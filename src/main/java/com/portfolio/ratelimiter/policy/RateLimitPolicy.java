package com.portfolio.ratelimiter.policy;

import com.portfolio.ratelimiter.core.Algorithm;
import java.time.Duration;

/**
 * An immutable rate limiting rule.
 *
 * <p>Encapsulation note: the raw numbers Redis needs (refill period in millis, window in millis)
 * are derived here rather than being scattered across the caller. The policy owns the meaning of
 * its own fields — callers ask it questions, they do not reach in and recompute.
 *
 * @param name      stable identifier, used in the Redis key and in metric tags
 * @param algorithm which Lua strategy evaluates this policy
 * @param limit     capacity (token bucket) or hard ceiling (sliding window)
 * @param window    refill period (token bucket) or window size (sliding window)
 * @param failOpen  posture when the backend is unreachable: true = admit, false = reject
 */
public record RateLimitPolicy(
        String name,
        Algorithm algorithm,
        long limit,
        Duration window,
        boolean failOpen) {

    public RateLimitPolicy {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("policy name must not be blank");
        }
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be >= 1 for policy " + name);
        }
        if (window == null || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("window must be positive for policy " + name);
        }
    }

    /**
     * Tokens added per refill period. We refill the full limit over one window, which makes
     * "100 requests per minute" behave intuitively: a drained bucket is whole again after a minute.
     */
    public long refillTokens() {
        return limit;
    }

    public long windowMillis() {
        return window.toMillis();
    }

    public static RateLimitPolicy tokenBucket(String name, long limit, Duration window) {
        return new RateLimitPolicy(name, Algorithm.TOKEN_BUCKET, limit, window, true);
    }

    public static RateLimitPolicy slidingWindow(String name, long limit, Duration window) {
        return new RateLimitPolicy(name, Algorithm.SLIDING_WINDOW, limit, window, false);
    }
}
