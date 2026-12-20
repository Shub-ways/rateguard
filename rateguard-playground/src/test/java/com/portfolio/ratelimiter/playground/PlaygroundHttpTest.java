package com.portfolio.ratelimiter.playground;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.playground.PlaygroundInstance.Reply;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Runs, resets and secrecy over real HTTP. Each test gets its own playground and {@link StubBackend}. */
@ExtendWith(OutputCaptureExtension.class)
class PlaygroundHttpTest {

    private static final List<String> KEYS =
            List.of("secret-http-key-aaaa", "secret-http-key-bbbb", "secret-http-key-cccc");
    private static final String RUNS = "/playground/api/runs";

    private StubBackend backend;
    private PlaygroundInstance app;

    @BeforeEach
    void start() throws Exception {
        backend = new StubBackend(StubBackend.respond("200 OK\r\nX-RateGuard-Instance: stub", "{}"));
        app = new PlaygroundInstance(backend.url(), KEYS, "playground.request-timeout=1s",
                "playground.run-timeout=2s", "playground.runs-per-minute=4", "playground.quota-window=10m");
    }

    @AfterEach
    void stop() throws Exception {
        app.close();
        backend.close();
    }

    // ---- runs ----

    @Test
    void sendsExactlyTheRequestedNumberOfRequestsWithTheClientsOwnKey() throws Exception {
        Reply a = app.run("client-a", 20, 5);
        assertThat(a.status()).isEqualTo(200);
        assertThat(a.json().get("statusCounts").get("200").asInt()).isEqualTo(20);
        assertThat(a.json().get("instances").get("stub").asInt()).isEqualTo(20);
        assertThat(backend.received).hasSize(20).allMatch(r -> r.contains(KEYS.get(0)));
        app.run("client-b", 1, 1);
        assertThat(backend.received.get(20)).contains(KEYS.get(1));
    }

    @Test
    void aSecondSimultaneousRunIsRefusedNotQueued() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        backend.behaviour = (socket, out) -> {
            release.await();
            StubBackend.respond("200 OK", "{}").answer(socket, out);
        };
        CompletableFuture<Reply> first = CompletableFuture.supplyAsync(() -> {
            try {
                return app.run("client-a", 1, 1);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        while (backend.received.isEmpty()) {
            Thread.sleep(5);
        }
        Reply second = app.run("client-b", 1, 1);
        Reply reset = app.post("/playground/api/clients/client-a/reset", "{}");
        release.countDown();

        assertThat(second.status()).isEqualTo(409);
        assertThat(second.json().get("error").asString()).isEqualTo("run_in_progress");
        assertThat(reset.status()).isEqualTo(409);
        assertThat(first.get(10, TimeUnit.SECONDS).status()).isEqualTo(200);
        Thread.sleep(200);
        assertThat(backend.received).as("the refused run never reached the backend").hasSize(1);
        assertThat(app.run("client-b", 1, 1).status()).as("free again").isEqualTo(200);
    }

    @Test
    void ownRunLimitIsSeparateFromTheBackend() throws Exception {
        for (int i = 0; i < 4; i++) {
            assertThat(app.run("client-a", 1, 1).status()).isEqualTo(200);
        }
        Reply limited = app.run("client-b", 1, 1);
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.json().get("source").asString()).isEqualTo("playground");
        assertThat(Integer.parseInt(limited.header("Retry-After"))).isBetween(1, 15);
        assertThat(limited.json().get("retryAfterSeconds").asInt()).isBetween(1, 15);
        assertThat(backend.received).hasSize(4);
    }

    @Test
    void wholeRunHasADeadlineAndUnsentRequestsAreReportedAsSuch() throws Exception {
        backend.behaviour = (socket, out) -> Thread.sleep(10_000);
        Reply r = app.run("client-a", 4, 1); // 1 s per request, 2 s per run
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.json().get("statusCounts").isEmpty()).isTrue();
        assertThat(r.json().get("failures").get("TIMEOUT").asInt()
                + r.json().get("failures").get("NOT_SENT").asInt()).isEqualTo(4);
        assertThat(r.json().get("durationMs").asDouble()).isBetween(1900.0, 4000.0);
        assertThat(backend.received.size()).isEqualTo(r.json().get("maybeConsumed").asInt());
        assertThat(r.json().get("results").get(3).get("status").isNull()).isTrue();
    }

    // ---- secrets ----

    @Test
    void keysNeverAppearInAnyResponseOrLog(CapturedOutput output) throws Exception {
        StringBuilder seen = new StringBuilder();
        for (String path : List.of("/", "/app.js", "/playground/api/config", "/actuator/health", "/missing")) {
            Reply r = app.get(path);
            seen.append(r.head()).append(r.body());
        }
        // The backend echoes the key in a header and the body.
        backend.behaviour = StubBackend.respond("200 OK\r\nX-Echo: " + KEYS.get(0), KEYS.get(0));
        for (Reply r : List.of(app.run("client-a", 1, 1), app.run("nobody", 1, 1), app.post(RUNS, "{"),
                app.post("/playground/api/clients/client-a/reset", "{}"),
                app.post("/playground/api/clients/client-a/reset", "{}"))) {
            seen.append(r.head()).append(r.body());
        }
        backend.close();
        seen.append(app.run("client-b", 1, 1).body());
        assertThat(seen.toString()).contains("CONNECTION_FAILED").doesNotContain("secret-http-key");
        assertThat(output.getAll()).contains("apiKeys=<3 configured>").doesNotContain("secret-http-key");
    }

    // ---- reset ----

    @Test
    void resetSwitchesToANewKeyAndThenWaitsForTheCooldown() throws Exception {
        Reply reset = app.post("/playground/api/clients/client-a/reset", "{}");
        assertThat(reset.status()).isEqualTo(200);
        assertThat(reset.json().get("identity").asInt()).isEqualTo(2);
        app.run("client-a", 1, 1);
        assertThat(backend.received.get(0)).contains(KEYS.get(2));

        Reply refused = app.post("/playground/api/clients/client-a/reset", "{}");
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.json().get("error").asString()).isEqualTo("no_fresh_identity");
        assertThat(Integer.parseInt(refused.header("Retry-After"))).as("window of 10 min + 5 s, less the time passed")
                .isBetween(601, 605);
        assertThat(app.post("/playground/api/clients/nobody/reset", "{}").status()).isEqualTo(404);
    }
}
