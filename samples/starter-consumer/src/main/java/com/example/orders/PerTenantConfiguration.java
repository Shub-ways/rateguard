package com.example.orders;

import com.portfolio.ratelimiter.spring.identity.ClientIdentification;
import com.portfolio.ratelimiter.spring.identity.ClientIdentifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Overrides how RateGuard tells clients apart: one quota per tenant instead of per IP address.
 * Only in the Spring profile "per-tenant". Clients can choose this header freely, so a real
 * application would take the tenant from the authenticated user.
 */
@Configuration(proxyBeanMethods = false)
@Profile("per-tenant")
class PerTenantConfiguration {

    @Bean
    ClientIdentifier perTenant() {
        return request -> {
            String tenant = request.getHeader("X-Tenant");
            return tenant == null
                    ? new ClientIdentification.Unidentified("missing_tenant", "The X-Tenant header is required.")
                    : new ClientIdentification.Identified("tenant:" + tenant);
        };
    }
}
