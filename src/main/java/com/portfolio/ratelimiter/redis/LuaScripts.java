package com.portfolio.ratelimiter.redis;

import com.portfolio.ratelimiter.core.Algorithm;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * Loads and caches the Lua scripts.
 *
 * <p>{@link DefaultRedisScript} computes the SHA1 once at construction, so Spring Data issues
 * {@code EVALSHA} rather than shipping the full script body on every request — meaningful when the
 * limiter runs on every inbound call. If the script has been evicted from Redis' cache (e.g. after
 * {@code SCRIPT FLUSH} or a failover), Spring transparently falls back to {@code EVAL} and the SHA
 * is repopulated. That fallback is exactly why the scripts must stay deterministic.
 *
 * <p>Note the {@code List<Long>} return type: Lua tables of integers arrive as a Java list, and
 * Redis truncates Lua numbers to integers on the wire — which is why the token bucket floors its
 * fractional token count before returning.
 */
public final class LuaScripts {

    @SuppressWarnings("unchecked")
    private static final RedisScript<List> TOKEN_BUCKET =
            new DefaultRedisScript<>(read("scripts/token_bucket.lua"), List.class);

    @SuppressWarnings("unchecked")
    private static final RedisScript<List> SLIDING_WINDOW =
            new DefaultRedisScript<>(read("scripts/sliding_window.lua"), List.class);

    private LuaScripts() {
    }

    @SuppressWarnings("rawtypes")
    public static RedisScript<List> forAlgorithm(Algorithm algorithm) {
        return switch (algorithm) {
            case TOKEN_BUCKET -> TOKEN_BUCKET;
            case SLIDING_WINDOW -> SLIDING_WINDOW;
        };
    }

    private static String read(String path) {
        try (var in = new ClassPathResource(path).getInputStream()) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to load Lua script: " + path, e);
        }
    }
}
