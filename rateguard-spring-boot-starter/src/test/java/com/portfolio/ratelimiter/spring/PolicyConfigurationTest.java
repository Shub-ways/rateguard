package com.portfolio.ratelimiter.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.core.FixedWindowRateLimiter;
import com.portfolio.ratelimiter.core.RateLimitResult;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.spring.RateGuardPolicies.Policy;
import com.portfolio.ratelimiter.spring.identity.ClientGroupResolver;
import com.portfolio.ratelimiter.spring.identity.ClientIdentification;
import com.portfolio.ratelimiter.spring.identity.ClientIdentifier;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.server.PathContainer;

/** Settings of route policies and client groups: what they build, and which ones fail startup. */
@ExtendWith(OutputCaptureExtension.class)
class PolicyConfigurationTest {

    private static final AutoConfigurations RATE_GUARD = AutoConfigurations.of(RateGuardAutoConfiguration.class,
            UnsupportedWebApplicationAutoConfiguration.class);
    private static final String PREMIUM_KEY = "premium-secret-4711";

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner().withConfiguration(RATE_GUARD)
            .withPropertyValues("rateguard.protected-paths=/api/**", "rateguard.client-identification.mode=IP");
    /** Two policies and a premium group identified by API key. */
    private final WebApplicationContextRunner policies = new WebApplicationContextRunner().withConfiguration(RATE_GUARD)
            .withPropertyValues("rateguard.protected-paths=/api/**", "rateguard.limit=10",
                    "rateguard.client-identification.api-keys=free-1,free-2",
                    "rateguard.client-identification.groups.premium.api-keys=" + PREMIUM_KEY,
                    "rateguard.group-limits.premium.limit=100",
                    "rateguard.policies[0].name=search", "rateguard.policies[0].paths=/api/search/**",
                    "rateguard.policies[0].limit=3", "rateguard.policies[0].window=1s",
                    "rateguard.policies[0].algorithm=TOKEN_BUCKET",
                    "rateguard.policies[0].group-limits.premium.limit=30",
                    "rateguard.policies[1].name=admin", "rateguard.policies[1].paths=/admin/**,/api/admin",
                    "rateguard.policies[1].limit=1");

    @Test
    void buildsTheConfiguredPoliciesInOrderWithTheDefaultLast() {
        policies.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            RateGuardPolicies built = ctx.getBean(RateGuardPolicies.class);
            assertThat(built.all()).extracting(Policy::name).containsExactly("search", "admin", "default");
            Policy search = built.all().getFirst();
            assertThat(search.algorithm()).isEqualTo("TOKEN_BUCKET");
            assertThat(search.defaultQuota().limit()).isEqualTo(3);
            assertThat(search.quota("premium").limit()).isEqualTo(30);
            assertThat(search.quota("gold")).as("a group without own quota").isSameAs(search.defaultQuota());
            Policy admin = built.all().get(1);
            assertThat(admin.algorithm()).as("inherited").isEqualTo("FIXED_WINDOW");
            assertThat(admin.defaultQuota().window()).as("inherited").hasSeconds(60);
            assertThat(admin.quota("premium")).as("no premium quota here").isSameAs(admin.defaultQuota());
            Policy fallback = built.all().getLast();
            assertThat(fallback.quota("premium").limit()).isEqualTo(100);
            assertThat(fallback.defaultQuota().limiter()).isSameAs(ctx.getBean(RateLimiter.class));
            assertThat(built.knows("premium")).isTrue();
            assertThat(built.knows("gold")).isFalse();
        });
    }

    /** First match wins, exclusions beat every policy, and policy paths are protected without protected-paths. */
    @Test
    void selectsTheFirstMatchingPolicyDeterministically() {
        policies.withPropertyValues("rateguard.excluded-paths=/api/search/health").run(ctx -> {
            RateGuardPolicies built = ctx.getBean(RateGuardPolicies.class);
            for (int i = 0; i < 3; i++) {
                assertThat(name(built, "/api/search/x")).isEqualTo("search");
                assertThat(name(built, "/api/search")).isEqualTo("search");
                assertThat(name(built, "/api/admin")).isEqualTo("admin");
                assertThat(name(built, "/admin/users/1")).as("not under protected-paths, still protected").isEqualTo("admin");
                assertThat(name(built, "/api/admin/x")).as("only /api/admin itself is admin's").isEqualTo("default");
                assertThat(name(built, "/api/orders")).isEqualTo("default");
                assertThat(name(built, "/api/search/health")).as("excluded").isNull();
                assertThat(name(built, "/public")).as("not protected").isNull();
            }
        });
    }

    private static String name(RateGuardPolicies policies, String path) {
        Policy policy = policies.select(PathContainer.parsePath(path));
        return policy == null ? null : policy.name();
    }

    static Stream<Arguments> invalidSettings() {
        return Stream.of(
                Arguments.of("invalid policy name", new String[] {"rateguard.policies[0].name=Search",
                        "rateguard.policies[0].paths=/api/s", "rateguard.policies[0].limit=1"}, "not a valid name"),
                Arguments.of("name with a colon", new String[] {"rateguard.policies[0].name=a:b",
                        "rateguard.policies[0].paths=/api/s", "rateguard.policies[0].limit=1"}, "not a valid name"),
                Arguments.of("too long name", new String[] {"rateguard.policies[0].name=" + "a".repeat(33),
                        "rateguard.policies[0].paths=/api/s", "rateguard.policies[0].limit=1"}, "not a valid name"),
                Arguments.of("missing name", new String[] {"rateguard.policies[0].paths=/api/s",
                        "rateguard.policies[0].limit=1"}, "not a valid name"),
                Arguments.of("reserved name", new String[] {"rateguard.policies[0].name=default",
                        "rateguard.policies[0].paths=/api/s", "rateguard.policies[0].limit=1"}, "is reserved"),
                Arguments.of("duplicate name", new String[] {"rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths=/api/a", "rateguard.policies[0].limit=1",
                        "rateguard.policies[1].name=a", "rateguard.policies[1].paths=/api/b",
                        "rateguard.policies[1].limit=1"}, "is used twice"),
                Arguments.of("no paths", new String[] {"rateguard.policies[0].name=a",
                        "rateguard.policies[0].limit=1"}, "must name at least one path"),
                Arguments.of("blank paths", new String[] {"rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths= , ", "rateguard.policies[0].limit=1"}, "must name at least one path"),
                Arguments.of("relative path", new String[] {"rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths=api/a", "rateguard.policies[0].limit=1"}, "must start with \"/\""),
                Arguments.of("malformed path", new String[] {"rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths=/api/**/{", "rateguard.policies[0].limit=1"}, "not a valid path pattern"),
                Arguments.of("missing limit", new String[] {"rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths=/api/a"}, "limit must be set and > 0"),
                Arguments.of("zero limit", new String[] {"rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths=/api/a", "rateguard.policies[0].limit=0"}, "limit must be set and > 0"),
                Arguments.of("zero window", new String[] {"rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths=/api/a", "rateguard.policies[0].limit=1",
                        "rateguard.policies[0].window=0s"}, "window must be at least 1ms"),
                Arguments.of("shadowed by /**", new String[] {"rateguard.policies[0].name=all",
                        "rateguard.policies[0].paths=/api/**", "rateguard.policies[0].limit=100",
                        "rateguard.policies[1].name=search", "rateguard.policies[1].paths=/api/search/**",
                        "rateguard.policies[1].limit=1"}, "can never select policy search"),
                Arguments.of("shadowed literal path", new String[] {"rateguard.policies[0].name=items",
                        "rateguard.policies[0].paths=/api/items/*", "rateguard.policies[0].limit=100",
                        "rateguard.policies[1].name=export", "rateguard.policies[1].paths=/api/items/export",
                        "rateguard.policies[1].limit=1"}, "can never select policy export"),
                Arguments.of("same pattern twice", new String[] {"rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths=/api/x", "rateguard.policies[0].limit=100",
                        "rateguard.policies[1].name=b", "rateguard.policies[1].paths=/api/y,/api/x",
                        "rateguard.policies[1].limit=1"}, "can never select policy b"),
                Arguments.of("excluded policy path", new String[] {"rateguard.excluded-paths=/api/public/**",
                        "rateguard.policies[0].name=a", "rateguard.policies[0].paths=/api/public/search",
                        "rateguard.policies[0].limit=1"}, "would never be rate limited"),
                Arguments.of("unknown field in a policy", new String[] {"rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths=/api/a", "rateguard.policies[0].limit=1",
                        "rateguard.policies[0].limits=5"}, null),
                Arguments.of("misspelled algorithm", new String[] {"rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths=/api/a", "rateguard.policies[0].limit=1",
                        "rateguard.policies[0].algorithm=LEAKY_BUCKET"}, null),
                Arguments.of("group limit without limit", new String[] {"rateguard.client-identification.mode=API_KEY",
                        "rateguard.client-identification.api-keys=k1",
                        "rateguard.client-identification.groups.premium.api-keys=k2",
                        "rateguard.group-limits.premium.window=1s"}, "limit must be set and > 0"),
                Arguments.of("group limit for an undefined group", new String[] {
                        "rateguard.client-identification.mode=API_KEY", "rateguard.client-identification.api-keys=k1",
                        "rateguard.client-identification.groups.premium.api-keys=k2",
                        "rateguard.group-limits.premum.limit=50"}, "no such group"),
                Arguments.of("undefined group in a policy", new String[] {
                        "rateguard.client-identification.mode=API_KEY", "rateguard.client-identification.api-keys=k1",
                        "rateguard.client-identification.groups.premium.api-keys=k2", "rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths=/api/a", "rateguard.policies[0].limit=1",
                        "rateguard.policies[0].group-limits.gold.limit=50"}, "no such group"),
                Arguments.of("group named default", new String[] {"rateguard.group-limits.default.limit=50"},
                        "is reserved"),
                Arguments.of("invalid group name", new String[] {"rateguard.group-limits[Pre_mium].limit=50"},
                        "not a valid name"),
                Arguments.of("group without keys", new String[] {"rateguard.client-identification.mode=API_KEY",
                        "rateguard.client-identification.api-keys=k1",
                        "rateguard.client-identification.groups.premium.api-keys="}, "is empty"),
                Arguments.of("groups in IP mode", new String[] {
                        "rateguard.client-identification.groups.premium.api-keys=k2"}, "needs mode API_KEY"),
                Arguments.of("key in a group and in the default", new String[] {
                        "rateguard.client-identification.mode=API_KEY", "rateguard.client-identification.api-keys=k1,k2",
                        "rateguard.client-identification.groups.premium.api-keys=k2"}, "also listed elsewhere"),
                Arguments.of("key in two groups", new String[] {"rateguard.client-identification.mode=API_KEY",
                        "rateguard.client-identification.api-keys=k1",
                        "rateguard.client-identification.groups.premium.api-keys=k2",
                        "rateguard.client-identification.groups.gold.api-keys= k2 "}, "also listed elsewhere"),
                Arguments.of("group limits with explicit token bucket", new String[] {
                        "rateguard.algorithm=TOKEN_BUCKET", "rateguard.token-bucket.capacity=20",
                        "rateguard.client-identification.mode=API_KEY", "rateguard.client-identification.api-keys=k1",
                        "rateguard.client-identification.groups.premium.api-keys=k2",
                        "rateguard.group-limits.premium.limit=50"}, "can't be combined with rateguard.token-bucket"),
                Arguments.of("group limits without any groups", new String[] {"rateguard.group-limits.premium.limit=50"},
                        "nothing puts clients into groups"),
                Arguments.of("too few fallback buckets for keys x policies", new String[] {
                        "rateguard.client-identification.mode=API_KEY", "rateguard.client-identification.api-keys=k1,k2",
                        "rateguard.redis.failure-mode=LOCAL_FALLBACK", "rateguard.redis.local-fallback.max-clients=3",
                        "rateguard.policies[0].name=a", "rateguard.policies[0].paths=/api/a",
                        "rateguard.policies[0].limit=1"}, "times the number of policies"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidSettings")
    void invalidSettingsFailStartup(String description, String[] settings, String message) {
        runner.withPropertyValues(settings).run(ctx -> {
            assertThat(ctx).hasFailed();
            if (message != null) {
                assertThat(ctx.getStartupFailure()).hasStackTraceContaining(message);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"SLIDING_WINDOW_COUNTER"})
    void policiesWithAnAlgorithmRedisLacksFailStartup(String algorithm) {
        runner.withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class, SslAutoConfiguration.class))
                .withPropertyValues("rateguard.backend=REDIS", "rateguard.policies[0].name=a",
                        "rateguard.policies[0].paths=/api/a", "rateguard.policies[0].limit=1",
                        "rateguard.policies[0].algorithm=" + algorithm)
                .run(ctx -> assertThat(ctx.getStartupFailure()).rootCause()
                        .hasMessageContaining("rateguard.policies[0].algorithm " + algorithm + " is not supported"));
    }

    @Test
    void aKeyPrefixLeavingNoRoomForPolicyNamesFailsStartup() {
        runner.withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class, SslAutoConfiguration.class))
                .withPropertyValues("rateguard.backend=REDIS", "rateguard.redis.key-prefix=" + "p".repeat(100),
                        "rateguard.policies[0].name=" + "a".repeat(30), "rateguard.policies[0].paths=/api/a",
                        "rateguard.policies[0].limit=1")
                .run(ctx -> assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("too long"));
    }

    @Test
    void tooManyPoliciesOrGroupsFailStartup() {
        List<String> many = new java.util.ArrayList<>();
        for (int i = 0; i <= RateGuardProperties.MAX_POLICIES; i++) {
            many.addAll(List.of("rateguard.policies[" + i + "].name=p" + i, "rateguard.policies[" + i + "].paths=/api/p" + i,
                    "rateguard.policies[" + i + "].limit=1"));
        }
        runner.withPropertyValues(many.toArray(String[]::new)).run(ctx -> assertThat(ctx.getStartupFailure())
                .rootCause().hasMessageContaining("At most 64"));
        List<String> groups = new java.util.ArrayList<>();
        for (int i = 0; i <= RateGuardProperties.MAX_GROUPS; i++) {
            groups.add("rateguard.group-limits.g" + i + ".limit=10");
        }
        runner.withPropertyValues(groups.toArray(String[]::new)).run(ctx -> assertThat(ctx.getStartupFailure())
                .rootCause().hasMessageContaining("At most 16"));
    }

    /** Spring Boot shows the bound values of failed settings; keys of groups must not be among them. */
    @Test
    void startupFailuresNeverShowGroupKeys(CapturedOutput output) {
        policies.withPropertyValues("rateguard.policies[1].limit=0").run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("limit must be set");
            StringBuilder all = new StringBuilder();
            for (Throwable t = ctx.getStartupFailure(); t != null; t = t.getCause()) {
                all.append(t).append('\n');
            }
            assertThat(all.toString()).doesNotContain(PREMIUM_KEY).doesNotContain("free-1");
        });
        new WebApplicationContextRunner().withConfiguration(RATE_GUARD).withPropertyValues(
                "rateguard.protected-paths=/api/**", "rateguard.client-identification.api-keys=k1",
                "rateguard.client-identification.groups.premium.api-keys=" + PREMIUM_KEY,
                "rateguard.client-identification.groups.gold.api-keys=" + PREMIUM_KEY).run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("also listed elsewhere");
                });
        assertThat(output).doesNotContain(PREMIUM_KEY);
        assertThat(new RateGuardProperties.Group(List.of(PREMIUM_KEY)).toString()).doesNotContain(PREMIUM_KEY);
    }

    // ---- extension points ----

    @Test
    void anApplicationsLimiterStillWorksWithoutPoliciesButNotWithThem() {
        RateLimiter own = new FixedWindowRateLimiter(new com.portfolio.ratelimiter.core.RateLimitPolicy(1,
                java.time.Duration.ofMinutes(1)), java.time.Clock.systemUTC());
        runner.withBean("ownLimiter", RateLimiter.class, () -> own).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(RateGuardPolicies.class).all().getLast().defaultQuota().limiter()).isSameAs(own);
        });
        runner.withBean("ownLimiter", RateLimiter.class, () -> own).withPropertyValues("rateguard.policies[0].name=a",
                "rateguard.policies[0].paths=/api/a", "rateguard.policies[0].limit=1").run(ctx ->
                assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining("defines its own RateLimiter"));
    }

    @Test
    void groupsOfRateGuardsKeysNeedRateGuardsIdentifierAndResolver() {
        ClientIdentifier ownIdentifier = request -> new ClientIdentification.Identified("x");
        policies.withBean(ClientIdentifier.class, () -> ownIdentifier).run(ctx -> assertThat(ctx.getStartupFailure())
                .rootCause().hasMessageContaining("doesn't check RateGuard's API keys"));
        ClientGroupResolver ownResolver = (request, clientId) -> "premium";
        policies.withBean(ClientGroupResolver.class, () -> ownResolver).run(ctx -> assertThat(ctx.getStartupFailure())
                .rootCause().hasMessageContaining("application's ClientGroupResolver decides"));
    }

    /**
     * Groups named only in limits are fine with an application's resolver; it decides who is in them. It has to run
     * after Spring Security, though: before it, all it could go by is what the client sent.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "RateGuard after Spring Security | rateguard.filter-order=-99 | ",
            "both moved, RateGuard after | rateguard.filter-order=-400 | spring.security.filter.order=-500",
            "RateGuard last | rateguard.filter-order=2147483647 | "})
    void anApplicationsResolverAfterSpringSecurityNeedsNoGroupDefinitions(String name, String order, String security,
                                                                         CapturedOutput output) {
        ClientGroupResolver ownResolver = (request, clientId) -> "partner";
        runner.withBean(ClientGroupResolver.class, () -> ownResolver)
                .withPropertyValues("rateguard.group-limits.partner.limit=50", order)
                .withPropertyValues(security == null ? new String[0] : new String[] {security}).run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(RateGuardPolicies.class).knows("partner")).isTrue();
                });
        assertThat(output).doesNotContain("before Spring Security");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "default order | | ",
            "same order as Spring Security | rateguard.filter-order=-100 | ",
            "Spring Security moved later | rateguard.filter-order=0 | spring.security.filter.order=10",
            "first of all | rateguard.filter-order=-2147483648 | "})
    void anApplicationsResolverBeforeSpringSecurityFailsStartup(String name, String order, String security) {
        ClientGroupResolver ownResolver = (request, clientId) -> "partner";
        List<String> settings = new ArrayList<>(List.of("rateguard.group-limits.partner.limit=50"));
        if (order != null) {
            settings.add(order);
        }
        if (security != null) {
            settings.add(security);
        }
        runner.withBean(ClientGroupResolver.class, () -> ownResolver).withPropertyValues(settings.toArray(String[]::new))
                .run(ctx -> assertThat(ctx.getStartupFailure()).rootCause()
                        .hasMessageContaining("would run before Spring Security")
                        .hasMessageContaining("allow-group-resolver-before-security=true"));
    }

    /** For a resolver that trusts nothing the client chooses, e.g. a certificate the server verified. */
    @Test
    void anApplicationCanAllowItsResolverBeforeSpringSecurityExplicitly(CapturedOutput output) {
        ClientGroupResolver ownResolver = (request, clientId) -> "partner";
        runner.withBean(ClientGroupResolver.class, () -> ownResolver).withPropertyValues(
                "rateguard.group-limits.partner.limit=50",
                "rateguard.client-identification.allow-group-resolver-before-security=true").run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(RateGuardProperties.class).clientIdentification().toString())
                            .contains("allowGroupResolverBeforeSecurity=true");
                });
        assertThat(output).contains("allow-group-resolver-before-security=true): it must trust nothing a client can"
                + " choose");
    }

    /** RateGuard's own resolver only uses API keys RateGuard has checked, so the default order is fine. */
    @Test
    void apiKeyGroupsNeedNoPermissionAtTheDefaultOrder(CapturedOutput output) {
        policies.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(RateGuardProperties.class).filterOrder()).isLessThan(-100);
            assertThat(ctx.getBean(ClientGroupResolver.class)).isInstanceOf(BuiltInGroupResolver.class);
        });
        assertThat(output).doesNotContain("before Spring Security");
    }

    @Test
    void warnsIfAGroupGetsLessThanTheDefault(CapturedOutput output) {
        policies.withPropertyValues("rateguard.policies[0].group-limits.premium.limit=2").run(ctx ->
                assertThat(ctx).hasNotFailed());
        assertThat(output).contains("policy search: group premium has a smaller quota").contains("least-privileged");
    }

    @Test
    void withoutPoliciesNothingChangesAndNothingIsLoggedAboutThem(CapturedOutput output) {
        runner.run(ctx -> {
            RateGuardPolicies built = ctx.getBean(RateGuardPolicies.class);
            assertThat(built.all()).hasSize(1);
            assertThat(built.all().getFirst().groupQuotas()).isEmpty();
            RateLimitResult first = built.all().getFirst().defaultQuota().limiter().tryAcquire("c");
            assertThat(first.limit()).isEqualTo(5);
        });
        assertThat(output).doesNotContain("RateGuard policies");
    }

    /** Micrometer holds the object of a gauge only weakly; the counts of all policies must survive a collection. */
    @Test
    void theClientGaugesOfAllPoliciesSurviveGarbageCollection() {
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        java.time.Clock clock = java.time.Clock.systemUTC();
        var first = com.portfolio.ratelimiter.core.Algorithm.FIXED_WINDOW.inMemory(
                new com.portfolio.ratelimiter.core.RateLimitPolicy(5, java.time.Duration.ofMinutes(1)), clock);
        var local = new com.portfolio.ratelimiter.core.TokenBucketRateLimiter(5, 5, java.time.Duration.ofMinutes(1), clock, 10);
        ExpiredClientEvictor evictor = new ExpiredClientEvictor(new java.util.ArrayList<>(List.of(first)),
                new java.util.ArrayList<>(List.of(local)), java.time.Duration.ofMinutes(1), registry);
        first.tryAcquire("a");
        local.tryAcquire("a");
        local.tryAcquire("b");
        java.lang.ref.WeakReference<Object> canary = new java.lang.ref.WeakReference<>(new Object());
        for (int i = 0; i < 20 && canary.get() != null; i++) {
            System.gc();
        }
        assertThat(canary.get()).as("a collection took place").isNull();
        assertThat(registry.get(ExpiredClientEvictor.METRIC_TRACKED).gauge().value()).isEqualTo(1);
        assertThat(registry.get(ExpiredClientEvictor.METRIC_FALLBACK_TRACKED).gauge().value()).isEqualTo(2);
        assertThat(evictor.evictNow()).isZero();
    }
}
