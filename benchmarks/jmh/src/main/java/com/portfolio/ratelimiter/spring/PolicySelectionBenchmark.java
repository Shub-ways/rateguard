package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.core.Algorithm;
import com.portfolio.ratelimiter.core.RateLimitPolicy;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.http.server.PathContainer;

/**
 * What choosing the policy costs per request, without any limiter. {@code selectBothReadings} parses both readings
 * of the URL and selects a policy for each, as the filter did at first; {@code applicable} is what the filter does
 * now ({@link RateGuardPolicies#applicable}): if both readings are the same plain text, as here, it selects once.
 * In the package of the starter, because {@link RateGuardPolicies} is internal to it.
 *
 * <p>{@code policies} named policies with two patterns each ({@code /api/v1/r<i>/**} and
 * {@code /api/v2/r<i>/items/{id}}), plus the default policy for {@code /api/**} and the exclusion
 * {@code /actuator/**}. {@code target}: FIRST matches the first policy, LAST the last one, DEFAULT none of the
 * named ones, UNPROTECTED no policy at all, so the whole list is scanned.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(value = 2, jvmArgsAppend = {"-Xms1g", "-Xmx1g"})
public class PolicySelectionBenchmark {

    @Param({"0", "8", "64"})
    int policies;

    @Param({"FIRST", "LAST", "DEFAULT", "UNPROTECTED"})
    String target;

    private RateGuardPolicies built;
    private String sent;
    private String resolved;

    @Setup
    public void setUp() {
        Map<String, String> settings = new HashMap<>();
        settings.put("rateguard.protected-paths", "/api/**");
        settings.put("rateguard.client-identification.mode", "IP");
        for (int i = 0; i < policies; i++) {
            settings.put("rateguard.policies[" + i + "].name", "p" + i);
            settings.put("rateguard.policies[" + i + "].paths", "/api/v1/r" + i + "/**,/api/v2/r" + i + "/items/{id}");
            settings.put("rateguard.policies[" + i + "].limit", "10");
        }
        RateGuardProperties properties = new Binder(new MapConfigurationPropertySource(settings))
                .bind("rateguard", RateGuardProperties.class).get();
        Clock clock = Clock.systemUTC();
        built = RateGuardPolicies.of(properties, Algorithm.FIXED_WINDOW.inMemory(new RateLimitPolicy(5,
                        Duration.ofMinutes(1)), clock), null, (policy, group, algorithm, quota) -> algorithm.inMemory(quota, clock),
                clock, null);
        int last = Math.max(0, policies - 1);
        sent = switch (target) {
            case "FIRST" -> "/api/v1/r0/orders/42";
            case "LAST" -> "/api/v2/r" + last + "/items/42";
            case "DEFAULT" -> "/api/v3/orders/42";
            default -> "/static/js/app.js";
        };
        resolved = sent;
        String expected = switch (target) {
            case "FIRST", "LAST" -> policies == 0 ? "default" : target.equals("FIRST") ? "p0" : "p" + last;
            case "DEFAULT" -> "default";
            default -> null;
        };
        RateGuardPolicies.Policy selected = built.select(PathContainer.parsePath(sent));
        if (!java.util.Objects.equals(expected, selected == null ? null : selected.name())) {
            throw new IllegalStateException("selected " + (selected == null ? null : selected.name()) + " for " + sent);
        }
    }

    @Benchmark
    public void selectBothReadings(Blackhole blackhole) {
        blackhole.consume(built.select(PathContainer.parsePath(sent)));
        blackhole.consume(built.select(PathContainer.parsePath(resolved)));
    }

    @Benchmark
    public Object applicable() {
        return built.applicable(sent, resolved);
    }
}
