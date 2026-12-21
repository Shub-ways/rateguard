package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.core.Algorithm;
import com.portfolio.ratelimiter.core.ClientCapacity;
import com.portfolio.ratelimiter.core.InMemoryRateLimiter;
import com.portfolio.ratelimiter.core.RateLimitPolicy;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.core.TokenBucketRateLimiter;
import com.portfolio.ratelimiter.spring.RateGuardProperties.GroupQuota;
import com.portfolio.ratelimiter.spring.RateLimiterFactory.TokenBucketSettings;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * Which quota applies to a path, and for which client group: the named policies in their order, then the
 * default policy for the other protected paths. Immutable and thread-safe.
 */
final class RateGuardPolicies {

    static final String DEFAULT = RateGuardProperties.DEFAULT;

    /**
     * What one client group may do under one policy.
     *
     * @param limit         reported as {@code X-RateLimit-Limit}; for logging
     * @param limiter       decides; its state is separate from every other quota's (own Redis keys or own map)
     * @param localFallback decides while the backend is unavailable in mode LOCAL_FALLBACK, otherwise null
     */
    record Quota(String policy, String group, String algorithm, long limit, Duration window, RateLimiter limiter,
                 RateLimiter localFallback) {
    }

    /** A policy: its paths, and its quota for each group that has one of its own. */
    record Policy(String name, int order, String algorithm, List<PathPattern> paths, Quota defaultQuota,
                  Map<String, Quota> groupQuotas) {

        /** The quota of {@code group}, the default one if the group has none here. */
        Quota quota(String group) {
            return groupQuotas.getOrDefault(group, defaultQuota);
        }

        List<Quota> quotas() {
            List<Quota> all = new ArrayList<>();
            all.add(defaultQuota);
            all.addAll(groupQuotas.values());
            return all;
        }

        private Policy map(UnaryOperator<RateLimiter> guard) {
            Map<String, Quota> mapped = new LinkedHashMap<>();
            groupQuotas.forEach((group, quota) -> mapped.put(group, guarded(quota, guard)));
            return new Policy(name, order, algorithm, paths, guarded(defaultQuota, guard), Collections.unmodifiableMap(mapped));
        }

        private static Quota guarded(Quota q, UnaryOperator<RateLimiter> guard) {
            return new Quota(q.policy(), q.group(), q.algorithm(), q.limit(), q.window(), guard.apply(q.limiter()),
                    q.localFallback());
        }
    }

    /** Creates the limiter of a quota other than the default policy's default one. */
    @FunctionalInterface
    interface QuotaLimiters {
        RateLimiter create(String policy, String group, Algorithm algorithm, RateLimitPolicy quota);
    }

    private final List<Policy> named;
    private final Policy defaultPolicy;
    private final List<PathPattern> protectedPaths;
    private final List<PathPattern> excludedPaths;
    private final Set<String> groups;

    private RateGuardPolicies(List<Policy> named, Policy defaultPolicy, List<PathPattern> protectedPaths,
                              List<PathPattern> excludedPaths, Set<String> groups) {
        this.named = List.copyOf(named);
        this.defaultPolicy = defaultPolicy;
        this.protectedPaths = List.copyOf(protectedPaths);
        this.excludedPaths = List.copyOf(excludedPaths);
        this.groups = Set.copyOf(groups);
    }

    /** One quota for everybody on the protected paths: RateGuard before policies existed. */
    static RateGuardPolicies single(RateLimiter limiter, RateLimiter localFallback, List<String> protectedPaths,
                                    List<String> excludedPaths, String algorithm) {
        Quota quota = new Quota(DEFAULT, DEFAULT, algorithm, 0, null, limiter, localFallback);
        return new RateGuardPolicies(List.of(), new Policy(DEFAULT, Integer.MAX_VALUE, algorithm, List.of(), quota, Map.of()),
                parse(protectedPaths), parse(excludedPaths), Set.of());
    }

    /**
     * @param defaultLimiter the default policy's limiter for the group default; its Redis keys are those of
     *                       RateGuard before policies existed
     * @param defaultFallback its local fallback, null unless the failure mode is LOCAL_FALLBACK
     * @param capacity       shared by all local fallbacks; null unless the failure mode is LOCAL_FALLBACK
     */
    static RateGuardPolicies of(RateGuardProperties properties, RateLimiter defaultLimiter, RateLimiter defaultFallback,
                                QuotaLimiters limiters, Clock clock, ClientCapacity capacity) {
        boolean fallback = properties.redis().failureMode() == RateGuardProperties.FailureMode.LOCAL_FALLBACK;
        Quota defaultQuota = new Quota(DEFAULT, DEFAULT, properties.algorithm().name(),
                RateLimiterFactory.effectiveLimit(properties), properties.window(), defaultLimiter, defaultFallback);
        Policy defaultPolicy = new Policy(DEFAULT, Integer.MAX_VALUE, properties.algorithm().name(), List.of(), defaultQuota,
                groupQuotas(DEFAULT, properties.algorithm(), properties.window(), properties.groupLimits(), limiters,
                        fallback, properties, clock, capacity));
        List<Policy> named = new ArrayList<>();
        for (int i = 0; i < properties.policies().size(); i++) {
            RateGuardProperties.Policy config = properties.policies().get(i);
            Algorithm algorithm = config.algorithm() != null ? config.algorithm() : properties.algorithm();
            Duration window = config.window() != null ? config.window() : properties.window();
            RateLimitPolicy limits = new RateLimitPolicy(config.limit(), window);
            Quota quota = new Quota(config.name(), DEFAULT, algorithm.name(), config.limit(), window,
                    limiters.create(config.name(), DEFAULT, algorithm, limits),
                    fallback ? localFallback(limits, properties, clock, capacity) : null);
            named.add(new Policy(config.name(), i, algorithm.name(), parse(config.paths()), quota,
                    groupQuotas(config.name(), algorithm, window, config.groupLimits(), limiters, fallback, properties,
                            clock, capacity)));
        }
        Set<String> groups = new LinkedHashSet<>(properties.clientIdentification().groups().keySet());
        groups.addAll(RateGuardProperties.groupNames(properties.groupLimits(), properties.policies()));
        return new RateGuardPolicies(named, defaultPolicy, parse(properties.protectedPaths()),
                parse(properties.excludedPaths()), groups);
    }

    private static Map<String, Quota> groupQuotas(String policy, Algorithm algorithm, Duration policyWindow,
                                                  Map<String, GroupQuota> configured, QuotaLimiters limiters,
                                                  boolean fallback, RateGuardProperties properties, Clock clock,
                                                  ClientCapacity capacity) {
        Map<String, Quota> quotas = new LinkedHashMap<>();
        for (String group : configured.keySet().stream().sorted().toList()) {
            GroupQuota config = configured.get(group);
            Duration window = config.window() != null ? config.window() : policyWindow;
            RateLimitPolicy limits = new RateLimitPolicy(config.limit(), window);
            quotas.put(group, new Quota(policy, group, algorithm.name(), config.limit(), window,
                    limiters.create(policy, group, algorithm, limits),
                    fallback ? localFallback(limits, properties, clock, capacity) : null));
        }
        return Collections.unmodifiableMap(quotas);
    }

    private static TokenBucketRateLimiter localFallback(RateLimitPolicy limits, RateGuardProperties properties,
                                                        Clock clock, ClientCapacity capacity) {
        return RateLimiterFactory.localFallback(new TokenBucketSettings(limits.limit(), limits.limit(), limits.window()),
                properties.redis().localFallback(), clock, capacity);
    }

    private static List<PathPattern> parse(List<String> patterns) {
        PathPatternParser parser = PathPatternParser.defaultInstance;
        return patterns.stream().map(parser::parse).toList();
    }

    /**
     * The policy that decides about {@code path}: the first named one with a matching pattern, else the
     * default one if a protected pattern matches; null if the path isn't limited at all. Excluded paths
     * are never limited.
     */
    Policy select(PathContainer path) {
        for (PathPattern excluded : excludedPaths) {
            if (excluded.matches(path)) {
                return null;
            }
        }
        for (Policy policy : named) {
            for (PathPattern pattern : policy.paths()) {
                if (pattern.matches(path)) {
                    return policy;
                }
            }
        }
        for (PathPattern pattern : protectedPaths) {
            if (pattern.matches(path)) {
                return defaultPolicy;
            }
        }
        return null;
    }

    /** For paths from the container: decoded already, so "%" and ";" left in them are ordinary characters. */
    private static final PathContainer.Options ALREADY_DECODED = PathContainer.Options.create('/', false);

    /**
     * The policies for both readings of a URL, in policy order: {@code sent}, the path as the client sent it, which
     * is decoded and loses its path parameters ({@code ;a=b}) when parsed; and {@code resolved}, the path as the
     * servlet container resolved it, taken as it is. Different policies for the two readings both apply.
     *
     * <p>If both are the same text without {@code %} or {@code ;}, decoding and path parameters change nothing,
     * both parse to the same segments and select the same policy, so the policy is selected once. Any other pair,
     * even the same text with {@code %} or {@code ;} (from a container that doesn't decode), is selected twice.
     */
    List<Policy> applicable(String sent, String resolved) {
        Policy bySent = select(PathContainer.parsePath(sent));
        Policy byResolved = sameReading(sent, resolved) ? bySent
                : select(PathContainer.parsePath(resolved, ALREADY_DECODED));
        if (bySent == null || bySent == byResolved) {
            return byResolved == null ? List.of() : List.of(byResolved);
        }
        if (byResolved == null) {
            return List.of(bySent);
        }
        return bySent.order() < byResolved.order() ? List.of(bySent, byResolved) : List.of(byResolved, bySent);
    }

    /** Whether both readings parse to the same segments: same text, nothing to decode, no path parameters. */
    static boolean sameReading(String sent, String resolved) {
        return sent.equals(resolved) && sent.indexOf('%') < 0 && sent.indexOf(';') < 0;
    }

    /** All policies in the order they are checked in, the default one last. */
    List<Policy> all() {
        List<Policy> all = new ArrayList<>(named);
        all.add(defaultPolicy);
        return all;
    }

    /** Whether there is more than one quota: named policies, or groups. Without, RateGuard behaves as before them. */
    boolean several() {
        return !named.isEmpty() || !groups.isEmpty();
    }

    /** Whether some setting names {@code group}; the others get the default quota. */
    boolean knows(String group) {
        return groups.contains(group);
    }

    /** The same policies with every limiter, not the local fallbacks, wrapped by {@code guard}. */
    RateGuardPolicies guarded(UnaryOperator<RateLimiter> guard) {
        return new RateGuardPolicies(named.stream().map(p -> p.map(guard)).toList(), defaultPolicy.map(guard),
                protectedPaths, excludedPaths, groups);
    }

    /** The in-memory limiters and local fallbacks, each once, for eviction. */
    List<InMemoryRateLimiter<?>> inMemoryLimiters(boolean fallbacks) {
        Map<Object, InMemoryRateLimiter<?>> unique = new IdentityHashMap<>();
        for (Policy policy : all()) {
            for (Quota quota : policy.quotas()) {
                RateLimiter limiter = fallbacks ? quota.localFallback() : quota.limiter();
                if (limiter instanceof InMemoryRateLimiter<?> inMemory) {
                    unique.putIfAbsent(inMemory, inMemory);
                }
            }
        }
        return List.copyOf(unique.values());
    }

    /** For the startup log. */
    String describe() {
        StringBuilder text = new StringBuilder();
        for (Policy policy : all()) {
            text.append(text.isEmpty() ? "" : "; ").append(policy.name()).append(' ')
                    .append(policy.paths().isEmpty() ? protectedPaths : policy.paths()).append(' ')
                    .append(policy.algorithm()).append(' ');
            for (Quota quota : policy.quotas()) {
                text.append(quota.group()).append('=').append(quota.limit()).append('/')
                        .append(quota.window() == null ? "?" : quota.window().toMillis() + "ms").append(' ');
            }
        }
        return text.append("except ").append(excludedPaths).toString();
    }
}
