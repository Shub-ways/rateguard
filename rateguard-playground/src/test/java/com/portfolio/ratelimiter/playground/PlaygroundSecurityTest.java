package com.portfolio.ratelimiter.playground;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.ratelimiter.playground.PlaygroundInstance.Reply;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Input validation, browser protections and startup checks. Stateless, so all tests share one playground. */
@ExtendWith(OutputCaptureExtension.class)
class PlaygroundSecurityTest {

    private static final List<String> KEYS =
            List.of("secret-http-key-aaaa", "secret-http-key-bbbb", "secret-http-key-cccc");
    private static final String RUNS = "/playground/api/runs";
    private static final String VALID = "{\"client\":\"client-a\",\"count\":1,\"concurrency\":1}";

    private static StubBackend backend;
    private static PlaygroundInstance app;

    @BeforeAll
    static void start() throws Exception {
        backend = new StubBackend(StubBackend.respond("200 OK", "{}"));
        app = new PlaygroundInstance(backend.url(), KEYS);
    }

    @BeforeEach
    void forgetEarlierRequests() {
        backend.received.clear();
    }

    @AfterAll
    static void stop() throws Exception {
        app.close();
        backend.close();
    }

    // ---- input ----

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"client\":\"client-a\",\"count\":0,\"concurrency\":1}",
            "{\"client\":\"client-a\",\"count\":21,\"concurrency\":1}",
            "{\"client\":\"client-a\",\"count\":1.9,\"concurrency\":1}",
            "{\"client\":\"client-a\",\"count\":1,\"concurrency\":6}",
            "{\"client\":\"client-a\",\"count\":1}",
            "{\"client\":\"<script>\",\"count\":1,\"concurrency\":1}",
            "{\"count\":1,\"concurrency\":1}",
            "{\"client\":\"client-a\",\"count\":1,\"concurrency\":1,\"url\":\"http://evil.example/\"}",
            "{\"client\":\"client-a\",\"count\":1,\"concurrency\":1,\"headers\":{\"X-API-Key\":\"x\"}}",
            "null", "[]", "not json"})
    void invalidRunsAreRefusedWithoutSendingOrEchoing(String body) throws Exception {
        Reply r = app.post(RUNS, body);
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.body()).doesNotContain("evil", "<script>");
        assertThat(backend.received).isEmpty();
    }

    @Test
    void targetCannotBeInfluencedByTheCaller() throws Exception {
        Reply r = app.send("POST " + RUNS + "?url=http://evil.example/&path=/actuator/metrics", VALID,
                "Host: localhost", "X-Playground-Request: 1", "Content-Type: application/json",
                "X-Forwarded-Host: evil.example", "X-Evil: yes");
        assertThat(r.status()).isEqualTo(200);
        assertThat(backend.received.get(0)).startsWith("GET /api/v1/demo/resource HTTP").doesNotContain("vil");
    }

    // ---- browser security ----

    @ParameterizedTest
    @ValueSource(strings = {"evil.example", "evil.example:8090", "localhost.evil.example", "192.168.1.10:8090",
            "127.0.0.1.evil.example", ""})
    void foreignHostsAreRefused(String host) throws Exception {
        for (String path : List.of("/", "/playground/api/config", "/actuator/health")) {
            assertThat(app.send("GET " + path, "", "Host: " + host).status()).as(path).isEqualTo(403);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "LOCALHOST:8090", "127.0.0.1:8090", "[::1]:8090", "[::1]"})
    void localHostsAreAccepted(String host) throws Exception {
        assertThat(app.send("GET /playground/api/config", "", "Host: " + host).status()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "X-Other: 1",                                                       // custom header missing
            "X-Playground-Request: 1\r\nOrigin: http://evil.example",
            "X-Playground-Request: 1\r\nOrigin: null",
            "X-Playground-Request: 1\r\nOrigin: http://localhost:3000",         // another local app
            "X-Playground-Request: 1\r\nSec-Fetch-Site: cross-site",
            "X-Playground-Request: 1\r\nSec-Fetch-Site: same-site"})
    void crossSitePostsAreRefused(String headers) throws Exception {
        for (String path : List.of(RUNS, "/playground/api/clients/client-a/reset")) {
            Reply r = app.send("POST " + path, VALID, "Host: localhost:8090", "Content-Type: application/json", headers);
            assertThat(r.status()).isEqualTo(403);
        }
        assertThat(backend.received).isEmpty();
    }

    @Test
    void preflightGetsNoCorsPermission() throws Exception {
        Reply r = app.send("OPTIONS " + RUNS, "", "Host: localhost", "Origin: http://evil.example",
                "Access-Control-Request-Method: POST", "Access-Control-Request-Headers: x-playground-request");
        assertThat(r.status()).isEqualTo(405);
        assertThat(r.head().toLowerCase()).doesNotContain("access-control-");
    }

    @Test
    void oversizedFormAndUndeclaredBodiesAreRefused() throws Exception {
        String padded = VALID + " ".repeat(2000);
        assertThat(app.post(RUNS, padded).status()).isEqualTo(413);
        assertThat(app.send("POST " + RUNS, "client=client-a&count=1&concurrency=1", "Host: localhost",
                "X-Playground-Request: 1", "Content-Type: application/x-www-form-urlencoded").status()).isEqualTo(415);
        assertThat(PlaygroundInstance.send(app.port, "POST " + RUNS, "", "Host: localhost",
                "X-Playground-Request: 1", "Content-Type: application/json").status()).isEqualTo(400);
        assertThat(backend.received).isEmpty();
    }

    @Test
    void everyResponseHasStrictBrowserHeaders() throws Exception {
        for (String path : List.of("/", "/app.js", "/styles.css", "/playground/api/config", "/missing")) {
            Reply r = app.get(path);
            assertThat(r.header("Content-Security-Policy")).as(path)
                    .contains("default-src 'none'", "script-src 'self'", "frame-ancestors 'none'")
                    .doesNotContain("unsafe", "*");
            assertThat(r.header("X-Content-Type-Options")).isEqualTo("nosniff");
            assertThat(r.header("X-Frame-Options")).isEqualTo("DENY");
            assertThat(r.header("Cache-Control")).isEqualTo("no-store");
            assertThat(r.head().toLowerCase()).doesNotContain("access-control-");
        }
        assertThat(app.get("/actuator/health").status()).isEqualTo(200);
        assertThat(app.get("/actuator/env").status()).isEqualTo(404);
    }

    @Test
    void pageHasNoInlineCodeOrExternalResources() throws Exception {
        String html = app.get("/").body();
        assertThat(html).contains("<script src=\"/app.js\" defer></script>")
                .doesNotContainPattern("<script>|\\son\\w+=|\\sstyle=|https?://");
        assertThat(app.get("/app.js").body()).doesNotContain("innerHTML", "insertAdjacentHTML", "eval(", "http://");
    }

    // ---- startup ----

    @ParameterizedTest
    @ValueSource(strings = {
            "playground.api-keys=leaky-secret-key-1,leaky-secret-key-2",                           // no spare
            "playground.api-keys=leaky-secret-key-1,leaky-secret-key-1,leaky-secret-key-2",        // duplicate
            "playground.api-keys=leaky-secret-key-1,leaky-secret-key-2,leaky-secret bad",          // bad character
            "playground.clients=only-one",
            "playground.target-base-url=http://user:leaky-secret@localhost/",
            "playground.target-base-url=http://localhost/some/path",
            "playground.target-base-url=file:///etc/passwd",
            "playground.max-requests=100000"})
    void invalidConfigurationStopsStartupWithoutPrintingKeys(String property, CapturedOutput output) {
        assertThatThrownBy(() -> new PlaygroundInstance(URI.create("http://localhost"), KEYS, property).close());
        assertThat(output.getAll()).contains("playground.").doesNotContain("leaky-secret-key", "secret-http-key");
    }
}
