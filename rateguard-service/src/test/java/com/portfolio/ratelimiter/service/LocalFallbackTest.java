package com.portfolio.ratelimiter.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.portfolio.ratelimiter.core.InMemoryRateLimiter;
import com.portfolio.ratelimiter.core.RateLimitResult;
import com.portfolio.ratelimiter.spring.ExpiredClientEvictor;
import com.portfolio.ratelimiter.spring.LocalFallback;
import com.portfolio.ratelimiter.spring.RateGuardAutoConfiguration;
import com.portfolio.ratelimiter.spring.RateLimitFilter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * LOCAL_FALLBACK without Docker: HTTP behaviour with a switchable backend and a controlled clock,
 * and the configuration. Limit 5 per 60 s, the local share of 2 instances: 2 at once, then one per 24 s.
 */
@SpringBootTest(properties = {
        "rateguard.client-identification.mode=IP",
        "rateguard.redis.failure-mode=LOCAL_FALLBACK",
        "rateguard.redis.local-fallback.instances=2",
        "rateguard.redis.local-fallback.max-clients=3"
})
@AutoConfigureMockMvc
@Import({TestClockConfiguration.class, ToggleableBackend.Config.class})
class LocalFallbackTest {

    @Autowired
    MockMvc mvc;
    @Autowired
    ToggleableBackend backend;
    @Autowired
    MutableClock clock;
    @Autowired
    MeterRegistry meters;
    @Autowired
    ExpiredClientEvictor evictor;

    @BeforeEach
    void freshStart() {
        backend.setDown(false);
        clock.set((clock.millis() / 60_000 + 100) * 60_000);
        evictor.evictNow();
    }

    private ResultActions request(String ip) throws Exception {
        return mvc.perform(get("/api/v1/demo/resource").with(r -> {
            r.setRemoteAddr(ip);
            return r;
        }));
    }

    @Test
    void limitsLocallyDuringTheOutageAndSaysSo() throws Exception {
        request("10.0.0.1").andExpect(status().isOk())
                .andExpect(header().string(RateLimitFilter.LIMIT_HEADER, "5"))
                .andExpect(header().doesNotExist(RateLimitFilter.ENFORCEMENT_HEADER));
        double redisAllowed = outcome("allowed");
        double localAllowed = outcome("local_allowed");
        double localRejected = outcome("local_rejected");

        backend.setDown(true);
        for (int remaining = 1; remaining >= 0; remaining--) {
            request("10.0.0.1").andExpect(status().isOk())
                    .andExpect(header().string(RateLimitFilter.ENFORCEMENT_HEADER, "local"))
                    .andExpect(header().string(RateLimitFilter.LIMIT_HEADER, "2"))
                    .andExpect(header().string(RateLimitFilter.REMAINING_HEADER, String.valueOf(remaining)));
        }
        request("10.0.0.1").andExpect(status().isTooManyRequests())
                .andExpect(header().string(RateLimitFilter.ENFORCEMENT_HEADER, "local"))
                .andExpect(header().string(RateLimitFilter.RETRY_AFTER_HEADER, "24"))
                .andExpect(jsonPath("$.error").value("rate_limit_exceeded"));
        request("10.0.0.2").andExpect(status().isOk()); // another client has its own bucket

        assertThat(outcome("local_allowed") - localAllowed).isEqualTo(3);
        assertThat(outcome("local_rejected") - localRejected).isEqualTo(1);
        assertThat(outcome("allowed")).isEqualTo(redisAllowed);

        backend.setDown(false);
        request("10.0.0.1").andExpect(status().isOk())
                .andExpect(header().string(RateLimitFilter.REMAINING_HEADER, "3"))
                .andExpect(header().doesNotExist(RateLimitFilter.ENFORCEMENT_HEADER));

        backend.setDown(true); // the next outage continues with the same bucket
        request("10.0.0.1").andExpect(status().isTooManyRequests());
        clock.advance(24_000);
        request("10.0.0.1").andExpect(status().isOk());
    }

    @Test
    void refusesClientsBeyondTheMaximumWith503UntilIdleOnesAreEvicted() throws Exception {
        backend.setDown(true);
        for (int i = 1; i <= 3; i++) {
            request("10.0.1." + i).andExpect(status().isOk());
        }
        double failClosed = outcome("fail_closed");
        for (int i = 4; i <= 50; i++) {
            request("10.0.1." + i).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error").value("rate_limiter_unavailable"))
                    .andExpect(header().doesNotExist(RateLimitFilter.LIMIT_HEADER));
        }
        assertThat(outcome("fail_closed") - failClosed).isEqualTo(47);
        assertThat(meters.get(ExpiredClientEvictor.METRIC_FALLBACK_TRACKED).gauge().value()).isEqualTo(3);
        request("10.0.1.1").andExpect(status().isOk()); // known clients are not affected

        clock.advance(60_000);
        assertThat(evictor.evictNow()).isEqualTo(3);
        request("10.0.1.50").andExpect(status().isOk());
    }

    @Test
    void metricTagsNeverContainClients() throws Exception {
        backend.setDown(true);
        request("10.0.0.77");
        for (Meter meter : meters.getMeters()) {
            if (meter.getId().getName().startsWith("rateguard")) {
                assertThat(meter.getId().toString()).doesNotContain("10.0.0.77");
            }
        }
    }

    private double outcome(String outcome) {
        return meters.get(RateLimitFilter.METRIC_REQUESTS).tag("outcome", outcome).counter().count();
    }

    // ---- configuration ----

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RateGuardAutoConfiguration.class))
            .withPropertyValues("rateguard.protected-paths=/api/**", "rateguard.client-identification.mode=IP");

    private void fallbackOf(Consumer<InMemoryRateLimiter<?>> check, String... properties) {
        runner.withPropertyValues("rateguard.redis.failure-mode=LOCAL_FALLBACK").withPropertyValues(properties)
                .run(ctx -> check.accept(ctx.getBean(LocalFallback.class).limiter().orElseThrow()));
    }

    @Test
    void isOffUnlessChosen() {
        runner.run(ctx -> assertThat(ctx.getBean(LocalFallback.class).limiter()).isEmpty());
        runner.withPropertyValues("rateguard.redis.failure-mode=FAIL_OPEN")
                .run(ctx -> assertThat(ctx.getBean(LocalFallback.class).limiter()).isEmpty());
    }

    @Test
    void sharesKeepTheConfiguredRateWithoutRounding() {
        fallbackOf(limiter -> {
            assertThat(limiter.tryAcquire("x")).isEqualTo(RateLimitResult.allow(5, 4));
        });
        // 10 per 60 s over 3 instances: 3 at once, then one every 18 s = 10 per 180 s on each instance.
        fallbackOf(limiter -> {
            for (int i = 0; i < 3; i++) {
                assertThat(limiter.allowRequest("x")).isTrue();
            }
            RateLimitResult rejected = limiter.tryAcquire("x");
            assertThat(rejected.limit()).isEqualTo(3);
            assertThat(rejected.retryAfter()).isBetween(Duration.ofSeconds(16), Duration.ofSeconds(18));
        }, "rateguard.limit=10", "rateguard.redis.local-fallback.instances=3");
        // More instances than requests: one request each, the rate is still shared.
        fallbackOf(limiter -> {
            assertThat(limiter.tryAcquire("x")).isEqualTo(RateLimitResult.allow(1, 0));
            assertThat(limiter.tryAcquire("x").retryAfter())
                    .isBetween(Duration.ofSeconds(118), Duration.ofSeconds(120));
        }, "rateguard.limit=5", "rateguard.redis.local-fallback.instances=10");
    }

    @Test
    void usesTheTokenBucketSettingsOnlyForThatAlgorithm() {
        String[] bucket = {"rateguard.token-bucket.capacity=8", "rateguard.token-bucket.refill-tokens=1",
                "rateguard.token-bucket.refill-period=10s", "rateguard.redis.local-fallback.instances=2"};
        fallbackOf(limiter -> {
            for (int i = 0; i < 4; i++) {
                assertThat(limiter.tryAcquire("x").limit()).isEqualTo(4);
            }
            assertThat(limiter.tryAcquire("x").retryAfter())
                    .isBetween(Duration.ofSeconds(18), Duration.ofSeconds(20));
        }, "rateguard.algorithm=TOKEN_BUCKET", bucket[0], bucket[1], bucket[2], bucket[3]);
        fallbackOf(limiter -> assertThat(limiter.tryAcquire("x").limit()).isEqualTo(2),
                "rateguard.algorithm=SLIDING_WINDOW_LOG", bucket[0], bucket[1], bucket[2], bucket[3]);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rateguard.redis.circuit-breaker.failure-threshold=0",
            "rateguard.redis.circuit-breaker.recovery-interval=0s",
            "rateguard.redis.local-fallback.instances=0",
            "rateguard.redis.local-fallback.max-clients=0"
    })
    void invalidSettingsFailStartup(String property) {
        runner.withPropertyValues(property).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining(property.split("=")[0]);
        });
    }

    @Test
    void everyConfiguredApiKeyMustFitIntoTheFallback() {
        WebApplicationContextRunner keys = runner.withPropertyValues("rateguard.client-identification.mode=API_KEY",
                "rateguard.client-identification.api-keys=secret-a,secret-b,secret-c",
                "rateguard.redis.local-fallback.max-clients=2");
        keys.run(ctx -> assertThat(ctx).as("irrelevant in other modes").hasNotFailed());
        keys.withPropertyValues("rateguard.redis.failure-mode=LOCAL_FALLBACK").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("number of configured API keys (3)")
                    .hasMessageNotContaining("secret");
        });
    }
}
