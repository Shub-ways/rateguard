package com.portfolio.ratelimiter.service.config;

import com.portfolio.ratelimiter.core.InMemoryRateLimiter;
import com.portfolio.ratelimiter.core.RateLimiter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * Periodically removes idle client records from an in-memory limiter so memory
 * tracks recently active clients rather than every client ever seen.
 *
 * <p>{@link InMemoryRateLimiter#evictExpired()} only removes state that is
 * indistinguishable from a brand-new client, so eviction never changes a
 * decision (covered by core and HTTP tests). With the Redis backend, whose keys
 * expire by TTL, only the {@link LocalFallback}'s buckets need it, if there are any.
 */
public class ExpiredClientEvictor implements SchedulingConfigurer {

    public static final String METRIC_TRACKED = "rateguard.clients.tracked";
    public static final String METRIC_FALLBACK_TRACKED = "rateguard.fallback.clients";

    private static final Logger log = LoggerFactory.getLogger(ExpiredClientEvictor.class);

    private final List<InMemoryRateLimiter<?>> limiters = new ArrayList<>();
    private final Duration interval;

    public ExpiredClientEvictor(RateLimiter limiter, LocalFallback fallback, Duration interval,
                                MeterRegistry meterRegistry) {
        this.interval = interval;
        if (limiter instanceof InMemoryRateLimiter<?> inMemory) {
            limiters.add(inMemory);
            Gauge.builder(METRIC_TRACKED, inMemory, InMemoryRateLimiter::trackedClients)
                    .description("Client records currently held in memory")
                    .register(meterRegistry);
        }
        fallback.limiter().ifPresent(local -> {
            limiters.add(local);
            Gauge.builder(METRIC_FALLBACK_TRACKED, local, InMemoryRateLimiter::trackedClients)
                    .description("Clients that currently have a local fallback bucket")
                    .register(meterRegistry);
        });
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        if (!limiters.isEmpty()) {
            registrar.addFixedDelayTask(this::evictNow, interval);
        }
    }

    /** Runs one eviction pass; also called directly by tests. */
    public int evictNow() {
        int removed = limiters.stream().mapToInt(InMemoryRateLimiter::evictExpired).sum();
        if (removed > 0) {
            log.debug("Evicted {} idle client records; {} remain", removed,
                    limiters.stream().mapToInt(InMemoryRateLimiter::trackedClients).sum());
        }
        return removed;
    }
}
