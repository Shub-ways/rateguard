package com.portfolio.ratelimiter.playground;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.ratelimiter.playground.CallResult.Outcome;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class BackendClientTest {

    private static final String KEY = "unit-test-key-0123456789";

    @BeforeAll
    static void noRetries() {
        BackendClient.disableAutomaticRetries();
    }

    private static CallResult call(URI url, int timeoutMs) {
        try (BackendClient client = new BackendClient(url, Duration.ofMillis(timeoutMs), 1000)) {
            return client.call(1, KEY, Duration.ofMillis(timeoutMs), System.nanoTime());
        }
    }

    private static void assertNoResponseData(CallResult r) {
        assertThat(r.status()).isNull();
        assertThat(r.headers()).isEmpty();
        assertThat(r.body()).isNull();
    }

    @Test
    void copiesTheRealResponseAndSendsTheKeyToTheFixedPath() throws Exception {
        try (StubBackend stub = new StubBackend(StubBackend.respond("429 Too Many\r\nRetry-After: 7", "{\"a\":1}"))) {
            CallResult r = call(stub.url(), 5000);
            assertThat(r.outcome()).isEqualTo(Outcome.RESPONSE);
            assertThat(r.status()).isEqualTo(429);
            assertThat(r.numericHeader("retry-after")).isEqualTo(7);
            assertThat(r.body()).isEqualTo("{\"a\":1}");
            assertThat(stub.received).hasSize(1);
            assertThat(stub.received.get(0)).startsWith("GET /api/v1/demo/resource HTTP/1.1")
                    .contains("X-API-Key: " + KEY);
        }
    }

    /** With the JDK's default settings the server receives this GET twice. */
    @Test
    void connectionClosedWithoutAnswerIsNotSentAgain() throws Exception {
        try (StubBackend stub = new StubBackend((socket, out) -> socket.close())) {
            CallResult r = call(stub.url(), 5000);
            Thread.sleep(300);
            assertThat(stub.received).hasSize(1);
            assertThat(r.outcome()).isEqualTo(Outcome.CONNECTION_LOST);
            assertNoResponseData(r);
        }
    }

    @Test
    void redirectIsReportedButNotFollowed() throws Exception {
        try (StubBackend other = new StubBackend(StubBackend.respond("200 OK", "other"));
             StubBackend stub = new StubBackend(
                     StubBackend.respond("302 Found\r\nLocation: " + other.url() + "/", ""))) {
            CallResult r = call(stub.url(), 5000);
            assertThat(r.status()).isEqualTo(302);
            assertThat(stub.received).hasSize(1);
            assertThat(other.received).isEmpty();
        }
    }

    @Test
    void noAnswerInTimeIsATimeoutAndSentOnce() throws Exception {
        try (StubBackend stub = new StubBackend((socket, out) -> Thread.sleep(5000))) {
            CallResult r = call(stub.url(), 300);
            assertThat(r.outcome()).isEqualTo(Outcome.TIMEOUT);
            assertNoResponseData(r);
            assertThat(r.finishedMs() - r.startedMs()).isBetween(290.0, 3000.0);
            assertThat(stub.received).hasSize(1);
        }
    }

    @Test
    void bodyThatNeverEndsIsATimeoutToo() throws Exception {
        try (StubBackend stub = new StubBackend((socket, out) -> {
            out.write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\npartial".getBytes());
            out.flush();
            Thread.sleep(5000);
        })) {
            CallResult r = call(stub.url(), 300);
            assertThat(r.outcome()).isEqualTo(Outcome.TIMEOUT);
            assertNoResponseData(r);
        }
    }

    @Test
    void truncatedBodyIsALostConnection() throws Exception {
        try (StubBackend stub = new StubBackend((socket, out) ->
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\npartial".getBytes()))) {
            CallResult r = call(stub.url(), 5000);
            assertThat(r.outcome()).isEqualTo(Outcome.CONNECTION_LOST);
            assertNoResponseData(r);
            assertThat(stub.received).hasSize(1);
        }
    }

    @Test
    void refusedConnectionIsReportedAsNotConnected() throws Exception {
        int freePort;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            freePort = s.getLocalPort();
        }
        CallResult r = call(URI.create("http://127.0.0.1:" + freePort), 5000);
        assertThat(r.outcome()).isEqualTo(Outcome.CONNECTION_FAILED);
        assertNoResponseData(r);
    }

    @Test
    void oversizedBodyIsDiscardedButItsRealStatusIsKept() throws Exception {
        try (StubBackend atLimit = new StubBackend(StubBackend.respond("200 OK", "x".repeat(1000)));
             StubBackend over = new StubBackend(StubBackend.respond("200 OK", "x".repeat(1001)))) {
            assertThat(call(atLimit.url(), 5000).body()).hasSize(1000);
            CallResult r = call(over.url(), 5000);
            assertThat(r.outcome()).isEqualTo(Outcome.RESPONSE_TOO_LARGE);
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.body()).isNull();
        }
    }

    @Test
    void aKeyEchoedByTheTargetNeverReachesTheResult() throws Exception {
        try (StubBackend stub = new StubBackend(StubBackend.respond("200 OK\r\nX-Echo: " + KEY, "key=" + KEY))) {
            assertThat(call(stub.url(), 5000).toString()).doesNotContain(KEY).contains("[key removed by playground]");
        }
    }

    @Test
    void refusesToWorkWhileAutomaticRetriesAreOn() {
        System.clearProperty(BackendClient.RETRY_LIMIT);
        try {
            assertThatThrownBy(() -> new BackendClient(URI.create("http://localhost"), Duration.ofSeconds(1), 1))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            BackendClient.disableAutomaticRetries();
        }
    }
}
