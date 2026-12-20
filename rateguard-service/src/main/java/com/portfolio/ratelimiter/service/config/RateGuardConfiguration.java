package com.portfolio.ratelimiter.service.config;

import com.portfolio.ratelimiter.core.CircuitBreakerRateLimiter;
import com.portfolio.ratelimiter.core.CircuitBreakerRateLimiter.State;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.service.identity.ApiKeyClientIdentifier;
import com.portfolio.ratelimiter.service.identity.ClientIdentifier;
import com.portfolio.ratelimiter.service.identity.IpClientIdentifier;
import com.portfolio.ratelimiter.service.web.RateLimitFilter;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.resource.Delay;
import io.lettuce.core.resource.Transports;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.socket.SocketChannel;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Wires the HTTP layer to the limiter library. Controllers never construct
 * limiters; the backend (in-memory or Redis) is chosen here from
 * {@code rateguard.backend} and injected as a plain {@link RateLimiter}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RateGuardProperties.class)
@EnableScheduling
public class RateGuardConfiguration {

    public static final String METRIC_CIRCUIT_STATE = "rateguard.circuit.state";
    public static final String METRIC_CIRCUIT_TRANSITIONS = "rateguard.circuit.transitions";
    public static final String METRIC_CIRCUIT_SKIPPED = "rateguard.circuit.skipped";

    private static final Logger log = LoggerFactory.getLogger(RateGuardConfiguration.class);

    @Bean
    Clock rateGuardClock() {
        return Clock.systemUTC();
    }

    @Bean
    RateLimiter rateLimiter(RateGuardProperties properties, Clock clock,
                            ObjectProvider<StringRedisTemplate> redisTemplate) {
        RateLimiter limiter = RateLimiterFactory.create(properties, clock, redisTemplate::getObject);
        log.info("RateGuard: backend={}, algorithm={}, limit={}, window={}, clientIdentification={}{}",
                properties.backend(), properties.algorithm(), RateLimiterFactory.effectiveLimit(properties),
                properties.window(), properties.clientIdentification(),
                properties.backend() == RateGuardProperties.Backend.REDIS
                        ? ", redis.failureMode=" + properties.redis().failureMode()
                          + ", redis.timeSource=" + properties.redis().timeSource()
                          + ", redis.circuitBreaker=" + properties.redis().circuitBreaker()
                        : "");
        return limiter;
    }

    @Bean
    LocalFallback localFallback(RateGuardProperties properties, Clock clock) {
        if (properties.redis().failureMode() != RateGuardProperties.FailureMode.LOCAL_FALLBACK) {
            return new LocalFallback(Optional.empty());
        }
        log.info("RateGuard: {} during Redis outages. Limits are then approximate: each instance counts alone",
                properties.redis().localFallback());
        return new LocalFallback(Optional.of(RateLimiterFactory.localFallback(properties, clock)));
    }

    /**
     * Lettuce: reconnect automatically, but while disconnected reject commands
     * immediately instead of queueing them until the command timeout. A Redis
     * outage then costs each request at most the connect/command timeout, and
     * the failure policy applies straight away.
     */
    @Bean
    LettuceClientConfigurationBuilderCustomizer rateGuardLettuceOptions(
            ObjectProvider<DataRedisProperties> redisProperties) {
        DataRedisProperties props = redisProperties.getIfAvailable();
        Duration connectTimeout = props != null && props.getConnectTimeout() != null
                ? props.getConnectTimeout()
                : Duration.ofMillis(500);
        return builder -> builder.clientOptions(ClientOptions.builder()
                .autoReconnect(true)
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .socketOptions(SocketOptions.builder().connectTimeout(connectTimeout).build())
                .build());
    }

    /**
     * Find Redis again soon after it is back:
     * <ul>
     *   <li>Retry a lost connection at least once per second. Lettuce's default backs off to 30 s.</li>
     *   <li>Look the host name up again for each retry. By default the old address is reused for the
     *       DNS record's lifetime (10 minutes in Docker), even if Redis came back under a new one.</li>
     * </ul>
     */
    @Bean
    ClientResourcesBuilderCustomizer rateGuardLettuceReconnect() {
        return builder -> builder
                .reconnectDelay(Delay.exponential(Duration.ZERO, Duration.ofSeconds(1), 2, TimeUnit.MILLISECONDS))
                .addressResolverGroup(new DnsAddressResolverGroup(new DnsNameResolverBuilder()
                        .datagramChannelType(Transports.datagramChannelClass())
                        .socketChannelType(Transports.socketChannelClass().asSubclass(SocketChannel.class))
                        .ttl(0, 1)));
    }

    @Bean
    ClientIdentifier clientIdentifier(RateGuardProperties properties) {
        RateGuardProperties.ClientIdentification config = properties.clientIdentification();
        return switch (config.mode()) {
            case API_KEY -> new ApiKeyClientIdentifier(config.apiKeyHeader(), config.apiKeys());
            case IP -> new IpClientIdentifier();
        };
    }

    @Bean
    FilterRegistrationBean<RateLimitFilter> rateLimitFilter(RateLimiter limiter, ClientIdentifier identifier,
                                                            LocalFallback localFallback,
                                                            RateGuardProperties properties,
                                                            ObjectProvider<MeterRegistry> meterRegistry) {
        MeterRegistry meters = meterRegistry.getIfAvailable(SimpleMeterRegistry::new);
        RateLimiter guarded = properties.backend() == RateGuardProperties.Backend.REDIS
                && properties.redis().circuitBreaker().enabled()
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
        // After Spring's observation filter (HIGHEST_PRECEDENCE + 1) so 401/429/503 responses are still observed.
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        registration.setEnabled(properties.enabled());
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

    @Bean
    ExpiredClientEvictor expiredClientEvictor(RateLimiter limiter, LocalFallback localFallback,
                                              RateGuardProperties properties,
                                              ObjectProvider<MeterRegistry> meterRegistry) {
        return new ExpiredClientEvictor(limiter, localFallback, properties.evictionInterval(),
                meterRegistry.getIfAvailable(SimpleMeterRegistry::new));
    }
}
