package com.portfolio.ratelimiter.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.core.ResilientRateLimiter;
import com.portfolio.ratelimiter.metrics.RateLimiterMetrics;
import com.portfolio.ratelimiter.policy.PolicyResolver;
import com.portfolio.ratelimiter.redis.RedisRateLimiter;
import com.portfolio.ratelimiter.web.IdentityResolver;
import com.portfolio.ratelimiter.web.RateLimitFilter;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Composition root. All wiring lives here so the components themselves stay free of framework glue. */
@Configuration
public class RateLimiterConfiguration {

    private static final List<String> EXCLUDED_PATHS =
            List.of("/actuator/**", "/admin/**", "/error");

    /**
     * Injected rather than calling {@code System.currentTimeMillis()} inline. This is what makes
     * the refill maths testable: a test can advance a fixed clock by 30 seconds instantly instead
     * of sleeping for 30 seconds.
     */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public CircuitBreaker rateLimiterCircuitBreaker(MeterRegistry meterRegistry) {
        var config = CircuitBreakerConfig.custom()
                // Percentage-based rather than a raw count: a fixed count trips on 5 failures whether
                // that is 5-out-of-10 or 5-out-of-100000.
                .failureRateThreshold(50)
                // Do not judge until there is a statistically meaningful sample, or one unlucky
                // timeout at startup opens the breaker for everyone.
                .minimumNumberOfCalls(10)
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(50)
                .waitDurationInOpenState(Duration.ofSeconds(5))
                // Half-open lets a trickle of real traffic probe recovery instead of flipping the
                // full load back onto a Redis that may still be cold.
                .permittedNumberOfCallsInHalfOpenState(5)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .recordExceptions(com.portfolio.ratelimiter.core.RateLimiterBackendException.class)
                .build();

        var registry = CircuitBreakerRegistry.of(config);
        // Publishes breaker state transitions as metrics -- without this an open breaker is invisible.
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meterRegistry);
        return registry.circuitBreaker("redis-rate-limiter");
    }

    @Bean
    public RateLimiter rateLimiter(
            StringRedisTemplate redisTemplate,
            Clock clock,
            CircuitBreaker circuitBreaker,
            RateLimiterMetrics metrics) {
        // Decorator chain: Redis limiter wrapped in resilience. The filter sees only RateLimiter.
        return new ResilientRateLimiter(new RedisRateLimiter(redisTemplate, clock), circuitBreaker, metrics);
    }

    @Bean
    public FilterRegistrationBean<RateLimitFilter> rateLimitFilter(
            RateLimiter rateLimiter,
            PolicyResolver policyResolver,
            IdentityResolver identityResolver,
            RateLimiterMetrics metrics,
            ObjectMapper objectMapper) {

        var registration = new FilterRegistrationBean<>(new RateLimitFilter(
                rateLimiter, policyResolver, identityResolver, metrics, objectMapper, EXCLUDED_PATHS));
        registration.addUrlPatterns("/*");
        // Run early: rejecting at the edge is the entire point. Anything that allocates or queries
        // before the limiter has decided is work an attacker can force us to do for free.
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }
}
