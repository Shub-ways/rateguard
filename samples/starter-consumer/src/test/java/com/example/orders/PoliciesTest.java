package com.example.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Route policies and client groups, set up in application settings only: the export is limited to 1 request a
 * day for everybody and 3 for the premium group; the other order endpoints keep 3 per minute.
 */
class PoliciesTest {

    static final List<String> SETTINGS = List.of("--rateguard.client-identification.mode=API_KEY",
            "--rateguard.client-identification.api-keys=free-1,free-2,free-3,free-4,free-5,free-6,free-7",
            "--rateguard.client-identification.groups.premium.api-keys=premium-1,premium-2",
            "--rateguard.policies[0].name=export", "--rateguard.policies[0].paths=/api/orders/export",
            "--rateguard.policies[0].limit=1", "--rateguard.policies[0].window=24h",
            "--rateguard.policies[0].group-limits.premium.limit=3");

    /** A way into the export from an endpoint with the generous quota. */
    @Controller
    static class Forwarding {
        @GetMapping("/api/orders/latest-export")
        String forward() {
            return "forward:/api/orders/export";
        }
    }

    /** Further ways into the export, through a plain servlet. */
    @Configuration(proxyBeanMethods = false)
    static class Detours {
        @Bean
        ServletRegistrationBean<HttpServlet> dispatching() {
            HttpServlet servlet = new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response)
                        throws ServletException, IOException {
                    switch (request.getPathInfo()) {
                        case "/include" -> request.getRequestDispatcher("/api/orders/export").include(request, response);
                        case "/async" -> {
                            AsyncContext async = request.startAsync();
                            async.dispatch("/api/orders/export");
                        }
                        default -> request.getRequestDispatcher("/api/orders/export").forward(request, response);
                    }
                }
            };
            ServletRegistrationBean<HttpServlet> registration = new ServletRegistrationBean<>(servlet, "/api/orders/via/*");
            registration.setAsyncSupported(true);
            return registration;
        }
    }

    private static Orders start(String... more) {
        List<String> settings = new ArrayList<>(SETTINGS);
        settings.addAll(List.of(more));
        return Orders.start(List.of(StoppedClock.class, Forwarding.class, Detours.class), settings.toArray(String[]::new));
    }

    @Test
    void theExportHasItsOwnStricterQuotaAndPremiumKeysGetMore() throws Exception {
        try (Orders orders = start()) {
            assertThat(orders.statuses(2, "/api/orders/export", "X-API-Key", "free-1")).containsExactly(200, 429);
            assertThat(orders.statuses(4, "/api/orders", "X-API-Key", "free-1")).containsExactly(200, 200, 200, 429);
            assertThat(orders.statuses(4, "/api/orders/export", "X-API-Key", "premium-1"))
                    .containsExactly(200, 200, 200, 429);
            HttpResponse<String> premium = orders.get("/api/orders", "X-API-Key", "premium-1");
            assertThat(premium.headers().firstValue("X-RateLimit-Limit")).as("no premium quota there").hasValue("3");
            assertThat(orders.statuses(1, "/about")).containsExactly(200);
            System.out.printf("EVIDENCE Spring Boot %s, Java %s: policies export 1, premium 3, orders 3%n",
                    SpringBootVersion.getVersion(), Runtime.version());
        }
    }

    @Test
    void groupHeadersCookiesAndParametersAreIgnored() throws Exception {
        try (Orders orders = start()) {
            assertThat(orders.statuses(3, "/api/orders/export?group=premium", "X-API-Key", "free-2",
                    "X-Group", "premium", "X-RateGuard-Group", "premium", "Cookie", "group=premium"))
                    .containsExactly(200, 429, 429);
        }
    }

    @Test
    void noDetourRunsTheExportMoreOftenThanItsQuota() throws Exception {
        try (Orders orders = start()) {
            String[] keys = {"free-3", "free-4", "free-5", "free-6", "free-7"};
            String[] detours = {"/api/orders/latest-export", "/api/orders/via/forward", "/api/orders/via/include",
                    "/api/orders/via/async", "/api/orders/x/../export"};
            for (int i = 0; i < detours.length; i++) {
                List<String> bodies = new ArrayList<>();
                for (int n = 0; n < 3; n++) {
                    bodies.add(orders.get(detours[i], "X-API-Key", keys[i]).body());
                }
                long ran = bodies.stream().filter(body -> body.startsWith("id,total")).count();
                if (detours[i].contains("..")) {
                    // Spring MVC answers this spelling with 404, but RateGuard charges the export anyway.
                    assertThat(ran).as(detours[i] + " " + bodies).isLessThanOrEqualTo(1);
                } else {
                    assertThat(ran).as(detours[i] + " " + bodies).isEqualTo(1);
                }
                assertThat(bodies.subList(1, 3)).as(detours[i]).noneMatch(body -> body.startsWith("id,total"));
                assertThat(orders.statuses(1, "/api/orders/export", "X-API-Key", keys[i])).as(detours[i])
                        .containsExactly(429);
            }
        }
    }

    @Test
    void aPolicyThatCanNeverBeSelectedFailsStartup() {
        assertThatThrownBy(() -> start("--rateguard.policies[1].name=wider", "--rateguard.policies[1].paths=/api/orders/**",
                "--rateguard.policies[1].limit=100", "--rateguard.policies[2].name=narrow",
                "--rateguard.policies[2].paths=/api/orders/export/csv", "--rateguard.policies[2].limit=1").close())
                .hasStackTraceContaining("can never select policy narrow");
    }
}
