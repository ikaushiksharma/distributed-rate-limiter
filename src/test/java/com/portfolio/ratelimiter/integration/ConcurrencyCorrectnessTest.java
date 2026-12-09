package com.portfolio.ratelimiter.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.ratelimiter.core.RateLimitRequest;
import com.portfolio.ratelimiter.core.RateLimiter;
import com.portfolio.ratelimiter.policy.RateLimitPolicy;
import com.portfolio.ratelimiter.redis.RedisRateLimiter;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * The load-bearing test of this entire project.
 *
 * <p>Correctness under contention is the reason the algorithm lives in Lua instead of Java. These
 * tests hammer a single bucket from many threads at once and assert that the number of admissions
 * is <em>exactly</em> the limit — not "roughly" the limit. A read-modify-write implemented with
 * client-side GET/SET would over-admit here, and the failure would be invisible under light load,
 * which is precisely what makes it dangerous in production.
 *
 * <p>Note the {@link CountDownLatch} start gate: without it, threads trickle in as the executor
 * schedules them and the test never actually creates contention — a very common way for a
 * concurrency test to pass while proving nothing.
 */
@SpringBootTest
class ConcurrencyCorrectnessTest extends RedisTestBase {

    private static final int THREADS = 64;
    private static final int REQUESTS_PER_THREAD = 20;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Test
    @DisplayName("token bucket admits exactly `limit` under 1280 concurrent requests")
    void tokenBucketIsExactUnderContention() throws Exception {
        // A long window means zero refill during the test, so the expected count is exactly capacity.
        var policy = RateLimitPolicy.tokenBucket("concurrency", 100, Duration.ofHours(1));
        assertExactAdmissions(policy, 100);
    }

    @Test
    @DisplayName("sliding window admits exactly `limit` under 1280 concurrent requests")
    void slidingWindowIsExactUnderContention() throws Exception {
        var policy = RateLimitPolicy.slidingWindow("concurrency", 100, Duration.ofHours(1));
        assertExactAdmissions(policy, 100);
    }

    private void assertExactAdmissions(RateLimitPolicy policy, int expected) throws Exception {
        RateLimiter limiter = new RedisRateLimiter(redisTemplate, Clock.systemUTC());
        var request = RateLimitRequest.of("contended-" + UUID.randomUUID(), policy);

        var allowed = new AtomicInteger();
        var denied = new AtomicInteger();
        var startGate = new CountDownLatch(1);
        var finished = new CountDownLatch(THREADS);

        try (ExecutorService pool = Executors.newFixedThreadPool(THREADS)) {
            for (int i = 0; i < THREADS; i++) {
                pool.submit(() -> {
                    try {
                        startGate.await();   // all threads released simultaneously -> real contention
                        for (int r = 0; r < REQUESTS_PER_THREAD; r++) {
                            if (limiter.tryAcquire(request).allowed()) {
                                allowed.incrementAndGet();
                            } else {
                                denied.incrementAndGet();
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                });
            }

            startGate.countDown();
            assertThat(finished.await(60, TimeUnit.SECONDS)).as("workers completed in time").isTrue();
        }

        int total = THREADS * REQUESTS_PER_THREAD;
        assertThat(allowed.get())
                .as("EXACTLY %d admissions -- any excess proves a lost update", expected)
                .isEqualTo(expected);
        assertThat(denied.get()).isEqualTo(total - expected);
    }

    @Test
    @DisplayName("concurrent traffic across many identities never leaks capacity between buckets")
    void independentIdentitiesDoNotInterfere() throws Exception {
        RateLimiter limiter = new RedisRateLimiter(redisTemplate, Clock.systemUTC());
        var policy = RateLimitPolicy.tokenBucket("isolation", 10, Duration.ofHours(1));

        List<String> identities = java.util.stream.IntStream.range(0, 20)
                .mapToObj(i -> "tenant-" + UUID.randomUUID())
                .toList();

        var startGate = new CountDownLatch(1);
        var finished = new CountDownLatch(identities.size());
        var perIdentityAllowed = new java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>();

        try (ExecutorService pool = Executors.newFixedThreadPool(identities.size())) {
            for (String identity : identities) {
                perIdentityAllowed.put(identity, new AtomicInteger());
                pool.submit(() -> {
                    try {
                        startGate.await();
                        var req = RateLimitRequest.of(identity, policy);
                        for (int r = 0; r < 30; r++) {
                            if (limiter.tryAcquire(req).allowed()) {
                                perIdentityAllowed.get(identity).incrementAndGet();
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        finished.countDown();
                    }
                });
            }
            startGate.countDown();
            assertThat(finished.await(60, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(perIdentityAllowed.values())
                .as("every identity gets its own full budget, no more and no less")
                .allSatisfy(count -> assertThat(count.get()).isEqualTo(10));
    }
}
