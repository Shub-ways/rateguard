package com.portfolio.ratelimiter.service.config;

import com.portfolio.ratelimiter.core.InMemoryRateLimiter;
import java.util.Optional;

/**
 * The in-memory limiter of failure mode {@code LOCAL_FALLBACK}; empty in the other modes.
 * A type of its own, so that it can never be injected as <em>the</em> {@code RateLimiter}.
 */
public record LocalFallback(Optional<InMemoryRateLimiter<?>> limiter) {
}
