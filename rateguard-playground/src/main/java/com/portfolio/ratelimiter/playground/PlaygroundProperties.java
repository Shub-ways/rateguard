package com.portfolio.ratelimiter.playground;

import java.net.URI;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Everything under {@code playground.*}. Only the operator sets these; the browser can choose
 * nothing but a client name, a request count and a concurrency. Invalid values stop startup.
 *
 * @param targetBaseUrl    origin of the RateGuard deployment; the request path is fixed in {@link BackendClient}
 * @param apiKeys          pool of keys used only by the playground; messages about it never contain a key
 * @param clients          names shown in the browser, each with its own key and therefore its own quota
 * @param allowedHosts     accepted {@code Host} names (defends against DNS rebinding)
 * @param maxRequests      largest burst per run
 * @param maxConcurrency   most requests in flight at once
 * @param requestTimeout   limit for one request, including its body
 * @param runTimeout       limit for a whole run; unsent requests are reported as not sent
 * @param maxResponseBytes largest response body that is read
 * @param runsPerMinute    the playground's own abuse limit, separate from the demonstrated quota
 * @param quotaWindow      the backend's {@code rateguard.window} (for a customised token bucket, the time of a full
 *                         refill); decides how long a replaced key rests, see {@link #identityCooldown()}
 */
@ConfigurationProperties("playground")
public record PlaygroundProperties(
        @DefaultValue("http://localhost:8080") URI targetBaseUrl,
        @DefaultValue List<String> apiKeys,
        @DefaultValue({"client-a", "client-b"}) List<String> clients,
        @DefaultValue({"localhost", "127.0.0.1", "[::1]"}) List<String> allowedHosts,
        @DefaultValue("20") int maxRequests,
        @DefaultValue("5") int maxConcurrency,
        @DefaultValue("3s") Duration requestTimeout,
        @DefaultValue("15s") Duration runTimeout,
        @DefaultValue("16384") int maxResponseBytes,
        @DefaultValue("20") int runsPerMinute,
        @DefaultValue("60s") Duration quotaWindow) {

    /** Covers a request that timed out here but reached Redis a little later. */
    private static final Duration COOLDOWN_MARGIN = Duration.ofSeconds(5);

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9._~-]{16,128}");
    private static final Pattern CLIENT = Pattern.compile("[a-z0-9-]{1,32}");

    public PlaygroundProperties {
        apiKeys = apiKeys.stream().map(String::trim).filter(k -> !k.isEmpty()).toList();
        clients = List.copyOf(clients);
        allowedHosts = List.copyOf(allowedHosts);

        require("http".equals(targetBaseUrl.getScheme()) || "https".equals(targetBaseUrl.getScheme()),
                "target-base-url must be http or https");
        require(targetBaseUrl.getHost() != null && targetBaseUrl.getUserInfo() == null
                        && (targetBaseUrl.getPath().isEmpty() || targetBaseUrl.getPath().equals("/"))
                        && targetBaseUrl.getQuery() == null && targetBaseUrl.getFragment() == null,
                "target-base-url must be an origin only, such as http://localhost:8080");
        require(clients.size() >= 2 && new HashSet<>(clients).size() == clients.size()
                        && clients.stream().allMatch(c -> CLIENT.matcher(c).matches()),
                "clients needs at least two distinct names of a-z, 0-9 and '-'");
        require(apiKeys.size() > clients.size(),
                "api-keys needs one key per client plus at least one spare for resets (set PLAYGROUND_API_KEYS); "
                        + "found " + apiKeys.size() + " for " + clients.size() + " clients");
        require(new HashSet<>(apiKeys).size() == apiKeys.size(), "api-keys must be distinct");
        require(apiKeys.stream().allMatch(k -> KEY.matcher(k).matches()),
                "every api-key must be 16-128 characters of A-Z, a-z, 0-9 and ._~-");
        require(apiKeys.stream().noneMatch(k -> k.startsWith("replace-with")),
                "api-keys still contains the .env.example placeholder");
        require(!allowedHosts.isEmpty(), "allowed-hosts must not be empty");
        require(maxRequests >= 1 && maxRequests <= 100, "max-requests must be 1-100");
        require(maxConcurrency >= 1 && maxConcurrency <= 20, "max-concurrency must be 1-20");
        require(requestTimeout.toMillis() >= 1 && runTimeout.compareTo(requestTimeout) >= 0,
                "request-timeout must be positive and no longer than run-timeout");
        require(maxResponseBytes >= 1, "max-response-bytes must be positive");
        require(runsPerMinute >= 1, "runs-per-minute must be positive");
        require(quotaWindow.toMillis() >= 1, "quota-window must be at least 1ms");
    }

    /**
     * How long a replaced key rests before another client may get it. Any quota it used is back after
     * one full window, so this is always longer than the window, whatever the window is.
     */
    Duration identityCooldown() {
        return quotaWindow.plus(COOLDOWN_MARGIN);
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalArgumentException("playground." + message);
        }
    }

    @Override
    public String toString() {
        return "PlaygroundProperties[targetBaseUrl=" + targetBaseUrl + ", clients=" + clients
                + ", apiKeys=<" + apiKeys.size() + " configured>]";
    }
}
