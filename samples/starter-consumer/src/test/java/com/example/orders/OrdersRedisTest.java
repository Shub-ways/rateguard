package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootVersion;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/** One quota for all instances in a real Redis. Needs Docker and the Maven profile "redis". */
@Tag("redis")
class OrdersRedisTest {

    /**
     * RateGuard's Redis timeout for these tests only; the production default stays 500 ms. RateGuard connects on the
     * first protected request, and Lettuce gives that connection's initialization (HELLO, CLIENT SETINFO) the same
     * limit as a command. In a cold JVM under the parallel builds of scripts/verify-starter.ps1 it took up to 705 ms
     * and was refused with 503 (see CONTRIBUTING.md). Applied to every test, as any of them may run first.
     */
    private static final String TIME_FOR_FIRST_CONNECTION = "--rateguard.redis.command-timeout=5s";

    private final GenericContainer<?> redis =
            new GenericContainer<>(DockerImageName.parse("redis:7.4.2-alpine")).withExposedPorts(6379);

    @BeforeEach
    void startRedis() {
        redis.start();
    }

    @AfterEach
    void stopRedis() {
        redis.stop();
    }

    private Orders start(String... more) {
        List<String> settings = new ArrayList<>(List.of("--rateguard.backend=REDIS", TIME_FOR_FIRST_CONNECTION,
                "--spring.data.redis.host=" + redis.getHost(), "--spring.data.redis.port=" + redis.getMappedPort(6379)));
        settings.addAll(List.of(more));
        return Orders.start(settings.toArray(String[]::new));
    }

    /** For failure messages: what each instance was asked and answered. */
    private static Supplier<String> requests(Orders... instances) {
        return () -> {
            List<String> histories = new ArrayList<>();
            for (int i = 0; i < instances.length; i++) {
                histories.add("instance " + (char) ('a' + i) + " " + instances[i].history());
            }
            return String.join(" | ", histories);
        };
    }

    @Test
    void twoInstancesShareOneQuotaAndRefuseWhenRedisIsGone() throws Exception {
        try (Orders a = start(); Orders b = start()) {
            List<Integer> statuses = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                statuses.add(a.get("/api/orders").statusCode());
                statuses.add(b.get("/api/orders").statusCode());
            }
            assertThat(statuses).as(requests(a, b)).containsExactly(200, 200, 200, 429, 429, 429);
            assertThat(redis.execInContainer("redis-cli", "--scan", "--pattern", "rateguard:*").getStdout().strip().lines())
                    .hasSize(1);
            redis.stop();
            HttpResponse<String> unavailable = a.get("/api/orders");
            assertThat(unavailable.statusCode()).as(requests(a, b)).isEqualTo(503);
            assertThat(unavailable.body()).as(requests(a, b)).contains("rate_limiter_unavailable");
            System.out.printf("EVIDENCE Spring Boot %s, Java %s, Redis, 2 instances: %s, without Redis 503%n",
                    SpringBootVersion.getVersion(), Runtime.version(), statuses);
        }
    }

    @Test
    void localFallbackKeepsLimitingWithoutRedis() throws Exception {
        try (Orders orders = start("--rateguard.redis.failure-mode=LOCAL_FALLBACK")) {
            assertThat(orders.get("/api/orders").headers().firstValue("X-RateGuard-Enforcement")).as(requests(orders))
                    .isEmpty();
            redis.stop();
            assertThat(orders.statuses(4, "/api/orders")).as(requests(orders)).containsExactly(200, 200, 200, 429);
            assertThat(orders.get("/api/orders").headers().firstValue("X-RateGuard-Enforcement")).as(requests(orders))
                    .hasValue("local");
        }
    }

    /** Each policy and group has its own quota, shared by both instances; the default quota keeps its 1.1.0 key. */
    @Test
    void routePoliciesAndGroupsAreSharedByAllInstances() throws Exception {
        String[] settings = PoliciesTest.SETTINGS.toArray(String[]::new);
        try (Orders a = start(settings); Orders b = start(settings)) {
            assertThat(a.statuses(1, "/api/orders/export", "X-API-Key", "free-1")).as(requests(a, b))
                    .containsExactly(200);
            assertThat(b.statuses(1, "/api/orders/export", "X-API-Key", "free-1")).as(requests(a, b))
                    .containsExactly(429);
            assertThat(b.statuses(2, "/api/orders/export", "X-API-Key", "premium-1")).as(requests(a, b))
                    .containsExactly(200, 200);
            assertThat(a.statuses(2, "/api/orders/export", "X-API-Key", "premium-1")).as(requests(a, b))
                    .containsExactly(200, 429);
            assertThat(a.statuses(2, "/api/orders", "X-API-Key", "free-1")).as(requests(a, b))
                    .containsExactly(200, 200);
            assertThat(b.statuses(2, "/api/orders", "X-API-Key", "free-1")).as(requests(a, b))
                    .containsExactly(200, 429);
            List<String> keys = redis.execInContainer("redis-cli", "--scan", "--pattern", "rateguard:*").getStdout()
                    .strip().lines().sorted().toList();
            assertThat(keys).hasSize(3);
            assertThat(keys.get(0)).startsWith("rateguard:fw:3:60000:{key:");
            assertThat(keys.get(1)).startsWith("rateguard:p:export:default:fw:1:86400000:{key:");
            assertThat(keys.get(2)).startsWith("rateguard:p:export:premium:fw:3:86400000:{key:");
            System.out.printf("EVIDENCE Spring Boot %s, Java %s, Redis, 2 instances, policies: export 1 / premium 3"
                    + " shared, keys %d%n", SpringBootVersion.getVersion(), Runtime.version(), keys.size());
        }
    }
}
