package com.portfolio.ratelimiter.redis;

import com.portfolio.ratelimiter.core.RateLimitPolicy;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Distributed sliding-window log: same semantics as
 * {@link com.portfolio.ratelimiter.core.SlidingWindowLogRateLimiter} (at most
 * {@code limit} accepted in any interval of length {@code window}, no boundary
 * burst, exact {@code retryAfter}, all at millisecond resolution), with state
 * shared by every application instance through Redis.
 *
 * <p>Redis state per client: one sorted set with one member per accepted
 * request in the window, so never more than {@code limit} members; 1 round trip
 * per request; TTL = time until the newest member leaves the window + 1 s.
 * Memory grows with {@code limit}, unlike the fixed window and token bucket, so
 * limits above {@link #MAX_LIMIT} are refused.
 *
 * <p>One deliberate difference: after the clock steps <em>backwards</em>,
 * {@code retryAfter} here includes the time the clock needs to catch up.
 */
public final class RedisSlidingWindowLogRateLimiter extends RedisRateLimiter {

    /**
     * Largest supported limit. One request may have to trim a full log, and Redis serves nobody else
     * meanwhile. At 10,000 that took about 2 ms and a full key 1.1 MB: each below 1% of the default
     * 500 ms command timeout and of the 128 MB Redis in compose.yaml. At 1,000,000 it took over
     * 300 ms and 102 MB. Measurements: docs/EVIDENCE.md.
     */
    public static final int MAX_LIMIT = 10_000;

    private final List<String> args;

    public RedisSlidingWindowLogRateLimiter(StringRedisTemplate redis, RateLimitPolicy policy,
                                            String keyPrefix, RedisTime time) {
        super(redis, "sliding_window_log.lua", keyPrefix,
                "swl:" + policy.limit() + ":" + policy.windowMillis(), time, policy.limit());
        if (policy.limit() > MAX_LIMIT) {
            throw new IllegalArgumentException("SLIDING_WINDOW_LOG on Redis supports a limit of at most " + MAX_LIMIT
                    + ", was " + policy.limit() + ": it stores one entry per accepted request. "
                    + "Use TOKEN_BUCKET or FIXED_WINDOW for larger limits");
        }
        requireScriptSafe(policy.windowMillis(), "window (ms)");
        this.args = List.of(Integer.toString(policy.limit()), Long.toString(policy.windowMillis()));
    }

    @Override
    protected List<String> policyArguments() {
        return args;
    }
}
