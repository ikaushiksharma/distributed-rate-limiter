package com.portfolio.ratelimiter.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.core.RateLimitRequest;
import com.portfolio.ratelimiter.policy.RateLimitPolicy;
import com.portfolio.ratelimiter.redis.RedisRateLimiter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Verifies the token bucket's refill mathematics against a real Redis.
 *
 * <p>Uses a mutable fixed clock so elapsed time is <em>simulated</em>, not slept. A test that
 * asserts "after 30 seconds the bucket has refilled" by calling {@code Thread.sleep(30_000)} is
 * both slow and flaky; advancing an injected clock is instant and exact.
 */
@SpringBootTest
class TokenBucketAlgorithmTest extends RedisTestBase {

    @Autowired
    private StringRedisTemplate redisTemplate;

    private MutableClock clock;
    private RedisRateLimiter limiter;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        limiter = new RedisRateLimiter(redisTemplate, clock);
    }

    private RateLimitRequest request(RateLimitPolicy policy) {
        return RateLimitRequest.of("tenant-" + UUID.randomUUID(), policy);
    }

    @Test
    @DisplayName("a cold bucket starts full, so a first-time caller is never penalised")
    void coldBucketStartsFull() {
        var policy = RateLimitPolicy.tokenBucket("test", 5, Duration.ofMinutes(1));
        var req = request(policy);

        var first = limiter.tryAcquire(req);

        assertThat(first.allowed()).isTrue();
        assertThat(first.remaining()).isEqualTo(4);
    }

    @Test
    @DisplayName("exactly `limit` requests are admitted, and the next one is denied")
    void enforcesExactCapacity() {
        var policy = RateLimitPolicy.tokenBucket("test", 5, Duration.ofMinutes(1));
        var req = request(policy);

        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire(req).allowed())
                    .as("request %d of the burst", i + 1)
                    .isTrue();
        }

        var denied = limiter.tryAcquire(req);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.remaining()).isZero();
        assertThat(denied.retryAfter()).isPositive();
    }

    @Test
    @DisplayName("tokens accrue continuously, not in a lump at the window boundary")
    void refillsProportionallyToElapsedTime() {
        // 60 tokens per 60s == exactly 1 token per second.
        var policy = RateLimitPolicy.tokenBucket("test", 60, Duration.ofSeconds(60));
        var req = request(policy);

        for (int i = 0; i < 60; i++) {
            limiter.tryAcquire(req);
        }
        assertThat(limiter.tryAcquire(req).allowed()).as("bucket drained").isFalse();

        clock.advance(Duration.ofSeconds(10));

        // 10 seconds -> 10 tokens. Exactly 10 should succeed, the 11th must not.
        for (int i = 0; i < 10; i++) {
            assertThat(limiter.tryAcquire(req).allowed())
                    .as("token %d accrued during the 10s pause", i + 1)
                    .isTrue();
        }
        assertThat(limiter.tryAcquire(req).allowed()).as("only 10 tokens accrued").isFalse();
    }

    @Test
    @DisplayName("refill saturates at capacity — idle time does not bank unlimited burst")
    void refillClampsAtCapacity() {
        var policy = RateLimitPolicy.tokenBucket("test", 10, Duration.ofSeconds(10));
        var req = request(policy);

        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire(req);
        }

        // Idle for 100x the window. A naive implementation would accrue 1000 tokens.
        clock.advance(Duration.ofSeconds(1000));

        for (int i = 0; i < 10; i++) {
            assertThat(limiter.tryAcquire(req).allowed()).isTrue();
        }
        assertThat(limiter.tryAcquire(req).allowed())
                .as("burst is capped at capacity regardless of idle duration")
                .isFalse();
    }

    @Test
    @DisplayName("retryAfter is long enough that a client honouring it is actually admitted")
    void retryAfterIsAccurate() {
        var policy = RateLimitPolicy.tokenBucket("test", 10, Duration.ofSeconds(10));
        var req = request(policy);

        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire(req);
        }

        var denied = limiter.tryAcquire(req);
        assertThat(denied.allowed()).isFalse();

        // Waiting one millisecond less than advised must still be denied...
        clock.advance(denied.retryAfter().minusMillis(1));
        assertThat(limiter.tryAcquire(req).allowed())
                .as("retryAfter must not be optimistic")
                .isFalse();

        // ...and honouring it in full must succeed.
        clock.advance(Duration.ofMillis(1));
        assertThat(limiter.tryAcquire(req).allowed())
                .as("retryAfter must not be needlessly pessimistic")
                .isTrue();
    }

    @Test
    @DisplayName("a clock that jumps backwards cannot mint free tokens")
    void backwardsClockJumpIsSafe() {
        var policy = RateLimitPolicy.tokenBucket("test", 5, Duration.ofSeconds(5));
        var req = request(policy);

        for (int i = 0; i < 5; i++) {
            limiter.tryAcquire(req);
        }

        // Simulate NTP stepping the clock backwards.
        clock.rewind(Duration.ofSeconds(60));

        assertThat(limiter.tryAcquire(req).allowed())
                .as("negative elapsed time must clamp to zero, not refill the bucket")
                .isFalse();
    }

    @Test
    @DisplayName("distinct identities get independent buckets")
    void bucketsAreIsolatedPerIdentity() {
        var policy = RateLimitPolicy.tokenBucket("test", 2, Duration.ofMinutes(1));
        var alice = RateLimitRequest.of("alice", policy);
        var bob = RateLimitRequest.of("bob", policy);

        limiter.tryAcquire(alice);
        limiter.tryAcquire(alice);
        assertThat(limiter.tryAcquire(alice).allowed()).isFalse();

        assertThat(limiter.tryAcquire(bob).allowed())
                .as("bob must be unaffected by alice exhausting her bucket")
                .isTrue();
    }

    @Test
    @DisplayName("a multi-permit call consumes its full cost atomically")
    void multiPermitRequestsConsumeProportionally() {
        var policy = RateLimitPolicy.tokenBucket("test", 10, Duration.ofMinutes(1));
        var identity = "tenant-" + UUID.randomUUID();

        var expensive = new RateLimitRequest(identity, policy, 7);
        assertThat(limiter.tryAcquire(expensive).allowed()).isTrue();
        assertThat(limiter.tryAcquire(expensive).allowed())
                .as("only 3 tokens remain, a 7-token call must be rejected")
                .isFalse();

        var cheap = new RateLimitRequest(identity, policy, 3);
        assertThat(limiter.tryAcquire(cheap).allowed())
                .as("a cheaper call still fits in the remaining budget")
                .isTrue();
    }

    /** A {@link Clock} whose instant can be moved by tests. */
    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        void rewind(Duration d) {
            now = now.minus(d);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
