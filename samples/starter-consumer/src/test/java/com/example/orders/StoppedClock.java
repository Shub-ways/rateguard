package com.example.orders;

import com.portfolio.ratelimiter.spring.RateGuardClock;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.springframework.context.annotation.Bean;

/**
 * Stops RateGuard's clock in the middle of a minute and of a day, so that no window of a test's quota can end while
 * the test runs: with the system clock, a test whose requests crossed a whole minute got a fresh quota half-way and
 * counted too many requests through. Requests, dispatches, the filter and the limiter stay real; only the time the
 * limiter reads is fixed. Tests that need it give this class to {@link Orders#start}; it has no stereotype annotation,
 * so component scanning never adds it to other applications.
 */
final class StoppedClock {

    static final Instant NOW = Instant.parse("2026-01-01T12:00:30Z");

    @Bean
    RateGuardClock stoppedRateGuardClock() {
        return new RateGuardClock(Clock.fixed(NOW, ZoneOffset.UTC));
    }
}
