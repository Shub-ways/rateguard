package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.core.InMemoryRateLimiter;
import com.portfolio.ratelimiter.core.RateLimiter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;

/**
 * Periodically removes idle client records from an in-memory limiter so memory
 * tracks recently active clients rather than every client ever seen.
 *
 * <p>{@link InMemoryRateLimiter#evictExpired()} only removes state that is
 * indistinguishable from a brand-new client, so eviction never changes a
 * decision (covered by core and HTTP tests). With the Redis backend, whose keys
 * expire by TTL, only the {@link LocalFallback}'s buckets need it, if there are any.
 *
 * <p>Runs on a daemon thread of its own: using Spring's scheduler would mean switching on
 * {@code @Scheduled} processing for the whole application.
 */
public class ExpiredClientEvictor implements InitializingBean, DisposableBean {

    public static final String METRIC_TRACKED = "rateguard.clients.tracked";
    public static final String METRIC_FALLBACK_TRACKED = "rateguard.fallback.clients";

    private static final Logger log = LoggerFactory.getLogger(ExpiredClientEvictor.class);

    private final List<InMemoryRateLimiter<?>> limiters = new ArrayList<>();
    private final Duration interval;
    private final List<InMemoryRateLimiter<?>> inMemory;
    private final List<InMemoryRateLimiter<?>> fallbacks;
    /** Null if there is nothing to evict. */
    private ScheduledExecutorService executor;

    public ExpiredClientEvictor(RateLimiter limiter, LocalFallback fallback, Duration interval,
                                MeterRegistry meterRegistry) {
        this(limiter instanceof InMemoryRateLimiter<?> inMemory ? List.of(inMemory) : List.of(),
                fallback.limiter().map(List::<InMemoryRateLimiter<?>>of).orElse(List.of()), interval, meterRegistry);
    }

    /**
     * @param inMemory  the in-memory limiters of all policies and groups
     * @param fallbacks their local fallbacks, if any
     */
    public ExpiredClientEvictor(List<InMemoryRateLimiter<?>> inMemory, List<InMemoryRateLimiter<?>> fallbacks,
                                Duration interval, MeterRegistry meterRegistry) {
        this.interval = interval;
        this.inMemory = List.copyOf(inMemory);
        this.fallbacks = List.copyOf(fallbacks);
        limiters.addAll(inMemory);
        limiters.addAll(fallbacks);
        // One gauge each, summed over all policies and groups: the tags stay as they were. Micrometer holds
        // a gauge's object weakly: these lists are kept by this bean, and referenced strongly too.
        if (!inMemory.isEmpty()) {
            Gauge.builder(METRIC_TRACKED, this.inMemory, ExpiredClientEvictor::tracked)
                    .description("Client records currently held in memory")
                    .strongReference(true)
                    .register(meterRegistry);
        }
        if (!fallbacks.isEmpty()) {
            Gauge.builder(METRIC_FALLBACK_TRACKED, this.fallbacks, ExpiredClientEvictor::tracked)
                    .description("Clients that currently have a local fallback bucket")
                    .strongReference(true)
                    .register(meterRegistry);
        }
    }

    @Override
    public void afterPropertiesSet() {
        if (limiters.isEmpty()) {
            return;
        }
        executor = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "rateguard-eviction");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(() -> {
            try {
                evictNow();
            } catch (RuntimeException e) { // would otherwise end the schedule
                log.warn("Could not evict idle client records; trying again in {}", interval, e);
            }
        }, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public void destroy() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private static double tracked(List<InMemoryRateLimiter<?>> limiters) {
        return limiters.stream().mapToInt(InMemoryRateLimiter::trackedClients).sum();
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
