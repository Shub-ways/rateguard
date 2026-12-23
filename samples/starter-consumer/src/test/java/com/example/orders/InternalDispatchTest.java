package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.spring.RateGuardClock;
import com.portfolio.ratelimiter.spring.RateLimitFilter;
import com.portfolio.ratelimiter.spring.identity.ClientIdentifier;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.error.ErrorPage;
import org.springframework.boot.web.error.ErrorPageRegistrar;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * Protected functionality that is reached from inside the application: an unprotected endpoint forwards to a
 * protected one, or dispatches to or includes it. What counts is how often the protected code runs, not only the
 * status. Each scenario uses its own client ("tenant"), so that one application serves them all.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InternalDispatchTest {

    private static final int LIMIT = 2;
    private static final AtomicInteger PROTECTED_CODE_RAN = new AtomicInteger();
    private static final AtomicInteger TEAPOT_PAGE_RAN = new AtomicInteger();

    private static class HandledBelow extends RuntimeException {
    }

    @Controller
    static class Endpoints {
        @GetMapping("/api/counted")
        @ResponseBody
        String counted() {
            PROTECTED_CODE_RAN.incrementAndGet();
            return "protected content";
        }

        @GetMapping("/api/deferred")
        @ResponseBody
        Callable<String> deferred() { // answered in a second, ASYNC dispatch of the same request
            return this::counted;
        }

        @GetMapping({"/open/forward", "/api/forward"})
        String forward() {
            return "forward:/api/counted";
        }

        @GetMapping("/open/nested")
        String nested() {
            return "forward:/open/forward";
        }

        @GetMapping("/open/nested-protected")
        String nestedProtected() {
            return "forward:/api/forward";
        }

        @GetMapping("/open/forward-open")
        String forwardToUnprotected() {
            return "forward:/about";
        }

        @GetMapping("/open/view")
        String view() {
            return "forward:/WEB-INF/views/page";
        }

        @GetMapping("/open/exception")
        String exception() {
            throw new HandledBelow();
        }

        @ExceptionHandler(HandledBelow.class)
        String handle() {
            return "forward:/api/counted";
        }

        @GetMapping({"/open/error/{status}", "/api/error/{status}"})
        void error(@org.springframework.web.bind.annotation.PathVariable("status") int status, HttpServletResponse response)
                throws IOException {
            response.sendError(status);
        }

        /** The error page for 418, on a protected path: checked like the endpoint it is (since 1.1.0). */
        @GetMapping("/api/teapot")
        @ResponseBody
        String teapot() {
            TEAPOT_PAGE_RAN.incrementAndGet();
            return "teapot page";
        }

        /** The error page for 410 forwards to protected functionality. */
        @GetMapping("/open/gone")
        String gone() {
            return "forward:/api/counted";
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Servlets {
        @Bean
        ServletRegistrationBean<HttpServlet> dispatching() {
            HttpServlet servlet = new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response)
                        throws ServletException, IOException {
                    switch (request.getPathInfo()) {
                        case "/forward" -> request.getRequestDispatcher("/api/counted").forward(request, response);
                        case "/async" -> {
                            AsyncContext async = request.startAsync();
                            async.dispatch("/api/counted");
                        }
                        case "/include" -> {
                            response.getWriter().write("page ");
                            request.getRequestDispatcher("/api/part").include(request, response);
                        }
                        case "/include-twice" -> {
                            response.getWriter().write("page ");
                            request.getRequestDispatcher("/api/part").include(request, response);
                            request.getRequestDispatcher("/api/part").include(request, response);
                        }
                        case "/include-then-forward" -> {
                            request.getRequestDispatcher("/api/part").include(request, response);
                            request.getRequestDispatcher("/api/counted").forward(request, response);
                        }
                        default -> response.sendError(404);
                    }
                }
            };
            ServletRegistrationBean<HttpServlet> registration = new ServletRegistrationBean<>(servlet, "/servlet/*");
            registration.setAsyncSupported(true);
            return registration;
        }

        /** A fragment for includes, which must write like the page around it. */
        @Bean
        ServletRegistrationBean<HttpServlet> part() {
            return new ServletRegistrationBean<>(new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    PROTECTED_CODE_RAN.incrementAndGet();
                    response.getWriter().write("protected content");
                }
            }, "/api/part");
        }

        /** Like a JSP: only reachable by a forward. */
        @Bean
        ServletRegistrationBean<HttpServlet> view() {
            return new ServletRegistrationBean<>(new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    response.getWriter().write("view");
                }
            }, "/WEB-INF/views/*");
        }

        @Bean
        ErrorPageRegistrar errorPages() {
            return registry -> registry.addErrorPages(new ErrorPage(HttpStatus.I_AM_A_TEAPOT, "/api/teapot"),
                    new ErrorPage(HttpStatus.GONE, "/open/gone"));
        }
    }

    /** Two filters of the application's own, instead of RateGuard's registration. */
    @Configuration(proxyBeanMethods = false)
    static class RegisteredTwice {
        private static FilterRegistrationBean<RateLimitFilter> registration(String name, RateLimiter limiter,
                                                                            ClientIdentifier identifier) {
            FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(new RateLimitFilter(limiter,
                    identifier, List.of("/api/**"), List.of(), "X", new SimpleMeterRegistry()));
            registration.setName(name);
            return registration;
        }

        @Bean
        FilterRegistrationBean<RateLimitFilter> one(RateLimiter limiter, ClientIdentifier identifier) {
            return registration("one", limiter, identifier);
        }

        @Bean
        FilterRegistrationBean<RateLimitFilter> two(RateLimiter limiter, ClientIdentifier identifier) {
            return registration("two", limiter, identifier);
        }
    }

    private Map<String, Orders> apps;

    @BeforeAll
    void start() {
        String[] settings = {"--rateguard.limit=" + LIMIT, "--spring.profiles.active=per-tenant"};
        apps = Map.of("once", Orders.start(List.of(StoppedClock.class, Endpoints.class, Servlets.class), settings),
                "twice", Orders.start(List.of(StoppedClock.class, Endpoints.class, Servlets.class, RegisteredTwice.class), settings));
    }

    /** Every window would otherwise be a real clock minute, and a test crossing one would get a fresh quota. */
    @Test
    void rateGuardReadsTheStoppedClock() {
        for (Orders app : apps.values()) {
            assertThat(app.context().getBean(RateGuardClock.class).clock().instant()).isEqualTo(StoppedClock.NOW);
        }
    }

    @AfterAll
    void stop() {
        apps.values().forEach(Orders::close);
    }

    private static int remaining(Orders app, String tenant) throws Exception {
        return Integer.parseInt(app.get("/api/orders", "X-Tenant", tenant).headers().firstValue("X-RateLimit-Remaining")
                .orElseThrow());
    }

    private static int nextTenant;

    private static String newTenant() {
        return "t" + nextTenant++;
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/counted", "/api/deferred", "/api/forward", "/open/forward", "/open/nested",
            "/open/nested-protected", "/open/exception", "/servlet/forward", "/servlet/async"})
    void theProtectedCodeRunsOnlyAsOftenAsTheLimitAllows(String path) throws Exception {
        for (Map.Entry<String, Orders> app : apps.entrySet()) {
            String tenant = newTenant();
            int before = PROTECTED_CODE_RAN.get();
            List<Integer> statuses = app.getValue().statuses(5, path, "X-Tenant", tenant);
            int ran = PROTECTED_CODE_RAN.get() - before;
            System.out.printf("EVIDENCE-DISPATCH %s, filter registered %s: protected code ran %d times, %s%n", path,
                    app.getKey(), ran, statuses);
            assertThat(ran).as("protected code ran").isEqualTo(LIMIT);
            assertThat(statuses).containsExactly(200, 200, 429, 429, 429);
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"/api/counted", "/api/deferred", "/api/forward", "/open/forward", "/open/nested",
            "/open/nested-protected", "/open/exception", "/servlet/forward", "/servlet/async", "/servlet/include",
            "/servlet/include-twice", "/servlet/include-then-forward", "/api/error/500", "/api/error/418"})
    void oneRequestIsChargedExactlyOnce(String path) throws Exception {
        for (Map.Entry<String, Orders> app : apps.entrySet()) {
            String tenant = newTenant();
            app.getValue().get(path, "X-Tenant", tenant);
            assertThat(remaining(app.getValue(), tenant)).as("left after this and one more request, filter registered "
                    + app.getKey()).isEqualTo(LIMIT - 2);
        }
    }

    /** An include can't change the status of the surrounding page; the protected part is left out. */
    @ParameterizedTest(name = "{0}: {1} per request")
    @CsvSource({"/servlet/include, 1", "/servlet/include-twice, 2"})
    void includedProtectedContentIsLeftOutOverTheLimit(String path, int perRequest) throws Exception {
        for (Orders app : apps.values()) {
            String tenant = newTenant();
            int before = PROTECTED_CODE_RAN.get();
            List<String> bodies = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                HttpResponse<String> page = app.get(path, "X-Tenant", tenant);
                assertThat(page.statusCode()).isEqualTo(200);
                bodies.add(page.body());
            }
            assertThat(PROTECTED_CODE_RAN.get() - before).isEqualTo(LIMIT * perRequest);
            assertThat(bodies.get(1)).contains("protected content");
            assertThat(bodies.subList(2, 5)).containsOnly("page ");
        }
    }

    @Test
    void aRefusedIncludeCannotBeFollowedByAForward() throws Exception {
        for (Orders app : apps.values()) {
            String tenant = newTenant();
            app.statuses(LIMIT, "/api/orders", "X-Tenant", tenant);
            int before = PROTECTED_CODE_RAN.get();
            assertThat(app.get("/servlet/include-then-forward", "X-Tenant", tenant).statusCode()).isEqualTo(429);
            assertThat(PROTECTED_CODE_RAN.get()).isEqualTo(before);
        }
    }

    @Test
    void aRequestRefusedInSeveralDispatchesIsOneRejection() throws Exception {
        Orders app = apps.get("once");
        String tenant = newTenant();
        app.statuses(LIMIT, "/api/orders", "X-Tenant", tenant);
        Counter rejected = app.context().getBean(MeterRegistry.class).get("rateguard.requests").tag("outcome", "rejected")
                .counter();
        double before = rejected.count();
        app.get("/servlet/include-then-forward", "X-Tenant", tenant);
        assertThat(rejected.count() - before).isEqualTo(1);
    }

    @Test
    void aForwardToAProtectedEndpointNeedsAnIdentifiedClientToo() throws Exception {
        for (Orders app : apps.values()) {
            int before = PROTECTED_CODE_RAN.get();
            HttpResponse<String> response = app.get("/open/forward");
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(PROTECTED_CODE_RAN.get()).isEqualTo(before);
        }
    }

    @Test
    void unprotectedForwardsAndErrorDispatchesAreNotCounted() throws Exception {
        for (Orders app : apps.values()) {
            String tenant = newTenant();
            assertThat(app.statuses(5, "/open/forward-open", "X-Tenant", tenant)).containsOnly(200);
            assertThat(app.statuses(5, "/open/error/500", "X-Tenant", tenant)).containsOnly(500);
            assertThat(app.statuses(5, "/no-such-page", "X-Tenant", tenant)).as("Spring Boot's error page")
                    .containsOnly(404);
            assertThat(remaining(app, tenant)).isEqualTo(LIMIT - 1);
        }
    }

    /** An error page of the application's own on a protected path is checked like the endpoint it is. */
    @Test
    void anErrorPageOnAProtectedPathIsLimited() throws Exception {
        for (Orders app : apps.values()) {
            int before = TEAPOT_PAGE_RAN.get();
            HttpResponse<String> anonymous = app.get("/open/error/418");
            assertThat(anonymous.statusCode()).as("needs an identified client").isEqualTo(401);
            assertThat(TEAPOT_PAGE_RAN.get()).isEqualTo(before);
            String tenant = newTenant();
            assertThat(app.get("/open/error/418", "X-Tenant", tenant).body()).isEqualTo("teapot page");
            assertThat(app.statuses(4, "/open/error/418", "X-Tenant", tenant)).containsExactly(418, 429, 429, 429);
            assertThat(TEAPOT_PAGE_RAN.get() - before).as("the error page ran").isEqualTo(LIMIT);
        }
    }

    @Test
    void anErrorPageThatForwardsToProtectedFunctionalityIsLimited() throws Exception {
        for (Orders app : apps.values()) {
            String tenant = newTenant();
            int before = PROTECTED_CODE_RAN.get();
            app.statuses(5, "/open/error/410", "X-Tenant", tenant);
            assertThat(PROTECTED_CODE_RAN.get() - before).isEqualTo(LIMIT);
        }
    }

    /** With everything protected except /open, the view behind an excluded endpoint isn't a request of its own. */
    @Test
    void viewsOfExcludedEndpointsAreNotCounted() throws Exception {
        try (Orders app = Orders.start(List.of(StoppedClock.class, Endpoints.class, Servlets.class), "--rateguard.limit=" + LIMIT,
                "--spring.profiles.active=per-tenant", "--rateguard.protected-paths=/**",
                "--rateguard.excluded-paths=/open/**")) {
            assertThat(app.get("/open/view", "X-Tenant", "v").body()).isEqualTo("view");
            assertThat(app.statuses(5, "/open/view", "X-Tenant", "v")).containsOnly(200);
            assertThat(app.statuses(3, "/open/forward", "X-Tenant", "v")).containsExactly(200, 200, 429);
            assertThat(app.statuses(1, "/WEB-INF/views/page", "X-Tenant", "v")).as("asked for directly").containsOnly(404);
        }
    }
}
