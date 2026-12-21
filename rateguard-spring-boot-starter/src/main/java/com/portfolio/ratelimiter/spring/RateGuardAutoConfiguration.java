package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.core.CircuitBreakerRateLimiter;
import com.portfolio.ratelimiter.core.CircuitBreakerRateLimiter.State;
import com.portfolio.ratelimiter.core.ClientCapacity;
import com.portfolio.ratelimiter.core.InMemoryRateLimiter;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.spring.RateGuardPolicies.Policy;
import com.portfolio.ratelimiter.spring.RateGuardPolicies.Quota;
import com.portfolio.ratelimiter.spring.RateGuardPolicies.QuotaLimiters;
import com.portfolio.ratelimiter.spring.identity.ApiKeyClientIdentifier;
import com.portfolio.ratelimiter.spring.identity.ClientGroupResolver;
import com.portfolio.ratelimiter.spring.identity.ClientIdentifier;
import com.portfolio.ratelimiter.spring.identity.IpClientIdentifier;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.DispatcherType;
import java.time.Clock;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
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
import org.springframework.core.env.Environment;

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
    /** Where Spring Boot puts Spring Security's filter chain by default. */
    private static final int SPRING_SECURITY_FILTER_ORDER = -100;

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

    /**
     * The route policies with their quotas. The default policy's quota for the group default is the
     * {@link RateLimiter} bean; the others are RateGuard's own, which an application's limiter can't replace.
     */
    @Bean
    RateGuardPolicies rateGuardPolicies(RateGuardProperties properties, RateLimiter limiter, RateGuardClock clock,
                                        ObjectProvider<QuotaLimiters> redisLimiters, ListableBeanFactory beans) {
        boolean ownLimiter = !Arrays.asList(beans.getBeanNamesForType(RateLimiter.class)).contains("rateGuardRateLimiter");
        if (ownLimiter && (!properties.policies().isEmpty() || !properties.groupLimits().isEmpty())) {
            throw new IllegalStateException("rateguard.policies and rateguard.group-limits need RateGuard's own limiters,"
                    + " but the application defines its own RateLimiter bean. Remove one of them");
        }
        ClientCapacity capacity = null;
        RateLimiter defaultFallback = null;
        if (properties.redis().failureMode() == RateGuardProperties.FailureMode.LOCAL_FALLBACK) {
            capacity = new ClientCapacity(properties.redis().localFallback().maxClients());
            defaultFallback = RateLimiterFactory.localFallback(properties, clock.clock(), capacity);
        }
        QuotaLimiters limiters = redisLimiters.getIfAvailable(
                () -> (policy, group, algorithm, quota) -> algorithm.inMemory(quota, clock.clock()));
        return RateGuardPolicies.of(properties, limiter, defaultFallback, limiters, clock.clock(), capacity);
    }

    @Bean
    LocalFallback rateGuardLocalFallback(RateGuardProperties properties, RateGuardPolicies policies) {
        if (properties.redis().failureMode() != RateGuardProperties.FailureMode.LOCAL_FALLBACK) {
            return new LocalFallback(Optional.empty());
        }
        log.info("RateGuard: {} during Redis outages, shared by all policies and groups. Limits are then"
                + " approximate: each instance counts alone", properties.redis().localFallback());
        return new LocalFallback(Optional.of(
                (InMemoryRateLimiter<?>) policies.all().getLast().defaultQuota().localFallback()));
    }

    @Bean
    @ConditionalOnMissingBean
    ClientIdentifier rateGuardClientIdentifier(RateGuardProperties properties) {
        RateGuardProperties.ClientIdentification config = properties.clientIdentification();
        return switch (config.mode()) {
            case API_KEY -> new ApiKeyClientIdentifier(config.apiKeyHeader(), config.apiKeys(), config.groupKeys());
            case IP -> new IpClientIdentifier();
        };
    }

    /** Groups from RateGuard's API keys, if clients are identified by them; otherwise everybody is in default. */
    @Bean
    @ConditionalOnMissingBean
    ClientGroupResolver rateGuardClientGroupResolver(ClientIdentifier identifier) {
        return new BuiltInGroupResolver(identifier instanceof ApiKeyClientIdentifier apiKeys ? apiKeys : null);
    }

    @Bean
    @ConditionalOnMissingBean(value = RateLimitFilter.class, parameterizedContainer = FilterRegistrationBean.class)
    FilterRegistrationBean<RateLimitFilter> rateGuardFilterRegistration(
            RateLimiter limiter, ClientIdentifier identifier, ClientGroupResolver groupResolver,
            RateGuardPolicies policies, RateGuardProperties properties, ObjectProvider<RedisBackend> redisBackend,
            ObjectProvider<MeterRegistry> meterRegistry, Environment environment) {
        checkGroups(properties, identifier, groupResolver,
                environment.getProperty("spring.security.filter.order", Integer.class, SPRING_SECURITY_FILTER_ORDER));
        MeterRegistry meters = meterRegistry.getIfAvailable(SimpleMeterRegistry::new);
        boolean redis = redisBackend.getIfAvailable() != null;
        RateGuardPolicies guarded = policies;
        if (redis && properties.redis().circuitBreaker().enabled()) {
            // One breaker for all quotas: they share one Redis, so an outage is detected once.
            CircuitBreakerRateLimiter breaker = withCircuitBreaker(limiter, properties.redis().circuitBreaker(), meters);
            guarded = policies.guarded(quotaLimiter -> quotaLimiter == limiter ? breaker : breaker.guard(quotaLimiter));
        }
        RateLimitFilter filter = new RateLimitFilter(guarded, identifier, groupResolver, meters,
                properties.redis().failureMode(), properties.redis().unavailableRetryAfter(), properties.instanceId());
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
        if (!properties.policies().isEmpty() || policies.all().stream().anyMatch(p -> !p.groupQuotas().isEmpty())) {
            log.info("RateGuard policies, first match wins: {}", policies.describe());
        }
        warnIfDefaultIsNotLeastPrivileged(policies);
        if (properties.window().toMillis() < 1_000) {
            log.warn("RateGuard: rateguard.window is only {} ms. A number without a unit means milliseconds;"
                    + " write e.g. 60s", properties.window().toMillis());
        }
        return registration;
    }

    /** Group settings that would have no effect, which would give the members of a group the wrong quota. */
    private static void checkGroups(RateGuardProperties properties, ClientIdentifier identifier,
                                    ClientGroupResolver groupResolver, int securityOrder) {
        boolean builtIn = groupResolver instanceof BuiltInGroupResolver;
        var groups = properties.clientIdentification().groups();
        if (!groups.isEmpty()) {
            if (!builtIn) {
                throw new IllegalStateException("rateguard.client-identification.groups would never be used: the"
                        + " application's ClientGroupResolver decides about groups. Remove one of them");
            }
            if (!(identifier instanceof ApiKeyClientIdentifier apiKeys) || !apiKeys.groups().equals(groups.keySet())) {
                throw new IllegalStateException("rateguard.client-identification.groups would never be used: the"
                        + " application's ClientIdentifier doesn't check RateGuard's API keys");
            }
        }
        boolean groupLimits = !properties.groupLimits().isEmpty()
                || properties.policies().stream().anyMatch(policy -> !policy.groupLimits().isEmpty());
        if (groupLimits && builtIn && groups.isEmpty()) {
            throw new IllegalStateException("rateguard.group-limits are set, but nothing puts clients into groups:"
                    + " list the API keys of each group in rateguard.client-identification.groups, or define a"
                    + " ClientGroupResolver bean");
        }
        // Before authentication, all a resolver can see is what the client sent: a header, a cookie or an unverified
        // token claim would let anybody pick a bigger quota. The built-in resolver only uses API keys RateGuard checked.
        if (!builtIn && properties.filterOrder() <= securityOrder) {
            if (!properties.clientIdentification().allowGroupResolverBeforeSecurity()) {
                throw new IllegalStateException("The application's ClientGroupResolver would run before Spring"
                        + " Security (rateguard.filter-order=" + properties.filterOrder() + ", Spring Security at "
                        + securityOrder + "), where no client is authenticated yet. Set rateguard.filter-order above "
                        + securityOrder + ", or, only if the resolver trusts nothing a client can choose, set"
                        + " rateguard.client-identification.allow-group-resolver-before-security=true");
            }
            log.warn("RateGuard's groups come from the application's ClientGroupResolver before Spring Security"
                    + " (rateguard.client-identification.allow-group-resolver-before-security=true): it must trust"
                    + " nothing a client can choose");
        }
    }

    /** Unknown groups get the default quota; that's only safe if it is the smallest. */
    private static void warnIfDefaultIsNotLeastPrivileged(RateGuardPolicies policies) {
        for (Policy policy : policies.all()) {
            Quota base = policy.defaultQuota();
            if (base.window() == null) {
                continue;
            }
            for (Quota quota : policy.groupQuotas().values()) {
                boolean smaller = quota.limit() < base.limit() || quota.limit() * base.window().toMillis()
                        < base.limit() * quota.window().toMillis();
                if (smaller) {
                    log.warn("RateGuard policy {}: group {} has a smaller quota ({} per {} ms) than the default"
                            + " ({} per {} ms). Clients in no group or in an unknown one get the default quota, so it"
                            + " should be the least-privileged one", policy.name(), quota.group(), quota.limit(),
                            quota.window().toMillis(), base.limit(), base.window().toMillis());
                }
            }
        }
    }

    private static CircuitBreakerRateLimiter withCircuitBreaker(RateLimiter limiter, RateGuardProperties.CircuitBreaker config,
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
    ExpiredClientEvictor rateGuardClientEvictor(RateGuardPolicies policies, RateGuardProperties properties,
                                                ObjectProvider<MeterRegistry> meterRegistry) {
        return new ExpiredClientEvictor(policies.inMemoryLimiters(false), policies.inMemoryLimiters(true),
                properties.evictionInterval(), meterRegistry.getIfAvailable(SimpleMeterRegistry::new));
    }
}
