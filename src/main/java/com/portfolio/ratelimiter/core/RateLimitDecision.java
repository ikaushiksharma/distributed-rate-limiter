package com.portfolio.ratelimiter.core;

import java.time.Duration;

/**
 * The immutable outcome of a single limiter evaluation.
 *
 * <p>Modelled as a {@code record} so the decision is a value object: it has no identity, is safe to
 * share across threads, and gets structural {@code equals}/{@code hashCode} for free. Every field
 * needed to build the HTTP response headers is captured here, so the web layer never has to call
 * back into Redis for extra context.
 *
 * @param allowed    whether the caller may proceed
 * @param limit      the configured ceiling for the matched policy
 * @param remaining  tokens/permits left after this evaluation (never negative)
 * @param retryAfter how long the caller should wait before retrying; {@link Duration#ZERO} if allowed
 * @param resetAt    epoch millis at which the window/bucket is fully replenished
 * @param degraded   true when the decision came from the fallback path rather than Redis
 */
public record RateLimitDecision(
        boolean allowed,
        long limit,
        long remaining,
        Duration retryAfter,
        long resetAt,
        boolean degraded) {

    public static RateLimitDecision allow(long limit, long remaining, long resetAt) {
        return new RateLimitDecision(true, limit, Math.max(0, remaining), Duration.ZERO, resetAt, false);
    }

    public static RateLimitDecision deny(long limit, Duration retryAfter, long resetAt) {
        return new RateLimitDecision(false, limit, 0, retryAfter, resetAt, false);
    }

    /**
     * Marks this decision as produced while the Redis backend was unavailable. Used by the
     * circuit-breaker fallback so that dashboards can separate "genuinely under limit" from
     * "we could not tell, and this is our failure posture".
     */
    public RateLimitDecision asDegraded() {
        return new RateLimitDecision(allowed, limit, remaining, retryAfter, resetAt, true);
    }
}
