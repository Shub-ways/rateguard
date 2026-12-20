package com.portfolio.ratelimiter.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.spring.identity.ClientIdentification;
import com.portfolio.ratelimiter.spring.identity.ClientIdentifier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The filter together with others in a real Tomcat with Spring Security: its position, and being registered twice. */
class FilterChainTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @RestController
    static class Endpoint {
        @GetMapping("/api/x")
        String x(Principal user) {
            return "hello " + user.getName();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(Endpoint.class)
    static class App {
        @Bean
        UserDetailsService users() {
            return new InMemoryUserDetailsManager(User.withUsername("ann").password("{noop}pw").build(),
                    User.withUsername("bob").password("{noop}pw").build());
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Secured {
        @Bean
        SecurityFilterChain chain(HttpSecurity http) {
            return http.authorizeHttpRequests(r -> r.anyRequest().authenticated()).httpBasic(Customizer.withDefaults()).build();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class PerUser {
        @Bean
        ClientIdentifier perUser() {
            return request -> request.getUserPrincipal() == null
                    ? new ClientIdentification.Unidentified("no_user", "Log in first.")
                    : new ClientIdentification.Identified("user:" + request.getUserPrincipal().getName());
        }
    }

    private static ConfigurableApplicationContext start(Class<?>[] more, String... extra) {
        Class<?>[] sources = new Class<?>[more.length + 1];
        sources[0] = App.class;
        System.arraycopy(more, 0, sources, 1, more.length);
        List<String> args = new ArrayList<>(List.of("--server.port=0", "--rateguard.protected-paths=/api/**",
                "--rateguard.limit=3", "--rateguard.window=24h", "--rateguard.client-identification.mode=IP"));
        args.addAll(List.of(extra));
        return new SpringApplicationBuilder(sources).run(args.toArray(String[]::new));
    }

    private static HttpResponse<String> get(ConfigurableApplicationContext app, String user, String password) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(
                "http://localhost:" + app.getEnvironment().getProperty("local.server.port") + "/api/x"));
        if (user != null) {
            request.header("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8)));
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static List<Integer> statuses(ConfigurableApplicationContext app, String user, String password, int n)
            throws Exception {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            statuses.add(get(app, user, password).statusCode());
        }
        return statuses;
    }

    @Test
    void byDefaultRequestsThatSecurityWouldRefuseAreLimitedToo() throws Exception {
        try (var app = start(new Class<?>[] {Secured.class})) {
            assertThat(statuses(app, "ann", "guess", 5)).as("password guessing").containsExactly(401, 401, 401, 429, 429);
            assertThat(get(app, "ann", "pw").statusCode()).as("same client address").isEqualTo(429);
        }
    }

    @Test
    void afterSecurityTheQuotaIsPerUserAndRefusedRequestsAreNotCounted() throws Exception {
        try (var app = start(new Class<?>[] {Secured.class, PerUser.class}, "--rateguard.filter-order=0")) {
            assertThat(statuses(app, "ann", "guess", 5)).containsOnly(401);
            assertThat(get(app, "ann", "pw").body()).isEqualTo("hello ann");
            assertThat(statuses(app, "ann", "pw", 3)).containsExactly(200, 200, 429);
            assertThat(statuses(app, "bob", "pw", 4)).containsExactly(200, 200, 200, 429);
        }
    }

    /** The mistake is visible at once: nobody gets in, instead of everybody being let through. */
    @Test
    void aUserBasedIdentifierBeforeSecurityRefusesEverybody() throws Exception {
        try (var app = start(new Class<?>[] {Secured.class, PerUser.class})) {
            HttpResponse<String> response = get(app, "ann", "pw");
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(response.body()).contains("no_user");
        }
    }

    private static RateLimitFilter second(RateLimiter limiter, ClientIdentifier identifier) {
        return new RateLimitFilter(limiter, identifier, List.of("/**"), List.of(), "X", new SimpleMeterRegistry());
    }

    /** Registered by Spring Boot as a servlet filter because it is a bean, and added to the security chain as well. */
    @Configuration(proxyBeanMethods = false)
    static class InBothChains {
        @Bean
        RateLimitFilter mine(RateLimiter limiter, ClientIdentifier identifier) {
            return second(limiter, identifier);
        }

        @Bean
        SecurityFilterChain chain(HttpSecurity http, RateLimitFilter mine) {
            return http.authorizeHttpRequests(r -> r.anyRequest().authenticated()).httpBasic(Customizer.withDefaults())
                    .addFilterBefore(mine, AuthorizationFilter.class).build();
        }
    }

    /** Two separate filters, under different names, on the same quota. */
    @Configuration(proxyBeanMethods = false)
    static class TwoRegistrations {
        @Bean
        FilterRegistrationBean<RateLimitFilter> first(RateLimiter limiter, ClientIdentifier identifier) {
            FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(second(limiter, identifier));
            registration.setName("first");
            return registration;
        }

        @Bean
        FilterRegistrationBean<RateLimitFilter> other(RateLimiter limiter, ClientIdentifier identifier) {
            FilterRegistrationBean<RateLimitFilter> registration = new FilterRegistrationBean<>(second(limiter, identifier));
            registration.setName("other");
            return registration;
        }
    }

    @Test
    void aRequestPassingSeveralRegistrationsIsCountedOnce() throws Exception {
        for (Class<?>[] config : new Class<?>[][] {{InBothChains.class}, {Secured.class, TwoRegistrations.class}}) {
            try (var app = start(config)) {
                assertThat(statuses(app, "ann", "pw", 4)).as(config[config.length - 1].getSimpleName())
                        .containsExactly(200, 200, 200, 429);
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class QuotingIdentifier {
        @Bean
        ClientIdentifier quoting() {
            return request -> new ClientIdentification.Unidentified("bad\"code", "Unknown \"tenant\" \\ <b>\n\u00e9</b>");
        }
    }

    @Test
    void messagesOfACustomIdentifierCannotBreakTheJsonAnswer() throws Exception {
        try (var app = start(new Class<?>[] {QuotingIdentifier.class})) {
            HttpResponse<String> response = get(app, null, null);
            JsonNode json = JsonMapper.shared().readTree(response.body());
            assertThat(json.get("error").asString()).isEqualTo("bad\"code");
            assertThat(json.get("message").asString()).isEqualTo("Unknown \"tenant\" \\ <b>\n\u00e9</b>");
            assertThat(response.body()).doesNotContain("<b>");
        }
    }
}
