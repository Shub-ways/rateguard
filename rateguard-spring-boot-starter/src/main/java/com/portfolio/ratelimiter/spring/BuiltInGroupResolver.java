package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.spring.identity.ApiKeyClientIdentifier;
import com.portfolio.ratelimiter.spring.identity.ClientGroupResolver;
import jakarta.servlet.http.HttpServletRequest;

/**
 * RateGuard's group resolver: the group of an API key, as configured in
 * {@code rateguard.client-identification.groups}; everybody else is in the group default. Reads nothing that
 * the client sends besides the key that identified it.
 */
final class BuiltInGroupResolver implements ClientGroupResolver {

    /** Null if clients aren't identified by RateGuard's API keys. */
    private final ApiKeyClientIdentifier apiKeys;

    BuiltInGroupResolver(ApiKeyClientIdentifier apiKeys) {
        this.apiKeys = apiKeys;
    }

    @Override
    public String group(HttpServletRequest request, String clientId) {
        return apiKeys == null ? DEFAULT_GROUP : apiKeys.groupOf(clientId);
    }
}
