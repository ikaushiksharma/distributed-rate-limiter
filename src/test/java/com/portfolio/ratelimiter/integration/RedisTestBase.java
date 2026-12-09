package com.portfolio.ratelimiter.integration;

import com.redis.testcontainers.RedisContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Shared Redis container for integration tests.
 *
 * <p>Deliberately a real Redis rather than an embedded fake. The entire correctness argument of
 * this service rests on Redis executing Lua atomically on a single thread — a mock would assert
 * that our code calls a method, not that the algorithm is actually race-free. The container is
 * {@code static} so it is started once per JVM and shared across every test class (Testcontainers'
 * singleton pattern), which keeps a full suite run in seconds rather than minutes.
 */
@Testcontainers
public abstract class RedisTestBase {

    protected static final RedisContainer REDIS =
            new RedisContainer(DockerImageName.parse("redis:7.4-alpine"));

    static {
        REDIS.start();
        // No explicit stop: Testcontainers' Ryuk sidecar reaps the container when the JVM exits.
    }

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }
}
