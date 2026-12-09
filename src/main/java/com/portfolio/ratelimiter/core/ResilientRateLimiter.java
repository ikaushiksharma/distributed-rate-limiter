package com.portfolio.ratelimiter.core;

import com.portfolio.ratelimiter.metrics.RateLimiterMetrics;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decorator that gives the limiter a defined behaviour when Redis is unhealthy.
 *
 * <p>This is the Decorator pattern and the Open/Closed Principle working together: resilience is
 * added around {@link RedisRateLimiter} without editing a line of it, and the web layer still only
 * knows about {@link RateLimiter}.
 *
 * <p>Why a circuit breaker rather than just catching the exception: without one, every request
 * during a Redis outage still pays the full connection timeout before failing over. At any real
 * traffic level that converts a dependency outage into a latency collapse of the whole service.
 * The breaker trips after a failure threshold and then fails fast — microseconds instead of
 * seconds — while periodically probing for recovery.
 *
 * <p>The fail-open/fail-closed choice is per-policy, not global, because it is a business decision:
 * a public search endpoint should stay available if the limiter dies; a password-reset or
 * payment-initiation endpoint should not.
 */
public class ResilientRateLimiter implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(ResilientRateLimiter.class);

    private final RateLimiter delegate;
    private final CircuitBreaker circuitBreaker;
    private final RateLimiterMetrics metrics;

    public ResilientRateLimiter(RateLimiter delegate, CircuitBreaker circuitBreaker, RateLimiterMetrics metrics) {
        this.delegate = delegate;
        this.circuitBreaker = circuitBreaker;
        this.metrics = metrics;
    }

    @Override
    public RateLimitDecision tryAcquire(RateLimitRequest request) {
        try {
            return circuitBreaker.executeSupplier(() -> delegate.tryAcquire(request));
        } catch (CallNotPermittedException e) {
            // Breaker is open: we are not even attempting Redis. Expected during an outage, so this
            // is debug-level -- logging at warn here would produce one line per request.
            log.debug("Circuit open, applying fallback for policy {}", request.policy().name());
            return fallback(request);
        } catch (RateLimiterBackendException e) {
            log.warn("Rate limiter backend failure for policy {}: {}",
                    request.policy().name(), e.getMessage());
            return fallback(request);
        }
    }

    private RateLimitDecision fallback(RateLimitRequest request) {
        var policy = request.policy();
        metrics.recordDegraded(policy.name(), policy.failOpen());

        if (policy.failOpen()) {
            // Admit, but report zero remaining so well-behaved clients self-throttle, and mark the
            // decision degraded so the `degraded=true` metric makes the blast radius visible.
            return RateLimitDecision.allow(policy.limit(), 0, System.currentTimeMillis()).asDegraded();
        }
        return RateLimitDecision
                .deny(policy.limit(), Duration.ofSeconds(1), System.currentTimeMillis())
                .asDegraded();
    }
}
