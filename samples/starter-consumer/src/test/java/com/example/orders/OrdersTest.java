package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.ratelimiter.spring.RateGuardClock;
import com.portfolio.ratelimiter.spring.RateLimitFilter;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootVersion;

/**
 * What an application gets from the dependency and a few lines of application.yml. Tests that count requests stop
 * RateGuard's clock ({@link StoppedClock}), so that their window can't end half-way.
 */
class OrdersTest {

    private static Orders start(String... settings) {
        Orders orders = Orders.start(List.of(StoppedClock.class), settings);
        try {
            assertThat(orders.context().getBean(RateGuardClock.class).clock().instant()).as("RateGuard's clock")
                    .isEqualTo(StoppedClock.NOW);
        } catch (AssertionError e) {
            orders.close();
            throw e;
        }
        return orders;
    }

    @Test
    void threeRequestsPassAndTheFourthIsRejected() throws Exception {
        try (Orders orders = start()) {
            for (int remaining = 2; remaining >= 0; remaining--) {
                HttpResponse<String> allowed = orders.get("/api/orders");
                assertThat(allowed.statusCode()).isEqualTo(200);
                assertThat(allowed.body()).contains("order-1");
                assertThat(allowed.headers().firstValue("X-RateLimit-Remaining")).hasValue(String.valueOf(remaining));
            }
            HttpResponse<String> rejected = orders.get("/api/orders");
            assertThat(rejected.statusCode()).isEqualTo(429);
            assertThat(rejected.body()).contains("rate_limit_exceeded").doesNotContain("order-1");
            assertThat(rejected.headers().firstValue("Retry-After")).isPresent();
            assertThat(orders.statuses(5, "/about")).as("not a protected path").containsOnly(200);
            assertThat(orders.get("/actuator/health").statusCode()).as("health is unaffected").isEqualTo(200);
            System.out.printf("EVIDENCE Spring Boot %s, Java %s: 200, 200, 200, 429%n", SpringBootVersion.getVersion(),
                    Runtime.version());
        }
    }

    @Test
    void canBeSwitchedOff() throws Exception {
        try (Orders orders = Orders.start("--rateguard.enabled=false", "--rateguard.protected-paths=")) {
            assertThat(orders.statuses(10, "/api/orders")).containsOnly(200);
            assertThat(orders.get("/api/orders").headers().firstValue("X-RateLimit-Limit")).isEmpty();
        }
    }

    @Test
    void theClientIdentifierCanBeReplaced() throws Exception {
        try (Orders orders = start("--spring.profiles.active=per-tenant")) {
            assertThat(orders.statuses(4, "/api/orders", "X-Tenant", "a")).containsExactly(200, 200, 200, 429);
            assertThat(orders.statuses(1, "/api/orders", "X-Tenant", "b")).containsExactly(200);
            assertThat(orders.get("/api/orders").body()).contains("missing_tenant");
        }
    }

    @Test
    void doesNotStartWithoutProtectedPaths() {
        assertThatThrownBy(() -> Orders.start("--rateguard.protected-paths=").close())
                .hasStackTraceContaining("rateguard.protected-paths must be set");
    }

    @Test
    void theRedisBackendAsksForTheMissingClient() {
        assertThatThrownBy(() -> Orders.start("--rateguard.backend=REDIS").close())
                .hasStackTraceContaining("spring-boot-starter-data-redis");
    }

    @Test
    void rateGuardComesFromItsJarAndBringsNoRedisClient() {
        assertThat(RateLimitFilter.class.getProtectionDomain().getCodeSource().getLocation().getPath())
                .contains("rateguard-spring-boot-starter").endsWith(".jar");
        for (String name : new String[] {"io.lettuce.core.RedisClient", "io.netty.channel.Channel",
                "org.springframework.data.redis.core.RedisTemplate"}) {
            assertThatThrownBy(() -> Class.forName(name)).isInstanceOf(ClassNotFoundException.class);
        }
    }
}
