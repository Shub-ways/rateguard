package com.portfolio.ratelimiter.core;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * The most clients that one or more {@link InMemoryRateLimiter}s may hold state for together. Shared by
 * several limiters, it bounds their memory as a whole, however the clients are spread over them.
 *
 * <p>Thread-safe. A client counts once per limiter that holds state for it.
 */
public final class ClientCapacity {

    private final int max;
    private final AtomicInteger used = new AtomicInteger();

    /** @param max most clients, at least 1 */
    public ClientCapacity(int max) {
        if (max < 1) {
            throw new IllegalArgumentException("maxClients must be >= 1");
        }
        this.max = max;
    }

    public int max() {
        return max;
    }

    /** Clients currently counted. */
    public int used() {
        return used.get();
    }

    boolean tryReserve() {
        if (used.incrementAndGet() > max) {
            used.decrementAndGet();
            return false;
        }
        return true;
    }

    void release() {
        used.decrementAndGet();
    }
}
