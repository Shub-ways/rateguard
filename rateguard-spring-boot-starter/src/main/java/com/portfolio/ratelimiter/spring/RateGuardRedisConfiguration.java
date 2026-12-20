package com.portfolio.ratelimiter.spring;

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

    @Bean
    RateLimiter rateGuardRateLimiter(RateGuardProperties properties, RateGuardClock clock,
                                     RateGuardRedisConnection connection) {
        return limiter(properties, clock.clock(), connection.template());
    }

    private static RateLimiter limiter(RateGuardProperties properties, Clock clock, StringRedisTemplate redis) {
        RateGuardProperties.Redis config = properties.redis();
        RedisTime time = switch (config.timeSource()) {
            case REDIS_SERVER -> RedisTime.server();
            case APPLICATION -> RedisTime.application(clock);
        };
        return switch (properties.algorithm()) {
            case FIXED_WINDOW ->
                    new RedisFixedWindowRateLimiter(redis, RateLimiterFactory.policy(properties), config.keyPrefix(), time);
            case SLIDING_WINDOW_LOG ->
                    new RedisSlidingWindowLogRateLimiter(redis, RateLimiterFactory.policy(properties),
                            config.keyPrefix(), time);
            case TOKEN_BUCKET -> {
                TokenBucketSettings tb = TokenBucketSettings.of(properties);
                yield new RedisTokenBucketRateLimiter(redis, tb.capacity(), tb.refillTokens(), tb.refillPeriod(),
                        config.keyPrefix(), time);
            }
            case SLIDING_WINDOW_COUNTER -> throw new IllegalArgumentException(
                    "rateguard.algorithm=" + properties.algorithm() + " is not supported with rateguard.backend=REDIS;"
                            + " supported: FIXED_WINDOW, SLIDING_WINDOW_LOG, TOKEN_BUCKET");
        };
    }
}
