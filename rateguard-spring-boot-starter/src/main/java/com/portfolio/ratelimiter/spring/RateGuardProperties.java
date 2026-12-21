package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.core.Algorithm;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.Ordered;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * Everything under {@code rateguard.*} in {@code application.yml}.
 * Invalid values and unknown names fail application startup instead of surfacing at request time
 * or being ignored. (Spring Boot doesn't report unknown names in environment variables.)
 *
 * @param enabled              master switch; if false, RateGuard adds nothing to the application, and these
 *                             settings aren't even read ({@link OnRateGuardEnabled})
 * @param backend              where limiter state lives: this JVM, or Redis (shared by all instances)
 * @param algorithm            which algorithm to use
 * @param limit                requests per window (also the token-bucket default capacity/refill)
 * @param window               window length (also the token-bucket default refill period)
 * @param tokenBucket          optional token-bucket overrides; unset fields fall back to limit/window
 * @param protectedPaths       Spring path patterns that are rate limited; required, there is no default,
 *                             so that nobody relies on protection that was never set up
 * @param excludedPaths        path patterns never rate limited, even if they match protectedPaths
 * @param filterOrder          position of the filter. The default runs before Spring Security (-100), so that
 *                             requests it would refuse are limited too. Use a value above -100 if the
 *                             {@code ClientIdentifier} needs the logged-in user
 * @param clientIdentification how a request is mapped to a client
 * @param evictionInterval     how often idle in-memory client records are removed
 * @param redis                Redis backend settings (used when backend = REDIS)
 * @param instanceId           if set, echoed in an {@code X-RateGuard-Instance} response header
 *                             (useful to demonstrate load balancing; leave empty in production)
 * @param groupLimits          quotas of client groups on paths that no policy names; other groups, and
 *                             the group {@code default}, get {@code limit} per {@code window}
 * @param policies             route policies, checked in this order: the first one with a matching path
 *                             decides. Their paths are protected too. Paths that no policy names, but
 *                             protectedPaths does, get the quota above (the "default" policy)
 */
@ConfigurationProperties(prefix = "rateguard", ignoreUnknownFields = false)
public record RateGuardProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("IN_MEMORY") Backend backend,
        @DefaultValue("FIXED_WINDOW") Algorithm algorithm,
        @DefaultValue("5") int limit,
        @DefaultValue("60s") Duration window,
        @DefaultValue TokenBucket tokenBucket,
        List<String> protectedPaths,
        @DefaultValue("/actuator/**") List<String> excludedPaths,
        @DefaultValue("" + DEFAULT_FILTER_ORDER) int filterOrder,
        @DefaultValue ClientIdentification clientIdentification,
        @DefaultValue("30s") Duration evictionInterval,
        @DefaultValue Redis redis,
        @DefaultValue("") String instanceId,
        @DefaultValue Map<String, GroupQuota> groupLimits,
        @DefaultValue List<Policy> policies) {

    /** After Spring's observation filter (HIGHEST_PRECEDENCE + 1), so that 401, 429 and 503 are still observed. */
    public static final int DEFAULT_FILTER_ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

    /** Name of the policy for paths that no named policy covers, and of the group of everybody else. */
    public static final String DEFAULT = "default";
    /** Policy and group names: they become part of Redis keys and metric tags. */
    static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,31}");
    /** Keep the work per request and the number of metrics bounded. */
    static final int MAX_POLICIES = 64;
    static final int MAX_GROUPS = 16;

    public RateGuardProperties {
        protectedPaths = cleanPaths("rateguard.protected-paths", protectedPaths);
        excludedPaths = cleanPaths("rateguard.excluded-paths", excludedPaths);
        if (limit <= 0) {
            throw new IllegalArgumentException("rateguard.limit must be > 0");
        }
        if (window.toMillis() < 1) {
            throw new IllegalArgumentException("rateguard.window must be at least 1ms");
        }
        if (protectedPaths.isEmpty()) {
            throw new IllegalArgumentException("rateguard.protected-paths must be set, e.g. to /api/**: without it"
                    + " nothing would be rate limited. To switch RateGuard off, set rateguard.enabled=false");
        }
        for (String path : protectedPaths) {
            for (String excluded : excludedPaths) {
                if (covers(excluded, path)) {
                    throw new IllegalArgumentException("rateguard.protected-paths: " + path + " would never be"
                            + " rate limited, because rateguard.excluded-paths contains " + excluded);
                }
            }
        }
        if (evictionInterval.toMillis() < 1) {
            throw new IllegalArgumentException("rateguard.eviction-interval must be at least 1ms");
        }
        groupLimits = groupLimits == null ? Map.of() : Map.copyOf(groupLimits);
        policies = policies == null ? List.of() : List.copyOf(policies);
        validateGroups(clientIdentification, groupLimits, policies, algorithm, tokenBucket);
        validatePolicies(policies, excludedPaths, backend, algorithm, redis.keyPrefix(), groupNames(groupLimits, policies));
        int keys = clientIdentification.allApiKeys().size();
        long buckets = (long) keys * (policies.size() + 1);
        if (redis.failureMode() == FailureMode.LOCAL_FALLBACK && clientIdentification.mode() == Mode.API_KEY
                && buckets > redis.localFallback().maxClients()) {
            throw new IllegalArgumentException("rateguard.redis.local-fallback.max-clients must be at least the"
                    + " number of configured API keys (" + keys + ")" + (policies.isEmpty() ? ""
                    : " times the number of policies including the default one (" + (policies.size() + 1) + "): "
                    + buckets));
        }
    }

    /** The groups that some quota names, in a stable order. */
    static Set<String> groupNames(Map<String, GroupQuota> groupLimits, List<Policy> policies) {
        Set<String> names = new LinkedHashSet<>(groupLimits.keySet().stream().sorted().toList());
        for (Policy policy : policies) {
            names.addAll(policy.groupLimits().keySet().stream().sorted().toList());
        }
        return names;
    }

    private static void validateGroups(ClientIdentification identification, Map<String, GroupQuota> groupLimits,
                                       List<Policy> policies, Algorithm algorithm, TokenBucket tokenBucket) {
        Map<String, Group> groups = identification.groups();
        for (String group : groups.keySet()) {
            requireName("rateguard.client-identification.groups", group);
            if (groups.get(group).apiKeys().isEmpty()) {
                throw new IllegalArgumentException("rateguard.client-identification.groups." + group + ".api-keys is"
                        + " empty: a group's members are the API keys listed there");
            }
        }
        if (!groups.isEmpty() && identification.mode() != Mode.API_KEY) {
            throw new IllegalArgumentException("rateguard.client-identification.groups needs mode API_KEY: their"
                    + " members are API keys. With other identification, define a ClientGroupResolver bean");
        }
        Set<String> seen = new HashSet<>(identification.apiKeys());
        for (Map.Entry<String, Group> group : groups.entrySet()) {
            for (String key : new LinkedHashSet<>(group.getValue().apiKeys())) {
                if (!seen.add(key)) { // never name the key itself
                    throw new IllegalArgumentException("rateguard.client-identification.groups." + group.getKey()
                            + ".api-keys contains a key that is also listed elsewhere: a key belongs to one group only");
                }
            }
        }
        checkGroupLimits("rateguard.group-limits", groupLimits, groups);
        for (int i = 0; i < policies.size(); i++) {
            checkGroupLimits("rateguard.policies[" + i + "].group-limits", policies.get(i).groupLimits(), groups);
        }
        Set<String> all = new HashSet<>(groups.keySet());
        all.addAll(groupNames(groupLimits, policies));
        if (all.size() > MAX_GROUPS) {
            throw new IllegalArgumentException("At most " + MAX_GROUPS + " client groups are supported, found "
                    + all.size());
        }
        if (!groupLimits.isEmpty() && algorithm == Algorithm.TOKEN_BUCKET && (tokenBucket.capacity() != null
                || tokenBucket.refillTokens() != null || tokenBucket.refillPeriod() != null)) {
            throw new IllegalArgumentException("rateguard.group-limits can't be combined with rateguard.token-bucket"
                    + " settings: a group's limit per window would be ambiguous. Remove one of them");
        }
    }

    private static void checkGroupLimits(String property, Map<String, GroupQuota> limits, Map<String, Group> groups) {
        for (Map.Entry<String, GroupQuota> entry : limits.entrySet()) {
            String group = entry.getKey();
            requireName(property, group);
            if (!groups.isEmpty() && !groups.containsKey(group)) {
                throw new IllegalArgumentException(property + "." + group + ": no such group in"
                        + " rateguard.client-identification.groups " + groups.keySet());
            }
            GroupQuota quota = entry.getValue();
            if (quota.limit() == null || quota.limit() <= 0) {
                throw new IllegalArgumentException(property + "." + group + ".limit must be set and > 0");
            }
            if (quota.window() != null && quota.window().toMillis() < 1) {
                throw new IllegalArgumentException(property + "." + group + ".window must be at least 1ms");
            }
        }
    }

    private static void validatePolicies(List<Policy> policies, List<String> excludedPaths, Backend backend,
                                         Algorithm algorithm, String keyPrefix, Set<String> groups) {
        if (policies.size() > MAX_POLICIES) {
            throw new IllegalArgumentException("At most " + MAX_POLICIES + " rateguard.policies are supported");
        }
        Set<String> names = new HashSet<>();
        List<String> earlierPaths = new java.util.ArrayList<>();
        List<String> earlierOwners = new java.util.ArrayList<>();
        for (int i = 0; i < policies.size(); i++) {
            Policy policy = policies.get(i);
            String property = "rateguard.policies[" + i + "]";
            requireName(property + ".name", policy.name());
            if (!names.add(policy.name())) {
                throw new IllegalArgumentException(property + ".name: " + policy.name() + " is used twice");
            }
            List<String> paths = cleanPaths(property + ".paths", policy.paths());
            if (paths.isEmpty()) {
                throw new IllegalArgumentException(property + ".paths must name at least one path");
            }
            if (policy.limit() == null || policy.limit() <= 0) {
                throw new IllegalArgumentException(property + ".limit must be set and > 0");
            }
            if (policy.window() != null && policy.window().toMillis() < 1) {
                throw new IllegalArgumentException(property + ".window must be at least 1ms");
            }
            Algorithm effective = policy.algorithm() != null ? policy.algorithm() : algorithm;
            if (backend == Backend.REDIS && effective == Algorithm.SLIDING_WINDOW_COUNTER) {
                throw new IllegalArgumentException(property + ".algorithm " + effective + " is not supported with"
                        + " rateguard.backend=REDIS; supported: FIXED_WINDOW, SLIDING_WINDOW_LOG, TOKEN_BUCKET");
            }
            for (String path : paths) {
                parse(property + ".paths", path);
                for (String excluded : excludedPaths) {
                    if (shadows(excluded, path)) {
                        throw new IllegalArgumentException(property + ".paths: " + path + " would never be rate"
                                + " limited, because rateguard.excluded-paths contains " + excluded);
                    }
                }
                for (int j = 0; j < earlierPaths.size(); j++) {
                    if (shadows(earlierPaths.get(j), path)) {
                        throw new IllegalArgumentException(property + ".paths: " + path + " can never select policy "
                                + policy.name() + ", because the earlier policy " + earlierOwners.get(j) + " has "
                                + earlierPaths.get(j) + " and the first matching policy wins. List the narrower one first");
                    }
                }
            }
            for (String path : paths) {
                earlierPaths.add(path);
                earlierOwners.add(policy.name());
            }
        }
        if (backend == Backend.REDIS) {
            Set<String> allPolicies = new LinkedHashSet<>(names);
            allPolicies.add(DEFAULT);
            int longest = keyPrefix.length() + ":p:".length() + allPolicies.stream().mapToInt(String::length).max().orElse(0)
                    + 1 + Math.max(DEFAULT.length(), groups.stream().mapToInt(String::length).max().orElse(0));
            if ((!policies.isEmpty() || !groups.isEmpty()) && longest > 128) {
                throw new IllegalArgumentException("rateguard.redis.key-prefix is too long for policy and group names:"
                        + " together they would need " + longest + " characters, at most 128 are possible");
            }
        }
    }

    /**
     * Whether every path that {@code later} matches is matched by {@code earlier} as well. Certain for patterns
     * ending in "/**" and for patterns without wildcards or variables; other overlaps aren't detected.
     */
    static boolean shadows(String earlier, String later) {
        if (covers(earlier, later)) {
            return true;
        }
        boolean literal = later.chars().noneMatch(c -> c == '*' || c == '?' || c == '{' || c == '%');
        return literal && parse("", earlier).matches(PathContainer.parsePath(later));
    }

    private static org.springframework.web.util.pattern.PathPattern parse(String property, String pattern) {
        try {
            return PathPatternParser.defaultInstance.parse(pattern);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(property + ": " + pattern + " is not a valid path pattern: "
                    + e.getMessage(), e);
        }
    }

    private static void requireName(String property, String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(property + ": \"" + name + "\" is not a valid name: use 1 to 32"
                    + " lower-case letters, digits and \"-\", starting with a letter or digit");
        }
        if (name.equals(DEFAULT)) {
            throw new IllegalArgumentException(property + ": \"" + DEFAULT + "\" is reserved. The default quota is"
                    + " set by rateguard.limit and rateguard.window, or a policy's limit and window");
        }
    }

    /**
     * A route policy.
     *
     * @param name        unique; part of Redis keys and metric tags
     * @param paths       Spring path patterns; they are protected even if protectedPaths doesn't name them
     * @param limit       requests per window for the group {@code default}, and for groups without own limits
     * @param window      window length; if unset, {@code rateguard.window}
     * @param algorithm   if unset, {@code rateguard.algorithm}. A token bucket here holds {@code limit} tokens
     *                    and gains {@code limit} per window; {@code rateguard.token-bucket} doesn't apply
     * @param groupLimits quotas of client groups on this policy's paths
     */
    public record Policy(String name, List<String> paths, Integer limit, Duration window, Algorithm algorithm,
                         Map<String, GroupQuota> groupLimits) {

        public Policy {
            paths = paths == null ? List.of() : paths.stream().map(String::trim).filter(p -> !p.isEmpty()).toList();
            groupLimits = groupLimits == null ? Map.of() : Map.copyOf(groupLimits);
        }
    }

    /**
     * What one client group may do under one policy.
     *
     * @param limit  requests per window, required
     * @param window window length; if unset, the policy's window
     */
    public record GroupQuota(Integer limit, Duration window) {
    }

    /**
     * Members of a client group.
     *
     * @param apiKeys the API keys of its members; they are valid keys too. Supply them like the others, from
     *                the environment or a secret store, never committed
     */
    public record Group(@DefaultValue List<String> apiKeys) {

        public Group {
            apiKeys = apiKeys == null ? List.of()
                    : apiKeys.stream().map(String::trim).filter(k -> !k.isEmpty()).toList();
        }

        @Override
        public String toString() {
            return "Group[apiKeys=<" + apiKeys.size() + " configured>]";
        }
    }

    /** Whether {@code excluded} matches everything that {@code path} does; only for patterns ending in "/**". */
    private static boolean covers(String excluded, String path) {
        String all = excluded.replaceFirst("\\{\\*[^}]*}$", "**");
        String part = path.replaceFirst("\\{\\*[^}]*}$", "**");
        return all.equals(part) || all.endsWith("/**")
                && (part + "/").startsWith(all.substring(0, all.length() - 2));
    }

    private static List<String> cleanPaths(String property, List<String> paths) {
        List<String> cleaned = paths == null ? List.of()
                : paths.stream().map(String::trim).filter(path -> !path.isEmpty()).toList();
        for (String path : cleaned) {
            if (!path.startsWith("/")) { // would never match anything
                throw new IllegalArgumentException(property + " must start with \"/\", was \"" + path + "\"");
            }
        }
        return cleaned;
    }

    public enum Backend {
        /** Per-JVM state: fast, but N instances allow N x limit. */
        IN_MEMORY,
        /** Shared state in Redis via atomic Lua scripts (all algorithms except SLIDING_WINDOW_COUNTER). */
        REDIS
    }

    /** Token-bucket overrides; null fields fall back to {@code limit} and {@code window}. */
    public record TokenBucket(Long capacity, Long refillTokens, Duration refillPeriod) {
    }

    /**
     * @param mode         {@code API_KEY} (authenticated) or {@code IP} (local demos)
     * @param apiKeyHeader request header carrying the API key
     * @param apiKeys      accepted API keys of the group {@code default}; supply via environment/secret store,
     *                     never commit real keys
     * @param groups       client groups by name, whose members are further API keys. Only for mode API_KEY
     * @param allowGroupResolverBeforeSecurity lets an application's own {@code ClientGroupResolver} run before
     *                     Spring Security's filter chain. Nobody is authenticated there yet, so set it only if the
     *                     resolver trusts nothing a client can choose (e.g. a client certificate the server has
     *                     verified). Without it, startup fails in that case
     */
    public record ClientIdentification(
            @DefaultValue("API_KEY") Mode mode,
            @DefaultValue("X-API-Key") String apiKeyHeader,
            @DefaultValue List<String> apiKeys,
            @DefaultValue Map<String, Group> groups,
            @DefaultValue("false") boolean allowGroupResolverBeforeSecurity) {

        public ClientIdentification {
            apiKeys = apiKeys.stream().map(String::trim).filter(k -> !k.isEmpty()).toList();
            groups = groups == null ? Map.of() : Map.copyOf(groups);
        }

        /** The keys of the group default and of all other groups. */
        public List<String> allApiKeys() {
            List<String> all = new java.util.ArrayList<>(apiKeys);
            groups.values().forEach(group -> all.addAll(group.apiKeys()));
            return List.copyOf(new LinkedHashSet<>(all));
        }

        /** The API keys of each group, without the group default. */
        public Map<String, List<String>> groupKeys() {
            Map<String, List<String>> keys = new HashMap<>();
            groups.forEach((name, group) -> keys.put(name, group.apiKeys()));
            return keys;
        }

        @Override
        public String toString() {
            // Never print key material, e.g. in startup failure messages.
            return "ClientIdentification[mode=" + mode + ", apiKeyHeader=" + apiKeyHeader
                    + ", apiKeys=<" + apiKeys.size() + " configured>, groups=" + groups
                    + ", allowGroupResolverBeforeSecurity=" + allowGroupResolverBeforeSecurity + "]";
        }
    }

    public enum Mode {
        API_KEY,
        IP
    }

    /**
     * @param keyPrefix             namespace for every Redis key (letters, digits, {@code :._-})
     * @param failureMode           what to do when Redis cannot answer
     * @param unavailableRetryAfter {@code Retry-After} sent with 503 in FAIL_CLOSED mode
     * @param commandTimeout        longest wait for an answer from Redis
     * @param connectTimeout        longest wait for a new connection to Redis
     * @param timeSource            whose clock defines windows and refills
     * @param circuitBreaker        when to stop calling a failing Redis, and when to try again
     * @param localFallback         settings of failure mode LOCAL_FALLBACK, ignored in the others
     */
    public record Redis(
            @DefaultValue("rateguard") String keyPrefix,
            @DefaultValue("FAIL_CLOSED") FailureMode failureMode,
            @DefaultValue("5s") Duration unavailableRetryAfter,
            @DefaultValue("500ms") Duration commandTimeout,
            @DefaultValue("500ms") Duration connectTimeout,
            @DefaultValue("REDIS_SERVER") TimeSource timeSource,
            @DefaultValue CircuitBreaker circuitBreaker,
            @DefaultValue LocalFallback localFallback) {

        public Redis {
            if (unavailableRetryAfter.toSeconds() < 1) {
                throw new IllegalArgumentException("rateguard.redis.unavailable-retry-after must be at least 1s");
            }
            if (commandTimeout.toMillis() < 1 || connectTimeout.toMillis() < 1) {
                throw new IllegalArgumentException(
                        "rateguard.redis.command-timeout and connect-timeout must be at least 1ms");
            }
        }
    }

    /**
     * @param enabled          false: every request tries Redis, even during an outage
     * @param failureThreshold consecutive failures that open the circuit
     * @param recoveryInterval how long Redis is left alone before one request probes it
     */
    public record CircuitBreaker(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("5") int failureThreshold,
            @DefaultValue("1s") Duration recoveryInterval) {

        public CircuitBreaker {
            if (failureThreshold < 1) {
                throw new IllegalArgumentException("rateguard.redis.circuit-breaker.failure-threshold must be >= 1");
            }
            if (recoveryInterval.toMillis() < 1) {
                throw new IllegalArgumentException(
                        "rateguard.redis.circuit-breaker.recovery-interval must be at least 1ms");
            }
        }
    }

    /**
     * @param instances  number of app instances sharing the quota; each enforces this fraction of it
     * @param maxClients most clients one instance keeps a local bucket for; further ones get 503
     */
    public record LocalFallback(
            @DefaultValue("1") int instances,
            @DefaultValue("10000") int maxClients) {

        public LocalFallback {
            if (instances < 1) {
                throw new IllegalArgumentException("rateguard.redis.local-fallback.instances must be >= 1");
            }
            if (maxClients < 1) {
                throw new IllegalArgumentException("rateguard.redis.local-fallback.max-clients must be >= 1");
            }
        }
    }

    public enum FailureMode {
        /** Let requests through unlimited while the backend is unavailable (availability first). */
        FAIL_OPEN,
        /** Refuse protected requests with 503 while the backend is unavailable (protection first). */
        FAIL_CLOSED,
        /**
         * Limit each client with a token bucket in this JVM while the backend is unavailable.
         * Approximate: instances don't know about each other's requests.
         */
        LOCAL_FALLBACK
    }

    public enum TimeSource {
        /** Redis {@code TIME}: one clock for all instances, immune to app-server clock skew. */
        REDIS_SERVER,
        /** The clock of this JVM: deterministic tests; skew-sensitive in production. */
        APPLICATION
    }
}
