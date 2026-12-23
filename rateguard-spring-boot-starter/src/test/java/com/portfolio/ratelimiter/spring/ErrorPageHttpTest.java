package com.portfolio.ratelimiter.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.spring.identity.ClientGroupResolver;
import com.portfolio.ratelimiter.spring.identity.ClientIdentifier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.Filter;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.ManagementWebSecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.web.error.ErrorPage;
import org.springframework.boot.web.error.ErrorPageRegistrar;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * Error pages in a real Tomcat. An error page on a protected path may be business functionality, so it needs a
 * valid key and quota like a forward; only Spring Boot's error controller renders errors without a check. What
 * counts is whether the protected code ran and what was charged, not the status: an error page answers with the
 * status of the error, so a 404 alone proves nothing.
 *
 * <p>Policies: reports ({@code /api/reports/**}, 1 per day, premium 2) and the default policy for the rest of
 * {@code /api/**} (3). Every test uses keys of its own, so one application serves all.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ErrorPageHttpTest {

    private static final Map<String, AtomicInteger> RAN = new ConcurrentHashMap<>();
    private static final AtomicInteger NEXT_KEY = new AtomicInteger();

    static class Boom extends RuntimeException {
    }

    private static void ran(String code) {
        RAN.computeIfAbsent(code, c -> new AtomicInteger()).incrementAndGet();
    }

    private static int runs(String code) {
        return RAN.computeIfAbsent(code, c -> new AtomicInteger()).get();
    }

    @Controller
    static class Endpoints {
        /** Business functionality of the strict policy; also, by the application's choice, an error page. */
        @RequestMapping("/api/reports/daily")
        @ResponseBody
        String report() {
            ran("report");
            return "report";
        }

        @GetMapping("/api/orders/list")
        @ResponseBody
        String orders() {
            return "orders";
        }

        /** An error page that only renders the error, on a protected path. */
        @RequestMapping("/api/errors/render")
        @ResponseBody
        String render(HttpServletRequest request) {
            ran("renderer");
            return "{\"rendered\":" + request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) + "}";
        }

        /** A protected error page that forwards to the strict policy. */
        @RequestMapping("/api/orders/relay")
        String protectedRelay() {
            return "forward:/api/reports/daily";
        }

        /** An unprotected error page that forwards to the strict policy. */
        @RequestMapping("/open/relay")
        String openRelay() {
            return "forward:/api/reports/daily";
        }

        @GetMapping({"/open/fail/{status}", "/api/orders/fail/{status}"})
        void fail(@PathVariable("status") int status, HttpServletResponse response) throws IOException {
            response.sendError(status);
        }

        @GetMapping("/open/boom")
        void boom() {
            throw new Boom();
        }

        @GetMapping("/open/async-boom")
        @ResponseBody
        Callable<String> asyncBoom() {
            return () -> {
                throw new Boom();
            };
        }
    }

    /** Business functionality, and the application's own error controller elsewhere, replacing Spring Boot's. */
    @Controller
    static class WeeklyReport {
        @GetMapping("/api/reports/weekly")
        @ResponseBody
        String weekly() {
            ran("report");
            return "{\"weekly\":\"report\"}";
        }
    }

    @Controller
    static class OwnErrorController implements ErrorController {
        @RequestMapping("/own-error")
        @ResponseBody
        String error() {
            return "own error page";
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Servlets {
        /** Business functionality as a plain servlet, mapped as an error page too. */
        @Bean
        ServletRegistrationBean<HttpServlet> servletReport() {
            return new ServletRegistrationBean<>(new HttpServlet() {
                @Override
                protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    ran("servlet-report");
                    response.getWriter().write("servlet report");
                }
            }, "/api/servlet/*");
        }

        /** Business functionality of the strict policy, written like the page that includes it. */
        @Bean
        ServletRegistrationBean<HttpServlet> reportPart() {
            return new ServletRegistrationBean<>(new HttpServlet() {
                @Override
                protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    ran("report");
                    response.getWriter().write("report part");
                }
            }, "/api/reports/part");
        }

        /** An unprotected error page that includes the strict policy's business functionality. */
        @Bean
        ServletRegistrationBean<HttpServlet> includingPage() {
            return new ServletRegistrationBean<>(new HttpServlet() {
                @Override
                protected void service(HttpServletRequest request, HttpServletResponse response)
                        throws ServletException, IOException {
                    response.getWriter().write("page ");
                    request.getRequestDispatcher("/api/reports/part").include(request, response);
                }
            }, "/open/include-page/*");
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class ErrorPages {
        @Bean
        ErrorPageRegistrar errorPages() {
            return registry -> registry.addErrorPages(
                    new ErrorPage(HttpStatus.NOT_FOUND, "/api/reports/daily"),
                    new ErrorPage(Boom.class, "/api/reports/daily"),
                    new ErrorPage(HttpStatus.UNAVAILABLE_FOR_LEGAL_REASONS, "/api/servlet/report"),
                    new ErrorPage(HttpStatus.I_AM_A_TEAPOT, "/open/relay"),
                    new ErrorPage(HttpStatus.CONFLICT, "/api/orders/relay"),
                    new ErrorPage(HttpStatus.GONE, "/open/include-page/x"),
                    new ErrorPage(HttpStatus.UNPROCESSABLE_CONTENT, "/api/errors/render"));
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
            ManagementWebSecurityAutoConfiguration.class})
    @Import({Endpoints.class, Servlets.class})
    static class App {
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

    /** Spring Security in front of the application, as an application would configure it for its error page. */
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import({Endpoints.class, Servlets.class})
    static class SecuredApp {
        @Bean
        UserDetailsService users() {
            return new InMemoryUserDetailsManager(User.withUsername("ann").password("{noop}pw").build());
        }

        @Bean
        SecurityFilterChain chain(HttpSecurity http) {
            return http.authorizeHttpRequests(r -> r.requestMatchers("/error", "/open/**").permitAll()
                            .anyRequest().authenticated())
                    .httpBasic(Customizer.withDefaults()).build();
        }
    }

    static final List<String> SETTINGS = List.of("--server.port=0", "--rateguard.protected-paths=/api/**",
            "--rateguard.limit=3", "--rateguard.window=24h",
            "--rateguard.client-identification.api-keys=" + keys("e", 300),
            "--rateguard.client-identification.groups.premium.api-keys=" + keys("q", 20),
            "--rateguard.policies[0].name=reports", "--rateguard.policies[0].paths=/api/reports/**",
            "--rateguard.policies[0].limit=1", "--rateguard.policies[0].group-limits.premium.limit=2",
            "--management.health.redis.enabled=false");

    private ConfigurableApplicationContext app;

    private static String keys(String prefix, int count) {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            keys.add(prefix + "-key-" + i);
        }
        return String.join(",", keys);
    }

    private static ConfigurableApplicationContext start(List<Class<?>> sources, String... extra) {
        List<String> args = new ArrayList<>(SETTINGS);
        args.addAll(List.of(extra));
        return new SpringApplicationBuilder(sources.toArray(Class<?>[]::new)).run(args.toArray(String[]::new));
    }

    @BeforeAll
    void startApp() {
        app = start(List.of(App.class, ErrorPages.class));
    }

    @AfterAll
    void stopApp() {
        app.close();
    }

    private static String freeKey() {
        return "e-key-" + NEXT_KEY.getAndIncrement();
    }

    /** Status, a space, the body and the headers, as {@link PolicyHttpTest#get} gives them. */
    private static String get(ConfigurableApplicationContext app, String target, String key, String... headers)
            throws IOException {
        List<String> all = new ArrayList<>(List.of(headers));
        if (key != null) {
            all.add("X-API-Key: " + key);
        }
        return PolicyHttpTest.get(app, target, all.toArray(String[]::new));
    }

    private static int status(String reply) {
        return Integer.parseInt(reply.substring(0, 3));
    }

    /** The quota left on the default policy, read with one more request there. */
    private static int defaultLeft(ConfigurableApplicationContext app, String prefix, String key) throws IOException {
        String reply = get(app, prefix + "/api/orders/list", key);
        int at = reply.indexOf("X-RateLimit-Remaining: ");
        return Integer.parseInt(reply.substring(at + 23, reply.indexOf('\r', at)));
    }

    // ---- business functionality mapped as an error page ----

    @ParameterizedTest(name = "{0}")
    @CsvSource({"/no-such-page, 404", "/open/fail/404, 404", "/open/boom, 500", "/open/async-boom, 500"})
    void aBusinessEndpointShownAsErrorPageNeedsAKeyAndQuota(String trigger, int errorStatus) throws Exception {
        int before = runs("report");
        String anonymous = get(app, trigger, null);
        assertThat(status(anonymous)).as("no key").isEqualTo(401);
        assertThat(anonymous).contains("missing_api_key");
        assertThat(runs("report")).as("the business code did not run without a key").isEqualTo(before);

        String key = freeKey();
        String allowed = get(app, trigger, key);
        assertThat(status(allowed)).isEqualTo(errorStatus);
        assertThat(runs("report") - before).as("ran once for a client with quota").isEqualTo(1);
        assertThat(status(get(app, "/api/reports/daily", key))).as("the error page used the reports quota of 1")
                .isEqualTo(429);

        String used = freeKey();
        assertThat(status(get(app, "/api/reports/daily", used))).isEqualTo(200);
        int ran = runs("report");
        String refused = get(app, trigger, used);
        assertThat(status(refused)).as("quota used up").isEqualTo(429);
        assertThat(refused).contains("rate_limit_exceeded").contains("Retry-After: ");
        assertThat(runs("report")).as("the business code did not run over the quota").isEqualTo(ran);
        System.out.printf("EVIDENCE-ERROR-PAGE %s: no key %d, with quota %d (ran once, charged), used up %d (did not run)%n",
                trigger, status(anonymous), status(allowed), status(refused));
    }

    @Test
    void aServletShownAsErrorPageIsCheckedLikeTheController() throws Exception {
        int before = runs("servlet-report");
        assertThat(status(get(app, "/open/fail/451", null))).isEqualTo(401);
        assertThat(runs("servlet-report")).isEqualTo(before);
        String key = freeKey();
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            statuses.add(status(get(app, "/open/fail/451", key)));
        }
        assertThat(statuses).as("default quota of 3").containsExactly(451, 451, 451, 429);
        assertThat(runs("servlet-report") - before).isEqualTo(3);
    }

    @Test
    void premiumClientsGetTheirQuotaAtErrorPagesToo() throws Exception {
        int before = runs("report");
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            statuses.add(status(get(app, "/no-such-page", "q-key-1")));
        }
        assertThat(statuses).containsExactly(404, 404, 429);
        assertThat(runs("report") - before).isEqualTo(2);
    }

    // ---- error pages that forward or include, and protected requests that fail ----

    @Test
    void errorPagesThatForwardToBusinessFunctionalityAreLimited() throws Exception {
        for (String trigger : List.of("/open/fail/418", "/open/fail/409")) {
            int before = runs("report");
            assertThat(status(get(app, trigger, null))).as(trigger).isEqualTo(401);
            String key = freeKey();
            List<Integer> statuses = List.of(status(get(app, trigger, key)), status(get(app, trigger, key)));
            assertThat(runs("report") - before).as(trigger + " " + statuses).isEqualTo(1);
            assertThat(statuses.get(1)).isEqualTo(429);
        }
        String key = freeKey();
        get(app, "/open/fail/409", key);
        assertThat(defaultLeft(app, "", key)).as("the protected error page used the default quota once").isEqualTo(1);
    }

    @Test
    void anErrorPageThatIncludesBusinessFunctionalityLeavesItOutWithoutQuota() throws Exception {
        int before = runs("report");
        String anonymous = get(app, "/open/fail/410", null);
        assertThat(status(anonymous)).isEqualTo(410);
        assertThat(anonymous).contains("page ").doesNotContain("report");
        assertThat(runs("report")).isEqualTo(before);
        String key = freeKey();
        assertThat(get(app, "/open/fail/410", key)).contains("report");
        String second = get(app, "/open/fail/410", key);
        assertThat(status(second)).isEqualTo(410);
        assertThat(second).doesNotContain("report");
        assertThat(runs("report") - before).isEqualTo(1);
    }

    @Test
    void aProtectedRequestThatFailsIsChargedOncePerPolicy() throws Exception {
        int before = runs("report");
        assertThat(status(get(app, "/api/orders/fail/404", null))).isEqualTo(401);
        assertThat(runs("report")).isEqualTo(before);
        String key = freeKey();
        assertThat(status(get(app, "/api/orders/fail/404", key))).isEqualTo(404);
        assertThat(status(get(app, "/api/orders/fail/404", key))).as("the error page's reports quota").isEqualTo(429);
        assertThat(runs("report") - before).isEqualTo(1);
        assertThat(defaultLeft(app, "", key)).as("default: two requests, each charged once").isZero();
    }

    // ---- error pages that only render the error ----

    /** The behaviour change of 1.1.0: such a page on a protected path is checked as well. */
    @Test
    void aRenderingErrorPageOnAProtectedPathIsCheckedToo() throws Exception {
        int before = runs("renderer");
        assertThat(status(get(app, "/open/fail/422", null))).isEqualTo(401);
        assertThat(runs("renderer")).isEqualTo(before);
        String key = freeKey();
        String rendered = get(app, "/open/fail/422", key);
        assertThat(status(rendered)).isEqualTo(422);
        assertThat(rendered).contains("{\"rendered\":422}");
        assertThat(defaultLeft(app, "", key)).isEqualTo(1);
    }

    @Test
    void springBootsErrorControllerRendersWithoutACheckEvenWhereEverythingIsProtected() throws Exception {
        try (var all = start(List.of(App.class, ErrorPages.class), "--rateguard.protected-paths=/**",
                "--rateguard.excluded-paths=/open/**")) {
            String error = get(all, "/open/fail/503", null);
            assertThat(status(error)).isEqualTo(503);
            assertThat(error).contains("\"status\":503").doesNotContain("missing_api_key");
            String key = "e-key-299";
            get(all, "/open/fail/503", key);
            assertThat(defaultLeft(all, "", key)).as("not charged").isEqualTo(2);
            assertThat(status(get(all, "/error", null))).as("asked for directly, /error is protected").isEqualTo(401);
            int before = runs("report");
            assertThat(status(get(all, "/open/fail/404", null))).as("the business error page").isEqualTo(401);
            assertThat(runs("report")).isEqualTo(before);
        }
    }

    @Test
    void aCustomErrorPathUnderAProtectedRouteStillRendersErrors() throws Exception {
        try (var custom = start(List.of(App.class), "--spring.web.error.path=/api/error")) {
            String error = get(custom, "/open/fail/503", null);
            assertThat(status(error)).isEqualTo(503);
            assertThat(error).contains("\"status\":503").contains("\"path\":\"/open/fail/503\"");
            assertThat(status(get(custom, "/api/error", null))).as("asked for directly").isEqualTo(401);
        }
    }

    /**
     * Pointing spring.web.error.path (Spring Boot 4's name for the former server.error.path) at business functionality exempts nothing: the handler decides, not the path.
     * (Next to Spring Boot's own error controller, Spring MVC chooses that one for the path; with the application's
     * error controller elsewhere, the business endpoint is what Spring Boot's error page reaches.)
     */
    @Test
    void anErrorPathOnABusinessEndpointExemptsNothing() throws Exception {
        try (var custom = start(List.of(App.class, WeeklyReport.class, OwnErrorController.class),
                "--spring.web.error.path=/api/reports/weekly")) {
            int before = runs("report");
            String anonymous = get(custom, "/open/fail/503", null, "Accept: application/json");
            assertThat(runs("report")).as("ran without a key: " + anonymous).isEqualTo(before);
            assertThat(status(anonymous)).as(anonymous).isEqualTo(401);
            assertThat(runs("report")).isEqualTo(before);
            String key = "e-key-298";
            String allowed = get(custom, "/open/fail/503", key, "Accept: application/json");
            assertThat(allowed).as("the business endpoint is the error page here").contains("\"weekly\":\"report\"");
            assertThat(runs("report") - before).isEqualTo(1);
            assertThat(status(get(custom, "/open/fail/503", key, "Accept: application/json"))).isEqualTo(429);
            assertThat(runs("report") - before).isEqualTo(1);
        }
    }

    // ---- filter registrations, context paths and Spring Security ----

    @Test
    void registeredThreeTimesAnErrorPageIsChargedOncePerPolicy() throws Exception {
        try (var thrice = start(List.of(App.class, ErrorPages.class, RegisteredThrice.class))) {
            int before = runs("report");
            List<Integer> statuses = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                statuses.add(status(get(thrice, "/no-such-page", "e-key-297")));
            }
            assertThat(statuses).containsExactly(404, 429, 429);
            assertThat(runs("report") - before).isEqualTo(1);
            get(thrice, "/open/fail/409", "e-key-296");
            assertThat(defaultLeft(thrice, "", "e-key-296")).isEqualTo(1);
        }
    }

    @Test
    void withAContextPathErrorPagesAreCheckedAndTheErrorControllerIsNot() throws Exception {
        try (var ctx = start(List.of(App.class, ErrorPages.class), "--server.servlet.context-path=/ctx",
                "--rateguard.protected-paths=/**", "--rateguard.excluded-paths=/open/**")) {
            int before = runs("report");
            assertThat(status(get(ctx, "/ctx/open/fail/404", null))).isEqualTo(401);
            assertThat(runs("report")).isEqualTo(before);
            assertThat(status(get(ctx, "/ctx/open/fail/404", "e-key-295"))).isEqualTo(404);
            assertThat(runs("report") - before).isEqualTo(1);
            String error = get(ctx, "/ctx/open/fail/503", null);
            assertThat(status(error)).isEqualTo(503);
            assertThat(error).contains("\"status\":503").doesNotContain("missing_api_key");
        }
    }

    /** With Spring MVC below a servlet path, Spring Boot's error page moves there and is still recognised. */
    @Test
    void withAServletPathTheErrorControllerIsStillRecognised() throws Exception {
        try (var mvc = start(List.of(App.class), "--spring.mvc.servlet.path=/mvc",
                "--rateguard.protected-paths=/**", "--rateguard.excluded-paths=/mvc/open/**")) {
            String error = get(mvc, "/mvc/open/fail/503", null);
            assertThat(status(error)).isEqualTo(503);
            assertThat(error).contains("\"status\":503").contains("\"path\":\"/mvc/open/fail/503\"")
                    .doesNotContain("missing_api_key");
            String key = "e-key-294";
            get(mvc, "/mvc/open/fail/503", key);
            assertThat(defaultLeft(mvc, "/mvc", key)).as("not charged").isEqualTo(2);
            assertThat(status(get(mvc, "/mvc/error", null))).as("asked for directly").isEqualTo(401);
        }
    }

    /**
     * RateGuard runs before Spring Security. Security's own 401 is rendered by the error controller, unchecked;
     * a business error page is checked by RateGuard before Security sees the dispatch.
     */
    @Test
    void withSpringSecurityTheErrorControllerRendersAndBusinessErrorPagesAreChecked() throws Exception {
        try (var secured = start(List.of(SecuredApp.class, ErrorPages.class), "--rateguard.protected-paths=/**",
                "--rateguard.excluded-paths=/open/**")) {
            String key = "e-key-294";
            String unauthorized = get(secured, "/api/orders/list", key);
            assertThat(status(unauthorized)).as("Security refuses: no login").isEqualTo(401);
            assertThat(unauthorized).doesNotContain("missing_api_key");
            int before = runs("report");
            String anonymous = get(secured, "/open/fail/404", null);
            assertThat(status(anonymous)).isEqualTo(401);
            assertThat(anonymous).contains("missing_api_key");
            assertThat(runs("report")).isEqualTo(before);
        }
    }

    /** Spellings through an excluded path still reach the protected route's check. */
    @Test
    void anExcludedPathIsNoWayIntoAProtectedRoute() throws Exception {
        int before = runs("report");
        for (String spelling : List.of("/actuator/../api/reports/daily", "/actuator/..;/api/reports/daily",
                "/actuator/%2e%2e/api/reports/daily", "/actuator;x=1/../api/reports/daily")) {
            assertThat(status(get(app, spelling, null))).as(spelling).isIn(400, 401, 404);
        }
        assertThat(runs("report")).isEqualTo(before);
    }
}
