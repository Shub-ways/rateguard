package com.portfolio.ratelimiter.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.portfolio.ratelimiter.core.RateLimitResult;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.spring.identity.ClientIdentification;
import com.portfolio.ratelimiter.spring.identity.ClientIdentifier;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisCredentials;
import io.lettuce.core.RedisCredentialsProvider;
import io.lettuce.core.cluster.ClusterClientOptions;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.ClientResourcesBuilderCustomizer;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStaticMasterReplicaConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.lettuce.RedisCredentialsProviderFactory;
import org.springframework.data.redis.connection.RedisConfiguration;
import org.springframework.scheduling.annotation.Scheduled;

/** When RateGuard switches itself on, how it is overridden, and that the host application is left alone. */
class AutoConfigurationTest {

    private static final AutoConfigurations RATE_GUARD = AutoConfigurations.of(RateGuardAutoConfiguration.class,
            UnsupportedWebApplicationAutoConfiguration.class);
    private static final String[] MINIMAL =
            {"rateguard.protected-paths=/api/**", "rateguard.client-identification.mode=IP"};

    /** An application without any RateGuard setting. */
    private final WebApplicationContextRunner bare = new WebApplicationContextRunner().withConfiguration(RATE_GUARD);
    private final WebApplicationContextRunner runner = bare.withPropertyValues(MINIMAL);
    private final WebApplicationContextRunner redis = runner.withPropertyValues("rateguard.backend=REDIS")
            .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class, SslAutoConfiguration.class));

    // ---- protected paths ----

    @Test
    void startupFailsWithoutProtectedPaths() {
        WebApplicationContextRunner ip = bare.withPropertyValues("rateguard.client-identification.mode=IP");
        for (String[] setting : new String[][] {{}, {"rateguard.protected-paths="}, {"rateguard.protected-paths= , "}}) {
            ip.withPropertyValues(setting).run(ctx -> {
                assertThat(ctx).as(Arrays.toString(setting)).hasFailed();
                assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("rateguard.protected-paths must be set")
                        .hasMessageContaining("rateguard.enabled=false");
            });
        }
    }

    @Test
    void patternsThatCouldNeverMatchFailStartup() {
        for (String property : List.of("rateguard.protected-paths", "rateguard.excluded-paths")) {
            runner.withPropertyValues(property + "=api/**").run(ctx -> {
                assertThat(ctx).hasFailed();
                assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining(property + " must start with \"/\"");
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rateguard.protected-path=/admin/**",          // misspelled names
            "rateguard.backnd=REDIS",
            "rateguard.redis.failuremode-x=FAIL_OPEN",
            "rateguard.client-identification.modus=IP",
            "rateguard.protected-paths=/api/**/{",         // malformed values
            "rateguard.backend=REDDIS",
            "rateguard.limit=ten",
            "rateguard.limit=-1",
            "rateguard.window=60 parsecs",
            "rateguard.filter-order=first",
            "rateguard.client-identification.mode=NONE",
            "rateguard.redis.failure-mode=FAIL",
            "rateguard.excluded-paths=/**",                // would undo the protection
            "rateguard.excluded-paths=/{*all}",
            "rateguard.excluded-paths=/health,/api/**",
            "rateguard.protected-paths=/api/**,/actuator/metrics/**"
    })
    void malformedUnknownOrSelfDefeatingSettingsFailStartup(String setting) {
        runner.withPropertyValues(setting).run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void usefulExclusionsAreAccepted() {
        for (String excluded : List.of("/api/public/**", "/api", "/apis/**", "/api/*/status", "")) {
            runner.withPropertyValues("rateguard.excluded-paths=" + excluded)
                    .run(ctx -> assertThat(ctx).as(excluded).hasNotFailed());
        }
    }

    /** With spring.main.lazy-initialization=true. */
    @Test
    void lazyInitializationSkipsNeitherTheChecksNorTheEviction() {
        new ReactiveWebApplicationContextRunner().withConfiguration(RATE_GUARD)
                .withInitializer(ctx -> ctx.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor()))
                .run(ctx -> assertThat(ctx).hasFailed());
        runner.withInitializer(ctx -> ctx.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor()))
                .run(ctx -> assertThat(evictionThreads()).isEqualTo(1));
    }

    // ---- switching on and off ----

    @ParameterizedTest
    @ValueSource(strings = {"false", "off", "no"})
    void disablingNeedsNoOtherSettingAndLeavesNoBeans(String value) {
        bare.withPropertyValues("rateguard.enabled=" + value, "rateguard.backend=REDIS").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(rateGuardBeans(ctx)).isEmpty();
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "on", "yes", "TRUE"})
    void everySpellingOfTrueProtects(String value) {
        runner.withPropertyValues("rateguard.enabled=" + value)
                .run(ctx -> assertThat(ctx.getBean(FilterRegistrationBean.class).getFilter()).isInstanceOf(RateLimitFilter.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ture", "", " "})
    void aMisspelledOrEmptySwitchFailsInsteadOfSilentlyRemovingTheProtection(String value) {
        assertThat(catchThrowable(() -> runner.withPropertyValues("rateguard.enabled=" + value).run(ctx -> {
            if (ctx.getStartupFailure() != null) {
                throw ctx.getStartupFailure();
            }
        }))).hasStackTraceContaining("rateguard.enabled");
    }

    @Test
    void webFluxApplicationsAreRefusedInsteadOfLeftUnprotected() {
        ReactiveWebApplicationContextRunner webFlux = new ReactiveWebApplicationContextRunner().withConfiguration(RATE_GUARD);
        webFlux.run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("WebFlux");
        });
        webFlux.withPropertyValues("rateguard.enabled=false").run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void applicationsWithoutAWebServerAreLeftAlone() {
        new ApplicationContextRunner().withConfiguration(RATE_GUARD).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(rateGuardBeans(ctx)).isEmpty();
        });
    }

    // ---- overriding ----

    private static final RateLimiter OWN_LIMITER = key -> RateLimitResult.allow(7, 6);

    @Test
    void theApplicationsLimiterIsUsedAsItIsAlsoWithBackendRedis() {
        redis.withBean("mine", RateLimiter.class, () -> OWN_LIMITER).withBean(SimpleMeterRegistry.class).run(ctx -> {
            assertThat(ctx.getBean(RateLimiter.class)).isSameAs(OWN_LIMITER);
            assertThat(ctx).hasSingleBean(FilterRegistrationBean.class).doesNotHaveBean(RedisBackend.class);
            assertThat(ctx.getBean(MeterRegistry.class).find(RateGuardAutoConfiguration.METRIC_CIRCUIT_STATE).gauge())
                    .as("no circuit breaker around it").isNull();
        });
        redis.withBean(SimpleMeterRegistry.class).run(ctx ->
                assertThat(ctx.getBean(MeterRegistry.class).find(RateGuardAutoConfiguration.METRIC_CIRCUIT_STATE).gauge())
                        .as("but around RateGuard's own").isNotNull());
    }

    @Test
    void theApplicationsIdentifierReplacesTheConfiguredOneAndNeedsNoApiKeys() {
        ClientIdentifier mine = request -> new ClientIdentification.Identified("tenant");
        bare.withPropertyValues("rateguard.protected-paths=/api/**").withBean("mine", ClientIdentifier.class, () -> mine)
                .run(ctx -> assertThat(ctx.getBean(ClientIdentifier.class)).isSameAs(mine));
    }

    private static RateLimitFilter filter(RateLimiter limiter, ClientIdentifier identifier) {
        return new RateLimitFilter(limiter, identifier, List.of("/own/**"), List.of(), "X", new SimpleMeterRegistry());
    }

    @Configuration(proxyBeanMethods = false)
    static class OwnFilter {
        @Bean
        RateLimitFilter ownFilter(RateLimiter limiter, ClientIdentifier identifier) {
            return filter(limiter, identifier);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class OwnRegistration {
        @Bean
        FilterRegistrationBean<RateLimitFilter> ownRegistration(RateLimiter limiter, ClientIdentifier identifier) {
            return new FilterRegistrationBean<>(filter(limiter, identifier));
        }
    }

    @Test
    void theApplicationsFilterOrRegistrationReplacesRateGuards() {
        runner.withUserConfiguration(OwnFilter.class).run(ctx ->
                assertThat(ctx).hasSingleBean(RateLimitFilter.class).doesNotHaveBean(FilterRegistrationBean.class));
        runner.withUserConfiguration(OwnRegistration.class).run(ctx ->
                assertThat(ctx.getBeanNamesForType(FilterRegistrationBean.class)).containsExactly("ownRegistration"));
    }

    @Test
    void theFilterOrderIsConfigurable() {
        runner.run(ctx -> assertThat(ctx.getBean(FilterRegistrationBean.class).getOrder()).isEqualTo(Integer.MIN_VALUE + 10));
        runner.withPropertyValues("rateguard.filter-order=-50")
                .run(ctx -> assertThat(ctx.getBean(FilterRegistrationBean.class).getOrder()).isEqualTo(-50));
    }

    // ---- the host application is left alone ----

    private static final AtomicInteger JOB_RUNS = new AtomicInteger();

    @Configuration(proxyBeanMethods = false)
    static class Host {
        static final Clock CLOCK = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);

        @Bean
        Clock clock() {
            return CLOCK;
        }

        /** A name RateGuard must not take. */
        @Bean
        String rateLimiter() {
            return "something else";
        }

        @Scheduled(fixedRate = 5)
        void job() {
            JOB_RUNS.incrementAndGet();
        }
    }

    @Test
    void theHostKeepsItsClockAndIsNotGivenAScheduler() {
        runner.withUserConfiguration(Host.class).withPropertyValues("rateguard.limit=1", "rateguard.window=100ms").run(ctx -> {
            assertThat(ctx.getBean(Clock.class)).isSameAs(Host.CLOCK);
            RateLimiter limiter = ctx.getBean(RateLimiter.class);
            assertThat(limiter.allowRequest("a")).isTrue();
            Thread.sleep(250);
            assertThat(limiter.allowRequest("a")).as("RateGuard's time goes on although the host's clock stands still").isTrue();
            assertThat(JOB_RUNS).as("@Scheduled stays off, as the host has it").hasValue(0);
        });
    }

    @Test
    void idleClientsAreEvictedOnAnOwnThreadThatEndsWithTheApplication() {
        runner.withPropertyValues("rateguard.window=20ms", "rateguard.eviction-interval=20ms").run(ctx -> {
            ctx.getBean(RateLimiter.class).allowRequest("a");
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (trackedClients(ctx) > 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(trackedClients(ctx)).isZero();
            assertThat(evictionThreads()).isEqualTo(1);
        });
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (evictionThreads() > 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(evictionThreads()).isZero();
    }

    private static int trackedClients(ApplicationContext ctx) {
        return ((com.portfolio.ratelimiter.core.InMemoryRateLimiter<?>) ctx.getBean(RateLimiter.class)).trackedClients();
    }

    private static long evictionThreads() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("rateguard-eviction")).count();
    }

    @Test
    void addsOnlyItsOwnBeansAndDoesNotTouchTheHostsRedisConnection() {
        WebApplicationContextRunner host = new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class))
                .withPropertyValues("spring.data.redis.timeout=7s", "spring.data.redis.client-name=host");
        Set<String> before = new TreeSet<>();
        String[] connection = new String[1];
        host.run(ctx -> {
            before.addAll(List.of(ctx.getBeanDefinitionNames()));
            connection[0] = describe(ctx.getBean(LettuceConnectionFactory.class));
        });
        host.withConfiguration(RATE_GUARD).withPropertyValues(MINIMAL).withPropertyValues("rateguard.backend=REDIS").run(ctx -> {
            Set<String> added = new TreeSet<>(List.of(ctx.getBeanDefinitionNames()));
            assertThat(added).containsAll(before);
            added.removeAll(before);
            assertThat(added).contains("rateGuardFilterRegistration").allMatch(name ->
                    name.startsWith("rateGuard") || name.startsWith("com.portfolio.ratelimiter.") || name.startsWith("rateguard-")
                            || name.startsWith("org.springframework.boot.context.properties."));
            assertThat(ctx).hasSingleBean(RedisConnectionFactory.class);
            assertThat(describe(ctx.getBean(LettuceConnectionFactory.class))).isEqualTo(connection[0]).contains("PT7S");
        });
    }

    private static String describe(LettuceConnectionFactory factory) {
        LettuceClientConfiguration client = factory.getClientConfiguration();
        ClientOptions options = client.getClientOptions().orElseThrow();
        return client.getCommandTimeout() + " " + client.getClientName() + " " + options.getDisconnectedBehavior() + " "
                + options.getSocketOptions().getConnectTimeout() + " " + options.isAutoReconnect() + " own resources: "
                + client.getClientResources().orElseThrow().reconnectDelay().getClass();
    }

    private static List<String> rateGuardBeans(ApplicationContext ctx) {
        return Arrays.stream(ctx.getBeanDefinitionNames())
                .filter(name -> name.toLowerCase().contains("rateguard") || name.contains("com.portfolio")).toList();
    }

    // ---- Redis ----

    @Test
    void theRedisClientIsOptionalUntilTheRedisBackendIsChosen() {
        FilteredClassLoader noRedis = new FilteredClassLoader("org.springframework.data.redis", "io.lettuce",
                "org.springframework.boot.data.redis");
        runner.withClassLoader(noRedis).run(ctx -> assertThat(ctx).hasNotFailed());
        runner.withClassLoader(noRedis).withPropertyValues("rateguard.backend=redis").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("spring-boot-starter-data-redis");
        });
    }

    private void ownConnection(java.util.function.Consumer<LettuceConnectionFactory> check, String... properties) {
        redis.withPropertyValues(properties).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            check.accept(ctx.getBean(RateGuardRedisConnection.class).factory());
        });
    }

    /** Built this way, the host's factory answers getStandaloneConfiguration() with localhost:6379. */
    @Test
    void findsTheHostsServerHoweverItsConnectionFactoryWasBuilt() {
        runner.withPropertyValues("rateguard.backend=REDIS")
                .withBean(LettuceConnectionFactory.class, () -> new LettuceConnectionFactory(
                        LettuceConnectionFactory.createRedisConfiguration("redis://u:p@real-host:7000/3")))
                .run(ctx -> {
                    LettuceConnectionFactory own = ctx.getBean(RateGuardRedisConnection.class).factory();
                    assertThat(own.getHostName() + ":" + own.getPort() + "/" + own.getDatabase()).isEqualTo("real-host:7000/3");
                    assertThat(own.getPassword()).isEqualTo("p");
                });
    }

    @Test
    void itsOwnConnectionUsesTheHostsServerWithRateGuardsTimeouts() {
        ownConnection(own -> {
            assertThat(own.getHostName()).isEqualTo("h");
            assertThat(own.getPort()).isEqualTo(7000);
            assertThat(own.getDatabase()).isEqualTo(3);
            assertThat(own.getPassword()).isEqualTo("p");
            assertThat(own.isUseSsl()).isTrue();
            LettuceClientConfiguration client = own.getClientConfiguration();
            assertThat(client.getVerifyMode()).isEqualTo(io.lettuce.core.SslVerifyMode.FULL);
            assertThat(client.getClientName()).hasValue("host");
            assertThat(client.getCommandTimeout()).isEqualTo(Duration.ofMillis(500));
            ClientOptions options = client.getClientOptions().orElseThrow();
            assertThat(options.getDisconnectedBehavior()).isEqualTo(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
            assertThat(options.getSocketOptions().getConnectTimeout()).isEqualTo(Duration.ofMillis(500));
        }, "spring.data.redis.url=rediss://u:p@h:7000/3", "spring.data.redis.timeout=9s",
                "spring.data.redis.client-name=host");
        ownConnection(own -> {
            assertThat(own.getClientConfiguration().getCommandTimeout()).isEqualTo(Duration.ofMillis(80));
            assertThat(own.getClientConfiguration().getClientOptions().orElseThrow().getSocketOptions().getConnectTimeout())
                    .isEqualTo(Duration.ofMillis(90));
        }, "rateguard.redis.command-timeout=80ms", "rateguard.redis.connect-timeout=90ms");
        redis.withPropertyValues("rateguard.redis.command-timeout=0s").run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void sentinelAndClusterSettingsAreTakenOver() {
        ownConnection(own -> {
            assertThat(own.isRedisSentinelAware()).isTrue();
            assertThat(own.getSentinelConfiguration().getSentinels()).hasSize(2);
        }, "spring.data.redis.sentinel.master=m", "spring.data.redis.sentinel.nodes=a:1,b:2");
        ownConnection(own -> {
            assertThat(own.isClusterAware()).isTrue();
            assertThat(own.getClientConfiguration().getClientOptions()).containsInstanceOf(ClusterClientOptions.class);
        }, "spring.data.redis.cluster.nodes=a:1,b:2");
    }

    @Test
    void credentialsProvidersAndClientResourcesCustomizersOfTheHostApplyToo() {
        RedisCredentialsProviderFactory credentials = new RedisCredentialsProviderFactory() {
            @Override
            public RedisCredentialsProvider createCredentialsProvider(RedisConfiguration redisConfiguration) {
                return RedisCredentialsProvider.from(() -> RedisCredentials.just("u", "p"));
            }
        };
        AtomicInteger customized = new AtomicInteger();
        redis.withBean(LettuceClientConfigurationBuilderCustomizer.class,
                        () -> builder -> builder.redisCredentialsProviderFactory(credentials))
                .withBean(ClientResourcesBuilderCustomizer.class, () -> builder -> customized.incrementAndGet())
                .run(ctx -> {
                    LettuceConnectionFactory own = ctx.getBean(RateGuardRedisConnection.class).factory();
                    assertThat(own.getClientConfiguration().getRedisCredentialsProviderFactory()).hasValue(credentials);
                    assertThat(customized).as("the host's client and RateGuard's").hasValue(2);
                });
    }

    @Test
    void connectionsItCannotCopyFailStartup() {
        runner.withPropertyValues("rateguard.backend=REDIS").run(ctx -> assertThat(ctx.getStartupFailure())
                .rootCause().hasMessageContaining("found none"));
        RedisConnectionFactory other = (RedisConnectionFactory) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {RedisConnectionFactory.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> 1;
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        runner.withPropertyValues("rateguard.backend=REDIS").withBean(RedisConnectionFactory.class, () -> other)
                .run(ctx -> assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("LettuceConnectionFactory"));
        runner.withPropertyValues("rateguard.backend=REDIS")
                .withBean(LettuceConnectionFactory.class,
                        () -> new LettuceConnectionFactory(new RedisStaticMasterReplicaConfiguration("primary", 6379)))
                .run(ctx -> assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("master/replica"));
    }
}
