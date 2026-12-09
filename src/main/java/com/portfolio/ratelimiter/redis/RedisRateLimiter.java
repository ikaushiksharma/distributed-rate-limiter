package com.portfolio.ratelimiter.redis;

import com.portfolio.ratelimiter.core.RateLimitDecision;
import com.portfolio.ratelimiter.core.RateLimitRequest;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.core.RateLimiterBackendException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * The real limiter: delegates the entire decision to an atomic Lua script in Redis.
 *
 * <p>Single Responsibility — this class does exactly one thing: marshal a {@link RateLimitRequest}
 * into script arguments and unmarshal the reply. It has no opinion on what to do when Redis is
 * down (that is {@code ResilientRateLimiter}'s job), no opinion on which policy applies (that is
 * {@code PolicyResolver}'s job), and no knowledge of HTTP at all.
 */
public class RedisRateLimiter implements RateLimiter {

    private final StringRedisTemplate redis;
    private final Clock clock;

    /**
     * Monotonic counter that makes sliding-window sorted-set members unique. Two requests arriving
     * in the same millisecond would otherwise generate the same member and ZADD would overwrite
     * one, silently under-counting and letting excess traffic through.
     */
    private final AtomicLong sequence = new AtomicLong();

    private final String instanceId = java.util.UUID.randomUUID().toString().substring(0, 8);

    public RedisRateLimiter(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    @Override
    public RateLimitDecision tryAcquire(RateLimitRequest request) {
        var policy = request.policy();
        long now = clock.millis();

        List<String> keys = List.of(request.redisKey());
        String[] args = switch (policy.algorithm()) {
            case TOKEN_BUCKET -> new String[] {
                    Long.toString(policy.limit()),          // capacity
                    Long.toString(policy.refillTokens()),   // tokens per period
                    Long.toString(policy.windowMillis()),   // period length
                    Integer.toString(request.permits()),
                    Long.toString(now)
            };
            case SLIDING_WINDOW -> new String[] {
                    Long.toString(policy.limit()),
                    Long.toString(policy.windowMillis()),
                    Integer.toString(request.permits()),
                    Long.toString(now),
                    instanceId + '-' + sequence.incrementAndGet()
            };
        };

        List<?> result;
        try {
            result = redis.execute(LuaScripts.forAlgorithm(policy.algorithm()), keys, (Object[]) args);
        } catch (DataAccessException e) {
            // Wrapped, not swallowed: the caller decides the failure posture, but it must be told.
            throw new RateLimiterBackendException(
                    "Rate limiter backend unavailable for key " + request.redisKey(), e);
        }

        if (result == null || result.size() < 4) {
            throw new RateLimiterBackendException(
                    "Malformed reply from rate limit script: " + result, null);
        }

        long allowed = toLong(result.get(0));
        long remaining = toLong(result.get(1));
        long retryAfterMs = toLong(result.get(2));
        long resetAt = toLong(result.get(3));

        return allowed == 1
                ? RateLimitDecision.allow(policy.limit(), remaining, resetAt)
                : RateLimitDecision.deny(policy.limit(), Duration.ofMillis(retryAfterMs), resetAt);
    }

    private static long toLong(Object value) {
        return value instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(value));
    }
}
