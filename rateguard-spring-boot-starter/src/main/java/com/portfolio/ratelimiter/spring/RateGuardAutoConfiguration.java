package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.core.CircuitBreakerRateLimiter;
import com.portfolio.ratelimiter.core.CircuitBreakerRateLimiter.State;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.spring.identity.ApiKeyClientIdentifier;
import com.portfolio.ratelimiter.spring.identity.ClientIdentifier;
import com.portfolio.ratelimiter.spring.identity.IpClientIdentifier;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.DispatcherType;
import java.time.Clock;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;

/**
 * Rate limiting for servlet-based applications, from {@code rateguard.*} settings alone.
 *
 * <p>Everything stays inside RateGuard: it defines no general-purpose beans (clock, scheduler, Redis
 * connection), and an application that sets {@code rateguard.enabled=false} gets no beans at all. An
 * application can define its own {@link RateLimiter}, {@link ClientIdentifier}, or
 * {@link RateLimitFilter} (as a bean or in a {@link FilterRegistrationBean}); RateGuard's then step aside.
 */
@AutoConfiguration(afterName = "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration")
@ConditionalOnWebApplication(type = Type.SERVLET)
@Conditional(OnRateGuardEnabled.class)
@EnableConfigurationProperties(RateGuardProperties.class)
@Import(RateGuardRedisConfiguration.class)
public class RateGuardAutoConfiguration {

    public static final String METRIC_CIRCUIT_STATE = "rateguard.circuit.state";
    public static final String METRIC_CIRCUIT_TRANSITIONS = "rateguard.circuit.transitions";
    public static final String METRIC_CIRCUIT_SKIPPED = "rateguard.circuit.skipped";

    private static final Logger log = LoggerFactory.getLogger(RateGuardAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    RateGuardClock rateGuardClock() {
        return new RateGuardClock(Clock.systemUTC());
    }

    /** Only reached if neither the application nor {@link RateGuardRedisConfiguration} defined a limiter. */
    @Bean
    @ConditionalOnMissingBean
    RateLimiter rateGuardRateLimiter(RateGuardProperties properties, RateGuardClock clock) {
        if (properties.backend() == RateGuardProperties.Backend.REDIS) {
            throw new IllegalStateException("rateguard.backend=REDIS needs a Redis client:"
                    + " add the dependency org.springframework.boot:spring-boot-starter-data-redis");
        }
        return RateLimiterFactory.inMemory(properties, clock.clock());
    }

    @Bean
    LocalFallback rateGuardLocalFallback(RateGuardProperties properties, RateGuardClock clock) {
        if (properties.redis().failureMode() != RateGuardProperties.FailureMode.LOCAL_FALLBACK) {
            return new LocalFallback(Optional.empty());
        }
        log.info("RateGuard: {} during Redis outages. Limits are then approximate: each instance counts alone",
                properties.redis().localFallback());
        return new LocalFallback(Optional.of(RateLimiterFactory.localFallback(properties, clock.clock())));
    }

    @Bean
    @ConditionalOnMissingBean
    ClientIdentifier rateGuardClientIdentifier(RateGuardProperties properties) {
        RateGuardProperties.ClientIdentification config = properties.clientIdentification();
        return switch (config.mode()) {
            case API_KEY -> new ApiKeyClientIdentifier(config.apiKeyHeader(), config.apiKeys());
            case IP -> new IpClientIdentifier();
        };
    }

    @Bean
    @ConditionalOnMissingBean(value = RateLimitFilter.class, parameterizedContainer = FilterRegistrationBean.class)
    FilterRegistrationBean<RateLimitFilter> rateGuardFilterRegistration(
            RateLimiter limiter, ClientIdentifier identifier, LocalFallback localFallback,
            RateGuardProperties properties, ObjectProvider<RedisBackend> redisBackend,
            ObjectProvider<MeterRegistry> meterRegistry) {
        MeterRegistry meters = meterRegistry.getIfAvailable(SimpleMeterRegistry::new);
        boolean redis = redisBackend.getIfAvailable() != null;
        RateLimiter guarded = redis && properties.redis().circuitBreaker().enabled()
                ? withCircuitBreaker(limiter, properties.redis().circuitBreaker(), meters)
                : limiter;
        RateLimitFilter filter = new RateLimitFilter(guarded, identifier,
                properties.protectedPaths(), properties.excludedPaths(),
                properties.algorithm().name(), meters,
                properties.redis().failureMode(), properties.redis().unavailableRetryAfter(),
                properties.instanceId(), localFallback.limiter().orElse(null));
        FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setName("rateGuardFilter");
        registration.addUrlPatterns("/*");
        registration.setDispatcherTypes(EnumSet.allOf(DispatcherType.class));
        registration.setOrder(properties.filterOrder());
        log.info("RateGuard protects {} except {}: limiter={}, limit={}, window={}, clientIdentifier={}, filterOrder={}{}",
                properties.protectedPaths(), properties.excludedPaths(), limiter.getClass().getSimpleName(),
                RateLimiterFactory.effectiveLimit(properties), properties.window(),
                identifier.getClass().getSimpleName(), properties.filterOrder(),
                redis ? ", redis.keyPrefix=" + properties.redis().keyPrefix()
                        + ", redis.failureMode=" + properties.redis().failureMode()
                        + ", redis.timeSource=" + properties.redis().timeSource()
                        + ", redis.circuitBreaker=" + properties.redis().circuitBreaker() : "");
        if (properties.window().toMillis() < 1_000) {
            log.warn("RateGuard: rateguard.window is only {} ms. A number without a unit means milliseconds;"
                    + " write e.g. 60s", properties.window().toMillis());
        }
        return registration;
    }

    private static RateLimiter withCircuitBreaker(RateLimiter limiter, RateGuardProperties.CircuitBreaker config,
                                                  MeterRegistry meters) {
        CircuitBreakerRateLimiter breaker = new CircuitBreakerRateLimiter(limiter, config.failureThreshold(),
                config.recoveryInterval(), (from, to) -> {
                    meters.counter(METRIC_CIRCUIT_TRANSITIONS, "to", tag(to)).increment();
                    // Not HALF_OPEN -> OPEN, which repeats for as long as the outage lasts.
                    if (from == State.CLOSED) {
                        log.warn("Circuit breaker opened after {} consecutive Redis failures; probing every {} ms",
                                config.failureThreshold(), config.recoveryInterval().toMillis());
                    } else if (to == State.CLOSED) {
                        log.info("Circuit breaker closed: Redis answers again");
                    }
                });
        for (State state : State.values()) {
            meters.counter(METRIC_CIRCUIT_TRANSITIONS, "to", tag(state));
            Gauge.builder(METRIC_CIRCUIT_STATE, breaker, b -> b.state() == state ? 1 : 0)
                    .description("1 for the circuit breaker's current state, 0 for the others")
                    .tag("state", tag(state))
                    .register(meters);
        }
        FunctionCounter.builder(METRIC_CIRCUIT_SKIPPED, breaker, CircuitBreakerRateLimiter::shortCircuitedCalls)
                .description("Decisions refused without calling Redis because the circuit was not closed")
                .register(meters);
        return breaker;
    }

    private static String tag(State state) {
        return state.name().toLowerCase(Locale.ROOT);
    }

    /** Not lazy: no other bean asks for it, so with lazy initialization it would never start. */
    @Bean
    @Lazy(false)
    ExpiredClientEvictor rateGuardClientEvictor(RateLimiter limiter, LocalFallback localFallback,
                                                RateGuardProperties properties,
                                                ObjectProvider<MeterRegistry> meterRegistry) {
        return new ExpiredClientEvictor(limiter, localFallback, properties.evictionInterval(),
                meterRegistry.getIfAvailable(SimpleMeterRegistry::new));
    }
}
