# Architecture — Distributed Rate Limiter

## 1. Problem statement

A horizontally scaled API needs a request budget enforced **globally**, not per instance. If each
of 10 pods enforces "100 requests/minute" locally, the real ceiling is 1000/minute — and it drifts
every time the deployment scales. The limit must therefore live in shared state.

That immediately creates the hard problem: shared state plus concurrent writers equals a race.

## 2. The central design problem: the lost update

The naive implementation:

```
tokens = redis.GET(key)        // instance A reads 1     instance B reads 1
if tokens > 0:                 // A: yes                 B: yes
    redis.SET(key, tokens - 1) // A writes 0             B writes 0
    allow()                    // A allows               B allows
```

Two requests admitted against a budget of one. Under low load this is invisible; under the load
that rate limiting exists to handle, it is systematic over-admission.

Three ways out, and why one wins:

| Approach | Verdict |
|---|---|
| Distributed lock (Redlock) | Correct but adds 2+ extra round trips per request and introduces lock-expiry edge cases. Far too expensive for a component on every request. |
| `WATCH`/`MULTI`/`EXEC` optimistic transaction | Correct, but retries under contention — and a rate limiter is *by definition* most contended exactly when it matters most. |
| **Lua script (`EVALSHA`)** | **Chosen.** Redis runs a script as a single atomic unit on its single-threaded command loop. One round trip, no lock, no retry, no contention penalty. |

Everything else in this service follows from that decision.

## 3. Component view

```
                    ┌──────────────────────────────────────────────┐
   HTTP request ───►│ RateLimitFilter          (OncePerRequestFilter)│
                    │  • runs before the dispatcher                 │
                    │  • excludes /actuator, /admin                 │
                    └───────────────┬──────────────────────────────┘
                                    │
                 ┌──────────────────┼───────────────────┐
                 ▼                  ▼                   ▼
        ┌────────────────┐ ┌────────────────┐ ┌──────────────────┐
        │IdentityResolver│ │ PolicyResolver │ │RateLimiterMetrics│
        │ tenant→key→ip  │ │ tenant>route>  │ │ bounded tag      │
        │ hashes secrets │ │ default        │ │ cardinality      │
        └────────────────┘ └────────────────┘ └──────────────────┘
                                    │
                                    ▼
                    ┌──────────────────────────────────┐
                    │ RateLimiter          «interface» │
                    └──────────────┬───────────────────┘
                                   │  (Decorator)
                    ┌──────────────▼───────────────────┐
                    │ ResilientRateLimiter             │
                    │  • CircuitBreaker                │
                    │  • per-policy fail open / closed │
                    └──────────────┬───────────────────┘
                                   │
                    ┌──────────────▼───────────────────┐
                    │ RedisRateLimiter                 │
                    │  • marshals args, unmarshals reply│
                    └──────────────┬───────────────────┘
                                   │ EVALSHA (1 round trip)
                    ┌──────────────▼───────────────────┐
                    │ Redis — single-threaded, atomic  │
                    │  token_bucket.lua                │
                    │  sliding_window.lua              │
                    └──────────────────────────────────┘
```

## 4. Request sequence

```
Client        Filter       IdentityRes   PolicyRes    Resilient     Redis
  │             │               │            │            │           │
  ├─ GET ──────►│               │            │            │           │
  │             ├─ resolve ────►│            │            │           │
  │             │◄─ tenant:acme─┤            │            │           │
  │             ├─ resolve(tenant, GET, /api/search) ─────►│           │
  │             │◄─ policy(TOKEN_BUCKET, 60/min, failOpen)─┤           │
  │             ├─ tryAcquire ───────────────────────────►│           │
  │             │               │            │            ├─ EVALSHA ►│
  │             │               │            │            │           ├─ atomic
  │             │               │            │            │◄─[1,59,0,t]┤  refill+
  │             │◄─ allow(limit=60, rem=59) ──────────────┤           │  consume
  │             │                                                     │
  │             ├─ X-RateLimit-Limit: 60                              │
  │             ├─ X-RateLimit-Remaining: 59                          │
  │◄─ 200 ──────┤                                                     │
```

Denied path returns `429` + `Retry-After` **without** invoking the downstream handler — the work is
never done, which is the entire point.

## 5. Algorithm selection

### Token bucket — `token_bucket.lua`

State: a hash of `{tokens, last_refill}`. Two fields per key regardless of limit.

Refill is **lazy**: rather than a background timer per bucket (impossible at millions of keys), the
script computes how much *should* have accrued since the key was last touched:

```lua
elapsed = max(0, now - last_refill)
tokens  = min(capacity, tokens + (elapsed / refill_period) * refill_tokens)
```

- `max(0, ...)` makes a backwards NTP step a no-op instead of a free refill.
- `min(capacity, ...)` stops idle time banking unlimited burst.

**Use when** bursts are legitimate and limits are large. O(1) memory per key.

### Sliding window log — `sliding_window.lua`

State: a sorted set, one member per request, scored by timestamp. Trim, then count, then insert —
all inside one atomic script.

The property that justifies its cost is boundary resistance. A fixed-window counter allows this:

```
   window 1              │ window 2
   ....................N │ N....................        ← 2N requests in ~0 seconds
                    t=59s│t=61s
```

A sliding window's trailing view still contains the first N, so it refuses. `SlidingWindowAlgorithmTest`
`#resistsWindowBoundaryBurst` asserts exactly this.

**Use when** the limit is a compliance/abuse ceiling that must be exact. O(limit) memory per key.

### Comparison

| | Token bucket | Sliding window log |
|---|---|---|
| Memory / key | 2 hash fields | up to `limit` members |
| Burst | allowed to capacity | none |
| Boundary-gameable | no | no |
| Redis ops | `HMGET`,`HSET`,`PEXPIRE` | `ZREMRANGEBYSCORE`,`ZCARD`,`ZADD`,`PEXPIRE` |
| Cost | O(1) | O(log N) |
| Fits | user-facing APIs | password reset, payments, compliance quotas |

## 6. Failure model

The limiter is a hard dependency on the request path, so its failure behaviour is a design output,
not an afterthought.

```
Redis healthy ──► enforce exactly
      │
      ├─ slow ─────► 250ms timeout ─┐
      └─ down ─────► conn refused ──┤
                                    ▼
                    ┌───────────────────────────────┐
                    │ CircuitBreaker                │
                    │ 50% of last 50 calls fail     │
                    │ (min 10 calls) → OPEN         │
                    └───────────────┬───────────────┘
                                    ▼
                    ┌───────────────────────────────┐
                    │ Per-POLICY posture            │
                    │  failOpen=true  → admit       │
                    │  failOpen=false → reject      │
                    │  both marked degraded=true    │
                    └───────────────────────────────┘
                                    │
                       after 5s → HALF_OPEN → 5 probes
                       success → CLOSED, failure → OPEN
```

**Why a breaker and not just a `catch`:** without it, every request during an outage still pays the
full connection timeout. At 1000 req/s with a 250ms timeout, the thread pool is exhausted in
milliseconds and a Redis outage becomes a total outage. The breaker converts that into a
microsecond-cost fallback.

**Why the posture is per-policy:** it is a product decision, not an infrastructure one.

| Endpoint | Posture | Reasoning |
|---|---|---|
| `GET /api/search` | fail **open** | Cheap and cached. A limiter outage must not become a search outage. |
| `POST /api/orders` | fail **closed** | Expensive, non-idempotent downstream. |
| `POST /api/auth/reset-password` | fail **closed** | Abuse target. If we cannot count, we do not allow. |

## 7. Key design decisions

| Decision | Alternative rejected | Reasoning |
|---|---|---|
| Lua `EVALSHA` | Redlock / `WATCH` retry | One atomic round trip, no contention penalty |
| Caller-supplied `now` | `redis.TIME` inside Lua | Keeps the script deterministic (replica-safe) and lets tests inject a virtual clock instead of sleeping |
| Caller-supplied unique member seed | `math.random` in Lua | Same determinism requirement; also guarantees uniqueness for same-millisecond requests |
| `{identity}` hash tag in key | plain key | Redis Cluster routes the key by the braced substring, so a key's data lands in one slot — required for single-slot script execution |
| Bucket TTL = time-to-full + margin | no expiry | Memory bounded by the *active* identity set. A full bucket is indistinguishable from a cold one, so expiry is free |
| `AtomicReference<Snapshot>` for policies | `synchronized` lookup | Lock-free reads on the hottest path; reload swaps one reference atomically |
| Metrics tagged by policy, never tenant | tag by tenant | Per-tenant tags create one time series per customer and eventually kill the metrics backend |
| `OncePerRequestFilter` | raw `Filter` | Prevents double-charging on `FORWARD`/`ERROR` dispatches |
| API keys stored as SHA-256, unknown ones limited by IP | any key gets its own bucket | Secrets stay out of config and Redis, and a made-up key per request is no way around the limit |
| `X-Tenant-Id` untrusted by default | always trust | The header is caller-controlled; trusting it lets anyone claim the highest plan |
| `X-Forwarded-For` untrusted by default | always trust | The header is caller-controlled; trusting it lets an attacker mint a fresh identity per request |

## 8. Scaling path

| Bottleneck | Signal | Response |
|---|---|---|
| Redis CPU (single-threaded) | `redis_cpu` near 100%, latency climbing | Redis Cluster. Keys already carry `{identity}` hash tags, so scripts stay single-slot |
| Connection pool exhaustion | `max-wait` timeouts, breaker opening | Raise `max-active`; it is bounded on purpose so a Redis stall cannot exhaust app threads |
| Sliding-window memory | `used_memory` growth ∝ traffic | Switch high-limit policies to token bucket; sorted-set cost is O(limit) per key |
| Hot key (one tenant dominating) | one slot saturated | Shard the key by `identity:hash(requestId) % N` and divide the limit by N — trades exactness for spread |

## 9. What is deliberately out of scope

- **Distributed clock consensus.** Bucket state lives in one place; only skew *between* successive
  calls matters, and the `max(0, elapsed)` clamp bounds the damage. Full consensus would cost more
  than the problem is worth.
- **Persistence of limiter state.** Redis runs with `appendonly no`. Losing state on restart costs
  at most one window of over-admission — much cheaper than fsync latency on every request.
- **Admin authentication.** `/admin/**` would sit behind an auth filter on a separate management
  port in a real deployment.
