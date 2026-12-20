package com.portfolio.ratelimiter.spring;

import java.time.Clock;

/**
 * The clock RateGuard measures windows with: the system clock, unless the application defines a bean of
 * this type, which is meant for tests. It is not a {@link Clock} bean, so that RateGuard neither uses nor
 * gets in the way of the application's own one.
 */
public record RateGuardClock(Clock clock) {
}
