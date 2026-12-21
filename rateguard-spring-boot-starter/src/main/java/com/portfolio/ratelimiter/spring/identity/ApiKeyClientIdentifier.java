package com.portfolio.ratelimiter.spring.identity;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Authenticated mode: the client must present one of the configured API keys.
 * Missing or unknown keys are refused; there is deliberately no fallback to
 * IP identification, which would let unauthenticated callers through.
 *
 * <p>Only SHA-256 digests of the keys are held. Lookups compare digests, so
 * response timing depends on the digest of the presented value, not on how
 * many leading characters of a real key it matches. The limiter key is
 * derived from the digest, so raw keys never reach the limiter's map, logs
 * or metrics.
 * <p>Keys can belong to client groups, which then get other quotas: {@link #groupOf} tells the group of an
 * identified client. As the group follows from the key, a client can't choose it.
 */
public final class ApiKeyClientIdentifier implements ClientIdentifier {

    private final String headerName;
    private final Set<String> validKeyDigests;
    /** Group by client id, for the keys of groups other than the default one. */
    private final Map<String, String> groups;

    public ApiKeyClientIdentifier(String headerName, List<String> apiKeys) {
        this(headerName, apiKeys, Map.of());
    }

    /**
     * @param apiKeys   keys of the group {@code default}
     * @param groupKeys keys of further groups, by group name; each key belongs to one group only
     */
    public ApiKeyClientIdentifier(String headerName, List<String> apiKeys, Map<String, List<String>> groupKeys) {
        this.headerName = Objects.requireNonNull(headerName, "headerName");
        Map<String, String> groupByClient = new HashMap<>();
        for (Map.Entry<String, List<String>> group : groupKeys.entrySet()) {
            for (String key : group.getValue()) {
                String clientId = "key:" + sha256Hex(key.trim());
                String previous = groupByClient.put(clientId, group.getKey());
                if (apiKeys.stream().anyMatch(k -> k.trim().equals(key.trim()))
                        || previous != null && !previous.equals(group.getKey())) {
                    throw new IllegalArgumentException("An API key is listed in more than one group");
                }
            }
        }
        this.groups = Map.copyOf(groupByClient);
        if (apiKeys.isEmpty() && groups.isEmpty()) {
            throw new IllegalArgumentException(
                    "rateguard.client-identification.mode=API_KEY requires at least one key in "
                            + "rateguard.client-identification.api-keys (e.g. env RATEGUARD_API_KEYS), "
                            + "or use mode=IP for local demos");
        }
        Set<String> digests = apiKeys.stream().map(String::trim).map(ApiKeyClientIdentifier::sha256Hex)
                .collect(Collectors.toSet());
        groups.keySet().forEach(clientId -> digests.add(clientId.substring("key:".length())));
        this.validKeyDigests = Set.copyOf(digests);
    }

    @Override
    public ClientIdentification identify(HttpServletRequest request) {
        String presented = request.getHeader(headerName);
        if (presented == null || presented.isBlank()) {
            return new ClientIdentification.Unidentified("missing_api_key", "An API key is required.");
        }
        String digest = sha256Hex(presented.trim());
        if (!validKeyDigests.contains(digest)) {
            return new ClientIdentification.Unidentified("invalid_api_key", "The API key is not valid.");
        }
        return new ClientIdentification.Identified("key:" + digest);
    }

    /**
     * The group of a client that this identifier identified; {@link ClientGroupResolver#DEFAULT_GROUP} for the
     * keys in {@code apiKeys} and for anything else.
     */
    public String groupOf(String clientId) {
        return groups.getOrDefault(clientId, ClientGroupResolver.DEFAULT_GROUP);
    }

    /** The groups that some key belongs to, without the group default. */
    public Set<String> groups() {
        return Set.copyOf(groups.values());
    }

    public String headerName() {
        return headerName;
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha256.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", e);
        }
    }
}
