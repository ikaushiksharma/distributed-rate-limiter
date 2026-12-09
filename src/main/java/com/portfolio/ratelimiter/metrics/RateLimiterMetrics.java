package com.portfolio.ratelimiter.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/**
 * Instrumentation for the limiter.
 *
 * <p>Meters are cached in a {@link ConcurrentHashMap} rather than resolved from the registry on
 * every call. Micrometer's {@code registry.counter(...)} does a map lookup plus tag-list allocation
 * each time; on a component that runs for every inbound HTTP request that allocation is worth
 * removing.
 *
 * <p>Tag cardinality is deliberately bounded: we tag by <em>policy name</em>, never by tenant or
 * identity. Tagging by tenant would create one time series per customer and eventually take down
 * the metrics backend — a classic and expensive production mistake.
 */
@Component
public class RateLimiterMetrics {

    private final MeterRegistry registry;
    private final ConcurrentHashMap<String, Counter> allowed = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Counter> denied = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Counter> degraded = new ConcurrentHashMap<>();
    private final Timer evaluationTimer;

    public RateLimiterMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.evaluationTimer = Timer.builder("ratelimiter.evaluation")
                .description("Time to reach a rate limit decision, including the Redis round trip")
                .publishPercentiles(0.5, 0.95, 0.99)
                .publishPercentileHistogram()
                .register(registry);
    }

    public void recordAllowed(String policy) {
        allowed.computeIfAbsent(policy, p -> Counter.builder("ratelimiter.decisions")
                .tag("policy", p).tag("outcome", "allowed").register(registry)).increment();
    }

    public void recordDenied(String policy) {
        denied.computeIfAbsent(policy, p -> Counter.builder("ratelimiter.decisions")
                .tag("policy", p).tag("outcome", "denied").register(registry)).increment();
    }

    public void recordDegraded(String policy, boolean failedOpen) {
        String key = policy + ':' + failedOpen;
        degraded.computeIfAbsent(key, k -> Counter.builder("ratelimiter.degraded")
                .tag("policy", policy)
                .tag("posture", failedOpen ? "fail_open" : "fail_closed")
                .register(registry)).increment();
    }

    public void recordLatency(long nanos) {
        evaluationTimer.record(nanos, TimeUnit.NANOSECONDS);
    }
}
