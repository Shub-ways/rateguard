package com.portfolio.ratelimiter.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.core.RateLimiterUnavailableException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertPathBuilderException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/** RateGuard and the host application on one real Redis, each over its own connection. */
@Testcontainers(disabledWithoutDocker = true)
class HostRedisTest {

    private static final DockerImageName IMAGE = DockerImageName.parse("redis:7.4.2-alpine");

    /**
     * Lettuce must connect, finish the TLS handshake and say HELLO within the command timeout. The JVM's first TLS
     * connection also initialises TLS, which can exceed RateGuard's 500 ms default on a busy CPU (over 700 ms seen
     * on one core). This test checks certificate trust, not timing; the fail-fast defaults are tested above.
     */
    private static final String TIME_FOR_TLS_SETUP = "rateguard.redis.command-timeout=5s";

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(IMAGE).withExposedPorts(6379)
            .withCommand("redis-server", "--requirepass", "secret");

    private static WebApplicationContextRunner host(GenericContainer<?> redis, String... properties) {
        return new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RateGuardAutoConfiguration.class, DataRedisAutoConfiguration.class,
                        SslAutoConfiguration.class))
                .withPropertyValues("rateguard.protected-paths=/api/**", "rateguard.client-identification.mode=IP",
                        "rateguard.backend=REDIS", "rateguard.limit=2", "rateguard.window=24h",
                        "spring.data.redis.host=" + redis.getHost(),
                        "spring.data.redis.port=" + redis.getMappedPort(6379))
                .withPropertyValues(properties);
    }

    @Test
    void usesTheHostsPasswordAndDatabaseWhileTheHostKeepsItsLongTimeout() {
        String prefix = "p" + UUID.randomUUID();
        host(REDIS, "spring.data.redis.password=secret", "spring.data.redis.database=2",
                "rateguard.redis.key-prefix=" + prefix).run(ctx -> {
                    RateLimiter limiter = ctx.getBean(RateLimiter.class);
                    assertThat(limiter.allowRequest("a")).isTrue();
                    assertThat(limiter.allowRequest("a")).isTrue();
                    assertThat(limiter.allowRequest("a")).isFalse();

                    StringRedisTemplate host = ctx.getBean(StringRedisTemplate.class); // the host's, on database 2
                    assertThat(host.keys(prefix + "*")).hasSize(1);
                    // The host's command waits for 2 s, four times RateGuard's timeout, and still succeeds.
                    long t0 = System.nanoTime();
                    assertThat(host.opsForList().leftPop("nothing-here-" + prefix, Duration.ofSeconds(2))).isNull();
                    assertThat(Duration.ofNanos(System.nanoTime() - t0)).isGreaterThan(Duration.ofMillis(1_900));
                });
    }

    @Test
    void aFrozenRedisFailsTheLimiterFastButNotTheHostsCommand() {
        host(REDIS, "spring.data.redis.password=secret").run(ctx -> {
            RateLimiter limiter = ctx.getBean(RateLimiter.class);
            StringRedisTemplate host = ctx.getBean(StringRedisTemplate.class);
            limiter.allowRequest("frozen");
            host.opsForValue().set("host-key", "kept");
            REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
            Thread thaw = new Thread(() -> {
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
            });
            thaw.start();
            try {
                long t0 = System.nanoTime();
                assertThatThrownBy(() -> limiter.allowRequest("frozen")).isInstanceOf(RateLimiterUnavailableException.class);
                assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofMillis(1_500));
                assertThat(host.opsForValue().get("host-key")).as("waits until Redis is back").isEqualTo("kept");
            } finally {
                thaw.join();
            }
        });
    }

    /** Redis that speaks only TLS, with a certificate that only the host's SSL bundle trusts. */
    @Test
    void usesTheHostsSslBundle(@TempDir Path dir) throws Exception {
        Path store = dir.resolve("redis.p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "redis", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=localhost",
                "-ext", "san=dns:localhost,ip:127.0.0.1", "-validity", "2", "-storetype", "PKCS12", "-storepass",
                "changeit", "-keystore", store.toString()).inheritIO().start();
        assertThat(keytool.waitFor()).isZero();
        KeyStore keys = KeyStore.getInstance(store.toFile(), "changeit".toCharArray());
        Path certificate = Files.writeString(dir.resolve("redis.crt"),
                pem("CERTIFICATE", keys.getCertificate("redis").getEncoded()));
        Path key = Files.writeString(dir.resolve("redis.key"),
                pem("PRIVATE KEY", keys.getKey("redis", "changeit".toCharArray()).getEncoded()));
        try (GenericContainer<?> tls = new GenericContainer<>(IMAGE).withExposedPorts(6379)
                .withCopyFileToContainer(MountableFile.forHostPath(certificate, 0644), "/tls/redis.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(key, 0644), "/tls/redis.key")
                .withCommand("redis-server", "--port", "0", "--tls-port", "6379", "--tls-cert-file", "/tls/redis.crt",
                        "--tls-key-file", "/tls/redis.key", "--tls-auth-clients", "no")) {
            tls.start();
            host(tls, TIME_FOR_TLS_SETUP, "spring.data.redis.ssl.bundle=redis",
                    "spring.ssl.bundle.pem.redis.truststore.certificate=" + certificate.toUri())
                    .run(ctx -> assertThat(ctx.getBean(RateLimiter.class).allowRequest("tls")).isTrue());
            host(tls, TIME_FOR_TLS_SETUP, "spring.data.redis.ssl.enabled=true").run(ctx -> // without the bundle
                    assertThatThrownBy(() -> ctx.getBean(RateLimiter.class).allowRequest("tls"))
                            .isInstanceOf(RateLimiterUnavailableException.class)
                            .as("the certificate is refused, not a timeout or any other failure")
                            .satisfies(e -> assertThat(causes(e)).anyMatch(SSLHandshakeException.class::isInstance))
                            .hasRootCauseInstanceOf(CertPathBuilderException.class));
        }
    }

    private static List<Throwable> causes(Throwable e) {
        List<Throwable> all = new ArrayList<>();
        for (Throwable cause = e; cause != null && !all.contains(cause); cause = cause.getCause()) {
            all.add(cause);
        }
        return all;
    }

    private static String pem(String type, byte[] content) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(content)
                + "\n-----END " + type + "-----\n";
    }
}
