package com.portfolio.ratelimiter.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.service.web.RateLimitFilter;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Circuit breaker and LOCAL_FALLBACK against a real Redis that is frozen (docker pause: commands
 * time out) or cut off (connections closed, new ones refused), and comes back with its data.
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisOutageTest {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4.2-alpine")).withExposedPorts(6379);

    private static final String KEY = "outage-client-one";
    private static final String OTHER = "outage-client-two";

    private final List<AppInstance> started = new ArrayList<>();
    private final String prefix = "outage-" + UUID.randomUUID().toString().substring(0, 8);
    private FaultProxy proxy;
    private boolean paused;

    @BeforeEach
    void startProxy() throws Exception {
        proxy = new FaultProxy(REDIS.getHost(), REDIS.getMappedPort(6379));
    }

    @AfterEach
    void cleanUp() throws Exception {
        if (paused) {
            unfreeze();
        }
        started.forEach(AppInstance::close);
        proxy.close();
    }

    private AppInstance start(String name, String failureMode, String algorithm, int limit) {
        Map<String, String> props = new HashMap<>(Map.of(
                "rateguard.backend", "REDIS",
                "rateguard.algorithm", algorithm,
                "rateguard.limit", String.valueOf(limit),
                "rateguard.window", "24h",
                "rateguard.client-identification.api-keys", KEY + "," + OTHER,
                "rateguard.redis.failure-mode", failureMode,
                "rateguard.redis.key-prefix", prefix,
                "rateguard.redis.local-fallback.instances", "2",
                "spring.data.redis.host", "localhost",
                "spring.data.redis.port", String.valueOf(proxy.port)));
        AppInstance app = AppInstance.start(name, props);
        started.add(app);
        return app;
    }

    @Test
    void frozenRedisCostsAFewTimeoutsAndThenNothing() throws Exception {
        AppInstance app = start("A", "FAIL_CLOSED", "FIXED_WINDOW", 1_000);
        assertThat(app.resource(KEY).statusCode()).isEqualTo(200);
        assertThat(circuit(app)).isEqualTo("closed");

        freeze();
        for (int i = 0; i < 5; i++) {
            assertThat(app.resource(KEY).statusCode()).isEqualTo(503);
        }
        assertThat(circuit(app)).isEqualTo("open");

        long from = System.nanoTime();
        int requests = 0;
        int slow = 0;
        while (System.nanoTime() - from < 3_000_000_000L) {
            long t0 = System.nanoTime();
            HttpResponse<String> r = app.resource(KEY);
            slow += System.nanoTime() - t0 > 400_000_000L ? 1 : 0;
            requests++;
            assertThat(r.statusCode()).isEqualTo(503);
            assertThat(r.headers().firstValue(RateLimitFilter.RETRY_AFTER_HEADER)).hasValue("5");
        }
        System.out.printf("EVIDENCE frozen Redis, open circuit: %d requests in 3 s from one thread, "
                + "%d waited for a timeout%n", requests, slow);
        // One probe per 1 s interval + 0.5 s timeout. Without the breaker: 6 requests, all slow.
        assertThat(slow).isBetween(1, 3);
        assertThat(requests).isGreaterThan(50);
        assertThat(metric(app, "rateguard.circuit.skipped", null)).isGreaterThan(50);

        unfreeze();
        assertThat(awaitRedisDecision(app).statusCode()).isEqualTo(200);
        assertThat(circuit(app)).isEqualTo("closed");
    }

    @ParameterizedTest
    @ValueSource(strings = {"FIXED_WINDOW", "SLIDING_WINDOW_LOG", "TOKEN_BUCKET"})
    void anExhaustedQuotaIsStillExhaustedAfterRecovery(String algorithm) throws Exception {
        AppInstance app = start("A", "LOCAL_FALLBACK", algorithm, 4);
        for (int i = 0; i < 4; i++) {
            assertThat(app.resource(KEY).statusCode()).isEqualTo(200);
        }
        assertThat(app.resource(KEY).statusCode()).isEqualTo(429);
        String key = redis("--scan", "--pattern", prefix + ":*");
        String stateBefore = redis("DUMP", key);
        assertThat(stateBefore).isNotBlank();

        proxy.cut();
        // The local bucket knows nothing about the used-up quota: this instance's half of it is granted again.
        assertThat(statuses(app, KEY, 5)).isEqualTo(Map.of(200, 2, 429, 3));

        // Nothing reached Redis (connection refused), and the outage reset nothing.
        if (!algorithm.equals("TOKEN_BUCKET")) { // its rejections store the refill progress
            assertThat(redis("DUMP", key)).isEqualTo(stateBefore);
        }
        proxy.restore();
        HttpResponse<String> first = awaitRedisDecision(app);
        assertThat(first.statusCode()).as("the probe itself is rejected, which still closes the circuit").isEqualTo(429);
        assertThat(circuit(app)).isEqualTo("closed");
        assertThat(app.resource(KEY).statusCode()).isEqualTo(429);
        assertThat(app.resource(OTHER).statusCode()).isEqualTo(200);
        if (!algorithm.equals("TOKEN_BUCKET")) {
            assertThat(redis("DUMP", key)).as("recovery wrote nothing for this client").isEqualTo(stateBefore);
        }
    }

    @Test
    void twoInstancesEnforceTheirLocalSharesConcurrentlyDuringAFreeze() throws Exception {
        AppInstance a = start("A", "LOCAL_FALLBACK", "FIXED_WINDOW", 20);
        AppInstance b = start("B", "LOCAL_FALLBACK", "FIXED_WINDOW", 20);
        for (AppInstance app : List.of(a, b)) { // one request of each client through Redis
            assertThat(app.resource(KEY).headers().firstValue(RateLimitFilter.ENFORCEMENT_HEADER)).isEmpty();
            app.resource(OTHER);
        }

        freeze();
        Map<String, Integer> outcome = new TreeMap<>();
        try (ExecutorService clients = Executors.newFixedThreadPool(40)) {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < 400; i++) {
                AppInstance app = i % 2 == 0 ? a : b;
                String client = i % 4 < 2 ? KEY : OTHER;
                results.add(clients.submit(() -> {
                    HttpResponse<String> r = app.resource(client);
                    assertThat(r.headers().firstValue(RateLimitFilter.ENFORCEMENT_HEADER)).hasValue("local");
                    assertThat(r.headers().firstValue(RateLimitFilter.LIMIT_HEADER)).hasValue("10");
                    return app.name + " " + client + " " + r.statusCode();
                }));
            }
            for (Future<String> result : results) {
                outcome.merge(result.get(), 1, Integer::sum);
            }
        }
        System.out.println("EVIDENCE 400 concurrent requests, frozen Redis, LOCAL_FALLBACK: " + outcome);
        for (String app : List.of("A", "B")) {
            for (String client : List.of(KEY, OTHER)) {
                assertThat(outcome).containsEntry(app + " " + client + " 200", 10)
                        .containsEntry(app + " " + client + " 429", 90);
            }
        }
        for (AppInstance app : List.of(a, b)) {
            assertThat(outcome(app, "local_allowed")).isEqualTo(20);
            assertThat(outcome(app, "local_rejected")).isEqualTo(180);
            assertThat(outcome(app, "allowed")).as("decided by Redis").isEqualTo(2);
            assertThat(outcome(app, "fail_open") + outcome(app, "fail_closed")).isZero();
            assertThat(metric(app, "rateguard.fallback.clients", null)).isEqualTo(2);
            assertThat(circuit(app)).isEqualTo("open");
        }

        unfreeze();
        for (AppInstance app : List.of(a, b)) {
            awaitRedisDecision(app);
            assertThat(circuit(app)).isEqualTo("closed");
        }
    }

    @Test
    void repeatedOutagesRecoverEachTimeWithoutANewLocalQuota() throws Exception {
        AppInstance app = start("A", "LOCAL_FALLBACK", "FIXED_WINDOW", 100);
        app.resource(KEY);
        for (int round = 0; round < 3; round++) {
            proxy.cut();
            statuses(app, KEY, 30);
            assertThat(circuit(app)).isEqualTo("open");
            proxy.restore();
            long t0 = System.nanoTime();
            assertThat(awaitRedisDecision(app).statusCode()).isEqualTo(200);
            System.out.printf("EVIDENCE recovery after refused connections, round %d: %d ms%n", round + 1,
                    (System.nanoTime() - t0) / 1_000_000);
            assertThat(circuit(app)).isEqualTo("closed");
        }
        assertThat(outcome(app, "local_allowed")).as("one local share of 50, not one per outage").isEqualTo(50);
        assertThat(metric(app, "rateguard.circuit.transitions", "to:closed")).isEqualTo(3);
    }

    @Test
    void failClosedNeverExceedsTheSharedQuotaWhenRedisFailsUnderRunningTraffic() throws Exception {
        AppInstance a = start("A", "FAIL_CLOSED", "FIXED_WINDOW", 300);
        AppInstance b = start("B", "FAIL_CLOSED", "FIXED_WINDOW", 300);
        a.resource(OTHER);
        b.resource(OTHER);
        AtomicBoolean stop = new AtomicBoolean();
        Map<Integer, Integer> total = new TreeMap<>();
        try (ExecutorService clients = Executors.newFixedThreadPool(16)) {
            List<Future<Map<Integer, Integer>>> results = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                AppInstance app = t % 2 == 0 ? a : b;
                results.add(clients.submit(() -> {
                    Map<Integer, Integer> seen = new TreeMap<>();
                    while (!stop.get()) {
                        seen.merge(app.resource(KEY).statusCode(), 1, Integer::sum);
                        Thread.sleep(20);
                    }
                    return seen;
                }));
            }
            Thread.sleep(150);
            proxy.cut(); // closes connections with requests in flight
            Thread.sleep(1_000);
            proxy.restore();
            awaitRedisDecision(a, OTHER);
            freeze(); // requests in flight now time out
            Thread.sleep(1_000);
            unfreeze();
            awaitRedisDecision(a, OTHER);
            awaitRedisDecision(b, OTHER);
            Thread.sleep(1_500);
            stop.set(true);
            for (Future<Map<Integer, Integer>> result : results) {
                result.get().forEach((status, count) -> total.merge(status, count, Integer::sum));
            }
        }
        System.out.println("EVIDENCE two instances, Redis cut off and frozen under traffic, quota 300: " + total);
        assertThat(total.keySet()).as("only normal answers and 503").isSubsetOf(200, 429, 503);
        assertThat(total).containsKeys(200, 503);
        assertThat(total.get(200)).isLessThanOrEqualTo(300);
        for (AppInstance app : List.of(a, b)) {
            assertThat(circuit(app)).isEqualTo("closed");
        }
    }

    @Test
    void withTheBreakerDisabledEveryRequestStillTriesRedis() throws Exception {
        started.add(AppInstance.start("A", Map.of(
                "rateguard.backend", "REDIS",
                "rateguard.client-identification.api-keys", KEY,
                "rateguard.redis.circuit-breaker.enabled", "false",
                "spring.data.redis.host", "localhost",
                "spring.data.redis.port", String.valueOf(proxy.port))));
        AppInstance app = started.getFirst();
        app.resource(KEY);
        freeze();
        for (int i = 0; i < 7; i++) {
            long t0 = System.nanoTime();
            assertThat(app.resource(KEY).statusCode()).isEqualTo(503);
            assertThat(System.nanoTime() - t0).isGreaterThan(400_000_000L);
        }
        assertThat(app.get("/actuator/metrics/rateguard.circuit.state", null).statusCode()).isEqualTo(404);
    }

    // ---- helpers ----

    private void freeze() {
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
        paused = true;
    }

    private void unfreeze() {
        REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        paused = false;
    }

    private static String redis(String... command) throws Exception {
        List<String> full = new ArrayList<>(List.of("redis-cli"));
        full.addAll(List.of(command));
        return REDIS.execInContainer(full.toArray(String[]::new)).getStdout().strip();
    }

    private static Map<Integer, Integer> statuses(AppInstance app, String client, int requests) throws Exception {
        Map<Integer, Integer> seen = new TreeMap<>();
        for (int i = 0; i < requests; i++) {
            seen.merge(app.resource(client).statusCode(), 1, Integer::sum);
        }
        return seen;
    }

    private static HttpResponse<String> awaitRedisDecision(AppInstance app) throws Exception {
        return awaitRedisDecision(app, KEY);
    }

    /** Polls until Redis, not the local fallback, decides a request; at most 5 s. */
    private static HttpResponse<String> awaitRedisDecision(AppInstance app, String client) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            HttpResponse<String> r = app.resource(client);
            if (r.headers().firstValue(RateLimitFilter.LIMIT_HEADER).isPresent()
                    && r.headers().firstValue(RateLimitFilter.ENFORCEMENT_HEADER).isEmpty()) {
                return r;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Redis did not take over again within 5 s");
    }

    private static String circuit(AppInstance app) throws Exception {
        List<String> current = new ArrayList<>();
        for (String state : List.of("closed", "open", "half_open")) {
            if (metric(app, "rateguard.circuit.state", "state:" + state) == 1) {
                current.add(state);
            }
        }
        assertThat(current).hasSize(1);
        return current.getFirst();
    }

    private static double outcome(AppInstance app, String outcome) throws Exception {
        return metric(app, RateLimitFilter.METRIC_REQUESTS, "outcome:" + outcome);
    }

    private static double metric(AppInstance app, String name, String tag) throws Exception {
        String body = app.get("/actuator/metrics/" + name + (tag == null ? "" : "?tag=" + tag), null).body();
        Matcher value = Pattern.compile("\"value\":([0-9.E]+)").matcher(body);
        assertThat(value.find()).as("%s %s: %s", name, tag, body).isTrue();
        return Double.parseDouble(value.group(1));
    }
}
