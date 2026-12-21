package com.portfolio.ratelimiter.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.core.Algorithm;
import com.portfolio.ratelimiter.core.RateLimitPolicy;
import com.portfolio.ratelimiter.spring.RateGuardPolicies.Policy;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.http.server.PathContainer;

/**
 * Choosing the policies for both readings of a URL. If both are the same plain text, the policy is selected once;
 * that must never give a different result than selecting it for each reading.
 */
class PolicySelectionTest {

    private static final RateGuardPolicies POLICIES = build();

    private static RateGuardPolicies build() {
        Map<String, String> settings = new HashMap<>();
        settings.put("rateguard.protected-paths", "/api/**");
        settings.put("rateguard.excluded-paths", "/api/search/health");
        settings.put("rateguard.client-identification.mode", "IP");
        String[][] policies = {{"search", "/api/search/**"}, {"admin", "/api/admin/**"}, {"reports", "/api/reports/{id}"}};
        for (int i = 0; i < policies.length; i++) {
            settings.put("rateguard.policies[" + i + "].name", policies[i][0]);
            settings.put("rateguard.policies[" + i + "].paths", policies[i][1]);
            settings.put("rateguard.policies[" + i + "].limit", "1");
        }
        RateGuardProperties properties = new Binder(new MapConfigurationPropertySource(settings))
                .bind("rateguard", RateGuardProperties.class).get();
        Clock clock = Clock.systemUTC();
        return RateGuardPolicies.of(properties, Algorithm.FIXED_WINDOW.inMemory(new RateLimitPolicy(5, Duration.ofMinutes(1)),
                clock), null, (policy, group, algorithm, quota) -> algorithm.inMemory(quota, clock), clock, null);
    }

    /** Selects for each reading, as the filter did before the shortcut. */
    private static List<Policy> selectingTwice(String sent, String resolved) {
        Policy bySent = POLICIES.select(PathContainer.parsePath(sent));
        Policy byResolved = POLICIES.select(PathContainer.parsePath(resolved, PathContainer.Options.create('/', false)));
        List<Policy> both = new ArrayList<>();
        for (Policy policy : POLICIES.all()) {
            if (policy == bySent || policy == byResolved) {
                both.add(policy);
            }
        }
        return both;
    }

    private static List<String> names(List<Policy> policies) {
        return policies.stream().map(Policy::name).toList();
    }

    /** The policies' names, or the exception, e.g. for an incomplete escape in the URL as sent. */
    private static String outcome(java.util.function.Supplier<List<Policy>> selection) {
        try {
            return names(selection.get()).toString();
        } catch (RuntimeException e) {
            return e.getClass().getName() + ": " + e.getMessage();
        }
    }

    @ParameterizedTest(name = "{0} | {1}: {2}")
    @CsvSource(delimiter = '|', value = {
            "/api/search/a | /api/search/a | true",
            "/api/x | /api/x | true",
            "/static/a.js | /static/a.js | true",
            "'' | '' | true",
            "/api/search/a | /api/admin/a | false",
            "/api/%61dmin/a | /api/%61dmin/a | false",
            "/api/search;v=1/a | /api/search;v=1/a | false",
            "/api/search/a | /api/search/a/ | false"})
    void onlyTheSamePlainTextIsSelectedOnce(String sent, String resolved, boolean once) {
        assertThat(RateGuardPolicies.sameReading(sent, resolved)).isEqualTo(once);
    }

    /** From a container that leaves "%" or ";" in the resolved path: the same text, but two different paths. */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "/api/%61dmin/users | admin,default",
            "/api/search;v=1/a | search,default",
            "/api/sea%72ch/a | search,default",
            "/api/search%2Fhealth | default",
            "/api/search/health;x | search"})
    void theSameTextWithEscapesOrPathParametersIsStillSelectedForEachReading(String path, String expected) {
        assertThat(names(POLICIES.applicable(path, path))).containsExactly(expected.split(","));
        assertThat(POLICIES.applicable(path, path)).isEqualTo(selectingTwice(path, path));
    }

    @Test
    void theShortcutSelectsTheSameAsSelectingTwice() {
        String[] segments = {"api", "search", "admin", "reports", "health", "x", "42", "", ".", "..", "%61dmin",
                "se%61rch", "search;v=1", ";a=1", "%2F", "%25", "%3B", "a%3Bb", "ä", "%C3%A4", "API", "admin;", "%"};
        Random random = new Random(5);
        List<String> paths = new ArrayList<>(List.of("", "/", "/api", "/api/", "/static/a.js"));
        for (int i = 0; i < 5_000; i++) {
            StringBuilder path = new StringBuilder();
            path.append(random.nextInt(10) == 0 ? "" : "/api");
            for (int n = random.nextInt(4); n >= 0; n--) {
                path.append('/').append(segments[random.nextInt(segments.length)]);
            }
            paths.add(path.toString());
        }
        int once = 0;
        for (int i = 0; i < paths.size(); i++) {
            String path = paths.get(i);
            assertThat(outcome(() -> POLICIES.applicable(path, path))).as(path)
                    .isEqualTo(outcome(() -> selectingTwice(path, path)));
            String other = paths.get(random.nextInt(paths.size()));
            assertThat(outcome(() -> POLICIES.applicable(path, other))).as(path + " | " + other)
                    .isEqualTo(outcome(() -> selectingTwice(path, other)));
            once += RateGuardPolicies.sameReading(path, path) ? 1 : 0;
        }
        assertThat(once).as("paths selected once").isBetween(1_000, paths.size() - 1_000);
    }
}
