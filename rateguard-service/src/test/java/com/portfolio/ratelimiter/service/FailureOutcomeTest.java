package com.portfolio.ratelimiter.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.core.RateLimitResult;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.core.RateLimiterUnavailableException;
import com.portfolio.ratelimiter.core.TokenBucketRateLimiter;
import com.portfolio.ratelimiter.service.config.RateGuardProperties.FailureMode;
import com.portfolio.ratelimiter.service.identity.IpClientIdentifier;
import com.portfolio.ratelimiter.service.web.RateLimitFilter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Which answer and which metric each way of deciding a request produces, and that none of them mix. */
class FailureOutcomeTest {

    private static final RateLimiter DOWN = key -> {
        throw new RateLimiterUnavailableException("down");
    };

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicInteger reachedEndpoint = new AtomicInteger();

    private RateLimitFilter filter(RateLimiter limiter, FailureMode mode, RateLimiter fallback) {
        return new RateLimitFilter(limiter, new IpClientIdentifier(), List.of("/**"), List.of(), "FIXED_WINDOW",
                meters, mode, Duration.ofSeconds(5), "", fallback);
    }

    private MockHttpServletResponse request(RateLimitFilter filter, String ip) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api");
        request.setRemoteAddr(ip);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (rq, rs) -> reachedEndpoint.incrementAndGet());
        return response;
    }

    /** The outcomes counted so far, without those that are still zero. */
    private Map<String, Integer> outcomes() {
        Map<String, Integer> counted = new TreeMap<>();
        for (Counter counter : meters.find(RateLimitFilter.METRIC_REQUESTS).counters()) {
            assertThat(counter.getId().getTags()).extracting("key").containsExactly("algorithm", "outcome");
            if (counter.count() > 0) {
                counted.put(counter.getId().getTag("outcome"), (int) counter.count());
            }
        }
        return counted;
    }

    @Test
    void redisDecisionsCountAsAllowedOrRejectedInEveryMode() throws Exception {
        for (FailureMode mode : FailureMode.values()) {
            request(filter(key -> RateLimitResult.allow(5, 4), mode, DOWN), "10.0.0.1");
            request(filter(key -> RateLimitResult.reject(5, Duration.ofSeconds(1)), mode, DOWN), "10.0.0.1");
        }
        assertThat(outcomes()).isEqualTo(Map.of("allowed", 3, "rejected", 3));
    }

    @Test
    void failOpenPassesAndCountsOnlyAsFailOpen() throws Exception {
        assertThat(request(filter(DOWN, FailureMode.FAIL_OPEN, null), "10.0.0.1").getStatus()).isEqualTo(200);
        assertThat(outcomes()).isEqualTo(Map.of("fail_open", 1));
        assertThat(reachedEndpoint).hasValue(1);
    }

    @Test
    void failClosedRefusesAndCountsOnlyAsFailClosed() throws Exception {
        assertThat(request(filter(DOWN, FailureMode.FAIL_CLOSED, null), "10.0.0.1").getStatus()).isEqualTo(503);
        assertThat(outcomes()).isEqualTo(Map.of("fail_closed", 1));
        assertThat(reachedEndpoint).hasValue(0);
    }

    @Test
    void localDecisionsHaveTheirOwnOutcomes() throws Exception {
        RateLimitFilter filter = filter(DOWN, FailureMode.LOCAL_FALLBACK,
                new TokenBucketRateLimiter(1, 1, Duration.ofDays(1), Clock.systemUTC(), 10));
        assertThat(request(filter, "10.0.0.1").getStatus()).isEqualTo(200);
        assertThat(request(filter, "10.0.0.1").getStatus()).isEqualTo(429);
        assertThat(outcomes()).isEqualTo(Map.of("local_allowed", 1, "local_rejected", 1));
    }

    @Test
    void clientsBeyondTheFallbackCapacityAreRefusedUnderConcurrencyNeverLetThrough() throws Exception {
        RateLimitFilter filter = filter(DOWN, FailureMode.LOCAL_FALLBACK,
                new TokenBucketRateLimiter(5, 1, Duration.ofDays(1), Clock.systemUTC(), 10));
        CyclicBarrier start = new CyclicBarrier(64);
        Map<Integer, Integer> statuses = new TreeMap<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(64)) {
            List<Future<List<Integer>>> results = new ArrayList<>();
            for (int t = 0; t < 64; t++) {
                int thread = t;
                results.add(threads.submit(() -> {
                    start.await();
                    List<Integer> seen = new ArrayList<>();
                    for (int i = 0; i < 20; i++) {
                        MockHttpServletResponse r = request(filter, "10.0." + thread + "." + i);
                        seen.add(r.getStatus());
                        if (r.getStatus() == 503) {
                            assertThat(r.getHeader("Retry-After")).isEqualTo("5");
                            assertThat(r.getContentAsString()).contains("rate_limiter_unavailable");
                            assertThat(r.getHeader(RateLimitFilter.ENFORCEMENT_HEADER)).isNull();
                        }
                    }
                    return seen;
                }));
            }
            for (Future<List<Integer>> result : results) {
                result.get().forEach(status -> statuses.merge(status, 1, Integer::sum));
            }
        }
        assertThat(statuses).isEqualTo(Map.of(200, 10, 503, 1_270));
        assertThat(reachedEndpoint).as("only the 10 clients that have a bucket").hasValue(10);
        assertThat(outcomes()).isEqualTo(Map.of("local_allowed", 10, "fail_closed", 1_270));
    }
}
