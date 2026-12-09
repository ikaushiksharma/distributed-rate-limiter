package com.portfolio.ratelimiter.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.core.RateLimitRequest;
import com.portfolio.ratelimiter.policy.RateLimitPolicy;
import com.portfolio.ratelimiter.redis.RedisRateLimiter;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Verifies the sliding window's defining property: it cannot be gamed at a window boundary.
 *
 * <p>The boundary test below is the whole reason this algorithm exists. It is the exact scenario a
 * fixed-window counter fails, and being able to demonstrate the failure is what separates
 * "I used a rate limiter" from "I know why this one".
 */
@SpringBootTest
class SlidingWindowAlgorithmTest extends RedisTestBase {

    @Autowired
    private StringRedisTemplate redisTemplate;

    private TokenBucketAlgorithmTest.MutableClock clock;
    private RedisRateLimiter limiter;

    @BeforeEach
    void setUp() {
        clock = new TokenBucketAlgorithmTest.MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        limiter = new RedisRateLimiter(redisTemplate, clock);
    }

    private RateLimitRequest request(RateLimitPolicy policy) {
        return RateLimitRequest.of("tenant-" + UUID.randomUUID(), policy);
    }

    @Test
    @DisplayName("admits exactly `limit` requests within the window")
    void enforcesLimitWithinWindow() {
        var policy = RateLimitPolicy.slidingWindow("test", 3, Duration.ofSeconds(10));
        var req = request(policy);

        assertThat(limiter.tryAcquire(req).remaining()).isEqualTo(2);
        assertThat(limiter.tryAcquire(req).remaining()).isEqualTo(1);
        assertThat(limiter.tryAcquire(req).remaining()).isZero();
        assertThat(limiter.tryAcquire(req).allowed()).isFalse();
    }

    @Test
    @DisplayName("THE boundary test: a fixed window would allow 2x the limit here, sliding does not")
    void resistsWindowBoundaryBurst() {
        // 5 requests per 10 seconds.
        var policy = RateLimitPolicy.slidingWindow("test", 5, Duration.ofSeconds(10));
        var req = request(policy);

        // t=9.0s..9.4s: burn the entire budget at the very end of a would-be fixed window.
        // The 100ms spacing matters: entries sharing one timestamp would all age out together,
        // which would hide the gradual-recovery property this test is meant to demonstrate.
        clock.advance(Duration.ofSeconds(9));
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire(req).allowed()).isTrue();
            clock.advance(Duration.ofMillis(100));
        }
        // Now at t=9.5s, with entries at 9.0, 9.1, 9.2, 9.3, 9.4.

        // t=11.5s: a fixed window keyed on the 10s bucket would have RESET at t=10s, admitting 5
        // more and letting 10 requests through in a ~2.5s span. The sliding window still sees all
        // five prior entries inside its trailing 10s view, so it correctly refuses.
        clock.advance(Duration.ofSeconds(2));
        assertThat(limiter.tryAcquire(req).allowed())
                .as("boundary-straddling burst must be rejected")
                .isFalse();

        // t=18.9s: the oldest entry (t=9.0s) expires at t=19.0s, so nothing has aged out yet.
        clock.advance(Duration.ofMillis(7400));
        assertThat(limiter.tryAcquire(req).allowed())
                .as("no capacity returns before the oldest entry actually leaves the window")
                .isFalse();

        // t=19.0s: the t=9.0s entry now falls outside the trailing window, freeing exactly one slot.
        clock.advance(Duration.ofMillis(100));
        assertThat(limiter.tryAcquire(req).allowed())
                .as("capacity returns gradually as individual entries expire")
                .isTrue();
        assertThat(limiter.tryAcquire(req).allowed())
                .as("only one slot freed, not the whole window")
                .isFalse();
    }

    @Test
    @DisplayName("entries age out individually, so recovery is gradual rather than a cliff")
    void entriesExpireIndividually() {
        var policy = RateLimitPolicy.slidingWindow("test", 3, Duration.ofSeconds(30));
        var req = request(policy);

        limiter.tryAcquire(req);                       // t=0
        clock.advance(Duration.ofSeconds(10));
        limiter.tryAcquire(req);                       // t=10
        clock.advance(Duration.ofSeconds(10));
        limiter.tryAcquire(req);                       // t=20
        assertThat(limiter.tryAcquire(req).allowed()).isFalse();

        clock.advance(Duration.ofSeconds(11));         // t=31: the t=0 entry expires
        assertThat(limiter.tryAcquire(req).allowed()).isTrue();
        assertThat(limiter.tryAcquire(req).allowed()).isFalse();
    }

    @Test
    @DisplayName("retryAfter points at the moment the oldest entry leaves the window")
    void retryAfterTracksOldestEntry() {
        var policy = RateLimitPolicy.slidingWindow("test", 2, Duration.ofSeconds(20));
        var req = request(policy);

        limiter.tryAcquire(req);                       // t=0
        clock.advance(Duration.ofSeconds(5));
        limiter.tryAcquire(req);                       // t=5

        var denied = limiter.tryAcquire(req);          // still t=5
        assertThat(denied.allowed()).isFalse();
        // Oldest is at t=0, expires at t=20, so from t=5 that is 15 seconds away.
        assertThat(denied.retryAfter()).isEqualTo(Duration.ofSeconds(15));

        clock.advance(denied.retryAfter());
        assertThat(limiter.tryAcquire(req).allowed()).isTrue();
    }

    @Test
    @DisplayName("requests in the same millisecond each consume a slot (unique members)")
    void sameMillisecondRequestsAreCountedIndividually() {
        // Regression guard: if sorted-set members were keyed only by timestamp, ZADD would
        // overwrite rather than append and 5 same-ms requests would count as 1.
        var policy = RateLimitPolicy.slidingWindow("test", 5, Duration.ofSeconds(60));
        var req = request(policy);

        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire(req).allowed()).isTrue();   // clock never advances
        }
        assertThat(limiter.tryAcquire(req).allowed())
                .as("all 5 same-millisecond requests must have been counted")
                .isFalse();
    }

    @Test
    @DisplayName("a multi-permit call is all-or-nothing, never partially admitted")
    void multiPermitIsAtomic() {
        var policy = RateLimitPolicy.slidingWindow("test", 5, Duration.ofSeconds(60));
        var identity = "tenant-" + UUID.randomUUID();

        assertThat(limiter.tryAcquire(new RateLimitRequest(identity, policy, 3)).allowed()).isTrue();

        // Only 2 slots remain; a 3-permit call must be rejected outright rather than consuming 2.
        assertThat(limiter.tryAcquire(new RateLimitRequest(identity, policy, 3)).allowed()).isFalse();

        assertThat(limiter.tryAcquire(new RateLimitRequest(identity, policy, 2)).allowed())
                .as("the rejected call must not have consumed partial capacity")
                .isTrue();
    }
}
