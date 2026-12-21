package com.portfolio.ratelimiter.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.core.RateLimitPolicy;
import com.portfolio.ratelimiter.redis.RedisFixedWindowRateLimiter;
import com.portfolio.ratelimiter.redis.RedisTime;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Route policies and client groups on a real Redis: their keys, quotas shared by several instances, one circuit
 * breaker for all of them, and LOCAL_FALLBACK per policy and group. Uses the application of {@link PolicyHttpTest}.
 */
@Testcontainers(disabledWithoutDocker = true)
class PolicyRedisTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4.2-alpine"))
            .withExposedPorts(6379);

    private static List<String> redis(String host, int port, String prefix, String... more) {
        List<String> settings = new ArrayList<>(List.of("--rateguard.backend=REDIS", "--spring.data.redis.host=" + host,
                "--spring.data.redis.port=" + port, "--rateguard.redis.key-prefix=" + prefix,
                "--spring.data.redis.timeout=500ms", "--spring.data.redis.connect-timeout=300ms"));
        settings.addAll(List.of(more));
        return settings;
    }

    private static ConfigurableApplicationContext start(List<String> redis, String... extra) {
        List<String> settings = new ArrayList<>(PolicyHttpTest.SETTINGS);
        settings.addAll(redis);
        return PolicyHttpTest.start(List.of(), settings, extra);
    }

    private static int status(ConfigurableApplicationContext app, String target, String key) throws Exception {
        return Integer.parseInt(PolicyHttpTest.get(app, target, "X-API-Key: " + key).substring(0, 3));
    }

    private static List<Integer> statuses(ConfigurableApplicationContext app, int count, String target, String key)
            throws Exception {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            statuses.add(status(app, target, key));
        }
        return statuses;
    }

    private static String clientId(String apiKey) throws Exception {
        return "key:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(apiKey.getBytes(StandardCharsets.UTF_8)));
    }

    private static StringRedisTemplate template() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        return new StringRedisTemplate(factory);
    }

    /** A port that nothing listens on: Redis is down from the start. */
    private static int closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Test
    void theDefaultQuotaKeepsItsKeysAndEveryOtherQuotaHasItsOwn() throws Exception {
        String prefix = "rg" + UUID.randomUUID().toString().substring(0, 8);
        try (var app = start(redis(REDIS.getHost(), REDIS.getMappedPort(6379), prefix),
                "--rateguard.group-limits.premium.limit=200")) {
            status(app, "/api/orders/a", "k-key-1");
            status(app, "/api/orders/a", "p-key-1");
            status(app, "/api/search/a", "k-key-1");
            status(app, "/api/search/a", "p-key-1");
            status(app, "/api/reports/a", "k-key-1");
            status(app, "/api/admin/a", "k-key-1");
        }
        String day = "86400000";
        String free = clientId("k-key-1");
        String premium = clientId("p-key-1");
        String legacy = prefix + ":fw:100:" + day + ":{" + free + "}";
        StringRedisTemplate redis = template();
        assertThat(redis.keys(prefix + "*")).containsExactlyInAnyOrder(
                legacy,
                prefix + ":p:default:premium:fw:200:" + day + ":{" + premium + "}",
                prefix + ":p:search:default:fw:2:" + day + ":{" + free + "}",
                prefix + ":p:search:premium:fw:5:" + day + ":{" + premium + "}",
                prefix + ":p:reports:default:fw:2:" + day + ":{" + free + "}",
                prefix + ":p:admin:default:fw:1:" + day + ":{" + free + "}");
        // The key that RateGuard 1.1.0 itself builds for the same settings, without any policy.
        assertThat(new RedisFixedWindowRateLimiter(redis, new RateLimitPolicy(100, Duration.ofDays(1)), prefix,
                RedisTime.server()).redisKey(free)).isEqualTo(legacy);
    }

    @Test
    void severalInstancesShareEachPolicysQuotaAndOnlyThat() throws Exception {
        List<String> settings = redis(REDIS.getHost(), REDIS.getMappedPort(6379), "rg" + UUID.randomUUID());
        try (var a = start(settings); var b = start(settings)) {
            assertThat(status(a, "/api/search/a", "k-key-2")).isEqualTo(200);
            assertThat(status(b, "/api/search/a", "k-key-2")).isEqualTo(200);
            assertThat(status(a, "/api/search/a", "k-key-2")).isEqualTo(429);
            assertThat(status(b, "/api/search/a", "k-key-2")).isEqualTo(429);
            assertThat(status(b, "/api/reports/a", "k-key-2")).as("its own quota").isEqualTo(200);
            assertThat(status(a, "/api/admin/a", "k-key-2")).isEqualTo(200);
            assertThat(status(b, "/api/admin/a", "k-key-2")).isEqualTo(429);
            assertThat(statuses(b, 4, "/api/search/a", "p-key-2")).containsExactly(200, 200, 200, 200);
            assertThat(statuses(a, 2, "/api/search/a", "p-key-2")).as("premium's 5, across both").containsExactly(200, 429);
        }
    }

    /** All quotas use one Redis: three failures on three policies open one circuit, which then spares all of them. */
    @Test
    void oneCircuitBreakerDetectsTheOutageForAllPolicies() throws Exception {
        try (var app = start(redis("localhost", closedPort(), "rg",
                "--rateguard.redis.circuit-breaker.failure-threshold=3",
                "--rateguard.redis.circuit-breaker.recovery-interval=1h"))) {
            assertThat(status(app, "/api/search/a", "k-key-3")).isEqualTo(503);
            assertThat(status(app, "/api/admin/a", "k-key-3")).isEqualTo(503);
            assertThat(status(app, "/api/orders/a", "p-key-3")).isEqualTo(503);
            MeterRegistry meters = app.getBean(MeterRegistry.class);
            assertThat(meters.get(RateGuardAutoConfiguration.METRIC_CIRCUIT_TRANSITIONS).tag("to", "open").counter()
                    .count()).isEqualTo(1);
            assertThat(meters.get(RateGuardAutoConfiguration.METRIC_CIRCUIT_STATE).tag("state", "open").gauge().value())
                    .isEqualTo(1);
            long started = System.nanoTime();
            for (String path : List.of("/api/search/a", "/api/admin/a", "/api/reports/a", "/api/orders/a")) {
                assertThat(statuses(app, 3, path, "k-key-3")).containsOnly(503);
            }
            assertThat(Duration.ofNanos(System.nanoTime() - started)).as("no request waited for Redis")
                    .isLessThan(Duration.ofSeconds(3));
            assertThat(meters.get(RateGuardAutoConfiguration.METRIC_CIRCUIT_SKIPPED).functionCounter().count())
                    .isEqualTo(12);
            assertThat(meters.get(RateGuardAutoConfiguration.METRIC_CIRCUIT_TRANSITIONS).tag("to", "open").counter()
                    .count()).isEqualTo(1);
        }
    }

    @Test
    void failOpenLetsEveryPolicyThroughWithoutHeaders() throws Exception {
        try (var app = start(redis("localhost", closedPort(), "rg", "--rateguard.redis.failure-mode=FAIL_OPEN",
                "--rateguard.redis.circuit-breaker.failure-threshold=1",
                "--rateguard.redis.circuit-breaker.recovery-interval=1h"))) {
            for (String path : List.of("/api/search/a", "/api/admin/a", "/api/orders/a")) {
                assertThat(statuses(app, 3, path, "k-key-4")).containsOnly(200);
            }
            assertThat(PolicyHttpTest.get(app, "/api/admin/a", "X-API-Key: k-key-4")).doesNotContain("X-RateLimit-Limit");
        }
    }

    /** While Redis is down, each policy and group is limited by its own local share. */
    @Test
    void localFallbackKeepsEveryPolicyAndGroupApart() throws Exception {
        try (var app = start(redis("localhost", closedPort(), "rg", "--rateguard.redis.failure-mode=LOCAL_FALLBACK",
                "--rateguard.redis.local-fallback.max-clients=1000",
                "--rateguard.redis.circuit-breaker.failure-threshold=1",
                "--rateguard.redis.circuit-breaker.recovery-interval=1h"))) {
            assertThat(statuses(app, 3, "/api/search/a", "k-key-5")).containsExactly(200, 200, 429);
            assertThat(statuses(app, 2, "/api/admin/a", "k-key-5")).containsExactly(200, 429);
            assertThat(statuses(app, 3, "/api/reports/a", "k-key-5")).containsExactly(200, 200, 429);
            assertThat(statuses(app, 6, "/api/search/a", "p-key-5")).containsExactly(200, 200, 200, 200, 200, 429);
            String reply = PolicyHttpTest.get(app, "/api/orders/a", "X-API-Key: k-key-5");
            assertThat(reply).startsWith("200").contains("X-RateGuard-Enforcement: local").contains("X-RateLimit-Limit: 100");
            assertThat(status(app, "/api/orders/../admin/x", "k-key-6")).isEqualTo(200);
            assertThat(status(app, "/api/admin/x", "k-key-6")).as("charged locally under admin as well").isEqualTo(429);
        }
    }

    /** max-clients bounds the local buckets of all policies and groups together, not each one. */
    @Test
    void theFallbackCapacityIsSharedByAllPolicies() throws Exception {
        List<String> settings = new ArrayList<>(PolicyHttpTest.SETTINGS.stream()
                .filter(s -> !s.contains("groups.") && !s.contains("group-limits") && !s.contains("api-keys")).toList());
        settings.add("--rateguard.client-identification.mode=IP");
        settings.addAll(redis("localhost", closedPort(), "rg", "--rateguard.redis.failure-mode=LOCAL_FALLBACK",
                "--rateguard.redis.local-fallback.max-clients=2", "--rateguard.redis.circuit-breaker.failure-threshold=1",
                "--rateguard.redis.circuit-breaker.recovery-interval=1h"));
        try (var app = PolicyHttpTest.start(List.of(), settings)) {
            assertThat(status(app, "/api/search/a", "-")).isEqualTo(200);
            assertThat(status(app, "/api/admin/a", "-")).isEqualTo(200);
            assertThat(status(app, "/api/reports/a", "-")).as("a third bucket").isEqualTo(503);
            assertThat(status(app, "/api/orders/a", "-")).isEqualTo(503);
            assertThat(status(app, "/api/search/a", "-")).as("existing buckets keep working").isEqualTo(200);
            assertThat(app.getBean(ExpiredClientEvictor.class).evictNow()).isZero();
            assertThat(app.getBean(MeterRegistry.class).get(ExpiredClientEvictor.METRIC_FALLBACK_TRACKED).gauge().value())
                    .isEqualTo(2);
            assertThat(Set.of(status(app, "/api/admin/a", "-"))).containsExactly(429);
        }
    }
}
