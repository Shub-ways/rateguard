package com.portfolio.ratelimiter.playground;

import com.portfolio.ratelimiter.playground.CallResult.Outcome;
import com.portfolio.ratelimiter.playground.DemoClients.Identity;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.stream.IntStream;

/** Sends a bounded burst: fixed count, bounded concurrency, and a deadline for the whole run. */
final class BurstRunner {

    private final PlaygroundProperties properties;

    BurstRunner(PlaygroundProperties properties) {
        this.properties = properties;
    }

    RunReport run(String client, Identity identity, int count, int concurrency) {
        AtomicReferenceArray<CallResult> results = new AtomicReferenceArray<>(count);
        AtomicInteger next = new AtomicInteger();
        long start = System.nanoTime();
        long deadline = start + properties.runTimeout().toNanos();

        // A client per run: no idle connection is carried over that the proxy may have closed meanwhile.
        // Connecting gets half the request's time, so "could not connect" is not confused with a timeout.
        try (BackendClient backend = new BackendClient(properties.targetBaseUrl(),
                     properties.requestTimeout().dividedBy(2), properties.maxResponseBytes());
             ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int w = 0; w < Math.min(concurrency, count); w++) {
                workers.submit(() -> {
                    for (int i = next.getAndIncrement(); i < count; i = next.getAndIncrement()) {
                        long left = deadline - System.nanoTime();
                        results.set(i, left <= 0
                                ? notSent(i + 1, start)
                                : backend.call(i + 1, identity.apiKey(), Duration.ofNanos(
                                        Math.min(left, properties.requestTimeout().toNanos())), start));
                    }
                });
            }
        } // closing the executor waits for the workers, each of which is bounded by the deadline
        double durationMs = BackendClient.millis(System.nanoTime() - start);
        List<CallResult> all = IntStream.range(0, count).mapToObj(results::get).toList();
        return RunReport.of(client, identity.number(), concurrency, durationMs, all);
    }

    private static CallResult notSent(int seq, long start) {
        double now = BackendClient.millis(System.nanoTime() - start);
        return new CallResult(seq, Outcome.NOT_SENT, null, List.of(), null, now, now);
    }
}
