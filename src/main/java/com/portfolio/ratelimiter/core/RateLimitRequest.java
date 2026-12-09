package com.portfolio.ratelimiter.core;

import com.portfolio.ratelimiter.policy.RateLimitPolicy;

/**
 * A resolved request to evaluate: the identity being limited, the policy that matched it, and how
 * many permits the call consumes.
 *
 * @param identity  the bucket key subject — typically a tenant id, API key, or client IP
 * @param policy    the policy resolved for this route/tenant pair
 * @param permits   cost of the call; lets an expensive endpoint consume more than one token
 */
public record RateLimitRequest(String identity, RateLimitPolicy policy, int permits) {

    public RateLimitRequest {
        if (identity == null || identity.isBlank()) {
            throw new IllegalArgumentException("identity must not be blank");
        }
        if (policy == null) {
            throw new IllegalArgumentException("policy must not be null");
        }
        if (permits < 1) {
            throw new IllegalArgumentException("permits must be >= 1, was " + permits);
        }
    }

    public static RateLimitRequest of(String identity, RateLimitPolicy policy) {
        return new RateLimitRequest(identity, policy, 1);
    }

    /** Namespaced Redis key. The algorithm is part of the key so switching strategies cannot read a stale structure of the wrong type. */
    public String redisKey() {
        return "rl:{" + identity + "}:" + policy.name() + ":" + policy.algorithm().name().toLowerCase();
    }
}
