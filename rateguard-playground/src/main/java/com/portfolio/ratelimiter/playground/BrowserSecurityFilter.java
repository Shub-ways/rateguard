package com.portfolio.ratelimiter.playground;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Keeps other web sites in the user's browser away from a server that listens on localhost.
 *
 * <ul>
 *   <li>{@code Host} must be a local name: stops DNS rebinding.</li>
 *   <li>State-changing requests need a custom header (which other origins can't send without a CORS
 *       preflight, and no CORS headers are ever returned) and, if sent, a matching {@code Origin}.</li>
 *   <li>Only GET, HEAD and POST; request bodies need a small declared length.</li>
 *   <li>Every response gets a strict CSP and related headers.</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class BrowserSecurityFilter extends OncePerRequestFilter {

    static final String REQUEST_HEADER = "X-Playground-Request";
    static final int MAX_REQUEST_BYTES = 1024;

    private static final String CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; "
            + "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

    private final Set<String> allowedHosts;

    BrowserSecurityFilter(PlaygroundProperties properties) {
        this.allowedHosts = Set.copyOf(properties.allowedHosts());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("Content-Security-Policy", CSP);
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cross-Origin-Opener-Policy", "same-origin");
        response.setHeader("Cross-Origin-Resource-Policy", "same-origin");
        response.setHeader("Cache-Control", "no-store");

        String host = request.getHeader("Host");
        if (host == null || !allowedHosts.contains(hostName(host))) {
            refuse(response, 403, "host_not_allowed", "The playground only answers on localhost.");
            return;
        }
        switch (request.getMethod()) {
            case "GET", "HEAD" -> { }
            case "POST" -> {
                String origin = request.getHeader("Origin");
                String site = request.getHeader("Sec-Fetch-Site");
                if (!"1".equals(request.getHeader(REQUEST_HEADER))
                        || origin != null && !origin.equalsIgnoreCase("http://" + host)
                        || site != null && !site.equals("same-origin")) {
                    refuse(response, 403, "cross_site_request", "Only the playground page may send this request.");
                    return;
                }
                if (request.getHeader("Transfer-Encoding") != null
                        || request.getContentLengthLong() > MAX_REQUEST_BYTES) {
                    refuse(response, 413, "request_too_large", "The request body is too large.");
                    return;
                }
            }
            default -> {
                response.setHeader("Allow", "GET, HEAD, POST");
                refuse(response, 405, "method_not_allowed", "Method not allowed.");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    /** Strips the port, keeping the brackets of an IPv6 literal. */
    private static String hostName(String host) {
        int colon = host.lastIndexOf(':');
        String name = colon > host.lastIndexOf(']') ? host.substring(0, colon) : host;
        return name.toLowerCase(Locale.ROOT);
    }

    private static void refuse(HttpServletResponse response, int status, String error, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        // Fixed strings only; never echo request data.
        response.getWriter().write("{\"source\":\"playground\",\"error\":\"" + error
                + "\",\"message\":\"" + message + "\"}");
    }
}
