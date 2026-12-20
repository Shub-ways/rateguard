package com.portfolio.ratelimiter.playground;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;

/**
 * The playground against the real thing: two unmodified RateGuard services in their own JVMs, one
 * real Redis, and a minimal round-robin balancer standing in for nginx (the real nginx is covered by
 * scripts/verify-playground.ps1). Skipped, not failed, when Docker is unavailable.
 */
@Testcontainers(disabledWithoutDocker = true)
class RealBackendIntegrationTest {

    private static final long WINDOW_MS = 600_000;
    private static final int KEYS_PER_TEST = 4;

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4.2-alpine")).withExposedPorts(6379);

    private static final List<String> KEYS = new ArrayList<>();
    private static final AtomicInteger nextKey = new AtomicInteger();
    private static final List<AutoCloseable> running = new ArrayList<>();
    private static URI balancer;
    private static URI shortWindow;

    @BeforeAll
    static void startBackends() throws Exception {
        BackendClient.disableAutomaticRetries();
        for (int i = 0; i < 24; i++) {
            KEYS.add("integration-key-%04d".formatted(i));
        }
        ChildProcess a = rateGuard("app-a", "5", WINDOW_MS + "ms");
        ChildProcess b = rateGuard("app-b", "5", WINDOW_MS + "ms");
        ChildProcess c = rateGuard("app-c", "1", "10ms");
        for (ChildProcess p : List.of(a, b, c)) {
            p.awaitHealthy();
        }
        balancer = roundRobin(a.port, b.port);
        shortWindow = URI.create("http://127.0.0.1:" + c.port);
    }

    @AfterAll
    static void stopBackends() throws Exception {
        for (AutoCloseable c : running) {
            c.close();
        }
    }

    private static ChildProcess rateGuard(String name, String limit, String window) throws Exception {
        Map<String, String> env = new HashMap<>(Map.of(
                "RATEGUARD_BACKEND", "REDIS", "RATEGUARD_LIMIT", limit, "RATEGUARD_WINDOW", window,
                "RATEGUARD_API_KEYS", String.join(",", KEYS), "RATEGUARD_INSTANCEID", name,
                "REDIS_HOST", REDIS.getHost(), "REDIS_PORT", String.valueOf(REDIS.getMappedPort(6379))));
        ChildProcess process = new ChildProcess(Path.of("../rateguard-service/target/classes"),
                "com.portfolio.ratelimiter.service.RateGuardApplication", env);
        running.add(process);
        return process;
    }

    private static URI roundRobin(int... ports) throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        AtomicInteger turn = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 50);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            try (exchange) {
                int port = ports[Math.floorMod(turn.getAndIncrement(), ports.length)];
                HttpResponse<byte[]> r = http.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + exchange.getRequestURI()))
                                .header("X-API-Key", exchange.getRequestHeaders().getFirst("X-API-Key")).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                r.headers().map().forEach((k, v) -> {
                    if (!Set.of("transfer-encoding", "connection", "date", "content-length").contains(k.toLowerCase())) {
                        exchange.getResponseHeaders().put(k, v);
                    }
                });
                exchange.sendResponseHeaders(r.statusCode(), r.body().length);
                exchange.getResponseBody().write(r.body());
            } catch (InterruptedException e) {
                throw new java.io.IOException(e);
            }
        });
        server.start();
        running.add(() -> server.stop(0));
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    /** Each test gets keys, and therefore quotas, that no other test uses. */
    private static PlaygroundInstance playground(URI target) {
        int from = nextKey.getAndAdd(KEYS_PER_TEST);
        return new PlaygroundInstance(target, KEYS.subList(from, from + KEYS_PER_TEST),
                "playground.quota-window=" + WINDOW_MS + "ms");
    }

    private static JsonNode run(PlaygroundInstance app, String client, int count, int concurrency) throws Exception {
        return app.run(client, count, concurrency).json();
    }

    private static int status(JsonNode report, String code) {
        return report.get("statusCounts").path(code).asInt(0);
    }

    private static String header(JsonNode result, String name) {
        for (JsonNode h : result.get("headers")) {
            if (h.get("name").asString().equalsIgnoreCase(name)) {
                return h.get("value").asString();
            }
        }
        return null;
    }

    @Test
    void sequentialBurstShowsOneQuotaSharedByBothInstances() throws Exception {
        waitForRoomInWindow();
        try (PlaygroundInstance app = playground(balancer)) {
            JsonNode report = run(app, "client-a", 12, 1);
            assertThat(status(report, "200")).isEqualTo(5);
            assertThat(status(report, "429")).isEqualTo(7);
            assertThat(report.get("limit").asInt()).isEqualTo(5);
            assertThat(report.get("quotaRenewedDuringRun").asBoolean()).isFalse();
            assertThat(report.get("instances").get("app-a").asInt()).isEqualTo(6);
            assertThat(report.get("instances").get("app-b").asInt()).isEqualTo(6);
            JsonNode results = report.get("results");
            for (int i = 0; i < 5; i++) {
                assertThat(header(results.get(i), RunReport.REMAINING)).isEqualTo(String.valueOf(4 - i));
                assertThat(results.get(i).get("body").asString()).contains("\"status\":\"ok\"");
            }
            assertThat(header(results.get(0), RunReport.INSTANCE))
                    .isNotEqualTo(header(results.get(1), RunReport.INSTANCE));
            assertThat(results.get(11).get("body").asString()).contains("rate_limit_exceeded");
            assertThat(Long.parseLong(header(results.get(11), "Retry-After"))).isBetween(1L, WINDOW_MS / 1000);
        }
    }

    @Test
    void parallelBurstAcceptsExactlyTheLimitAndClientsAreIndependent() throws Exception {
        waitForRoomInWindow();
        try (PlaygroundInstance app = playground(balancer)) {
            assertThat(status(run(app, "client-a", 20, 5), "200")).isEqualTo(5);
            JsonNode b = run(app, "client-b", 1, 1);
            assertThat(header(b.get("results").get(0), RunReport.REMAINING)).isEqualTo("4");
        }
    }

    @Test
    void newIdentityHasAFreshQuotaAndDeletesNothingInRedis() throws Exception {
        waitForRoomInWindow();
        try (PlaygroundInstance app = playground(balancer)) {
            run(app, "client-a", 6, 1);
            run(app, "client-b", 2, 1);
            Set<String> before = redisKeys();
            assertThat(app.post("/playground/api/clients/client-a/reset", "{}").status()).isEqualTo(200);

            JsonNode fresh = run(app, "client-a", 1, 1);
            assertThat(header(fresh.get("results").get(0), RunReport.REMAINING)).isEqualTo("4");
            JsonNode b = run(app, "client-b", 1, 1);
            assertThat(header(b.get("results").get(0), RunReport.REMAINING)).as("other client").isEqualTo("2");
            assertThat(redisKeys()).containsAll(before).hasSize(before.size() + 1);
        }
    }

    @Test
    void redisOutageIsShownAsTheBackendsReal503AndRecovers() throws Exception {
        waitForRoomInWindow();
        try (PlaygroundInstance app = playground(balancer)) {
            assertThat(status(run(app, "client-a", 1, 1), "200")).isEqualTo(1);
            REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
            try {
                JsonNode down = run(app, "client-b", 2, 2);
                assertThat(status(down, "503")).isEqualTo(2);
                JsonNode first = down.get("results").get(0);
                assertThat(first.get("body").asString()).contains("rate_limiter_unavailable");
                assertThat(header(first, "Retry-After")).isEqualTo("5");
                assertThat(header(first, RunReport.REMAINING)).isNull();
            } finally {
                REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
            }
            Thread.sleep(1000);
            assertThat(status(run(app, "client-a", 1, 1), "200")).as("recovered").isEqualTo(1);
        }
    }

    @Test
    void burstAcrossWindowBoundariesIsFlaggedInsteadOfLookingLikeAViolation() throws Exception {
        try (PlaygroundInstance app = playground(shortWindow)) { // limit 1 per 10 ms
            JsonNode report = run(app, "client-a", 20, 1);
            assertThat(status(report, "200")).isGreaterThan(1);
            assertThat(report.get("quotaRenewedDuringRun").asBoolean()).isTrue();
        }
    }

    @Test
    void keysTheBackendDoesNotKnowGetItsReal401() throws Exception {
        try (PlaygroundInstance app = new PlaygroundInstance(balancer,
                List.of("not-accepted-key-01", "not-accepted-key-02", "not-accepted-key-03"))) {
            JsonNode report = run(app, "client-a", 1, 1);
            assertThat(status(report, "401")).isEqualTo(1);
            assertThat(report.get("results").get(0).get("body").asString()).contains("invalid_api_key");
        }
    }

    // ---- helpers ----

    private static String redisCli(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("redis-cli"));
        command.addAll(List.of(args));
        return REDIS.execInContainer(command.toArray(String[]::new)).getStdout().trim();
    }

    /** Ignores the 10 ms windows of app-c, whose keys come and go. */
    private static Set<String> redisKeys() throws Exception {
        return Set.copyOf(redisCli("--scan", "--pattern", "rateguard:fw:5:*").lines().toList());
    }

    private static void waitForRoomInWindow() throws Exception {
        String[] time = redisCli("TIME").split("\\R");
        long nowMs = Long.parseLong(time[0].trim()) * 1000 + Long.parseLong(time[1].trim()) / 1000;
        long left = WINDOW_MS - nowMs % WINDOW_MS;
        if (left < 15_000) {
            Thread.sleep(left + 50);
        }
    }
}
