package com.portfolio.ratelimiter.core;

/**
 * Signals that the limiter could not reach a verdict because the backing store failed.
 *
 * <p>Deliberately unchecked: a backend outage is not something an individual call site can
 * meaningfully recover from. Recovery is a cross-cutting policy decision, handled once by
 * {@code ResilientRateLimiter} rather than repeated in every caller.
 */
public class RateLimiterBackendException extends RuntimeException {

    public RateLimiterBackendException(String message, Throwable cause) {
        super(message, cause);
    }
}
