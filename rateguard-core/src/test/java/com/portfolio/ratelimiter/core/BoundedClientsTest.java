package com.portfolio.ratelimiter.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** The optional maximum number of clients of an in-memory limiter. */
class BoundedClientsTest {

    private final MutableClock clock = new MutableClock(1_000_000);

    private TokenBucketRateLimiter limiter(int maxClients) {
        return new TokenBucketRateLimiter(2, 1, Duration.ofSeconds(1), clock, maxClients);
    }

    @Test
    void refusesFurtherClientsWithoutTouchingExistingOnesUntilEvictionMakesRoom() {
        TokenBucketRateLimiter limiter = limiter(2);
        assertTrue(limiter.allowRequest("a"));
        assertTrue(limiter.allowRequest("a"));
        assertTrue(limiter.allowRequest("b"));
        assertThrows(RateLimiterUnavailableException.class, () -> limiter.tryAcquire("c"));
        assertFalse(limiter.allowRequest("a"), "a did not get a fresh bucket");
        assertEquals(2, limiter.trackedClients());

        assertEquals(0, limiter.evictExpired(), "buckets in use stay");
        clock.advance(1_000); // b is full again, a is not
        assertEquals(1, limiter.evictExpired());
        assertTrue(limiter.allowRequest("c"));
        assertThrows(RateLimiterUnavailableException.class, () -> limiter.tryAcquire("b"));
    }

    @Test
    void theMaximumIsExactUnderConcurrencyAndAfterRepeatedEviction() throws Exception {
        TokenBucketRateLimiter limiter = limiter(100);
        ExecutorService threads = Executors.newFixedThreadPool(16);
        try {
            for (int round = 0; round < 5; round++) {
                CyclicBarrier start = new CyclicBarrier(16);
                List<Future<Integer>> admitted = new ArrayList<>();
                for (int t = 0; t < 16; t++) {
                    int thread = t;
                    admitted.add(threads.submit(() -> {
                        start.await();
                        int count = 0;
                        for (int i = 0; i < 50; i++) {
                            try {
                                limiter.tryAcquire("client-" + thread + "-" + i);
                                count++;
                            } catch (RateLimiterUnavailableException full) {
                                // expected for 700 of the 800
                            }
                        }
                        return count;
                    }));
                }
                int total = 0;
                for (Future<Integer> count : admitted) {
                    total += count.get();
                }
                assertEquals(100, total);
                assertEquals(100, limiter.trackedClients());
                clock.advance(10_000);
                assertEquals(100, limiter.evictExpired());
            }
        } finally {
            threads.shutdownNow();
        }
    }

    /** The default of LOCAL_FALLBACK, with four times as many clients and evictions running meanwhile. */
    @Test
    void tenThousandClientsAreNeverExceededWhileClientsComeAndGo() throws Exception {
        int max = 10_000;
        TokenBucketRateLimiter limiter = limiter(max);
        ExecutorService threads = Executors.newFixedThreadPool(33);
        try {
            assertEquals(max, admit(limiter, threads, "first"), "exactly the maximum of 40,000");
            assertEquals(max, limiter.trackedClients());

            AtomicBoolean stop = new AtomicBoolean();
            Future<Integer> evictor = threads.submit(() -> {
                int evicted = 0;
                while (!stop.get()) {
                    clock.advance(1_000); // every bucket used once is full again
                    evicted += limiter.evictExpired();
                }
                return evicted;
            });
            int admitted = max;
            for (int round = 0; round < 5; round++) {
                admitted += admit(limiter, threads, "round-" + round);
            }
            stop.set(true);
            int evicted = evictor.get();
            assertTrue(evicted > 0, "the evictor freed slots during the run");
            assertEquals(admitted - evicted, limiter.trackedClients(), "no slot was lost or used twice");
            assertTrue(limiter.trackedClients() <= max);

            clock.advance(10_000);
            limiter.evictExpired();
            assertEquals(0, limiter.trackedClients());
            assertEquals(max, admit(limiter, threads, "last"), "the whole capacity is available again");
        } finally {
            threads.shutdownNow();
        }
    }

    /** 32 threads send one request for each of 40,000 new clients; returns how many were decided. */
    private static int admit(TokenBucketRateLimiter limiter, ExecutorService threads, String name) throws Exception {
        CyclicBarrier start = new CyclicBarrier(32);
        List<Future<Integer>> counts = new ArrayList<>();
        for (int t = 0; t < 32; t++) {
            String prefix = name + "-" + t + "-";
            counts.add(threads.submit(() -> {
                start.await();
                int count = 0;
                for (int i = 0; i < 1_250; i++) {
                    try {
                        limiter.tryAcquire(prefix + i);
                        count++;
                    } catch (RateLimiterUnavailableException full) {
                        // at capacity
                    }
                }
                return count;
            }));
        }
        int total = 0;
        for (Future<Integer> count : counts) {
            total += count.get();
        }
        return total;
    }

    @Test
    void refusesAnInvalidMaximum() {
        assertThrows(IllegalArgumentException.class, () -> limiter(0));
    }

    @Test
    void limitersSharingACapacityAreBoundedTogetherAndEvictionFreesRoomForAllOfThem() {
        ClientCapacity shared = new ClientCapacity(3);
        TokenBucketRateLimiter first = new TokenBucketRateLimiter(1, 1, Duration.ofSeconds(1), clock, shared);
        TokenBucketRateLimiter second = new TokenBucketRateLimiter(5, 5, Duration.ofSeconds(1), clock, shared);
        assertTrue(first.allowRequest("a"));
        assertTrue(second.allowRequest("a"), "the same client in another limiter takes a place of its own");
        assertTrue(second.allowRequest("b"));
        assertEquals(3, shared.used());
        assertThrows(RateLimiterUnavailableException.class, () -> first.tryAcquire("c"));
        assertThrows(RateLimiterUnavailableException.class, () -> second.tryAcquire("c"));
        assertFalse(first.allowRequest("a"), "existing clients keep their state");

        clock.advance(1_000);
        assertEquals(1, first.evictExpired());
        assertEquals(2, shared.used());
        assertTrue(second.allowRequest("c"), "room freed in one limiter is usable by the other");
        assertEquals(3, shared.max());
        assertThrows(IllegalArgumentException.class, () -> new ClientCapacity(0));
    }
}
