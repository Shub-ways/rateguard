package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.core.Algorithm;
import com.portfolio.ratelimiter.core.RateLimitPolicy;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.redis.RedisFixedWindowRateLimiter;
import com.portfolio.ratelimiter.redis.RedisSlidingWindowLogRateLimiter;
import com.portfolio.ratelimiter.redis.RedisTime;
import com.portfolio.ratelimiter.redis.RedisTokenBucketRateLimiter;
import com.portfolio.ratelimiter.spring.RateLimiterFactory.TokenBucketSettings;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** The Redis limiter and its connection; only if the application has a Redis client and doesn't bring a limiter. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "rateguard.backend", havingValue = "REDIS")
@ConditionalOnClass({LettuceConnectionFactory.class, ClientResourcesBuilderCustomizer.class})
@ConditionalOnMissingBean(RateLimiter.class)
class RateGuardRedisConfiguration {

    @Bean
    RateGuardRedisConnection rateGuardRedisConnection(RateGuardProperties properties,
                                                      ObjectProvider<RedisConnectionFactory> connectionFactory,
                                                      ObjectProvider<ClientResourcesBuilderCustomizer> customizers) {
        RedisConnectionFactory application = connectionFactory.getIfUnique();
        if (!(application instanceof LettuceConnectionFactory lettuce)) {
            throw new IllegalStateException("rateguard.backend=REDIS takes the Redis address from the application's"
                    + " LettuceConnectionFactory, but found " + (application == null ? "none, or several and none of"
                    + " them @Primary" : application.getClass().getName()));
        }
        return new RateGuardRedisConnection(lettuce, properties.redis(), customizers.orderedStream().toList());
    }

    /** The default policy's limiter for the group default, with the keys RateGuard used before policies existed. */
    @Bean
    RateLimiter rateGuardRateLimiter(RateGuardProperties properties, RateGuardClock clock,
                                     RateGuardRedisConnection connection) {
        return limiter(properties.algorithm(), RateLimiterFactory.policy(properties), TokenBucketSettings.of(properties),
                properties.redis().keyPrefix(), time(properties, clock.clock()), connection.template());
    }

    /**
     * The limiters of all other quotas. Their keys have a namespace per policy and group,
     * {@code <prefix>:p:<policy>:<group>:<algorithm and limits>:{<client>}}, which can't be the same as each
     * other's or as the default quota's ({@code <prefix>:fw:...}, {@code :tb:}, {@code :swl:}): names contain
     * no ":" and no algorithm is called "p".
     */
    @Bean
    RateGuardPolicies.QuotaLimiters rateGuardRedisQuotaLimiters(RateGuardProperties properties, RateGuardClock clock,
                                                               RateGuardRedisConnection connection) {
        RedisTime time = time(properties, clock.clock());
        String prefix = properties.redis().keyPrefix();
        return (policy, group, algorithm, quota) -> limiter(algorithm, quota,
                new TokenBucketSettings(quota.limit(), quota.limit(), quota.window()),
                prefix + ":p:" + policy + ":" + group, time, connection.template());
    }

    private static RedisTime time(RateGuardProperties properties, Clock clock) {
        return switch (properties.redis().timeSource()) {
            case REDIS_SERVER -> RedisTime.server();
            case APPLICATION -> RedisTime.application(clock);
        };
    }

    private static RateLimiter limiter(Algorithm algorithm, RateLimitPolicy policy, TokenBucketSettings tb,
                                       String keyPrefix, RedisTime time, StringRedisTemplate redis) {
        return switch (algorithm) {
            case FIXED_WINDOW -> new RedisFixedWindowRateLimiter(redis, policy, keyPrefix, time);
            case SLIDING_WINDOW_LOG -> new RedisSlidingWindowLogRateLimiter(redis, policy, keyPrefix, time);
            case TOKEN_BUCKET -> new RedisTokenBucketRateLimiter(redis, tb.capacity(), tb.refillTokens(),
                    tb.refillPeriod(), keyPrefix, time);
            case SLIDING_WINDOW_COUNTER -> throw new IllegalArgumentException(
                    "rateguard.algorithm=" + algorithm + " is not supported with rateguard.backend=REDIS;"
                            + " supported: FIXED_WINDOW, SLIDING_WINDOW_LOG, TOKEN_BUCKET");
        };
    }
}
