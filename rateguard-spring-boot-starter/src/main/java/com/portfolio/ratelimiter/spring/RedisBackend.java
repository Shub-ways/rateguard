package com.portfolio.ratelimiter.spring;

/**
 * Present if the limiter in use is RateGuard's own Redis limiter. An interface without Redis types, so that
 * it can be asked for in applications that have no Redis client.
 */
interface RedisBackend {
}
