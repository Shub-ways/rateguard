package com.portfolio.ratelimiter.spring;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import io.lettuce.core.resource.Delay;
import io.lettuce.core.resource.Transports;
import io.netty.channel.socket.SocketChannel;
import io.netty.resolver.dns.DnsAddressResolverGroup;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.DirectFieldAccessor;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.data.redis.connection.RedisConfiguration;
import org.springframework.data.redis.connection.RedisStaticMasterReplicaConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.LettuceClientConfigurationBuilder;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.LettuceSslClientConfigurationBuilder;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * RateGuard's own connection to the Redis the application uses: same address, database, credentials and TLS
 * settings, but with the short timeouts and the reconnect behaviour a rate limiter needs.
 *
 * <p>The application's connection must not get these: rejecting commands while disconnected or giving up
 * after 500 ms may be wrong for its caches and sessions. The connection factory is deliberately not a bean,
 * because Spring Boot would then no longer create the application's one.
 */
final class RateGuardRedisConnection implements RedisBackend, DisposableBean {

    private final ClientResources resources;
    private final LettuceConnectionFactory factory;
    private final StringRedisTemplate template;

    RateGuardRedisConnection(LettuceConnectionFactory application, RateGuardProperties.Redis settings,
                             List<ClientResourcesBuilderCustomizer> customizers) {
        RedisConfiguration server = serverOf(application);
        this.resources = resources(customizers);
        this.factory = new LettuceConnectionFactory(server,
                client(application.getClientConfiguration(), settings, resources));
        factory.afterPropertiesSet();
        factory.start(); // does not connect yet: an unreachable Redis must not prevent the application's startup
        this.template = new StringRedisTemplate(factory);
    }

    /**
     * Reads the factory's private field. Its public getters can't be relied on: after the constructor that
     * takes a {@link RedisConfiguration}, and for fixed master/replica lists, they describe localhost:6379
     * whatever address is in use, and the limiter would silently talk to the wrong Redis.
     */
    private static RedisConfiguration serverOf(LettuceConnectionFactory application) {
        Object server = new DirectFieldAccessor(application).getPropertyValue("configuration");
        if (server instanceof RedisStaticMasterReplicaConfiguration) {
            throw new IllegalStateException("rateguard.backend=REDIS doesn't support a fixed master/replica list;"
                    + " use a single address or Sentinel");
        }
        return (RedisConfiguration) server;
    }

    /**
     * Reconnect automatically, but while disconnected reject commands immediately instead of queueing them
     * until the command timeout. A Redis outage then costs each request at most the connect or command
     * timeout, and the failure policy applies straight away.
     */
    private static LettuceClientConfiguration client(LettuceClientConfiguration application,
                                                     RateGuardProperties.Redis settings, ClientResources resources) {
        ClientOptions options = application.getClientOptions().orElseGet(ClientOptions::create);
        LettuceClientConfigurationBuilder client = LettuceClientConfiguration.builder()
                .clientResources(resources)
                .clientOptions(options.mutate() // keeps the TLS and protocol settings
                        .autoReconnect(true)
                        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                        .timeoutOptions(TimeoutOptions.enabled())
                        .socketOptions(options.getSocketOptions().mutate()
                                .connectTimeout(settings.connectTimeout()).build())
                        .build())
                .commandTimeout(settings.commandTimeout())
                .shutdownTimeout(application.getShutdownTimeout())
                .shutdownQuietPeriod(application.getShutdownQuietPeriod());
        application.getClientName().ifPresent(client::clientName);
        application.getRedisCredentialsProviderFactory().ifPresent(client::redisCredentialsProviderFactory);
        if (application.isUseSsl()) {
            LettuceSslClientConfigurationBuilder tls = client.useSsl().verifyPeer(application.getVerifyMode());
            if (application.isStartTls()) {
                tls.startTls();
            }
        }
        return client.build();
    }

    /**
     * Find Redis again soon after it is back:
     * <ul>
     *   <li>Retry a lost connection at least once per second. Lettuce's default backs off to 30 s.</li>
     *   <li>Look the host name up again for each retry. By default the old address is reused for the
     *       DNS record's lifetime (10 minutes in Docker), even if Redis came back under a new one.</li>
     * </ul>
     * The application's customizers come first, so that e.g. its Lettuce metrics include this connection.
     */
    private static ClientResources resources(List<ClientResourcesBuilderCustomizer> customizers) {
        DefaultClientResources.Builder builder = DefaultClientResources.builder();
        customizers.forEach(customizer -> customizer.customize(builder));
        return builder
                .reconnectDelay(Delay.exponential(Duration.ZERO, Duration.ofSeconds(1), 2, TimeUnit.MILLISECONDS))
                .addressResolverGroup(new DnsAddressResolverGroup(new DnsNameResolverBuilder()
                        .datagramChannelType(Transports.datagramChannelClass())
                        .socketChannelType(Transports.socketChannelClass().asSubclass(SocketChannel.class))
                        .ttl(0, 1)))
                .build();
    }

    StringRedisTemplate template() {
        return template;
    }

    LettuceConnectionFactory factory() {
        return factory;
    }

    @Override
    public void destroy() {
        factory.destroy();
        resources.shutdown(0, 2, TimeUnit.SECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
    }
}
