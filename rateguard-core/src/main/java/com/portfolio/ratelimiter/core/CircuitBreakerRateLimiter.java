package com.portfolio.ratelimiter.core;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Stops calling a failing backend, so that an outage does not cost every request a timeout.
 *
 * <ul>
 *   <li><b>CLOSED:</b> every request goes to the delegate. {@code failureThreshold} consecutive
 *       failures open the circuit; any decision resets the count.</li>
 *   <li><b>OPEN:</b> the delegate is not called. Requests fail at once with
 *       {@link CircuitOpenException}.</li>
 *   <li><b>HALF_OPEN:</b> once {@code recoveryInterval} has passed, exactly one request is sent to
 *       the delegate as a probe, while all others still fail at once. If the delegate decides it,
 *       the circuit closes; otherwise it opens for another interval.</li>
 * </ul>
 *
 * <p>Only a {@link RateLimiterUnavailableException} is a failure. "Quota exhausted" is a normal
 * decision and proves that the backend works, so a rejected probe closes the circuit too. For the
 * same reason a failure doesn't count if the backend decided another request in the meantime: a
 * burst that is too slow for the timeout, e.g. on a cold JVM, is not an outage.
 *
 * <h2>First contact</h2>
 * Until the backend has decided its first request, calls are made one at a time. Clients that
 * connect lazily, one caller after the other, would otherwise let a whole burst queue up for a
 * connect timeout each, out of this class's reach.
 *
 * <h2>Concurrency</h2>
 * Lock-free after first contact. Each state change installs a new {@link Phase} by compare-and-set, so only one thread
 * wins it, and that thread alone is the probe. A call reports its outcome to the phase it started
 * in. A request that was in flight when the circuit changed therefore can't close it, reopen it or
 * add to a later failure count. While healthy, the only cost is a few volatile reads and one
 * atomic increment per call.
 *
 * <h2>Several limiters, one backend</h2>
 * {@link #guard} puts further limiters of the same backend behind this breaker. All of them then count
 * towards the same failures and are cut off together, so an outage is detected once, not once per limiter.
 *
 * <p>The delegate must return or throw eventually: a probe that never ends would keep the circuit
 * half-open. The Redis limiters are bounded by their command timeout.
 */
public final class CircuitBreakerRateLimiter implements RateLimiter {

    public enum State {
        CLOSED, OPEN, HALF_OPEN
    }

    /** Told about each state change, on the thread that caused it. Must not throw. */
    @FunctionalInterface
    public interface Listener {
        void onTransition(State from, State to);
    }

    private static final class Phase {
        final State state;
        final long sinceNanos;
        final AtomicLong decisions = new AtomicLong();
        final AtomicInteger consecutiveFailures = new AtomicInteger();

        Phase(State state, long sinceNanos) {
            this.state = state;
            this.sinceNanos = sinceNanos;
        }
    }

    private final RateLimiter delegate;
    private final int failureThreshold;
    private final long recoveryNanos;
    private final Listener listener;
    private final LongSupplier nanoTime;
    private final AtomicReference<Phase> current;
    private final LongAdder shortCircuited = new LongAdder();
    private final ReentrantLock firstContact = new ReentrantLock();
    private volatile boolean contacted;

    public CircuitBreakerRateLimiter(RateLimiter delegate, int failureThreshold, Duration recoveryInterval,
                                     Listener listener) {
        // Monotonic time: a wall clock stepping back must not keep the circuit open.
        this(delegate, failureThreshold, recoveryInterval, listener, System::nanoTime);
    }

    CircuitBreakerRateLimiter(RateLimiter delegate, int failureThreshold, Duration recoveryInterval,
                              Listener listener, LongSupplier nanoTime) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.listener = Objects.requireNonNull(listener, "listener");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("failureThreshold must be >= 1");
        }
        if (recoveryInterval.toMillis() < 1) {
            throw new IllegalArgumentException("recoveryInterval must be at least 1 ms");
        }
        this.failureThreshold = failureThreshold;
        this.recoveryNanos = recoveryInterval.toNanos();
        this.current = new AtomicReference<>(new Phase(State.CLOSED, nanoTime.getAsLong()));
    }

    /**
     * @throws CircuitOpenException            if the delegate was not called
     * @throws RateLimiterUnavailableException if the delegate was called and could not decide
     */
    @Override
    public RateLimitResult tryAcquire(String key) {
        return acquire(delegate, key);
    }

    /**
     * A limiter that asks {@code other} behind this breaker: its calls and failures count together with
     * those of every other limiter guarded here, and it is cut off whenever the circuit is open.
     * {@code other} must use the same backend as the delegate.
     */
    public RateLimiter guard(RateLimiter other) {
        Objects.requireNonNull(other, "other");
        return key -> acquire(other, key);
    }

    private RateLimitResult acquire(RateLimiter limiter, String key) {
        Objects.requireNonNull(key, "key");
        Phase phase = current.get();
        if (phase.state == State.CLOSED) {
            return contacted ? callWhileClosed(limiter, key, phase) : callBeforeFirstContact(limiter, key, phase);
        }
        if (phase.state == State.OPEN && nanoTime.getAsLong() - phase.sinceNanos >= recoveryNanos) {
            Phase probing = new Phase(State.HALF_OPEN, nanoTime.getAsLong());
            if (current.compareAndSet(phase, probing)) {
                return probe(limiter, key, probing);
            }
        }
        throw shortCircuit();
    }

    private CircuitOpenException shortCircuit() {
        shortCircuited.increment();
        return new CircuitOpenException();
    }

    private RateLimitResult callBeforeFirstContact(RateLimiter limiter, String key, Phase phase) {
        firstContact.lock();
        try {
            if (current.get() != phase) {
                throw shortCircuit(); // the circuit opened while this request was waiting
            }
            if (!contacted) {
                return callWhileClosed(limiter, key, phase);
            }
        } finally {
            firstContact.unlock();
        }
        return callWhileClosed(limiter, key, phase);
    }

    private RateLimitResult callWhileClosed(RateLimiter limiter, String key, Phase phase) {
        long decisionsBefore = phase.decisions.get();
        RateLimitResult result;
        try {
            result = limiter.tryAcquire(key);
        } catch (RateLimiterUnavailableException e) {
            if (phase.decisions.get() == decisionsBefore
                    && phase.consecutiveFailures.incrementAndGet() >= failureThreshold) {
                leave(phase, State.OPEN);
            }
            throw e;
        }
        contacted = true;
        phase.decisions.incrementAndGet();
        if (phase.consecutiveFailures.get() != 0) {
            phase.consecutiveFailures.set(0);
        }
        return result;
    }

    private RateLimitResult probe(RateLimiter limiter, String key, Phase probing) {
        State next = State.OPEN; // also if the delegate throws something unexpected: never stay half-open
        try {
            listener.onTransition(State.OPEN, State.HALF_OPEN);
            RateLimitResult result = limiter.tryAcquire(key);
            contacted = true;
            next = State.CLOSED;
            return result;
        } finally {
            leave(probing, next);
        }
    }

    /** Ends {@code phase}, unless another thread already has. */
    private void leave(Phase phase, State next) {
        if (current.compareAndSet(phase, new Phase(next, nanoTime.getAsLong()))) {
            listener.onTransition(phase.state, next);
        }
    }

    public State state() {
        return current.get().state;
    }

    /** Requests refused so far without calling the delegate. */
    public long shortCircuitedCalls() {
        return shortCircuited.sum();
    }
}
