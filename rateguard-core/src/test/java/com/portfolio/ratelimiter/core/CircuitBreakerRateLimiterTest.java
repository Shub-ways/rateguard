package com.portfolio.ratelimiter.core;

import static com.portfolio.ratelimiter.core.CircuitBreakerRateLimiter.State.CLOSED;
import static com.portfolio.ratelimiter.core.CircuitBreakerRateLimiter.State.HALF_OPEN;
import static com.portfolio.ratelimiter.core.CircuitBreakerRateLimiter.State.OPEN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.portfolio.ratelimiter.core.CircuitBreakerRateLimiter.State;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class CircuitBreakerRateLimiterTest {

    private static final RateLimitResult ALLOWED = RateLimitResult.allow(5, 4);
    private static final RateLimitResult REJECTED = RateLimitResult.reject(5, Duration.ofSeconds(9));

    private final AtomicLong nanos = new AtomicLong(Long.MAX_VALUE - 5); // nanoTime may overflow at any moment
    private final AtomicInteger calls = new AtomicInteger();
    private final List<State> transitions = new CopyOnWriteArrayList<>();
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private volatile RateLimiter backend = key -> ALLOWED;
    private volatile Runnable beforeReadingTime = () -> { };

    private final CircuitBreakerRateLimiter breaker = new CircuitBreakerRateLimiter(key -> {
        calls.incrementAndGet();
        return backend.tryAcquire(key);
    }, 3, Duration.ofSeconds(1), (from, to) -> transitions.add(to), () -> {
        beforeReadingTime.run();
        return nanos.get();
    });

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    @Test
    void whileHealthyEveryRequestReachesTheBackendAndResultsAreUnchanged() {
        assertEquals(ALLOWED, breaker.tryAcquire("a"));
        backend = key -> REJECTED;
        for (int i = 0; i < 100; i++) {
            assertEquals(REJECTED, breaker.tryAcquire("a"));
        }
        assertEquals(101, calls.get());
        assertEquals(CLOSED, breaker.state());
        assertTrue(transitions.isEmpty(), "quota rejections are not failures");
    }

    @Test
    void opensAfterConsecutiveFailuresOnlyAndThenLeavesTheBackendAlone() {
        breaker.tryAcquire("a");
        fail(2);
        succeed(); // resets the count
        fail(2);
        assertEquals(CLOSED, breaker.state());
        fail(1);
        assertEquals(OPEN, breaker.state());

        int before = calls.get();
        for (int i = 0; i < 50; i++) {
            assertThrows(CircuitOpenException.class, () -> breaker.tryAcquire("a"));
        }
        assertEquals(before, calls.get(), "no backend calls while open");
        assertEquals(50, breaker.shortCircuitedCalls());
    }

    @Test
    void staysOpenForTheWholeRecoveryIntervalThenASuccessfulProbeCloses() {
        fail(3);
        int before = calls.get();
        backend = key -> ALLOWED;
        advanceMillis(999);
        assertThrows(CircuitOpenException.class, () -> breaker.tryAcquire("a"));
        advanceMillis(1);
        assertEquals(ALLOWED, breaker.tryAcquire("a"));
        assertEquals(before + 1, calls.get());
        assertEquals(List.of(OPEN, HALF_OPEN, CLOSED), transitions);
    }

    @Test
    void aProbeRejectedForQuotaProvesTheBackendWorks() {
        fail(3);
        advanceMillis(1_000);
        backend = key -> REJECTED;
        assertEquals(REJECTED, breaker.tryAcquire("a"));
        assertEquals(CLOSED, breaker.state());
    }

    @Test
    void aFailedProbeOpensForAnotherFullInterval() {
        fail(3);
        for (int i = 0; i < 5; i++) {
            advanceMillis(1_000);
            int before = calls.get();
            RateLimiterUnavailableException e =
                    assertThrows(RateLimiterUnavailableException.class, () -> breaker.tryAcquire("a"));
            assertFalse(e instanceof CircuitOpenException, "the probe reports the real failure");
            assertEquals(before + 1, calls.get(), "one failure is enough to open again");
            assertEquals(OPEN, breaker.state());
            advanceMillis(999);
            assertThrows(CircuitOpenException.class, () -> breaker.tryAcquire("a"));
            nanos.addAndGet(-TimeUnit.MILLISECONDS.toNanos(999));
        }
    }

    @Test
    void repeatedOutagesNeedTheFullThresholdEachTime() {
        for (int i = 0; i < 4; i++) {
            fail(2);
            assertEquals(CLOSED, breaker.state());
            fail(1);
            assertEquals(OPEN, breaker.state());
            advanceMillis(1_000);
            succeed();
            assertEquals(CLOSED, breaker.state());
        }
        assertEquals(12, transitions.size());
    }

    @Test
    void onlyOneOfManyConcurrentRequestsBecomesTheProbe() throws Exception {
        fail(3);
        advanceMillis(1_000);
        int before = calls.get();
        CountDownLatch probeStarted = new CountDownLatch(1);
        CountDownLatch finishProbe = new CountDownLatch(1);
        backend = key -> {
            probeStarted.countDown();
            await(finishProbe);
            return ALLOWED;
        };
        CountDownLatch others = new CountDownLatch(63);
        // Holds all 64 at the point where each has seen an open circuit that is due for a probe.
        CountDownLatch allSawOpen = new CountDownLatch(64);
        ThreadLocal<Boolean> arrived = ThreadLocal.withInitial(() -> false);
        beforeReadingTime = () -> {
            if (!arrived.get()) {
                arrived.set(true);
                allSawOpen.countDown();
                await(allSawOpen);
            }
        };
        List<Future<String>> results = concurrently(64, () -> {
            try {
                breaker.tryAcquire("a");
                return "decided";
            } catch (CircuitOpenException e) {
                others.countDown();
                return "short-circuited";
            }
        });
        await(probeStarted);
        await(others); // all 63 were answered while the probe is still running
        assertEquals(HALF_OPEN, breaker.state());
        finishProbe.countDown();

        int decided = 0;
        for (Future<String> result : results) {
            decided += result.get().equals("decided") ? 1 : 0;
        }
        assertEquals(1, decided);
        assertEquals(before + 1, calls.get());
        assertEquals(CLOSED, breaker.state());
    }

    @Test
    void aSuccessThatStartedBeforeTheOutageDoesNotCloseTheCircuit() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Future<Boolean> late = startHeldRequests(1, release, () -> ALLOWED).getFirst();
        fail(3);
        release.countDown();
        assertTrue(late.get());
        assertEquals(OPEN, breaker.state());
    }

    @Test
    void failuresThatStartedBeforeTheOutageDoNotCountAfterTheRecovery() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        List<Future<Boolean>> late = startHeldRequests(10, release, () -> {
            throw new RateLimiterUnavailableException("late");
        });
        fail(3);
        advanceMillis(1_000);
        succeed();
        assertEquals(CLOSED, breaker.state());

        release.countDown();
        for (Future<Boolean> result : late) {
            assertFalse(result.get());
        }
        assertEquals(CLOSED, breaker.state());
        fail(2);
        assertEquals(CLOSED, breaker.state(), "the late failures were not added to the new count");
        assertEquals(List.of(OPEN, HALF_OPEN, CLOSED), transitions);
    }

    /** Redis recovers while a probe and older requests are in flight: only the probe's result matters. */
    @Test
    void olderRequestsFinishingDuringAProbeDoNotEndItOrStartAnother() throws Exception {
        CountDownLatch releaseFailures = new CountDownLatch(1);
        CountDownLatch releaseSuccess = new CountDownLatch(1);
        List<Future<Boolean>> lateFailures = startHeldRequests(5, releaseFailures, () -> {
            throw new RateLimiterUnavailableException("late");
        });
        Future<Boolean> lateSuccess = startHeldRequests(1, releaseSuccess, () -> ALLOWED).getFirst();
        fail(3);
        advanceMillis(1_000);
        CountDownLatch probeInside = new CountDownLatch(1);
        CountDownLatch finishProbe = new CountDownLatch(1);
        backend = key -> {
            probeInside.countDown();
            await(finishProbe);
            return ALLOWED;
        };
        Future<RateLimitResult> probe = threads.submit(() -> breaker.tryAcquire("probe"));
        await(probeInside);
        int calls = this.calls.get();

        releaseFailures.countDown();
        for (Future<Boolean> late : lateFailures) {
            assertFalse(late.get());
        }
        releaseSuccess.countDown();
        assertTrue(lateSuccess.get());
        assertEquals(HALF_OPEN, breaker.state(), "the probe still owns the state");
        advanceMillis(60_000); // even a very slow probe is not joined by a second one
        assertThrows(CircuitOpenException.class, () -> breaker.tryAcquire("a"));
        assertEquals(calls, this.calls.get());

        finishProbe.countDown();
        assertEquals(ALLOWED, probe.get());
        assertEquals(CLOSED, breaker.state());
        assertEquals(List.of(OPEN, HALF_OPEN, CLOSED), transitions);
    }

    /** Real time and real races: 32 threads against a dead backend, then it recovers. */
    @Test
    void neverMoreThanOneProbeAtATimeUnderContinuousLoad() throws Exception {
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger mostInside = new AtomicInteger();
        AtomicInteger backendCalls = new AtomicInteger();
        AtomicBoolean up = new AtomicBoolean();
        AtomicBoolean stop = new AtomicBoolean();
        CircuitBreakerRateLimiter real = new CircuitBreakerRateLimiter(key -> {
            mostInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
            backendCalls.incrementAndGet();
            try {
                sleep(1);
                if (up.get()) {
                    return ALLOWED;
                }
                throw new RateLimiterUnavailableException("down");
            } finally {
                inside.decrementAndGet();
            }
        }, 1, Duration.ofMillis(5), (from, to) -> { });
        assertThrows(RateLimiterUnavailableException.class, () -> real.tryAcquire("a"));
        assertEquals(OPEN, real.state());

        List<Future<Integer>> load = concurrently(32, () -> {
            int decided = 0;
            while (!stop.get()) {
                try {
                    real.tryAcquire("a");
                    decided++;
                } catch (RateLimiterUnavailableException e) {
                    Thread.onSpinWait();
                }
            }
            return decided;
        });
        long start = System.nanoTime();
        sleep(500);
        int calls = backendCalls.get();
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
        assertEquals(1, mostInside.get(), "probes never overlapped");
        assertTrue(calls > 5, "it kept probing: " + calls);
        assertTrue(calls <= elapsedMillis / 5 + 3, calls + " calls in " + elapsedMillis + " ms, interval 5 ms");

        up.set(true);
        sleep(200);
        stop.set(true);
        int decided = 0;
        for (Future<Integer> count : load) {
            decided += count.get();
        }
        assertEquals(CLOSED, real.state());
        assertTrue(decided > 32, "all threads use the backend again");
    }

    @Test
    void failuresDoNotCountIfTheBackendDecidedSomethingElseMeanwhile() {
        breaker.tryAcquire("a");
        AtomicInteger waiting = new AtomicInteger();
        backend = key -> {
            if (key.equals("quick")) {
                return ALLOWED;
            }
            // Ten slow requests overlap; "quick" is decided while all of them wait; then all time out.
            if (waiting.incrementAndGet() < 10) {
                assertThrows(RateLimiterUnavailableException.class, () -> breaker.tryAcquire("slow"));
            } else {
                breaker.tryAcquire("quick");
            }
            throw new RateLimiterUnavailableException("timed out");
        };
        assertThrows(RateLimiterUnavailableException.class, () -> breaker.tryAcquire("slow"));
        assertEquals(10, waiting.get());
        assertEquals(CLOSED, breaker.state());
    }

    @Test
    void anUnexpectedExceptionNeverLeavesTheCircuitHalfOpen() {
        fail(3);
        advanceMillis(1_000);
        backend = key -> {
            throw new IllegalStateException("bug");
        };
        assertThrows(IllegalStateException.class, () -> breaker.tryAcquire("a"));
        assertEquals(OPEN, breaker.state());
        advanceMillis(1_000);
        succeed();
        assertEquals(CLOSED, breaker.state());
    }

    @Test
    void beforeFirstContactABurstTriesAnUnreachableBackendOnlyThresholdTimes() throws Exception {
        backend = key -> {
            sleep(50);
            throw new RateLimiterUnavailableException("connect timeout");
        };
        for (Future<String> result : concurrently(50, () -> {
            assertThrows(RateLimiterUnavailableException.class, () -> breaker.tryAcquire("a"));
            return "";
        })) {
            result.get();
        }
        assertEquals(3, calls.get(), "the other 47 did not wait for a timeout of their own");
        assertEquals(OPEN, breaker.state());
    }

    @Test
    void firstContactWithAHealthyBackendRefusesNobodyAndThenAllowsParallelCalls() throws Exception {
        CyclicBarrier allInside = new CyclicBarrier(49);
        AtomicInteger arrivals = new AtomicInteger();
        backend = key -> {
            if (arrivals.incrementAndGet() > 1) {
                try {
                    allInside.await(10, TimeUnit.SECONDS); // passes only if 49 calls run at once
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            return ALLOWED;
        };
        for (Future<RateLimitResult> result : concurrently(50, () -> breaker.tryAcquire("a"))) {
            assertEquals(ALLOWED, result.get());
        }
    }

    @Test
    void refusesInvalidSettingsAndNullKeys() {
        assertThrows(IllegalArgumentException.class, () -> new CircuitBreakerRateLimiter(
                backend, 0, Duration.ofSeconds(1), (from, to) -> { }));
        assertThrows(IllegalArgumentException.class, () -> new CircuitBreakerRateLimiter(
                backend, 1, Duration.ZERO, (from, to) -> { }));
        assertThrows(NullPointerException.class, () -> breaker.tryAcquire(null));
    }

    // ---- helpers ----

    /** Requests that have entered the backend and stay there until released; true = decided. */
    private List<Future<Boolean>> startHeldRequests(int count, CountDownLatch release,
                                                    Callable<RateLimitResult> thenReply) {
        succeed(); // first contact, so that calls may overlap
        CountDownLatch inside = new CountDownLatch(count);
        backend = key -> {
            inside.countDown();
            await(release);
            try {
                return thenReply.call();
            } catch (RateLimiterUnavailableException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            results.add(threads.submit(() -> {
                try {
                    return breaker.tryAcquire("held").allowed();
                } catch (RateLimiterUnavailableException e) {
                    return false;
                }
            }));
        }
        await(inside);
        return results;
    }

    @Test
    void limitersGuardedByOneBreakerShareItsFailuresAndAreCutOffTogether() {
        AtomicInteger otherCalls = new AtomicInteger();
        AtomicBoolean otherDown = new AtomicBoolean(true);
        RateLimiter other = breaker.guard(key -> {
            otherCalls.incrementAndGet();
            if (otherDown.get()) {
                throw new RateLimiterUnavailableException("down");
            }
            return REJECTED;
        });
        breaker.tryAcquire("a");
        fail(2);
        assertThrows(RateLimiterUnavailableException.class, () -> other.tryAcquire("a"));
        assertEquals(OPEN, breaker.state(), "two failures of one limiter and one of the other open it");
        assertEquals(List.of(OPEN), transitions);

        int before = calls.get();
        for (int i = 0; i < 20; i++) {
            assertThrows(CircuitOpenException.class, () -> breaker.tryAcquire("a"));
            assertThrows(CircuitOpenException.class, () -> other.tryAcquire("a"));
        }
        assertEquals(before, calls.get());
        assertEquals(1, otherCalls.get(), "neither backend is called while open");
        assertEquals(40, breaker.shortCircuitedCalls());

        advanceMillis(1_000);
        otherDown.set(false);
        assertEquals(REJECTED, other.tryAcquire("a"), "the other limiter can be the probe");
        assertEquals(CLOSED, breaker.state());
        succeed();
        assertThrows(NullPointerException.class, () -> other.tryAcquire(null));
        assertThrows(NullPointerException.class, () -> breaker.guard(null));
    }

    private void fail(int times) {
        backend = key -> {
            throw new RateLimiterUnavailableException("down");
        };
        for (int i = 0; i < times; i++) {
            assertThrows(RateLimiterUnavailableException.class, () -> breaker.tryAcquire("a"));
        }
    }

    private void succeed() {
        backend = key -> ALLOWED;
        assertEquals(ALLOWED, breaker.tryAcquire("a"));
    }

    private void advanceMillis(long millis) {
        nanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
    }

    private <T> List<Future<T>> concurrently(int count, Callable<T> task) {
        CyclicBarrier start = new CyclicBarrier(count);
        List<Future<T>> results = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            results.add(threads.submit(() -> {
                start.await();
                return task.call();
            }));
        }
        return results;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "timed out waiting");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
