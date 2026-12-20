package com.portfolio.ratelimiter.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.core.Algorithm;
import com.portfolio.ratelimiter.core.FixedWindowRateLimiter;
import com.portfolio.ratelimiter.core.RateLimitResult;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.core.SlidingWindowCounterRateLimiter;
import com.portfolio.ratelimiter.core.SlidingWindowLogRateLimiter;
import com.portfolio.ratelimiter.core.TokenBucketRateLimiter;
import com.portfolio.ratelimiter.redis.RedisFixedWindowRateLimiter;
import com.portfolio.ratelimiter.redis.RedisSlidingWindowLogRateLimiter;
import com.portfolio.ratelimiter.redis.RedisTokenBucketRateLimiter;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import com.portfolio.ratelimiter.spring.identity.ApiKeyClientIdentifier;
import com.portfolio.ratelimiter.spring.identity.ClientIdentifier;
import com.portfolio.ratelimiter.spring.identity.IpClientIdentifier;
import io.lettuce.core.resource.ClientResources;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;

/** Configuration binding, algorithm selection and fail-fast validation, without starting a server. */
class RateGuardConfigurationTest {

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RateGuardAutoConfiguration.class))
            .withPropertyValues("rateguard.protected-paths=/api/**");

    @ParameterizedTest(name = "{0}")
    @EnumSource(Algorithm.class)
    void selectsTheConfiguredAlgorithm(Algorithm algorithm) {
        Class<?> expected = switch (algorithm) {
            case FIXED_WINDOW -> FixedWindowRateLimiter.class;
            case SLIDING_WINDOW_LOG -> SlidingWindowLogRateLimiter.class;
            case SLIDING_WINDOW_COUNTER -> SlidingWindowCounterRateLimiter.class;
            case TOKEN_BUCKET -> TokenBucketRateLimiter.class;
        };
        runner.withPropertyValues("rateguard.algorithm=" + algorithm.name(),
                        "rateguard.client-identification.api-keys=k1")
                .run(ctx -> assertThat(ctx.getBean(RateLimiter.class)).isInstanceOf(expected));
    }

    @Test
    void defaultsToFixedWindowFivePerMinuteWithApiKeys() {
        runner.withPropertyValues("rateguard.client-identification.api-keys=k1").run(ctx -> {
            assertThat(ctx.getBean(RateLimiter.class)).isInstanceOf(FixedWindowRateLimiter.class);
            assertThat(ctx.getBean(ClientIdentifier.class)).isInstanceOf(ApiKeyClientIdentifier.class);
            RateLimitResult first = ctx.getBean(RateLimiter.class).tryAcquire("x");
            assertThat(first.limit()).isEqualTo(5);
            assertThat(first.remaining()).isEqualTo(4);
        });
    }

    @Test
    void tokenBucketOverridesAreApplied() {
        runner.withPropertyValues("rateguard.algorithm=TOKEN_BUCKET",
                        "rateguard.token-bucket.capacity=3",
                        "rateguard.token-bucket.refill-tokens=1",
                        "rateguard.token-bucket.refill-period=10s",
                        "rateguard.client-identification.api-keys=k1")
                .run(ctx -> {
                    RateLimiter limiter = ctx.getBean(RateLimiter.class);
                    for (int i = 0; i < 3; i++) {
                        assertThat(limiter.tryAcquire("x").limit()).isEqualTo(3);
                    }
                    RateLimitResult rejected = limiter.tryAcquire("x");
                    assertThat(rejected.allowed()).isFalse();
                    assertThat(rejected.retryAfter().toMillis()).isBetween(9_000L, 10_000L);
                });
    }

    @Test
    void apiKeyModeWithoutKeysFailsStartup() {
        runner.run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).rootCause()
                    .hasMessageContaining("requires at least one key");
        });
        runner.withPropertyValues("rateguard.client-identification.api-keys= , ")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void ipModeNeedsNoKeys() {
        runner.withPropertyValues("rateguard.client-identification.mode=IP")
                .run(ctx -> assertThat(ctx.getBean(ClientIdentifier.class))
                        .isInstanceOf(IpClientIdentifier.class));
    }

    @Test
    void invalidPolicyFailsStartup() {
        runner.withPropertyValues("rateguard.limit=0", "rateguard.client-identification.mode=IP")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("rateguard.window=0s", "rateguard.client-identification.mode=IP")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("rateguard.algorithm=LEAKY_BUCKET", "rateguard.client-identification.mode=IP")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void startupFailureNeverPrintsApiKeys() {
        runner.withPropertyValues("rateguard.limit=0",
                        "rateguard.client-identification.api-keys=super-secret-key")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    Throwable t = ctx.getStartupFailure();
                    while (t != null) {
                        assertThat(String.valueOf(t.getMessage())).doesNotContain("super-secret-key");
                        t = t.getCause();
                    }
                });
    }

    @Test
    void redisBackendSelectsDistributedFixedWindowAndTokenBucket() {
        WebApplicationContextRunner redisRunner = runner
                .withBean(LettuceConnectionFactory.class, () -> new LettuceConnectionFactory())
                .withPropertyValues("rateguard.backend=REDIS", "rateguard.client-identification.api-keys=k1");
        redisRunner.withPropertyValues("rateguard.algorithm=FIXED_WINDOW")
                .run(ctx -> assertThat(ctx.getBean(RateLimiter.class)).isInstanceOf(RedisFixedWindowRateLimiter.class));
        redisRunner.withPropertyValues("rateguard.algorithm=TOKEN_BUCKET")
                .run(ctx -> assertThat(ctx.getBean(RateLimiter.class)).isInstanceOf(RedisTokenBucketRateLimiter.class));
    }

    @Test
    void redisBackendSelectsDistributedSlidingWindowLog() {
        runner.withBean(LettuceConnectionFactory.class, () -> new LettuceConnectionFactory())
                .withPropertyValues("rateguard.backend=REDIS", "rateguard.algorithm=SLIDING_WINDOW_LOG",
                        "rateguard.client-identification.api-keys=k1")
                .run(ctx -> assertThat(ctx.getBean(RateLimiter.class))
                        .isInstanceOf(RedisSlidingWindowLogRateLimiter.class));
    }

    @Test
    void oversizedRedisSlidingWindowLogFailsStartupWhileOtherAlgorithmsAcceptTheSameLimit() {
        WebApplicationContextRunner large = runner
                .withBean(LettuceConnectionFactory.class, () -> new LettuceConnectionFactory())
                .withPropertyValues("rateguard.limit=10001", "rateguard.client-identification.api-keys=k1");
        large.withPropertyValues("rateguard.backend=REDIS", "rateguard.algorithm=SLIDING_WINDOW_LOG").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).rootCause()
                    .hasMessageContaining("at most 10000, was 10001").hasMessageContaining("TOKEN_BUCKET");
        });
        for (String other : new String[] {"REDIS:FIXED_WINDOW", "REDIS:TOKEN_BUCKET", "IN_MEMORY:SLIDING_WINDOW_LOG"}) {
            String[] backendAndAlgorithm = other.split(":");
            large.withPropertyValues("rateguard.backend=" + backendAndAlgorithm[0],
                            "rateguard.algorithm=" + backendAndAlgorithm[1])
                    .run(ctx -> assertThat(ctx).as(other).hasNotFailed());
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Algorithm.class, names = "SLIDING_WINDOW_COUNTER")
    void redisBackendRefusesAlgorithmsItDoesNotImplement(Algorithm algorithm) {
        runner.withBean(LettuceConnectionFactory.class, () -> new LettuceConnectionFactory())
                .withPropertyValues("rateguard.backend=REDIS", "rateguard.algorithm=" + algorithm.name(),
                        "rateguard.client-identification.api-keys=k1")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).rootCause()
                            .hasMessageContaining("not supported with rateguard.backend=REDIS");
                });
    }

    @Test
    void invalidRedisSettingsFailStartup() {
        runner.withPropertyValues("rateguard.client-identification.mode=IP",
                        "rateguard.redis.failure-mode=SOMETIMES")
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withPropertyValues("rateguard.client-identification.mode=IP",
                        "rateguard.redis.unavailable-retry-after=0s")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void lostRedisConnectionsAreRetriedAtLeastOncePerSecond() {
        AtomicReference<ClientResources> used = new AtomicReference<>();
        runner.withBean(LettuceConnectionFactory.class, () -> new LettuceConnectionFactory())
                .withPropertyValues("rateguard.backend=REDIS", "rateguard.client-identification.mode=IP").run(ctx -> {
                    ClientResources resources = ctx.getBean(RateGuardRedisConnection.class).factory()
                            .getClientConfiguration().getClientResources().orElseThrow();
                    for (int attempt = 1; attempt <= 100; attempt++) {
                        assertThat(resources.reconnectDelay().createDelay(attempt))
                                .isLessThanOrEqualTo(Duration.ofSeconds(1));
                    }
                    used.set(resources);
                });
        assertThat(used.get().eventExecutorGroup().isShuttingDown()).as("closed with the application").isTrue();
    }

    @Test
    void filterCanBeDisabled() {
        runner.withPropertyValues("rateguard.enabled=false", "rateguard.client-identification.mode=IP")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(FilterRegistrationBean.class));
    }
}
