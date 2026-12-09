package com.portfolio.ratelimiter.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.metrics.RateLimiterMetrics;
import com.portfolio.ratelimiter.policy.RateLimitPolicy;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Failure-posture tests.
 *
 * <p>These verify the behaviour that only shows up during an incident — which is exactly the
 * behaviour nobody tests and everybody discovers the hard way. A fake delegate is used rather than
 * a mock so the failure can be toggled mid-test to simulate Redis recovering.
 */
class ResilientRateLimiterTest {

    private RateLimiterMetrics metrics;

    @BeforeEach
    void setUp() {
        metrics = new RateLimiterMetrics(new SimpleMeterRegistry());
    }

    /** Delegate whose health is switchable at runtime. */
    private static final class FlakyLimiter implements RateLimiter {
        volatile boolean healthy = true;
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public RateLimitDecision tryAcquire(RateLimitRequest request) {
            calls.incrementAndGet();
            if (!healthy) {
                throw new RateLimiterBackendException("redis down", new RuntimeException());
            }
            return RateLimitDecision.allow(request.policy().limit(), 42, 0);
        }
    }

    private static CircuitBreaker breaker() {
        return CircuitBreaker.of("test", CircuitBreakerConfig.custom()
                .failureRateThreshold(50)
                .minimumNumberOfCalls(4)
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(4)
                .waitDurationInOpenState(Duration.ofMillis(200))
                .permittedNumberOfCallsInHalfOpenState(2)
                .recordExceptions(RateLimiterBackendException.class)
                .build());
    }

    private static RateLimitRequest failOpenRequest() {
        return RateLimitRequest.of("t1",
                new RateLimitPolicy("open", Algorithm.TOKEN_BUCKET, 10, Duration.ofMinutes(1), true));
    }

    private static RateLimitRequest failClosedRequest() {
        return RateLimitRequest.of("t1",
                new RateLimitPolicy("closed", Algorithm.SLIDING_WINDOW, 10, Duration.ofMinutes(1), false));
    }

    @Test
    @DisplayName("healthy path passes the delegate's decision straight through")
    void passesThroughWhenHealthy() {
        var limiter = new ResilientRateLimiter(new FlakyLimiter(), breaker(), metrics);

        var decision = limiter.tryAcquire(failOpenRequest());

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.remaining()).isEqualTo(42);
        assertThat(decision.degraded()).isFalse();
    }

    @Test
    @DisplayName("fail-open policy admits traffic when the backend dies, flagged as degraded")
    void failOpenAdmitsOnBackendFailure() {
        var delegate = new FlakyLimiter();
        delegate.healthy = false;
        var limiter = new ResilientRateLimiter(delegate, breaker(), metrics);

        var decision = limiter.tryAcquire(failOpenRequest());

        assertThat(decision.allowed()).as("availability preserved").isTrue();
        assertThat(decision.degraded()).as("but the response must admit it is guessing").isTrue();
        assertThat(decision.remaining())
                .as("reporting 0 remaining nudges well-behaved clients to back off")
                .isZero();
    }

    @Test
    @DisplayName("fail-closed policy rejects traffic when the backend dies")
    void failClosedRejectsOnBackendFailure() {
        var delegate = new FlakyLimiter();
        delegate.healthy = false;
        var limiter = new ResilientRateLimiter(delegate, breaker(), metrics);

        var decision = limiter.tryAcquire(failClosedRequest());

        assertThat(decision.allowed()).as("an abusable endpoint stays protected").isFalse();
        assertThat(decision.degraded()).isTrue();
        assertThat(decision.retryAfter()).isPositive();
    }

    @Test
    @DisplayName("the breaker opens and then stops calling the dead backend entirely")
    void breakerOpensAndShortCircuits() {
        var delegate = new FlakyLimiter();
        delegate.healthy = false;
        var cb = breaker();
        var limiter = new ResilientRateLimiter(delegate, cb, metrics);
        var request = failOpenRequest();

        // Fill the sliding window with failures to trip the breaker.
        for (int i = 0; i < 4; i++) {
            limiter.tryAcquire(request);
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        int callsBefore = delegate.calls.get();
        for (int i = 0; i < 50; i++) {
            assertThat(limiter.tryAcquire(request).degraded()).isTrue();
        }

        assertThat(delegate.calls.get())
                .as("an open breaker must not pay the timeout cost 50 more times")
                .isEqualTo(callsBefore);
    }

    @Test
    @DisplayName("the breaker closes again once the backend recovers")
    void breakerRecoversWhenBackendHeals() throws Exception {
        var delegate = new FlakyLimiter();
        delegate.healthy = false;
        var cb = breaker();
        var limiter = new ResilientRateLimiter(delegate, cb, metrics);
        var request = failOpenRequest();

        for (int i = 0; i < 4; i++) {
            limiter.tryAcquire(request);
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);

        delegate.healthy = true;
        cb.transitionToHalfOpenState();      // deterministic stand-in for waitDurationInOpenState

        for (int i = 0; i < 2; i++) {
            assertThat(limiter.tryAcquire(request).degraded())
                    .as("half-open probes reach the recovered backend")
                    .isFalse();
        }

        assertThat(cb.getState())
                .as("successful probes close the breaker and restore full enforcement")
                .isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @DisplayName("a malformed backend reply is treated as a failure, not silently allowed")
    void malformedReplyIsAFailure() {
        RateLimiter broken = request -> {
            throw new RateLimiterBackendException("malformed reply", null);
        };
        var limiter = new ResilientRateLimiter(broken, breaker(), metrics);

        assertThat(limiter.tryAcquire(failClosedRequest()).allowed()).isFalse();
    }
}
