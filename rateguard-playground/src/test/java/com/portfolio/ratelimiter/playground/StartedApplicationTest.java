package com.portfolio.ratelimiter.playground;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.playground.PlaygroundInstance.Reply;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Starts the application through its real {@code main} in a fresh JVM. The JDK reads the retry
 * setting only once per JVM, so only this proves that it takes effect in time in production.
 */
class StartedApplicationTest {

    @Test
    void droppedConnectionsAreNeverRetriedByTheRealApplication() throws Exception {
        try (StubBackend backend = new StubBackend((socket, out) -> socket.close());
             ChildProcess app = new ChildProcess(Path.of("target/classes"), PlaygroundApplication.class.getName(),
                     Map.of("PLAYGROUND_TARGET", backend.url().toString(),
                             "PLAYGROUND_API_KEYS", "secret-main-key-1,secret-main-key-2,secret-main-key-3"),
                     PlaygroundInstance.NO_REDIS_HEALTH, PlaygroundInstance.NO_RATEGUARD)
                     .awaitHealthy()) {
            Reply r = PlaygroundInstance.send(app.port, "POST /playground/api/runs",
                    "{\"client\":\"client-a\",\"count\":20,\"concurrency\":5}",
                    "Host: localhost", "X-Playground-Request: 1", "Content-Type: application/json");
            assertThat(r.json().get("failures").get("CONNECTION_LOST").asInt()).isEqualTo(20);
            Thread.sleep(300);
            assertThat(backend.received).hasSize(20);
            assertThat(Files.readString(app.log)).doesNotContain("secret-main-key");
        }
    }
}
