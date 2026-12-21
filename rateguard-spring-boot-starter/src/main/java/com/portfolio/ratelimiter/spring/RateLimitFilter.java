package com.portfolio.ratelimiter.spring;

import com.portfolio.ratelimiter.core.RateLimitResult;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.core.RateLimiterUnavailableException;
import com.portfolio.ratelimiter.spring.RateGuardProperties.FailureMode;
import com.portfolio.ratelimiter.spring.RateGuardPolicies.Policy;
import com.portfolio.ratelimiter.spring.RateGuardPolicies.Quota;
import com.portfolio.ratelimiter.spring.identity.ClientIdentification;
import com.portfolio.ratelimiter.spring.identity.ClientGroupResolver;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Enforces RateGuard's quotas on protected paths.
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
 * <h2>Policies</h2>
 * A path is limited by the first named policy that matches it, else by the default policy if it is protected
 * ({@link RateGuardPolicies}). Within the policy, the client's group ({@link ClientGroupResolver}) chooses the
 * quota; a group without one of its own, or unknown, gets the default quota.
 *
 * <p>A request is charged at most once per policy, however often it is filtered or dispatched, and a refused
 * one stays refused. Several policies are charged when one request reaches the paths of several:
 * <ul>
 *   <li>The URL as sent and as the servlet container resolved it select different policies (an unusual
 *       spelling). Both are checked, in policy order, and the request goes on only if both allow it.</li>
 *   <li>Forwards, includes and asynchronous dispatches lead to a path of another policy. That one is checked
 *       too, so an endpoint with a generous quota is no way around a strict one; and an unprotected endpoint
 *       is no way around any.</li>
 * </ul>
 * The checks of several policies are not atomic together: if a later one refuses, the quota that earlier ones
 * granted stays used, for this client only. Register the filter for all dispatcher types, as Spring Boot does
 * by default for this class.
 *
 * <p>Metrics are tagged only with low-cardinality values: algorithm and outcome, and with policies or groups
 * configured also the policy and group, whose names come from the configuration; client identifiers never appear in metric tags or log messages. Backend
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
    public static final String METRIC_UNKNOWN_GROUPS = "rateguard.groups.unknown";

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    /**
     * Request attribute with what has been decided about the request ({@link Charges}). It is the same for
     * every instance of this filter and stays until the request ends, so a request is charged once per policy
     * however often it is filtered or dispatched, and a refused one can't get through with a second dispatch.
     */
    private static final String DECISION = RateLimitFilter.class.getName() + ".DECISION";
    /** Request attribute with the path of the error page that the container chose, if any. */
    private static final String ERROR_PAGE = RateLimitFilter.class.getName() + ".ERROR_PAGE";
    /** Makes the base class's "already filtered" attribute unique per dispatch, see getAlreadyFilteredAttributeName. */
    private static final AtomicLong DISPATCHES = new AtomicLong();
    /** Group tag of requests whose client wasn't identified, so it has no group. */
    private static final String NO_GROUP = "none";

    private static final long MIN_NANOS_BETWEEN_OUTAGE_LOGS = Duration.ofSeconds(10).toNanos();
    private static final long MIN_NANOS_BETWEEN_GROUP_WARNINGS = Duration.ofMinutes(1).toNanos();

    private final RateGuardPolicies policies;
    private final ClientIdentifier identifier;
    private final ClientGroupResolver groupResolver;
    private final FailureMode failureMode;
    private final long unavailableRetryAfterSeconds;
    private final String instanceId;
    private final Map<Quota, Meters> meters = new IdentityHashMap<>();
    private final Map<Policy, Counter> unauthenticatedCounters = new IdentityHashMap<>();
    private final Map<Policy, Timer> decisionTimers = new IdentityHashMap<>();
    private final Counter unknownGroupCounter;
    private final AtomicBoolean backendDown = new AtomicBoolean(false);
    private final AtomicBoolean outageLogged = new AtomicBoolean(false);
    private volatile long lastOutageLogNanos = System.nanoTime() - MIN_NANOS_BETWEEN_OUTAGE_LOGS;
    private final AtomicLong lastGroupWarningNanos = new AtomicLong(System.nanoTime() - MIN_NANOS_BETWEEN_GROUP_WARNINGS);

    /** The counters of one quota. */
    private record Meters(Counter allowed, Counter rejected, Counter failOpen, Counter failClosed,
                          Counter localAllowed, Counter localRejected) {
    }

    /** What has been decided about one request, across all its dispatches. */
    private static final class Charges {
        final Set<String> policies = new HashSet<>();
        Refusal refusal;
        String clientId;
        String group;
    }

    public RateLimitFilter(RateLimiter limiter, ClientIdentifier identifier,
                           List<String> protectedPaths, List<String> excludedPaths,
                           String algorithmName, MeterRegistry meterRegistry) {
        this(limiter, identifier, protectedPaths, excludedPaths, algorithmName, meterRegistry,
                FailureMode.FAIL_CLOSED, Duration.ofSeconds(5), "", null);
    }

    /** One quota for every client on the protected paths. */
    public RateLimitFilter(RateLimiter limiter, ClientIdentifier identifier,
                           List<String> protectedPaths, List<String> excludedPaths,
                           String algorithmName, MeterRegistry meterRegistry,
                           FailureMode failureMode, Duration unavailableRetryAfter, String instanceId,
                           RateLimiter localFallback) {
        this(RateGuardPolicies.single(limiter, localFallback, protectedPaths, excludedPaths, algorithmName), identifier,
                (request, clientId) -> null, meterRegistry, failureMode, unavailableRetryAfter, instanceId);
    }

    RateLimitFilter(RateGuardPolicies policies, ClientIdentifier identifier, ClientGroupResolver groupResolver,
                    MeterRegistry meterRegistry, FailureMode failureMode, Duration unavailableRetryAfter,
                    String instanceId) {
        boolean tagged = policies.several();
        for (Policy policy : policies.all()) {
            for (Quota quota : policy.quotas()) {
                if (failureMode == FailureMode.LOCAL_FALLBACK && quota.localFallback() == null) {
                    throw new IllegalArgumentException("LOCAL_FALLBACK needs a local limiter");
                }
                meters.put(quota, new Meters(
                        outcomeCounter(meterRegistry, quota, quota.group(), "allowed", tagged),
                        outcomeCounter(meterRegistry, quota, quota.group(), "rejected", tagged),
                        outcomeCounter(meterRegistry, quota, quota.group(), "fail_open", tagged),
                        outcomeCounter(meterRegistry, quota, quota.group(), "fail_closed", tagged),
                        outcomeCounter(meterRegistry, quota, quota.group(), "local_allowed", tagged),
                        outcomeCounter(meterRegistry, quota, quota.group(), "local_rejected", tagged)));
            }
            unauthenticatedCounters.put(policy,
                    outcomeCounter(meterRegistry, policy.defaultQuota(), NO_GROUP, "unauthenticated", tagged));
            Timer.Builder timer = Timer.builder(METRIC_DECISION)
                    .description("Time spent in RateLimiter.tryAcquire")
                    .tag("algorithm", policy.algorithm());
            decisionTimers.put(policy, (tagged ? timer.tag("policy", policy.name()) : timer).register(meterRegistry));
        }
        this.policies = policies;
        this.identifier = identifier;
        this.groupResolver = groupResolver;
        this.failureMode = failureMode;
        this.unavailableRetryAfterSeconds = Math.max(1, unavailableRetryAfter.toSeconds());
        this.instanceId = instanceId == null ? "" : instanceId;
        this.unknownGroupCounter = Counter.builder(METRIC_UNKNOWN_GROUPS)
                .description("Requests whose ClientGroupResolver named a group without any quota; they got the default quota")
                .register(meterRegistry);
        Gauge.builder(METRIC_BACKEND_AVAILABLE, backendDown, down -> down.get() ? 0 : 1)
                .description("1 if the last rate-limit decision reached the backend, 0 otherwise")
                .register(meterRegistry);
    }

    /**
     * The base class lets a nested dispatch, e.g. a forward, pass unfiltered once the request has been through
     * this filter. With several policies, that forward may lead to a path of a stricter one; so every dispatch
     * is filtered, and the {@link Charges} make sure that nothing is charged twice.
     */
    @Override
    protected String getAlreadyFilteredAttributeName() {
        return DECISION + ".dispatch." + DISPATCHES.incrementAndGet();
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

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (request.getDispatcherType() == DispatcherType.ERROR && isErrorPage(request)) {
            return true;
        }
        return applicablePolicies(request).isEmpty();
    }

    /**
     * The policies that limit this dispatch, in policy order. A request is limited if either reading of its URL
     * is: the one as sent, which Spring MVC maps to controllers, or the one the servlet container resolved
     * ({@code //api}, {@code /x/../api} and {@code /;a/api} all become {@code /api}), which it maps to servlets.
     * Checking only one of them would let the other reach a protected endpoint without being counted; and if
     * they select different policies, both apply, so that no spelling can choose the more generous one.
     */
    private List<Policy> applicablePolicies(HttpServletRequest request) {
        DispatcherType dispatch = request.getDispatcherType();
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
            return List.of(); // a view (JSP) of an endpoint that was already checked; clients can't ask for it
        }
        String contextPath = request.getContextPath();
        String sent = uri.startsWith(contextPath) ? uri.substring(contextPath.length()) : uri;
        return policies.applicable(sent, resolved);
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

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        Charges existing = (Charges) request.getAttribute(DECISION);
        Charges charges = existing != null ? existing : new Charges();
        if (existing == null) {
            request.setAttribute(DECISION, charges);
        }
        if (charges.refusal != null) {
            charges.refusal.send(request, response);
            return;
        }
        List<Policy> due = new ArrayList<>(applicablePolicies(request));
        due.removeIf(policy -> charges.policies.contains(policy.name()));
        if (due.isEmpty()) {
            chain.doFilter(request, response);
            return;
        }
        if (!instanceId.isEmpty()) {
            response.setHeader(INSTANCE_HEADER, instanceId);
        }
        if (charges.clientId == null) {
            ClientIdentification identification = identifier.identify(request);
            if (identification instanceof ClientIdentification.Unidentified(String error, String message)) {
                unauthenticatedCounters.get(due.getFirst()).increment();
                log.debug("Refused unidentified request: {}", error);
                refuse(request, response, charges, new Refusal(HttpStatus.UNAUTHORIZED, error, message, null, null));
                return;
            }
            charges.clientId = ((ClientIdentification.Identified) identification).clientId();
            charges.group = groupOf(request, charges.clientId);
        }

        RateLimitResult shown = null;
        for (Policy policy : due) {
            Quota quota = policy.quota(charges.group);
            Meters counters = meters.get(quota);
            String clientId = charges.clientId;
            RateLimitResult result;
            boolean local = false;
            try {
                result = decisionTimers.get(policy).record(() -> quota.limiter().tryAcquire(clientId));
                onBackendAvailable();
            } catch (RateLimiterUnavailableException e) {
                onBackendUnavailable(e);
                if (failureMode == FailureMode.FAIL_OPEN) {
                    counters.failOpen().increment();
                    charges.policies.add(policy.name());
                    continue;
                }
                if (failureMode == FailureMode.FAIL_CLOSED) {
                    refuseUnavailable(request, response, charges, counters);
                    return;
                }
                try {
                    result = quota.localFallback().tryAcquire(clientId);
                } catch (RateLimiterUnavailableException tooManyClients) {
                    refuseUnavailable(request, response, charges, counters);
                    return;
                }
                local = true;
                response.setHeader(ENFORCEMENT_HEADER, "local");
            }
            if (!result.allowed()) {
                (local ? counters.localRejected() : counters.rejected()).increment();
                refuse(request, response, charges, new Refusal(HttpStatus.TOO_MANY_REQUESTS, "rate_limit_exceeded",
                        "Too many requests. Retry after the number of seconds in the Retry-After header.",
                        result.retryAfterSeconds(), result));
                return;
            }
            (local ? counters.localAllowed() : counters.allowed()).increment();
            charges.policies.add(policy.name());
            if (shown == null || result.remaining() < shown.remaining()) {
                shown = result; // with several policies, the one that runs out first
            }
        }
        if (shown != null) {
            response.setHeader(LIMIT_HEADER, Long.toString(shown.limit()));
            response.setHeader(REMAINING_HEADER, Long.toString(shown.remaining()));
        }
        chain.doFilter(request, response);
    }

    /** The client's group if a quota names it; else the group default, and unknown names are reported. */
    private String groupOf(HttpServletRequest request, String clientId) {
        String group = groupResolver.group(request, clientId);
        if (group == null || group.equals(ClientGroupResolver.DEFAULT_GROUP)) {
            return ClientGroupResolver.DEFAULT_GROUP;
        }
        if (policies.knows(group)) {
            return group;
        }
        unknownGroupCounter.increment();
        long last = lastGroupWarningNanos.get();
        long now = System.nanoTime();
        if (now - last >= MIN_NANOS_BETWEEN_GROUP_WARNINGS && lastGroupWarningNanos.compareAndSet(last, now)) {
            // Not the name: a faulty resolver might pass on something the client sent.
            log.warn("The ClientGroupResolver named a group that no quota is configured for; the default quota"
                    + " applies. See the metric {}", METRIC_UNKNOWN_GROUPS);
        }
        return ClientGroupResolver.DEFAULT_GROUP;
    }

    private void refuseUnavailable(HttpServletRequest request, HttpServletResponse response, Charges charges,
                                   Meters counters) throws IOException {
        counters.failClosed().increment();
        refuse(request, response, charges, new Refusal(HttpStatus.SERVICE_UNAVAILABLE, "rate_limiter_unavailable",
                "Rate limiting is temporarily unavailable. Retry later.", unavailableRetryAfterSeconds, null));
    }

    private static void refuse(HttpServletRequest request, HttpServletResponse response, Charges charges,
                               Refusal refusal) throws IOException {
        charges.refusal = refusal;
        refusal.send(request, response);
    }

    /** With {@code tagged}, also by policy and group; otherwise the meters are those of RateGuard before policies. */
    private static Counter outcomeCounter(MeterRegistry registry, Quota quota, String group, String outcome,
                                          boolean tagged) {
        Counter.Builder counter = Counter.builder(METRIC_REQUESTS)
                .description("Rate-limit decisions on protected endpoints")
                .tag("algorithm", quota.algorithm())
                .tag("outcome", outcome);
        return (tagged ? counter.tag("policy", quota.policy()).tag("group", group) : counter).register(registry);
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
}
