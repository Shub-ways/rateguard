package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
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
        List<String> settings = new ArrayList<>(List.of("--rateguard.backend=REDIS",
                "--spring.data.redis.host=" + redis.getHost(), "--spring.data.redis.port=" + redis.getMappedPort(6379)));
        settings.addAll(List.of(more));
        return Orders.start(settings.toArray(String[]::new));
    }

    @Test
    void twoInstancesShareOneQuotaAndRefuseWhenRedisIsGone() throws Exception {
        try (Orders a = start(); Orders b = start()) {
            List<Integer> statuses = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                statuses.add(a.get("/api/orders").statusCode());
                statuses.add(b.get("/api/orders").statusCode());
            }
            assertThat(statuses).containsExactly(200, 200, 200, 429, 429, 429);
            assertThat(redis.execInContainer("redis-cli", "--scan", "--pattern", "rateguard:*").getStdout().strip().lines())
                    .hasSize(1);
            redis.stop();
            HttpResponse<String> unavailable = a.get("/api/orders");
            assertThat(unavailable.statusCode()).isEqualTo(503);
            assertThat(unavailable.body()).contains("rate_limiter_unavailable");
            System.out.printf("EVIDENCE Spring Boot %s, Java %s, Redis, 2 instances: %s, without Redis 503%n",
                    SpringBootVersion.getVersion(), Runtime.version(), statuses);
        }
    }

    @Test
    void localFallbackKeepsLimitingWithoutRedis() throws Exception {
        try (Orders orders = start("--rateguard.redis.failure-mode=LOCAL_FALLBACK")) {
            assertThat(orders.get("/api/orders").headers().firstValue("X-RateGuard-Enforcement")).isEmpty();
            redis.stop();
            assertThat(orders.statuses(4, "/api/orders")).containsExactly(200, 200, 200, 429);
            assertThat(orders.get("/api/orders").headers().firstValue("X-RateGuard-Enforcement")).hasValue("local");
        }
    }

    /** Each policy and group has its own quota, shared by both instances; the default quota keeps its 1.1.0 key. */
    @Test
    void routePoliciesAndGroupsAreSharedByAllInstances() throws Exception {
        String[] settings = PoliciesTest.SETTINGS.toArray(String[]::new);
        try (Orders a = start(settings); Orders b = start(settings)) {
            assertThat(a.statuses(1, "/api/orders/export", "X-API-Key", "free-1")).containsExactly(200);
            assertThat(b.statuses(1, "/api/orders/export", "X-API-Key", "free-1")).containsExactly(429);
            assertThat(b.statuses(2, "/api/orders/export", "X-API-Key", "premium-1")).containsExactly(200, 200);
            assertThat(a.statuses(2, "/api/orders/export", "X-API-Key", "premium-1")).containsExactly(200, 429);
            assertThat(a.statuses(2, "/api/orders", "X-API-Key", "free-1")).containsExactly(200, 200);
            assertThat(b.statuses(2, "/api/orders", "X-API-Key", "free-1")).containsExactly(200, 429);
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
