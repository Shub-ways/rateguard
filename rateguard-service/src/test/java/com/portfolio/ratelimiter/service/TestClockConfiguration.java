package com.portfolio.ratelimiter.service;

import com.portfolio.ratelimiter.spring.RateGuardClock;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** Replaces RateGuard's clock so HTTP tests control time deterministically. */
@TestConfiguration(proxyBeanMethods = false)
public class TestClockConfiguration {

    @Bean
    MutableClock testClock() {
        return new MutableClock(1_700_000_000_000L);
    }

    @Bean
    RateGuardClock rateGuardTestClock(MutableClock testClock) {
        return new RateGuardClock(testClock);
    }
}
