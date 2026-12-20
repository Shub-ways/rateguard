package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.core.Algorithm;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.core.Ordered;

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
        @DefaultValue("") String instanceId) {

    /** After Spring's observation filter (HIGHEST_PRECEDENCE + 1), so that 401, 429 and 503 are still observed. */
    public static final int DEFAULT_FILTER_ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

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
        if (redis.failureMode() == FailureMode.LOCAL_FALLBACK && clientIdentification.mode() == Mode.API_KEY
                && clientIdentification.apiKeys().size() > redis.localFallback().maxClients()) {
            throw new IllegalArgumentException("rateguard.redis.local-fallback.max-clients must be at least the"
                    + " number of configured API keys (" + clientIdentification.apiKeys().size() + ")");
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
     * @param apiKeys      accepted API keys; supply via environment/secret store, never commit real keys
     */
    public record ClientIdentification(
            @DefaultValue("API_KEY") Mode mode,
            @DefaultValue("X-API-Key") String apiKeyHeader,
            @DefaultValue List<String> apiKeys) {

        public ClientIdentification {
            apiKeys = apiKeys.stream().map(String::trim).filter(k -> !k.isEmpty()).toList();
        }

        @Override
        public String toString() {
            // Never print key material, e.g. in startup failure messages.
            return "ClientIdentification[mode=" + mode + ", apiKeyHeader=" + apiKeyHeader
                    + ", apiKeys=<" + apiKeys.size() + " configured>]";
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
