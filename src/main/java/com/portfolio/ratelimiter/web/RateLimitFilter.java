package com.portfolio.ratelimiter.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ratelimiter.core.RateLimitDecision;
import com.portfolio.ratelimiter.core.RateLimitRequest;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.metrics.RateLimiterMetrics;
import com.portfolio.ratelimiter.policy.PolicyResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Enforcement point. Runs before the dispatcher so a throttled request never touches business code.
 *
 * <p>Extends {@link OncePerRequestFilter} rather than implementing {@code Filter} directly: without
 * it, a {@code FORWARD} or {@code ERROR} dispatch re-enters the chain and double-charges the
 * caller's budget for a single request.
 *
 * <p>Responses follow the conventions clients actually implement:
 * <ul>
 *   <li>{@code 429 Too Many Requests} with a {@code Retry-After} header in seconds (RFC 9110)
 *   <li>{@code X-RateLimit-Limit / -Remaining / -Reset} on every response, allowing a well-behaved
 *       client to pace itself <em>before</em> being rejected
 *   <li>a JSON problem body, so the failure is machine-readable rather than an HTML error page
 * </ul>
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimiter rateLimiter;
    private final PolicyResolver policyResolver;
    private final IdentityResolver identityResolver;
    private final RateLimiterMetrics metrics;
    private final ObjectMapper objectMapper;
    private final List<String> excludedPaths;
    private final AntPathMatcher matcher = new AntPathMatcher();

    public RateLimitFilter(
            RateLimiter rateLimiter,
            PolicyResolver policyResolver,
            IdentityResolver identityResolver,
            RateLimiterMetrics metrics,
            ObjectMapper objectMapper,
            List<String> excludedPaths) {
        this.rateLimiter = rateLimiter;
        this.policyResolver = policyResolver;
        this.identityResolver = identityResolver;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
        this.excludedPaths = excludedPaths;
    }

    /**
     * Health and metrics endpoints must never be rate limited: throttling them would blind the
     * very monitoring that tells you the system is in trouble, and could cause an orchestrator to
     * kill healthy pods because their liveness probe got a 429.
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = routedPath(request);
        return excludedPaths.stream().anyMatch(p -> matcher.match(p, path));
    }

    /**
     * The path as the container decoded and normalised it, which is the one Spring MVC routes on.
     *
     * <p>{@code getRequestURI()} is the raw text the client sent. Matching on that lets a caller
     * pick a weaker rule: {@code /api/auth/reset%2Dpassword} and
     * {@code /api/auth/reset-password;x=1} miss the strict policy, yet reach the same endpoint.
     */
    private static String routedPath(HttpServletRequest request) {
        String pathInfo = request.getPathInfo();
        return pathInfo == null ? request.getServletPath() : request.getServletPath() + pathInfo;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        var identity = identityResolver.resolve(request);
        var policy = policyResolver.resolve(identity.tenantId(), request.getMethod(), routedPath(request));

        long started = System.nanoTime();
        RateLimitDecision decision = rateLimiter.tryAcquire(RateLimitRequest.of(identity.key(), policy));
        metrics.recordLatency(System.nanoTime() - started);

        writeRateLimitHeaders(response, decision);

        if (decision.allowed()) {
            metrics.recordAllowed(policy.name());
            chain.doFilter(request, response);
            return;
        }

        metrics.recordDenied(policy.name());
        writeThrottledResponse(request, response, decision);
    }

    private void writeRateLimitHeaders(HttpServletResponse response, RateLimitDecision decision) {
        response.setHeader("X-RateLimit-Limit", Long.toString(decision.limit()));
        response.setHeader("X-RateLimit-Remaining", Long.toString(decision.remaining()));
        response.setHeader("X-RateLimit-Reset", Long.toString(decision.resetAt() / 1000));
        if (decision.degraded()) {
            response.setHeader("X-RateLimit-Degraded", "true");
        }
    }

    private void writeThrottledResponse(HttpServletRequest request, HttpServletResponse response,
                                        RateLimitDecision decision) throws IOException {
        // Retry-After is defined in whole seconds. Round *up* -- rounding down would advise a retry
        // that is still inside the window, producing a guaranteed second rejection.
        long retryAfterSeconds = Math.max(1, (decision.retryAfter().toMillis() + 999) / 1000);

        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);

        // RFC 9457 problem detail: a stable, parseable error contract.
        var body = Map.of(
                "type", "https://httpstatuses.io/429",
                "title", "Too Many Requests",
                "status", 429,
                "detail", "Rate limit exceeded. Retry after " + retryAfterSeconds + "s.",
                "instance", request.getRequestURI(),
                "retryAfterSeconds", retryAfterSeconds);

        objectMapper.writeValue(response.getOutputStream(), body);
    }
}
