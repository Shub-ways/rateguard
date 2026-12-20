package com.portfolio.ratelimiter.spring;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication.Type;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Lazy;

/** RateGuard is a servlet filter. A WebFlux application must not start believing that it is protected. */
@AutoConfiguration
@Lazy(false)
@ConditionalOnWebApplication(type = Type.REACTIVE)
@Conditional(OnRateGuardEnabled.class)
class UnsupportedWebApplicationAutoConfiguration implements InitializingBean {

    @Override
    public void afterPropertiesSet() {
        throw new IllegalStateException("RateGuard can't protect WebFlux applications, only servlet-based ones."
                + " Remove rateguard-spring-boot-starter or set rateguard.enabled=false");
    }
}
