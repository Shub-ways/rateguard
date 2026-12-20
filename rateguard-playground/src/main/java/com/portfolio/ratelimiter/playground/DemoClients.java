package com.portfolio.ratelimiter.playground;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Maps browser-visible client names to server-side API keys.
 *
 * <p>"Reset" gives a client a different key, i.e. a new identity with its own quota. No Redis
 * state is read or deleted, so nobody else's quota can be affected. The old key rests until its
 * quota has certainly expired; with no rested key left, the reset is refused.
 */
final class DemoClients {

    record Identity(int number, String apiKey) {
        @Override
        public String toString() {
            return "Identity[number=" + number + "]"; // never the key
        }
    }

    /** @param retryAfter zero if the reset happened, otherwise the wait until a key is available */
    record Reset(int identity, Duration retryAfter) {
    }

    private record Resting(String apiKey, Instant readyAt) {
    }

    private final Map<String, Identity> current = new LinkedHashMap<>();
    private final Deque<Resting> spare = new ArrayDeque<>(); // ordered by readyAt
    private final Duration cooldown;
    private final Clock clock;

    DemoClients(List<String> names, List<String> apiKeys, Duration cooldown, Clock clock) {
        this.cooldown = cooldown;
        this.clock = clock;
        for (int i = 0; i < apiKeys.size(); i++) {
            if (i < names.size()) {
                current.put(names.get(i), new Identity(1, apiKeys.get(i)));
            } else {
                spare.add(new Resting(apiKeys.get(i), Instant.MIN));
            }
        }
    }

    synchronized List<String> names() {
        return List.copyOf(current.keySet());
    }

    /** @return null for an unknown name */
    synchronized Identity identity(String name) {
        return current.get(name);
    }

    /**
     * Puts the current key to rest and takes the longest-rested spare. Configuration guarantees at
     * least one spare, and each reset puts one back, so the queue is never empty.
     */
    synchronized Reset reset(String name) {
        Identity old = current.get(name);
        Instant now = clock.instant();
        Resting next = spare.element();
        if (next.readyAt().isAfter(now)) {
            return new Reset(old.number(), Duration.between(now, next.readyAt()));
        }
        spare.remove();
        spare.add(new Resting(old.apiKey(), now.plus(cooldown)));
        Identity fresh = new Identity(old.number() + 1, next.apiKey());
        current.put(name, fresh);
        return new Reset(fresh.number(), Duration.ZERO);
    }
}
