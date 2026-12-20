package com.portfolio.ratelimiter.playground;

import com.portfolio.ratelimiter.core.RateLimitResult;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.core.TokenBucketRateLimiter;
import com.portfolio.ratelimiter.playground.DemoClients.Identity;
import com.portfolio.ratelimiter.playground.DemoClients.Reset;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The browser-facing API. A 200 from {@code /runs} means the run was executed; the backend's own
 * statuses are inside the report. Errors of the playground itself carry {@code "source":"playground"}
 * so they can't be mistaken for RateGuard's.
 */
@RestController
@RequestMapping("/playground/api")
class PlaygroundController {

    private static final Logger log = LoggerFactory.getLogger(PlaygroundController.class);

    private final PlaygroundProperties properties;
    private final DemoClients clients;
    private final BurstRunner runner;
    /** Own in-process limiter: never touches Redis or the demonstrated quota. */
    private final RateLimiter abuseLimit;
    /** One run at a time; a second one is refused, never queued. */
    private final Semaphore running = new Semaphore(1);

    PlaygroundController(PlaygroundProperties properties) {
        this.properties = properties;
        this.clients = new DemoClients(properties.clients(), properties.apiKeys(),
                properties.identityCooldown(), Clock.systemUTC());
        this.runner = new BurstRunner(properties);
        this.abuseLimit = new TokenBucketRateLimiter(properties.runsPerMinute(), properties.runsPerMinute(),
                Duration.ofMinutes(1));
        log.info("Playground: {}", properties);
    }

    record RunRequest(String client, Integer count, Integer concurrency) {
    }

    record ClientView(String name, int identity) {
    }

    record Config(List<ClientView> clients, String method, String path, int maxRequests, int maxConcurrency,
                  long requestTimeoutMs, long runTimeoutMs) {
    }

    record PlaygroundError(String source, String error, String message, Long retryAfterSeconds) {
    }

    @GetMapping("/config")
    Config config() {
        return new Config(
                clients.names().stream().map(n -> new ClientView(n, clients.identity(n).number())).toList(),
                "GET", BackendClient.PATH, properties.maxRequests(), properties.maxConcurrency(),
                properties.requestTimeout().toMillis(), properties.runTimeout().toMillis());
    }

    @PostMapping(path = "/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> run(@RequestBody RunRequest request) {
        if (request.client() == null || clients.identity(request.client()) == null) {
            return error(HttpStatus.BAD_REQUEST, "unknown_client", "Choose one of the listed clients.", null);
        }
        if (request.count() == null || request.count() < 1 || request.count() > properties.maxRequests()) {
            return error(HttpStatus.BAD_REQUEST, "invalid_count",
                    "count must be 1 to " + properties.maxRequests() + ".", null);
        }
        if (request.concurrency() == null || request.concurrency() < 1
                || request.concurrency() > properties.maxConcurrency()) {
            return error(HttpStatus.BAD_REQUEST, "invalid_concurrency",
                    "concurrency must be 1 to " + properties.maxConcurrency() + ".", null);
        }
        if (!running.tryAcquire()) {
            return busy();
        }
        try {
            RateLimitResult decision = abuseLimit.tryAcquire("all");
            if (!decision.allowed()) {
                return error(HttpStatus.TOO_MANY_REQUESTS, "playground_run_limit",
                        "The playground's own run limit was reached. No request was sent to RateGuard.",
                        decision.retryAfterSeconds());
            }
            Identity identity = clients.identity(request.client());
            return ResponseEntity.ok(runner.run(request.client(), identity, request.count(), request.concurrency()));
        } finally {
            running.release();
        }
    }

    @PostMapping("/clients/{name}/reset")
    ResponseEntity<?> reset(@PathVariable String name) {
        if (clients.identity(name) == null) {
            return error(HttpStatus.NOT_FOUND, "unknown_client", "Choose one of the listed clients.", null);
        }
        if (!running.tryAcquire()) {
            return busy();
        }
        try {
            Reset reset = clients.reset(name);
            if (!reset.retryAfter().isZero()) {
                return error(HttpStatus.CONFLICT, "no_fresh_identity",
                        "Every spare identity was used recently. Its quota must expire before it can be reused.",
                        reset.retryAfter().plusMillis(999).toSeconds());
            }
            return ResponseEntity.ok(new ClientView(name, reset.identity()));
        } finally {
            running.release();
        }
    }

    /** Fixed text: parser messages would echo the caller's input. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<PlaygroundError> unreadable() {
        return error(HttpStatus.BAD_REQUEST, "invalid_request",
                "Send a JSON object with only client, count and concurrency.", null);
    }

    private static ResponseEntity<PlaygroundError> busy() {
        return error(HttpStatus.CONFLICT, "run_in_progress",
                "Another run is in progress. This one was not queued; try again when it finishes.", null);
    }

    private static ResponseEntity<PlaygroundError> error(HttpStatus status, String code, String message,
                                                         Long retryAfterSeconds) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status);
        if (retryAfterSeconds != null) {
            response.header("Retry-After", Long.toString(retryAfterSeconds));
        }
        return response.body(new PlaygroundError("playground", code, message, retryAfterSeconds));
    }
}
