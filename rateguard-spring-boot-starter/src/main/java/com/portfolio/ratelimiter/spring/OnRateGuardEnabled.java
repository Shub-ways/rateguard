package com.portfolio.ratelimiter.spring;

import org.springframework.boot.autoconfigure.condition.ConditionMessage;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * {@code rateguard.enabled}, true if missing. Read as a boolean rather than compared with "true", so that
 * {@code on} or {@code yes} don't switch protection off, and a misspelled or empty value (which Spring
 * Boot would read as false) stops the startup.
 */
final class OnRateGuardEnabled extends SpringBootCondition {

    @Override
    public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Binder binder = Binder.get(context.getEnvironment());
        if (binder.bind("rateguard.enabled", String.class).map(String::isBlank).orElse(false)) {
            throw new IllegalStateException("rateguard.enabled is empty; set it to true or false");
        }
        boolean enabled = binder.bind("rateguard.enabled", Boolean.class).orElse(true);
        return new ConditionOutcome(enabled, ConditionMessage.forCondition("rateguard.enabled").because("is " + enabled));
    }
}
