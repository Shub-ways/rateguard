package com.portfolio.ratelimiter.playground;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.playground.CallResult.Header;
import com.portfolio.ratelimiter.playground.CallResult.Outcome;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RunReportTest {

    private static CallResult response(int status, int remaining, double started, double finished) {
        return new CallResult(1, Outcome.RESPONSE, status, List.of(new Header("x-ratelimit-limit", "2"),
                new Header("x-ratelimit-remaining", "" + remaining), new Header("x-rateguard-instance", "app-a")),
                "{}", started, finished);
    }

    private static CallResult failure(Outcome outcome) {
        return new CallResult(1, outcome, null, List.of(), null, 0, 1);
    }

    private static RunReport report(CallResult... results) {
        return RunReport.of("client-a", 1, 1, 10, List.of(results));
    }

    @Test
    void oneWindowIsNotARenewal() {
        RunReport r = report(response(200, 1, 0, 1), response(200, 0, 2, 3), response(429, 0, 4, 5));
        assertThat(r.quotaRenewedDuringRun()).isFalse();
        assertThat(r.statusCounts()).isEqualTo(Map.of(200, 2, 429, 1));
        assertThat(r.instances()).isEqualTo(Map.of("app-a", 3));
        assertThat(r.limit()).isEqualTo(2);
    }

    @Test
    void successAfterARejectionProvesARenewal() {
        assertThat(report(response(429, 0, 0, 1), response(200, 0, 2, 3)).quotaRenewedDuringRun()).isTrue();
    }

    @Test
    void growingRemainingProvesARenewal() {
        assertThat(report(response(200, 0, 0, 1), response(200, 1, 2, 3)).quotaRenewedDuringRun()).isTrue();
    }

    @Test
    void moreSuccessesThanTheLimitProveARenewal() {
        assertThat(report(response(200, 1, 0, 9), response(200, 0, 0, 9), response(200, 1, 0, 9))
                .quotaRenewedDuringRun()).isTrue();
    }

    @Test
    void overlappingRequestsFinishingOutOfOrderProveNothing() {
        assertThat(report(response(429, 0, 0, 5), response(200, 1, 1, 6), response(200, 0, 2, 4))
                .quotaRenewedDuringRun()).isFalse();
    }

    @Test
    void failuresAreCountedWithoutInventingStatuses() {
        RunReport r = report(failure(Outcome.TIMEOUT), failure(Outcome.CONNECTION_LOST),
                failure(Outcome.CONNECTION_FAILED), failure(Outcome.NOT_SENT));
        assertThat(r.statusCounts()).isEmpty();
        assertThat(r.failures()).hasSize(4);
        assertThat(r.maybeConsumed()).as("only timeout and lost connection").isEqualTo(2);
        assertThat(r.limit()).isNull();
    }
}
