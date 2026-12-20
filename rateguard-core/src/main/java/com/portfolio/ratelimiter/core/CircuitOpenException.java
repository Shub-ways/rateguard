package com.portfolio.ratelimiter.core;

/**
 * Thrown by {@link CircuitBreakerRateLimiter} instead of calling a backend that is known to be
 * failing. Callers handle it like any other {@link RateLimiterUnavailableException}.
 *
 * <p>It carries no stack trace: during an outage it is thrown for almost every request, always
 * from the same place.
 */
public final class CircuitOpenException extends RateLimiterUnavailableException {

    CircuitOpenException() {
        super("Rate-limit backend not called: circuit breaker is open");
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
