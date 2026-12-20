package com.portfolio.ratelimiter.playground;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.playground.DemoClients.Reset;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class DemoClientsTest {

    private Instant now = Instant.parse("2026-01-01T00:00:00Z");
    private final Clock clock = new Clock() {
        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    };
    private final DemoClients clients = new DemoClients(List.of("a", "b"), List.of("k1", "k2", "k3"),
            Duration.ofSeconds(60), clock);

    @Test
    void clientsHaveDifferentKeys() {
        assertThat(clients.identity("a").apiKey()).isEqualTo("k1");
        assertThat(clients.identity("b").apiKey()).isEqualTo("k2");
        assertThat(clients.identity("unknown")).isNull();
    }

    @Test
    void resetChangesOnlyThatClient() {
        assertThat(clients.reset("a")).isEqualTo(new Reset(2, Duration.ZERO));
        assertThat(clients.identity("a").apiKey()).isEqualTo("k3");
        assertThat(clients.identity("b").apiKey()).isEqualTo("k2");
    }

    @Test
    void usedKeysRestForTheWholeCooldown() {
        clients.reset("a"); // k1 rests
        now = now.plusSeconds(59);
        assertThat(clients.reset("b")).isEqualTo(new Reset(1, Duration.ofSeconds(1)));
        assertThat(clients.identity("b").apiKey()).as("refused reset changes nothing").isEqualTo("k2");
        now = now.plusSeconds(1);
        assertThat(clients.reset("b")).isEqualTo(new Reset(2, Duration.ZERO));
        assertThat(clients.identity("b").apiKey()).isEqualTo("k1");
    }

    @Test
    void identityDoesNotPrintItsKey() {
        assertThat(clients.identity("a").toString()).doesNotContain("k1");
    }
}
