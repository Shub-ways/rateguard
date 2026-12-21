package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.core.Algorithm;
import com.portfolio.ratelimiter.core.ClientCapacity;
import com.portfolio.ratelimiter.core.RateLimitPolicy;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.core.TokenBucketRateLimiter;
import java.time.Clock;
import java.time.Duration;

/** Turns the settings into in-memory limiters. The Redis ones are in {@link RateGuardRedisConfiguration}. */
final class RateLimiterFactory {

    private RateLimiterFactory() {
    }

    static RateLimiter inMemory(RateGuardProperties properties, Clock clock) {
        if (properties.algorithm() == Algorithm.TOKEN_BUCKET) {
            TokenBucketSettings tb = TokenBucketSettings.of(properties);
            return new TokenBucketRateLimiter(tb.capacity(), tb.refillTokens(), tb.refillPeriod(), clock);
        }
        return properties.algorithm().inMemory(policy(properties), clock);
    }

    /**
     * This instance's share of the configured quota as a token bucket, for failure mode
     * LOCAL_FALLBACK. The refill rates of all instances add up to exactly the configured rate: the
     * refill period is stretched, so nothing is rounded. The burst capacity is rounded down, but is
     * at least one request, or a client could never get through.
     */
    static TokenBucketRateLimiter localFallback(RateGuardProperties properties, Clock clock) {
        return localFallback(properties, clock, new ClientCapacity(properties.redis().localFallback().maxClients()));
    }

    /** @param capacity bounds the clients of this and of the other quotas' local fallbacks together */
    static TokenBucketRateLimiter localFallback(RateGuardProperties properties, Clock clock, ClientCapacity capacity) {
        TokenBucketSettings whole = properties.algorithm() == Algorithm.TOKEN_BUCKET
                ? TokenBucketSettings.of(properties)
                : new TokenBucketSettings(properties.limit(), properties.limit(), properties.window());
        return localFallback(whole, properties.redis().localFallback(), clock, capacity);
    }

    static TokenBucketRateLimiter localFallback(TokenBucketSettings whole, RateGuardProperties.LocalFallback config,
                                                Clock clock, ClientCapacity capacity) {
        return new TokenBucketRateLimiter(Math.max(1, whole.capacity() / config.instances()), whole.refillTokens(),
                whole.refillPeriod().multipliedBy(config.instances()), clock, capacity);
    }

    /** The value reported as {@code X-RateLimit-Limit}, for startup logging. */
    static long effectiveLimit(RateGuardProperties properties) {
        return properties.algorithm() == Algorithm.TOKEN_BUCKET
                ? TokenBucketSettings.of(properties).capacity()
                : properties.limit();
    }

    static RateLimitPolicy policy(RateGuardProperties properties) {
        return new RateLimitPolicy(properties.limit(), properties.window());
    }

    record TokenBucketSettings(long capacity, long refillTokens, Duration refillPeriod) {
        static TokenBucketSettings of(RateGuardProperties p) {
            RateGuardProperties.TokenBucket tb = p.tokenBucket();
            return new TokenBucketSettings(
                    tb.capacity() != null ? tb.capacity() : p.limit(),
                    tb.refillTokens() != null ? tb.refillTokens() : p.limit(),
                    tb.refillPeriod() != null ? tb.refillPeriod() : p.window());
        }
    }
}
