package com.portfolio.ratelimiter.playground;

import com.portfolio.ratelimiter.playground.CallResult.Outcome;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One finished run. The summary only counts what is in {@code results}.
 *
 * @param statusCounts          real HTTP statuses received
 * @param failures              requests without a complete response, by reason
 * @param instances             responses per {@code X-RateGuard-Instance}
 * @param quotaRenewedDuringRun the responses prove that quota came back mid-run (window boundary or
 *                              refill), so more than {@code limit} successes can be correct
 * @param maybeConsumed         requests that got no response but may have used quota
 */
public record RunReport(String client, int identity, int requested, int concurrency, double durationMs,
                        Map<Integer, Integer> statusCounts, Map<Outcome, Integer> failures,
                        Map<String, Integer> instances, Long limit, boolean quotaRenewedDuringRun,
                        int maybeConsumed, List<CallResult> results) {

    static final String LIMIT = "X-RateLimit-Limit";
    static final String REMAINING = "X-RateLimit-Remaining";
    static final String INSTANCE = "X-RateGuard-Instance";

    static RunReport of(String client, int identity, int concurrency, double durationMs, List<CallResult> results) {
        Map<Integer, Integer> statuses = new TreeMap<>();
        Map<Outcome, Integer> failures = new TreeMap<>();
        Map<String, Integer> instances = new TreeMap<>();
        Long limit = null;
        int maybeConsumed = 0;
        for (CallResult r : results) {
            if (r.status() != null) {
                statuses.merge(r.status(), 1, Integer::sum);
            }
            if (r.outcome() != Outcome.RESPONSE) {
                failures.merge(r.outcome(), 1, Integer::sum);
            }
            if (r.outcome() == Outcome.TIMEOUT || r.outcome() == Outcome.CONNECTION_LOST) {
                maybeConsumed++;
            }
            if (r.header(INSTANCE) != null) {
                instances.merge(r.header(INSTANCE), 1, Integer::sum);
            }
            if (limit == null) {
                limit = r.numericHeader(LIMIT);
            }
        }
        return new RunReport(client, identity, results.size(), concurrency, durationMs, statuses, failures,
                instances, limit, quotaRenewed(results, limit), maybeConsumed, results);
    }

    /**
     * Within one window the quota never grows. It must have been renewed if more than {@code limit}
     * requests were accepted, or if a request sent after another had finished saw more remaining
     * or was accepted after that one was rejected.
     */
    private static boolean quotaRenewed(List<CallResult> results, Long limit) {
        List<CallResult> decided = results.stream().filter(r -> r.numericHeader(REMAINING) != null).toList();
        long accepted = decided.stream().filter(r -> r.status() == 200).count();
        if (limit != null && accepted > limit) {
            return true;
        }
        for (CallResult earlier : decided) {
            for (CallResult later : decided) {
                if (later.startedMs() > earlier.finishedMs()
                        && (later.numericHeader(REMAINING) > earlier.numericHeader(REMAINING)
                            || earlier.status() == 429 && later.status() == 200)) {
                    return true;
                }
            }
        }
        return false;
    }
}
