package com.portfolio.ratelimiter.core;

/**
 * The rate limiting strategies supported by the gateway.
 *
 * <p>Each constant maps 1:1 to a Lua script that runs atomically inside Redis. The choice is a
 * genuine engineering trade-off rather than a preference:
 *
 * <ul>
 *   <li>{@link #TOKEN_BUCKET} — allows controlled bursts up to the bucket capacity, then degrades
 *       to a smooth refill rate. Best for user-facing APIs where a short burst is legitimate.
 *   <li>{@link #SLIDING_WINDOW} — enforces a hard ceiling over a rolling interval with no burst
 *       allowance. Costs more memory (one sorted-set member per request) but cannot be gamed by
 *       straddling a window boundary the way a fixed window can.
 * </ul>
 */
public enum Algorithm {
    TOKEN_BUCKET,
    SLIDING_WINDOW
}
