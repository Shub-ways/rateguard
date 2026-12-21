package com.portfolio.ratelimiter.spring.identity;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Decides which client group a request's client belongs to, and with it which quota of a policy applies
 * ({@code rateguard.group-limits}, {@code rateguard.policies[*].group-limits}).
 *
 * <h2>Trust boundary</h2>
 * A group is a privilege: a premium group gets a larger quota. Derive it only from something the client
 * can't choose: a verified credential, the authenticated user, or the application's own records about the
 * client. Never from a request header, cookie, query parameter or path that the client sends, even one
 * that only "names" its plan: any client could name the best one.
 *
 * <p>RateGuard's own resolver takes the group from the configured API keys
 * ({@code rateguard.client-identification.groups}). An application's resolver, defined as a bean, replaces
 * it, and then RateGuard's filter has to run after Spring Security ({@code rateguard.filter-order} above
 * -100, or above {@code spring.security.filter.order}): before it, nobody is authenticated yet, and all a
 * resolver could go by is what the client sent. Otherwise startup fails, unless
 * {@code rateguard.client-identification.allow-group-resolver-before-security=true} states that the resolver
 * trusts nothing a client can choose there (e.g. a client certificate the server has verified).
 *
 * <h2>Unknown groups</h2>
 * {@code null}, {@link #DEFAULT_GROUP} and any group without a configured quota get the default quota:
 * nobody gets more than that by accident. For this to be safe, the default quota must be the
 * least-privileged one. A non-null group that no quota names is also counted in the metric
 * {@code rateguard.groups.unknown} and logged as a warning, without the group's name.
 */
@FunctionalInterface
public interface ClientGroupResolver {

    String DEFAULT_GROUP = "default";

    /**
     * @param request  the request, for resolvers that need e.g. the authenticated user
     * @param clientId the client as the {@link ClientIdentifier} identified it
     * @return the group, or {@code null} for the default group. Must not throw for ordinary requests:
     *         an exception ends the request with an error
     */
    String group(HttpServletRequest request, String clientId);
}
