package com.portfolio.ratelimiter.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.spring.identity.ClientGroupResolver;
import com.portfolio.ratelimiter.spring.identity.ClientIdentifier;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.ManagementWebSecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.error.ErrorPage;
import org.springframework.boot.web.error.ErrorPageRegistrar;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * Route policies and client groups in a real Tomcat. What counts is how often the code behind a policy runs, not
 * only the status: no spelling, dispatch or forged input may run a strict endpoint more often than its quota.
 *
 * <p>Policies, first match wins: search ({@code /api/search/**}, 2 per day, premium 5), admin
 * ({@code /api/admin/**}, 1), reports ({@code /api/reports/**}, 2, the same numbers as search); the default
 * policy for the rest of {@code /api/**}, 100. Every test uses API keys of its own, so one application serves all.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class PolicyHttpTest {

    private static final Map<String, AtomicInteger> RAN = new ConcurrentHashMap<>();
    private static final AtomicInteger NEXT_KEY = new AtomicInteger();

    private static class HandledBelow extends RuntimeException {
    }

    private static void ran(String endpoint) {
        RAN.computeIfAbsent(endpoint, e -> new AtomicInteger()).incrementAndGet();
    }

    private static int runs(String endpoint) {
        return RAN.computeIfAbsent(endpoint, e -> new AtomicInteger()).get();
    }

    @Controller
    static class Endpoints {
        @GetMapping({"/api/search/{x}", "/api/reports/{x}", "/api/orders/{x}"})
        @ResponseBody
        String endpoint(HttpServletRequest request) {
            String path = request.getRequestURI();
            ran(path.contains("/search/") ? "search" : path.contains("/reports/") ? "reports" : "orders");
            return "ok";
        }

        @GetMapping("/api/orders/to-admin")
        String ordersToAdmin() {
            return "forward:/api/admin/x";
        }

        @GetMapping("/open/to-admin")
        String openToAdmin() {
            return "forward:/api/admin/x";
        }

        @GetMapping("/api/orders/to-search-to-admin")
        String nested() {
            return "forward:/api/search/to-admin";
        }

        @GetMapping("/api/search/to-admin")
        String searchToAdmin() {
            ran("search");
            return "forward:/api/admin/x";
        }

        @GetMapping("/api/search/forward-to-search")
        String samePolicy() {
            return "forward:/api/search/x";
        }

        @GetMapping("/api/orders/boom")
        String boom() {
            throw new HandledBelow();
        }

        @ExceptionHandler(HandledBelow.class)
        String handle() {
            return "forward:/api/admin/x";
        }

        @GetMapping("/api/orders/gone")
        void gone(HttpServletResponse response) throws IOException {
            response.sendError(410);
        }

        /** The error page for 410; it forwards to the strict policy. */
        @GetMapping("/open/gone")
        String errorPage() {
            return "forward:/api/admin/x";
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
            ManagementWebSecurityAutoConfiguration.class})
    @Import(Endpoints.class)
    static class App {
        /** The strict endpoint, a plain servlet, so that every spelling the container accepts reaches it. */
        @Bean
        ServletRegistrationBean<HttpServlet> admin() {
            return new ServletRegistrationBean<>(new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    ran("admin");
                    response.getWriter().write("admin");
                }
            }, "/api/admin/*");
        }

        /** On a path of the default policy: forwards, includes and dispatches asynchronously to admin. */
        @Bean
        ServletRegistrationBean<HttpServlet> dispatching() {
            HttpServlet servlet = new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response)
                        throws ServletException, IOException {
                    switch (request.getPathInfo()) {
                        case "/forward" -> request.getRequestDispatcher("/api/admin/x").forward(request, response);
                        case "/include" -> {
                            response.getWriter().write("page ");
                            request.getRequestDispatcher("/api/admin/x").include(request, response);
                        }
                        case "/include-then-forward" -> {
                            request.getRequestDispatcher("/api/admin/x").include(request, response);
                            request.getRequestDispatcher("/api/orders/after-include").forward(request, response);
                        }
                        case "/async" -> {
                            AsyncContext async = request.startAsync();
                            async.dispatch("/api/admin/x");
                        }
                        default -> response.sendError(404);
                    }
                }
            };
            ServletRegistrationBean<HttpServlet> registration = new ServletRegistrationBean<>(servlet, "/api/orders/servlet/*");
            registration.setAsyncSupported(true);
            return registration;
        }

        @Bean
        ErrorPageRegistrar errorPages() {
            return registry -> registry.addErrorPages(new ErrorPage(HttpStatus.GONE, "/open/gone"));
        }
    }

    /** RateGuard's filter a second time, and a twin with the same policies under another name. */
    @Configuration(proxyBeanMethods = false)
    static class RegisteredThrice {
        @Bean
        FilterRegistrationBean<Filter> again(FilterRegistrationBean<RateLimitFilter> rateGuard) {
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(rateGuard.getFilter());
            registration.setName("again");
            registration.setOrder(rateGuard.getOrder() + 1);
            return registration;
        }

        @Bean
        FilterRegistrationBean<Filter> twin(RateGuardPolicies policies, ClientIdentifier identifier,
                                            ClientGroupResolver groups) {
            FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>(new RateLimitFilter(policies,
                    identifier, groups, new SimpleMeterRegistry(), RateGuardProperties.FailureMode.FAIL_CLOSED,
                    Duration.ofSeconds(5), ""));
            registration.setName("twin");
            registration.setOrder(0);
            return registration;
        }
    }

    /**
     * Names groups that no quota knows. It reads a header only to produce such names in this test: a real
     * resolver must never take a group from anything the client sends.
     */
    @Configuration(proxyBeanMethods = false)
    static class UnknownGroups {
        @Bean
        ClientGroupResolver fromHeader() {
            return (request, clientId) -> "platinum-" + request.getHeader("X-Plan");
        }
    }

    static final List<String> SETTINGS = List.of("--server.port=0", "--rateguard.protected-paths=/api/**",
            "--rateguard.limit=100", "--rateguard.window=24h", "--rateguard.client-identification.api-keys=" + keys("k", 200),
            "--rateguard.client-identification.groups.premium.api-keys=" + keys("p", 20),
            "--rateguard.policies[0].name=search", "--rateguard.policies[0].paths=/api/search/**",
            "--rateguard.policies[0].limit=2", "--rateguard.policies[0].group-limits.premium.limit=5",
            "--rateguard.policies[1].name=admin", "--rateguard.policies[1].paths=/api/admin/**",
            "--rateguard.policies[1].limit=1",
            "--rateguard.policies[2].name=reports", "--rateguard.policies[2].paths=/api/reports/**",
            "--rateguard.policies[2].limit=2", "--management.health.redis.enabled=false");

    private ConfigurableApplicationContext app;

    private static String keys(String prefix, int count) {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            keys.add(prefix + "-key-" + i);
        }
        return String.join(",", keys);
    }

    static ConfigurableApplicationContext start(List<Class<?>> more, String... extra) {
        return start(more, SETTINGS, extra);
    }

    static ConfigurableApplicationContext start(List<Class<?>> more, List<String> settings, String... extra) {
        List<Class<?>> sources = new ArrayList<>(more);
        sources.addFirst(App.class);
        List<String> args = new ArrayList<>(settings);
        args.addAll(List.of(extra));
        return new SpringApplicationBuilder(sources.toArray(Class<?>[]::new)).run(args.toArray(String[]::new));
    }

    @BeforeAll
    void startApp() {
        app = start(List.of());
    }

    @AfterAll
    void stopApp() {
        app.close();
    }

    /** A free client's key that no other test uses. */
    private static String freeKey() {
        return "k-key-" + NEXT_KEY.getAndIncrement();
    }

    /** The URL exactly as written; status, a space and the body. */
    static String get(ConfigurableApplicationContext app, String target, String... headers) throws IOException {
        try (Socket socket = new Socket("localhost",
                Integer.parseInt(app.getEnvironment().getProperty("local.server.port")))) {
            socket.setSoTimeout(10_000);
            StringBuilder request = new StringBuilder("GET " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n");
            for (String header : headers) {
                request.append(header).append("\r\n");
            }
            socket.getOutputStream().write(request.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
            String reply = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int body = reply.indexOf("\r\n\r\n");
            return reply.substring(9, 12) + " " + (body < 0 ? "" : reply.substring(body + 4)) + "\n" + reply.substring(0, Math.max(body, 0));
        }
    }

    private int status(String target, String key, String... headers) throws IOException {
        List<String> all = new ArrayList<>(List.of(headers));
        all.add("X-API-Key: " + key);
        return Integer.parseInt(get(app, target, all.toArray(String[]::new)).substring(0, 3));
    }

    private List<Integer> statuses(int count, String target, String key, String... headers) throws IOException {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            statuses.add(status(target, key, headers));
        }
        return statuses;
    }

    // ---- quotas by route and group ----

    @Test
    void eachRouteHasTheQuotaOfItsPolicy() throws Exception {
        String key = freeKey();
        assertThat(statuses(3, "/api/search/a", key)).containsExactly(200, 200, 429);
        assertThat(statuses(2, "/api/admin/a", key)).containsExactly(200, 429);
        assertThat(statuses(5, "/api/orders/a", key)).as("default policy, untouched by the others").containsOnly(200);
        String reply = get(app, "/api/orders/b", "X-API-Key: " + key);
        assertThat(reply).contains("X-RateLimit-Limit: 100").contains("X-RateLimit-Remaining: 94");
    }

    @Test
    void policiesWithTheSameNumbersDoNotShareCounters() throws Exception {
        String key = freeKey();
        assertThat(statuses(3, "/api/search/a", key)).containsExactly(200, 200, 429);
        assertThat(statuses(3, "/api/reports/a", key)).containsExactly(200, 200, 429);
    }

    @Test
    void premiumKeysGetThePremiumQuotaWhereThereIsOneAndTheDefaultElsewhere() throws Exception {
        String premium = "p-key-1";
        assertThat(statuses(6, "/api/search/a", premium)).containsExactly(200, 200, 200, 200, 200, 429);
        assertThat(statuses(2, "/api/admin/a", premium)).as("admin has no premium quota").containsExactly(200, 429);
        assertThat(get(app, "/api/reports/a", "X-API-Key: " + premium)).contains("X-RateLimit-Limit: 2");
    }

    /** Nothing a client sends besides its key can move it into a group. */
    @Test
    void forgedGroupHeadersCookiesAndParametersChangeNothing() throws Exception {
        String key = freeKey();
        String premiumDigest = "key:" + HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest("p-key-2".getBytes(StandardCharsets.UTF_8)));
        String[] forged = {"X-RateGuard-Group: premium", "X-Group: premium", "X-Client-Group: premium",
                "X-Plan: premium", "X-Tier: premium", "Cookie: group=premium; plan=premium; tier=premium",
                "X-Forwarded-User: p-key-2"};
        for (String target : List.of("/api/search/a?group=premium&plan=premium&tier=premium",
                "/api/search/a;group=premium", "/api/search/premium", "/api/search/a?X-API-Key=p-key-2")) {
            assertThat(status(target, key, forged)).as(target).isIn(200, 429);
        }
        assertThat(status("/api/search/a", key)).as("2 per day, like any free client").isEqualTo(429);
        assertThat(status("/api/search/a", premiumDigest)).as("the digest is no key").isEqualTo(401);
        assertThat(status("/api/search/a", "P-KEY-2")).isEqualTo(401);
    }

    // ---- several policies for one request ----

    /** The admin servlet must run at most once for this key, however the URL is spelled. */
    @Test
    void noSpellingReachesAStricterPolicyWithoutBeingChargedThere() throws Exception {
        List<String> spellings = List.of("/api/admin/x", "//api/admin/x", "/api//admin/x", "/./api/admin/x",
                "/x/../api/admin/x", "/api/orders/../admin/x", "/api/search/../admin/x", "/api/reports/..;/admin/x",
                "/api/orders/%2e%2e/admin/x", "/api;a=b/admin/x", "/%61pi/admin/x", "/api/%61dmin/x",
                "/api/admin;v=1/x", "/api/orders;/../admin/x", "/public/../api/admin/x", "/api/search/x/../../admin/x");
        Map<String, String> bypasses = new TreeMap<>();
        int reached = 0;
        for (String spelling : spellings) {
            // Once with a fresh key: does it reach admin at all? Then admin is used up for that key.
            String key = freeKey();
            int before = runs("admin");
            status(spelling, key);
            if (runs("admin") == before) {
                continue;
            }
            reached++;
            for (String again : List.of(spelling, "/api/admin/x")) {
                if (status(again, key) != 429) {
                    bypasses.put(spelling + " then " + again, "not 429");
                }
            }
            // And the other way round: used up first by the plain path.
            String other = freeKey();
            status("/api/admin/x", other);
            int ran = runs("admin");
            if (status(spelling, other) != 429 || runs("admin") != ran) {
                bypasses.put("/api/admin/x then " + spelling, "not 429");
            }
        }
        System.out.printf("EVIDENCE policies: %d of %d spellings reached the strict endpoint, %d not limited by its"
                + " policy%n", reached, spellings.size(), bypasses.size());
        assertThat(reached).as("the test must reach the endpoint to prove anything").isGreaterThanOrEqualTo(10);
        assertThat(bypasses).isEmpty();
    }

    /**
     * {@code /api/search/../admin/x} is search's as sent and admin's as resolved: both are charged, search first.
     * The checks aren't atomic together, so when admin refuses, the search quota stays used: by this client only.
     * A request that admin refuses under its plain name costs nothing elsewhere.
     */
    @Test
    void whenTheReadingsDisagreeBothPoliciesApplyAndARefusalCanCostTheEarlierOne() throws Exception {
        String key = freeKey();
        assertThat(status("/api/admin/x", key)).isEqualTo(200);
        assertThat(statuses(3, "/api/admin/x", key)).as("refused by admin alone").containsOnly(429);
        assertThat(statuses(3, "/api/search/a", key)).as("search untouched by admin's refusals").containsExactly(200, 200, 429);

        String other = freeKey();
        assertThat(status("/api/admin/x", other)).isEqualTo(200);
        assertThat(status("/api/search/../admin/x", other)).isEqualTo(429);
        assertThat(statuses(2, "/api/search/a", other)).as("one search request was used by the refused one")
                .containsExactly(200, 429);

        String third = freeKey();
        int before = runs("admin");
        assertThat(statuses(3, "/api/orders/../admin/x", third)).containsExactly(200, 429, 429);
        assertThat(runs("admin") - before).isEqualTo(1);
    }

    // ---- dispatches ----

    /** From the default policy, an unprotected path or search, by each kind of dispatch, to admin. */
    @Test
    void noDispatchRunsTheStrictEndpointMoreOftenThanItsQuota() throws Exception {
        for (String route : List.of("/api/orders/to-admin", "/open/to-admin", "/api/orders/servlet/forward",
                "/api/orders/servlet/include", "/api/orders/servlet/async", "/api/orders/boom", "/api/orders/gone",
                "/api/orders/to-search-to-admin")) {
            String key = freeKey();
            int before = runs("admin");
            List<Integer> statuses = statuses(4, route, key);
            assertThat(runs("admin") - before).as(route + " " + statuses).isEqualTo(1);
            assertThat(status("/api/admin/x", key)).as(route + ": admin's quota is used up").isEqualTo(429);
        }
    }

    /** Once refused, a request stays refused: a later dispatch to a route with quota left doesn't get it through. */
    @Test
    void aRequestRefusedByOnePolicyIsNotServedByAnother() throws Exception {
        String key = freeKey();
        assertThat(status("/api/admin/x", key)).isEqualTo(200);
        int orders = runs("orders");
        String reply = get(app, "/api/orders/servlet/include-then-forward", "X-API-Key: " + key);
        assertThat(reply).startsWith("429").contains("rate_limit_exceeded");
        assertThat(runs("orders")).as("the forward after the refused include").isEqualTo(orders);
        assertThat(status("/api/orders/a", key)).as("orders itself is still allowed").isEqualTo(200);
    }

    @Test
    void aForwardWithinOnePolicyIsChargedOnceAndNestedForwardsChargeEachPolicyOnce() throws Exception {
        String key = freeKey();
        assertThat(statuses(3, "/api/search/forward-to-search", key)).containsExactly(200, 200, 429);

        String nested = freeKey();
        int search = runs("search");
        statuses(3, "/api/orders/to-search-to-admin", nested);
        assertThat(runs("search") - search).as("search's quota of 2, the third request refused there").isEqualTo(2);
        assertThat(status("/api/search/a", nested)).isEqualTo(429);
        assertThat(get(app, "/api/orders/a", "X-API-Key: " + nested)).as("default charged once per request")
                .contains("X-RateLimit-Remaining: 96");
    }

    @Test
    void registeringTheFilterAgainChargesNothingTwice() throws Exception {
        try (var thrice = start(List.of(RegisteredThrice.class))) {
            List<String> search = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                search.add(get(thrice, "/api/search/a", "X-API-Key: k-key-199").substring(0, 3));
            }
            assertThat(search).containsExactly("200", "200", "429");

            int before = runs("admin");
            for (int i = 0; i < 3; i++) {
                get(thrice, "/api/orders/to-admin", "X-API-Key: k-key-198");
            }
            assertThat(runs("admin") - before).isEqualTo(1);
            assertThat(get(thrice, "/api/admin/x", "X-API-Key: k-key-198")).startsWith("429");
            assertThat(get(thrice, "/api/orders/a", "X-API-Key: k-key-197")).contains("X-RateLimit-Remaining: 99");
        }
    }

    // ---- unknown groups and metrics ----

    @Test
    void unknownGroupsGetTheDefaultQuotaAreCountedAndLoggedWithoutTheirName(CapturedOutput output) throws Exception {
        List<String> withoutGroups = SETTINGS.stream().filter(setting -> !setting.contains(".groups.")).toList();
        try (var custom = start(List.of(UnknownGroups.class), withoutGroups,
                "--rateguard.policies[0].group-limits.platinum-x.limit=50", "--rateguard.filter-order=0")) {
            List<Integer> statuses = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                statuses.add(Integer.parseInt(get(custom, "/api/search/a", "X-API-Key: k-key-5", "X-Plan: secret-name")
                        .substring(0, 3)));
            }
            assertThat(statuses).as("default quota of search").containsExactly(200, 200, 429);
            assertThat(get(custom, "/api/search/a", "X-API-Key: k-key-6", "X-Plan: x")).as("a known group")
                    .contains("X-RateLimit-Limit: 50");
            MeterRegistry meters = custom.getBean(MeterRegistry.class);
            assertThat(meters.get(RateLimitFilter.METRIC_UNKNOWN_GROUPS).counter().count()).isEqualTo(3);
        }
        assertThat(output).contains("named a group that no quota is configured for").doesNotContain("platinum-secret-name");
    }

    @Test
    void metricsAreTaggedOnlyWithConfiguredNamesNeverWithClients() throws Exception {
        status("/api/search/a", "p-key-9");
        status("/api/search/a", "nobody");
        MeterRegistry meters = app.getBean(MeterRegistry.class);
        List<Meter> rateGuard = meters.getMeters().stream().filter(m -> m.getId().getName().startsWith("rateguard.")).toList();
        assertThat(rateGuard).isNotEmpty().hasSizeLessThan(200);
        for (Meter meter : rateGuard) {
            for (var tag : meter.getId().getTags()) {
                assertThat(tag.getValue()).as(meter.getId().toString()).doesNotContain("key").doesNotContain("nobody")
                        .doesNotContain("127.0.0.1");
                if (tag.getKey().equals("policy")) {
                    assertThat(tag.getValue()).isIn("search", "admin", "reports", "default");
                }
                if (tag.getKey().equals("group")) {
                    assertThat(tag.getValue()).isIn("default", "premium", "none");
                }
            }
        }
        assertThat(meters.get(RateLimitFilter.METRIC_REQUESTS).tags("policy", "search", "group", "premium",
                "outcome", "allowed").counter().count()).isPositive();
        assertThat(meters.get(RateLimitFilter.METRIC_REQUESTS).tags("policy", "search", "group", "none",
                "outcome", "unauthenticated").counter().count()).isPositive();
    }
}
