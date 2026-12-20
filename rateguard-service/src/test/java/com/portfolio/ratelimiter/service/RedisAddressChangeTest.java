package com.portfolio.ratelimiter.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.dockerjava.api.DockerClient;
import com.portfolio.ratelimiter.service.web.RateLimitFilter;
import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Redis comes back under the same host name but another IP address, as after a failover or a
 * container restart. RateGuard runs in a container too, so that it resolves the name with Docker's
 * own DNS server, whose records are valid for 10 minutes.
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisAddressChangeTest {

    private static final DockerImageName REDIS_IMAGE = DockerImageName.parse("redis:7.4.2-alpine");
    private static final String KEY = "address-change-key";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Test
    void findsRedisAgainUnderItsNewAddressWithTheQuotaIntact() throws Exception {
        try (Network network = Network.newNetwork();
             GenericContainer<?> redis = new GenericContainer<>(REDIS_IMAGE)
                     .withNetwork(network).withNetworkAliases("redis");
             GenericContainer<?> addressTaker = new GenericContainer<>(REDIS_IMAGE)
                     .withNetwork(network).withCommand("sleep", "600");
             GenericContainer<?> app = rateGuard(network)) {
            redis.start();
            app.start();
            assertThat(remaining(awaitRedisDecision(app))).isEqualTo(4);
            String oldAddress = address(redis, network);

            DockerClient docker = redis.getDockerClient();
            docker.stopContainerCmd(redis.getContainerId()).exec(); // a normal stop: Redis saves its data
            addressTaker.start(); // gets the free address, or Docker moves on to new ones; either way Redis can't keep it
            for (int i = 0; i < 10; i++) {
                assertThat(request(app).statusCode()).isEqualTo(503);
            }

            docker.startContainerCmd(redis.getContainerId()).exec();
            long restarted = System.nanoTime();
            String newAddress = address(redis, network);
            assertThat(newAddress).isNotEqualTo(oldAddress);

            HttpResponse<String> first = awaitRedisDecision(app);
            System.out.printf("EVIDENCE Redis moved from %s to %s, used again after %d ms%n", oldAddress, newAddress,
                    (System.nanoTime() - restarted) / 1_000_000);
            assertThat(remaining(first)).as("continues with the stored quota").isEqualTo(3);
        }
    }

    /** The compiled application on a plain JRE: "mvn test" runs before the jar is packaged. */
    private static GenericContainer<?> rateGuard(Network network) {
        GenericContainer<?> app = new GenericContainer<>(DockerImageName.parse("eclipse-temurin:25-jre"))
                .withNetwork(network)
                .withExposedPorts(8080)
                .withEnv("RATEGUARD_BACKEND", "REDIS")
                .withEnv("RATEGUARD_WINDOW", "24h")
                .withEnv("RATEGUARD_API_KEYS", KEY)
                .withEnv("REDIS_HOST", "redis")
                .waitingFor(Wait.forHttp("/actuator/health/readiness").withStartupTimeout(Duration.ofMinutes(2)));
        List<String> classpath = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            Path path = Path.of(entry);
            if (path.toFile().exists() && !path.endsWith("test-classes")) {
                String target = "/app/" + classpath.size() + "-" + path.getFileName();
                app.withCopyFileToContainer(MountableFile.forHostPath(path), target);
                classpath.add(target);
            }
        }
        return app.withCommand("java", "-cp", String.join(":", classpath), RateGuardApplication.class.getName());
    }

    private static String address(GenericContainer<?> container, Network network) {
        return container.getDockerClient().inspectContainerCmd(container.getContainerId()).exec()
                .getNetworkSettings().getNetworks().values().stream()
                .filter(n -> network.getId().equals(n.getNetworkID()))
                .findFirst().orElseThrow().getIpAddress();
    }

    private static HttpResponse<String> request(GenericContainer<?> app) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://" + app.getHost() + ":" + app.getMappedPort(8080)
                        + "/api/v1/demo/resource")).header("X-API-Key", KEY).timeout(Duration.ofSeconds(10)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> awaitRedisDecision(GenericContainer<?> app) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            HttpResponse<String> r = request(app);
            if (r.statusCode() == 200) {
                return r;
            }
            assertThat(r.statusCode()).isEqualTo(503);
            Thread.sleep(100);
        }
        throw new AssertionError("Redis was not used again within 30 s");
    }

    private static long remaining(HttpResponse<?> r) {
        return Long.parseLong(r.headers().firstValue(RateLimitFilter.REMAINING_HEADER).orElseThrow());
    }
}
