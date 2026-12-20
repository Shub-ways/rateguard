package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.core.RateLimitResult;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.core.RateLimiterUnavailableException;
import com.portfolio.ratelimiter.spring.RateGuardProperties.FailureMode;
import com.portfolio.ratelimiter.spring.identity.ClientIdentification;
import com.portfolio.ratelimiter.spring.identity.ClientIdentifier;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.PathContainer;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * Enforces the configured {@link RateLimiter} on protected paths.
 *
 * <ul>
 *   <li>Unidentified client: {@code 401}, no quota consumed.</li>
 *   <li>Allowed: request continues, with {@code X-RateLimit-Limit} and
 *       {@code X-RateLimit-Remaining} headers.</li>
 *   <li>Rejected: {@code 429} with the same headers plus {@code Retry-After}
 *       in whole seconds, rounded up (RFC 9110 delay-seconds).</li>
 *   <li>Backend unavailable ({@link RateLimiterUnavailableException}):
 *       FAIL_OPEN lets the request through without rate-limit headers;
 *       FAIL_CLOSED answers {@code 503} with {@code Retry-After} and error
 *       {@code rate_limiter_unavailable}, never a misleading 429;
 *       LOCAL_FALLBACK asks an in-memory limiter instead. Its answers look like
 *       normal ones, but describe this instance's local quota and are marked with
 *       {@code X-RateGuard-Enforcement: local}. If it can't decide either
 *       (too many clients), the answer is the 503 of FAIL_CLOSED.</li>
 * </ul>
 *
 * <p>Forwards, includes and asynchronous dispatches to a protected path are checked like requests for it,
 * so that an unprotected endpoint is no way around the limit; each request is counted at most once.
 * Register the filter for all dispatcher types, as Spring Boot does by default for this class.
 *
 * <p>Metrics are tagged only with low-cardinality values (algorithm, outcome);
 * client identifiers never appear in metric tags or log messages. Backend
 * outages are logged once (WARN when lost, INFO when back), not once per request,
 * and at most every 10 s if the backend keeps failing and answering in turn.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    public static final String LIMIT_HEADER = "X-RateLimit-Limit";
    public static final String REMAINING_HEADER = "X-RateLimit-Remaining";
    public static final String RETRY_AFTER_HEADER = "Retry-After";
    public static final String INSTANCE_HEADER = "X-RateGuard-Instance";
    public static final String ENFORCEMENT_HEADER = "X-RateGuard-Enforcement";
    public static final String METRIC_REQUESTS = "rateguard.requests";
    public static final String METRIC_DECISION = "rateguard.decision";
    public static final String METRIC_BACKEND_AVAILABLE = "rateguard.backend.available";

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    /**
     * Request attribute with the decision: {@link #ALLOWED} or a {@link Refusal}. It is the same for every
     * instance of this filter and stays until the request ends, so a request is counted once however often
     * it is filtered or dispatched, and a refused one can't get through with a second dispatch.
     */
    private static final String DECISION = RateLimitFilter.class.getName() + ".DECISION";
    private static final Object ALLOWED = "allowed";
    /** Request attribute with the path of the error page that the container chose, if any. */
    private static final String ERROR_PAGE = RateLimitFilter.class.getName() + ".ERROR_PAGE";

    private static final long MIN_NANOS_BETWEEN_OUTAGE_LOGS = Duration.ofSeconds(10).toNanos();

    /** For paths from the container: "%" and ";" left in them are ordinary characters. */
    private static final PathContainer.Options ALREADY_DECODED = PathContainer.Options.create('/', false);

    private final RateLimiter limiter;
    /** Null unless the failure mode is LOCAL_FALLBACK. */
    private final RateLimiter localFallback;
    private final ClientIdentifier identifier;
    private final List<PathPattern> protectedPaths;
    private final List<PathPattern> excludedPaths;
    private final FailureMode failureMode;
    private final long unavailableRetryAfterSeconds;
    private final String instanceId;
    private final Counter allowedCounter;
    private final Counter rejectedCounter;
    private final Counter unauthenticatedCounter;
    private final Counter failOpenCounter;
    private final Counter failClosedCounter;
    private final Counter localAllowedCounter;
    private final Counter localRejectedCounter;
    private final Timer decisionTimer;
    private final AtomicBoolean backendDown = new AtomicBoolean(false);
    private final AtomicBoolean outageLogged = new AtomicBoolean(false);
    private volatile long lastOutageLogNanos = System.nanoTime() - MIN_NANOS_BETWEEN_OUTAGE_LOGS;

    public RateLimitFilter(RateLimiter limiter, ClientIdentifier identifier,
                           List<String> protectedPaths, List<String> excludedPaths,
                           String algorithmName, MeterRegistry meterRegistry) {
        this(limiter, identifier, protectedPaths, excludedPaths, algorithmName, meterRegistry,
                FailureMode.FAIL_CLOSED, Duration.ofSeconds(5), "", null);
    }

    public RateLimitFilter(RateLimiter limiter, ClientIdentifier identifier,
                           List<String> protectedPaths, List<String> excludedPaths,
                           String algorithmName, MeterRegistry meterRegistry,
                           FailureMode failureMode, Duration unavailableRetryAfter, String instanceId,
                           RateLimiter localFallback) {
        if (failureMode == FailureMode.LOCAL_FALLBACK && localFallback == null) {
            throw new IllegalArgumentException("LOCAL_FALLBACK needs a local limiter");
        }
        this.limiter = limiter;
        this.localFallback = localFallback;
        this.identifier = identifier;
        this.protectedPaths = parse(protectedPaths);
        this.excludedPaths = parse(excludedPaths);
        this.failureMode = failureMode;
        this.unavailableRetryAfterSeconds = Math.max(1, unavailableRetryAfter.toSeconds());
        this.instanceId = instanceId == null ? "" : instanceId;
        this.allowedCounter = outcomeCounter(meterRegistry, algorithmName, "allowed");
        this.rejectedCounter = outcomeCounter(meterRegistry, algorithmName, "rejected");
        this.unauthenticatedCounter = outcomeCounter(meterRegistry, algorithmName, "unauthenticated");
        this.failOpenCounter = outcomeCounter(meterRegistry, algorithmName, "fail_open");
        this.failClosedCounter = outcomeCounter(meterRegistry, algorithmName, "fail_closed");
        this.localAllowedCounter = outcomeCounter(meterRegistry, algorithmName, "local_allowed");
        this.localRejectedCounter = outcomeCounter(meterRegistry, algorithmName, "local_rejected");
        this.decisionTimer = Timer.builder(METRIC_DECISION)
                .description("Time spent in RateLimiter.tryAcquire")
                .tag("algorithm", algorithmName)
                .register(meterRegistry);
        Gauge.builder(METRIC_BACKEND_AVAILABLE, backendDown, down -> down.get() ? 0 : 1)
                .description("1 if the last rate-limit decision reached the backend, 0 otherwise")
                .register(meterRegistry);
    }

    /** An asynchronous dispatch can lead to another path than the request did. */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    /**
     * Not the place to leave out error dispatches: the base class recognises them by request attributes that
     * Spring MVC also sets when an exception handler returns a view, which may be a forward to a protected path.
     */
    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    /**
     * A request is limited if either reading of its URL is: the one as sent, which Spring MVC maps to
     * controllers, or the one the servlet container resolved ({@code //api}, {@code /x/../api} and
     * {@code /;a/api} all become {@code /api}), which it maps to servlets. Checking only one of them
     * would let the other reach a protected endpoint without being counted.
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        DispatcherType dispatch = request.getDispatcherType();
        if (dispatch == DispatcherType.ERROR && isErrorPage(request)) {
            return true;
        }
        String uri = request.getRequestURI();
        String servletPath = request.getServletPath();
        String pathInfo = request.getPathInfo();
        if (dispatch == DispatcherType.INCLUDE && request.getAttribute(RequestDispatcher.INCLUDE_REQUEST_URI) != null) {
            uri = (String) request.getAttribute(RequestDispatcher.INCLUDE_REQUEST_URI);
            servletPath = (String) request.getAttribute(RequestDispatcher.INCLUDE_SERVLET_PATH);
            pathInfo = (String) request.getAttribute(RequestDispatcher.INCLUDE_PATH_INFO);
        }
        String resolved = (servletPath == null ? "" : servletPath) + (pathInfo == null ? "" : pathInfo);
        if (dispatch != DispatcherType.REQUEST && resolved.startsWith("/WEB-INF/")) {
            return true; // a view (JSP) of an endpoint that was already checked; clients can't ask for it
        }
        String contextPath = request.getContextPath();
        String sent = uri.startsWith(contextPath) ? uri.substring(contextPath.length()) : uri;
        return !isLimited(PathContainer.parsePath(sent))
                && !isLimited(PathContainer.parsePath(resolved, ALREADY_DECODED));
    }

    /**
     * Whether this is the container showing an error page, not somebody asking for a protected path. Forwards
     * made by an error page are checked like others, but Tomcat reports them as ERROR dispatches as well. So
     * the first ERROR dispatch of a request is the error page, and one to another path is a forward.
     */
    private static boolean isErrorPage(HttpServletRequest request) {
        Object errorPage = request.getAttribute(ERROR_PAGE);
        if (errorPage == null) {
            request.setAttribute(ERROR_PAGE, request.getRequestURI());
            return true;
        }
        return errorPage.equals(request.getRequestURI());
    }

    private boolean isLimited(PathContainer path) {
        return protectedPaths.stream().anyMatch(p -> p.matches(path))
                && excludedPaths.stream().noneMatch(p -> p.matches(path));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Object decision = request.getAttribute(DECISION);
        if (decision instanceof Refusal refusal) {
            refusal.send(request, response);
            return;
        }
        if (decision != null) {
            chain.doFilter(request, response);
            return;
        }
        if (!instanceId.isEmpty()) {
            response.setHeader(INSTANCE_HEADER, instanceId);
        }
        ClientIdentification identification = identifier.identify(request);
        if (identification instanceof ClientIdentification.Unidentified(String error, String message)) {
            unauthenticatedCounter.increment();
            log.debug("Refused unidentified request: {}", error);
            refuse(request, response, new Refusal(HttpStatus.UNAUTHORIZED, error, message, null, null));
            return;
        }
        String clientId = ((ClientIdentification.Identified) identification).clientId();

        RateLimitResult result;
        try {
            result = decisionTimer.record(() -> limiter.tryAcquire(clientId));
        } catch (RateLimiterUnavailableException e) {
            onBackendUnavailable(e);
            switch (failureMode) {
                case FAIL_OPEN -> {
                    failOpenCounter.increment();
                    request.setAttribute(DECISION, ALLOWED);
                    chain.doFilter(request, response);
                }
                case FAIL_CLOSED -> refuseUnavailable(request, response);
                case LOCAL_FALLBACK -> decideLocally(clientId, request, response, chain);
            }
            return;
        }
        onBackendAvailable();
        apply(result, allowedCounter, rejectedCounter, request, response, chain);
    }

    private void decideLocally(String clientId, HttpServletRequest request, HttpServletResponse response,
                               FilterChain chain) throws ServletException, IOException {
        RateLimitResult result;
        try {
            result = localFallback.tryAcquire(clientId);
        } catch (RateLimiterUnavailableException tooManyClients) {
            refuseUnavailable(request, response);
            return;
        }
        response.setHeader(ENFORCEMENT_HEADER, "local");
        apply(result, localAllowedCounter, localRejectedCounter, request, response, chain);
    }

    private void refuseUnavailable(HttpServletRequest request, HttpServletResponse response) throws IOException {
        failClosedCounter.increment();
        refuse(request, response, new Refusal(HttpStatus.SERVICE_UNAVAILABLE, "rate_limiter_unavailable",
                "Rate limiting is temporarily unavailable. Retry later.", unavailableRetryAfterSeconds, null));
    }

    private static void apply(RateLimitResult result, Counter allowed, Counter rejected, HttpServletRequest request,
                              HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        if (result.allowed()) {
            response.setHeader(LIMIT_HEADER, Long.toString(result.limit()));
            response.setHeader(REMAINING_HEADER, Long.toString(result.remaining()));
            allowed.increment();
            request.setAttribute(DECISION, ALLOWED);
            chain.doFilter(request, response);
            return;
        }
        rejected.increment();
        refuse(request, response, new Refusal(HttpStatus.TOO_MANY_REQUESTS, "rate_limit_exceeded",
                "Too many requests. Retry after the number of seconds in the Retry-After header.",
                result.retryAfterSeconds(), result));
    }

    private static void refuse(HttpServletRequest request, HttpServletResponse response, Refusal refusal)
            throws IOException {
        request.setAttribute(DECISION, refusal);
        refusal.send(request, response);
    }

    private void onBackendUnavailable(RateLimiterUnavailableException e) {
        backendDown.set(true);
        if (!outageLogged.get() && System.nanoTime() - lastOutageLogNanos >= MIN_NANOS_BETWEEN_OUTAGE_LOGS
                && outageLogged.compareAndSet(false, true)) {
            lastOutageLogNanos = System.nanoTime();
            log.warn("Rate-limit backend unavailable, applying {}: {}", failureMode, rootCause(e));
        }
    }

    private void onBackendAvailable() {
        if (backendDown.get()) {
            backendDown.set(false);
        }
        if (outageLogged.get() && outageLogged.compareAndSet(true, false)) {
            log.info("Rate-limit backend available again; normal enforcement resumed");
        }
    }

    private static String rootCause(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
    }

    /** @param result null if no limiter decided */
    private record Refusal(HttpStatus status, String error, String message, Long retryAfterSeconds,
                           RateLimitResult result) {

        void send(HttpServletRequest request, HttpServletResponse response) throws IOException {
            if (request.getDispatcherType() == DispatcherType.INCLUDE) {
                return; // can't change the status, and the JSON doesn't belong in the page: just leave the part out
            }
            if (result != null) {
                response.setHeader(LIMIT_HEADER, Long.toString(result.limit()));
                response.setHeader(REMAINING_HEADER, Long.toString(result.remaining()));
            }
            if (retryAfterSeconds != null) {
                response.setHeader(RETRY_AFTER_HEADER, Long.toString(retryAfterSeconds));
            }
            response.setStatus(status.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write("{\"status\":" + status.value()
                    + ",\"error\":" + json(error)
                    + ",\"message\":" + json(message)
                    + (retryAfterSeconds != null ? ",\"retryAfterSeconds\":" + retryAfterSeconds : "")
                    + "}");
        }
    }

    /** An application's own {@link ClientIdentifier} may put anything into its messages. */
    private static String json(String text) {
        StringBuilder quoted = new StringBuilder("\"");
        for (char c : String.valueOf(text).toCharArray()) {
            if (c == '"' || c == '\\' || c < ' ' || c == '<' || c > '~') {
                quoted.append(String.format("\\u%04x", (int) c));
            } else {
                quoted.append(c);
            }
        }
        return quoted.append('"').toString();
    }

    private static Counter outcomeCounter(MeterRegistry registry, String algorithm, String outcome) {
        return Counter.builder(METRIC_REQUESTS)
                .description("Rate-limit decisions on protected endpoints")
                .tag("algorithm", algorithm)
                .tag("outcome", outcome)
                .register(registry);
    }

    private static List<PathPattern> parse(List<String> patterns) {
        PathPatternParser parser = PathPatternParser.defaultInstance;
        return patterns.stream().map(parser::parse).toList();
    }
}
