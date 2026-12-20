package com.portfolio.ratelimiter.spring;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.ManagementWebSecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.WebMvcProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * No spelling of a URL may reach a protected endpoint without being counted.
 *
 * <p>Each URL is sent to two real Tomcats: one without RateGuard, which shows whether the URL reaches an
 * endpoint at all, and one with RateGuard whose quota is used up. Whatever reaches a protected endpoint on
 * the first must get 429 on the second. A 404 therefore never counts as protection, and the tests list URLs
 * that must reach the endpoint, so that they can't pass by testing nothing.
 */
class PathBypassTest {

    /** {@code PATH} is replaced by the rest of the endpoint's path. */
    private static final List<String> SPELLINGS = List.of(
            "/api/PATH", "//api/PATH", "///api/PATH", "/api//PATH", "/./api/PATH", "/api/./PATH",
            "/x/../api/PATH", "/x/%2e%2e/api/PATH", "/x/.%2E/api/PATH", "/x;/../api/PATH", "/x/..;/api/PATH",
            "/;a/api/PATH", "/;/api/PATH", "/api;a=b/PATH", "/api;/PATH", "/%61pi/PATH", "/a%70%69/PATH",
            "/%2561pi/PATH", "/api%2FPATH", "/%2Fapi/PATH", "/api%3B/PATH", "/api/PATH;v=1", "/api/PATH?x=/public",
            "/public/../api/PATH", "/public/..;/api/PATH", "/public/%2e%2e/api/PATH", "/public;/../api/PATH",
            "/api/../api/PATH", "/api/../public/PATH", "http://localhost/x/../api/PATH", "http://localhost//api/PATH");

    @RestController
    static class Endpoints {
        @GetMapping({"/api/v1/x", "/api/{a}/{b}/{c}", "/api/{a}/{b}/{c}/{d}"})
        String mvc() {
            return "REACHED PROTECTED";
        }

        @GetMapping({"/public/v1/x", "/other"})
        String open() {
            return "REACHED OPEN";
        }

        @GetMapping("/api/item/{name}")
        String item() {
            return "REACHED PROTECTED";
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class,
            ManagementWebSecurityAutoConfiguration.class})
    @Import(Endpoints.class)
    static class App {
        @Bean
        ServletRegistrationBean<HttpServlet> plainServlets() {
            return new ServletRegistrationBean<>(new HttpServlet() {
                @Override
                protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                    // *.do is served everywhere; only what is below /api is protected.
                    response.getWriter().write(request.getServletPath().startsWith("/api/")
                            ? "REACHED PROTECTED" : "REACHED OPEN");
                }
            }, "/api/legacy/*", "/api/exact", "*.do");
        }
    }

    private static ConfigurableApplicationContext start(boolean protectedApp, String... extra) {
        List<String> args = new ArrayList<>(List.of("--server.port=0", "--rateguard.enabled=" + protectedApp,
                "--rateguard.limit=1", "--rateguard.window=24h", "--rateguard.client-identification.mode=IP",
                "--rateguard.protected-paths=/api/**,/mvc/api/**", "--rateguard.excluded-paths=/public/**,/api/item/free",
                "--management.health.redis.enabled=false"));
        args.addAll(List.of(extra));
        return new SpringApplicationBuilder(App.class).run(args.toArray(String[]::new));
    }

    private static int port(ConfigurableApplicationContext context) {
        return Integer.parseInt(context.getEnvironment().getProperty("local.server.port"));
    }

    /** The URL exactly as written; HTTP clients would tidy it up. */
    private static String get(ConfigurableApplicationContext app, String target) throws IOException {
        try (Socket socket = new Socket("localhost", port(app))) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("GET " + target + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            String reply = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return reply.substring(9, 12) + (reply.contains("REACHED PROTECTED") ? " protected"
                    : reply.contains("REACHED OPEN") ? " open" : "");
        }
    }

    /** Spring Boot 4.2 no longer has the Ant path matcher; the starter is tested with it too. */
    static Stream<Arguments> setups() {
        boolean hasAnt = Arrays.stream(WebMvcProperties.MatchingStrategy.values())
                .anyMatch(strategy -> strategy.name().equals("ANT_PATH_MATCHER"));
        return Stream.of(Arguments.of("", "path_pattern_parser", "/"), Arguments.of("/app", "path_pattern_parser", "/"),
                        Arguments.of("", "ant_path_matcher", "/"), Arguments.of("", "path_pattern_parser", "/mvc"),
                        Arguments.of("/app", "ant_path_matcher", "/mvc"))
                .filter(setup -> hasAnt || !setup.get()[1].equals("ant_path_matcher"));
    }

    @ParameterizedTest(name = "context path ''{0}'', {1}, DispatcherServlet at {2}")
    @MethodSource("setups")
    void everySpellingThatReachesAProtectedEndpointIsLimited(String contextPath, String matching, String dispatcher)
            throws Exception {
        String[] settings = {"--server.servlet.context-path=" + contextPath,
                "--spring.mvc.pathmatch.matching-strategy=" + matching, "--spring.mvc.servlet.path=" + dispatcher};
        try (var open = start(false, settings); var limited = start(true, settings)) {
            assertThat(get(limited, contextPath + "/api/exact")).as("uses up the quota").isEqualTo("200 protected");

            Map<String, String> bypasses = new TreeMap<>();
            List<String> reached = new ArrayList<>();
            List<String> targets = new ArrayList<>();
            String mvc = dispatcher.equals("/") ? "" : dispatcher;
            for (String spelling : SPELLINGS) {
                for (String path : List.of("v1/x", "legacy/x", "exact", "file.do")) {
                    String url = spelling.replace("PATH", path);
                    String prefix = contextPath + (path.equals("v1/x") ? mvc : "");
                    targets.add(url.startsWith("http://localhost")
                            ? "http://localhost" + prefix + url.substring("http://localhost".length()) : prefix + url);
                }
            }
            if (!contextPath.isEmpty()) {
                targets.addAll(List.of("/%61pp/api/legacy/x", "//app/api/legacy/x", "/x/../app/api/legacy/x",
                        "/app;v=1/api/legacy/x", "/app;v=1//api/legacy/x", "/app/../app/api/legacy/x"));
            }
            for (String target : targets) {
                if (get(open, target).equals("200 protected")) {
                    reached.add(target);
                    String answer = get(limited, target);
                    if (!answer.equals("429")) {
                        bypasses.put(target, answer);
                    }
                }
            }
            System.out.printf("EVIDENCE context '%s', %s, dispatcher %s: %d of %d URLs reached a protected endpoint, "
                    + "%d not limited%n", contextPath, matching, dispatcher, reached.size(), targets.size(), bypasses.size());
            assertThat(reached).contains(contextPath + mvc + "/api/v1/x", contextPath + "//api/legacy/x",
                    contextPath + "/x/../api/legacy/x", contextPath + "/x/%2e%2e/api/exact", contextPath + "/;a/api/file.do",
                    contextPath + "/%61pi/legacy/x", contextPath + "/public/..;/api/legacy/x");
            assertThat(bypasses).as("reached a protected endpoint without being limited").isEmpty();
        }
    }

    @Test
    void pathsThatAreNotProtectedStayUnlimited() throws Exception {
        try (var limited = start(true)) {
            assertThat(get(limited, "/api/v1/x")).isEqualTo("200 protected");
            assertThat(get(limited, "/api/v1/x")).isEqualTo("429");
            for (String target : List.of("/public/v1/x", "/other", "/api/item/free")) {
                assertThat(get(limited, target)).as(target).startsWith("200");
            }
        }
    }

    /** ";" written as %3B is part of the name, so this is another item than the excluded one. */
    @Test
    void anExclusionCoversOnlyThePathItNames() throws Exception {
        try (var limited = start(true)) {
            assertThat(get(limited, "/api/item/a")).isEqualTo("200 protected");
            for (String target : List.of("/api/item/free%3Bpaid", "/api/item/free%253Bpaid", "/api/item/fre%2565",
                    "/x/../api/item/free%3Bpaid", "/x/../api/item/fre%2565")) {
                assertThat(get(limited, target)).as(target).isEqualTo("429");
            }
        }
    }
}
