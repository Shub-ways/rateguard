package com.portfolio.ratelimiter.core;

import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Base class for single-node limiters that keep one mutable state object per key.
 *
 * <h2>Concurrency model</h2>
 * Every read and write of a key's state happens inside
 * {@link ConcurrentHashMap#compute} / {@code computeIfPresent} for that key.
 * Those calls hold a per-bin lock and run the remapping function exactly once,
 * so updates to one key are serialized (linearizable) while different keys
 * proceed in parallel. State objects therefore need no locking of their own
 * and must never be touched outside these callbacks.
 *
 * <p>The clock is read <em>inside</em> the critical section. That makes the
 * time seen by successive requests for a key non-decreasing (for a monotonic
 * clock), which prevents a request that read the clock early from being
 * applied after a later one and dragging the state back into an older window.
 *
 * <h2>Memory</h2>
 * One state object per key, until {@link #evictExpired()} removes it. By default the number of keys
 * is not limited. With {@code maxClients} or a {@link ClientCapacity}, which several limiters can share,
 * requests of further new keys fail with
 * {@link RateLimiterUnavailableException} until an eviction makes room. Existing state is never
 * dropped early, because that would hand its client a fresh quota.
 *
 * @param <S> per-key mutable state
 */
public abstract class InMemoryRateLimiter<S> implements RateLimiter {

    private final ConcurrentHashMap<String, S> states = new ConcurrentHashMap<>();
    private final LongSupplier nowMillis;
    /** Null if the number of keys is not limited. Counts exactly, unlike the map's size(). */
    private final ClientCapacity capacity;

    protected InMemoryRateLimiter(LongSupplier nowMillis) {
        this(nowMillis, Integer.MAX_VALUE);
    }

    /** @param maxClients most keys to hold state for; {@link Integer#MAX_VALUE} means unlimited */
    protected InMemoryRateLimiter(LongSupplier nowMillis, int maxClients) {
        this(nowMillis, maxClients == Integer.MAX_VALUE ? null : new ClientCapacity(maxClients));
    }

    /** @param capacity limit on keys, possibly shared with other limiters; null means unlimited */
    protected InMemoryRateLimiter(LongSupplier nowMillis, ClientCapacity capacity) {
        this.nowMillis = Objects.requireNonNull(nowMillis, "clock");
        this.capacity = capacity;
    }

    private boolean bounded() {
        return capacity != null;
    }

    @Override
    public final RateLimitResult tryAcquire(String key) {
        Objects.requireNonNull(key, "key");
        RateLimitResult[] result = new RateLimitResult[1];
        states.compute(key, (k, state) -> {
            if (state == null && bounded() && !capacity.tryReserve()) {
                return null; // full: leave the key absent
            }
            long now = nowMillis.getAsLong();
            S current = (state != null) ? state : newState(now);
            result[0] = acquire(current, now);
            return current;
        });
        if (result[0] == null) {
            throw new RateLimiterUnavailableException("In-memory limiter is at its limit of tracked clients");
        }
        return result[0];
    }

    /**
     * Removes keys whose state is indistinguishable from a brand-new key, so
     * memory stays proportional to recently active clients. Safe to call
     * concurrently with {@link #tryAcquire}; intended to run periodically
     * (e.g. from a {@code ScheduledExecutorService}).
     *
     * @return number of keys removed
     */
    public final int evictExpired() {
        int removed = 0;
        for (String key : states.keySet()) {
            boolean[] evicted = {false};
            states.computeIfPresent(key, (k, state) -> {
                if (isExpired(state, nowMillis.getAsLong())) {
                    evicted[0] = true;
                    return null;
                }
                return state;
            });
            if (evicted[0]) {
                if (bounded()) {
                    capacity.release(); // only now that the key is gone, or the map could briefly exceed it
                }
                removed++;
            }
        }
        return removed;
    }

    /** Number of keys currently holding state (for monitoring and tests). */
    public final int trackedClients() {
        return states.size();
    }

    /** State for a key seen for the first time at {@code nowMillis}. */
    protected abstract S newState(long nowMillis);

    /** Applies one request to {@code state} (mutating it) and returns the decision. */
    protected abstract RateLimitResult acquire(S state, long nowMillis);

    /** True when {@code state} would behave exactly like {@link #newState} at {@code nowMillis}. */
    protected abstract boolean isExpired(S state, long nowMillis);

    protected static LongSupplier millisOf(Clock clock) {
        Objects.requireNonNull(clock, "clock");
        return clock::millis;
    }
}
