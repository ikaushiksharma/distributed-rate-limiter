package com.portfolio.ratelimiter.core;

/**
 * The single abstraction the web layer depends on.
 *
 * <p>This is the Dependency Inversion Principle in practice: {@code RateLimitFilter} is written
 * against this interface, so the Redis implementation, the circuit-breaker decorator, and the
 * in-memory test double are all interchangeable without touching the caller.
 */
public interface RateLimiter {

    /**
     * Atomically evaluates and, if permitted, consumes permits for the given request.
     *
     * @throws RateLimiterBackendException when the backing store cannot be reached
     */
    RateLimitDecision tryAcquire(RateLimitRequest request);
}
