# Distributed Rate Limiter

A production-shaped API rate limiting gateway built on Spring Boot 3.5 and Java 21, using
**atomic Lua scripts in Redis** so the limit holds globally across every instance of a horizontally
scaled service.

**51 tests, all passing**, including exact-count concurrency proofs against a real Redis via
Testcontainers.

---

## What it is

An enforcement filter that sits in front of your API and decides, per request, whether the caller is
within their budget — before any business code runs. It supports two algorithms, per-tenant and
per-route policies, hot reloading, and a defined failure posture for when Redis itself is down.

## The problem it solves

### Problem 1 — a local limiter is not a limit

Run 10 pods each enforcing "100 req/min" and your actual ceiling is 1000 req/min. Autoscale to 20
pods and it silently becomes 2000. The limit has to live in shared state to mean anything.

### Problem 2 — shared state creates a race

The obvious implementation is wrong:

```java
long tokens = redis.get(key);        // pod A reads 1   |  pod B reads 1
if (tokens > 0) {                    // A: yes          |  B: yes
    redis.set(key, tokens - 1);      // A writes 0      |  B writes 0
    allow();                         // ---- both admitted against a budget of one ----
}
```

This is a **lost update**. It never shows up in light testing and always shows up under the exact
load that rate limiting exists to survive.

**The fix:** move the entire read-modify-write into a Lua script. Redis executes scripts atomically
on its single-threaded command loop, so the whole cycle is serialized — one round trip, no
distributed lock, no optimistic-retry storm under contention.

`ConcurrencyCorrectnessTest` fires **1,280 concurrent requests from 64 threads** at a single bucket
with a limit of 100 and asserts that **exactly 100** are admitted. Not "about 100". Exactly.

### Problem 3 — the boundary burst

A fixed-window counter (`INCR` + `EXPIRE`) permits double the intended rate across a window edge:

```
   window 1                 │  window 2
   ...................100   │  100...................     ← 200 requests in ~2 seconds
                      t=59s │ t=61s
```

The sliding window log keeps a per-request entry and trims by a trailing timestamp, so the first 100
are still in view at t=61s. `SlidingWindowAlgorithmTest#resistsWindowBoundaryBurst` asserts it.

### Problem 4 — the limiter itself becomes the outage

If Redis dies and every request still waits out a 250 ms timeout, the thread pool exhausts in
milliseconds and a dependency outage becomes a total outage. A circuit breaker turns that into a
microsecond-cost fallback, and each policy declares whether it fails **open** (stay available) or
**closed** (stay protected).

---

## Features

- **Two algorithms** — token bucket (burst-tolerant, O(1) memory) and sliding window log
  (exact, boundary-proof, O(limit) memory)
- **Policy resolution** with precedence: tenant override → route rule → default
- **Hot reload** — policies swap atomically via `AtomicReference`, no restart, no lock on the read path
- **Per-policy failure posture** — fail-open for availability, fail-closed for abuse-sensitive routes
- **Circuit breaker** (Resilience4j) so an unhealthy Redis fails fast instead of exhausting threads
- **Standards-compliant responses** — `429`, `Retry-After` (RFC 9110), `X-RateLimit-*`,
  RFC 9457 problem+json body
- **Identity resolution** — tenant, from a known API key or a trusted gateway, else IP. No header is
  trusted by default
- **Observability** — Micrometer/Prometheus with deliberately bounded tag cardinality
- **Multi-permit requests** — an expensive endpoint can cost more than one token, atomically

---

## Quick start

```bash
# Everything: limiter + Redis + Prometheus + Grafana
docker compose up --build

# Allowed
curl -i localhost:8080/api/search

# Trip the strict policy (3 per 15 min) — the 4th returns 429
for i in $(seq 1 4); do
  curl -s -o /dev/null -w '%{http_code} ' \
    -X POST localhost:8080/api/auth/reset-password
done
# → 200 200 200 429

# Which policy would apply?
curl 'localhost:8080/admin/policies/resolve?method=POST&path=/api/auth/reset-password'
```

### Tests

```bash
mvn test        # 51 tests; Testcontainers starts a real Redis automatically
```

Requires a running Docker daemon. Works with Docker Desktop, Colima, Rancher, or Podman.
> On Colima the daemon socket is not at `/var/run/docker.sock`, so point Testcontainers at it once:
> ```bash
> echo 'docker.host=unix\:///'"$HOME"'/.colima/default/docker.sock' > ~/.testcontainers.properties
> ```
> The Ryuk socket hint is already set for you in the Surefire config in `pom.xml`.

---

## Configuration

```yaml
ratelimit:
  trust-proxy-headers: false      # XFF is caller-controlled — only enable behind a trusted proxy
  trust-tenant-header: false      # so is X-Tenant-Id — only behind a gateway that sets it itself

  api-keys:                       # sha256 of each key → its tenant; unknown keys are limited by IP
    "<sha256>": enterprise-acme

  default-rule:                   # catch-all: the gateway is never accidentally unlimited
    algorithm: TOKEN_BUCKET
    limit: 100
    window: 1m
    fail-open: true

  routes:                         # first match wins — order specific patterns above broad ones
    - name: password_reset
      pattern: /api/auth/reset-password
      method: POST
      algorithm: SLIDING_WINDOW   # exact: this is an abuse ceiling
      limit: 3
      window: 15m
      fail-open: false            # if we cannot count, we do not allow

  tenant-overrides:
    enterprise-acme: { limit: 10000, window: 1m }
```

---

## Java & engineering principles demonstrated

### Language features (Java 21)

| Feature | Where | Why it is the right tool |
|---|---|---|
| **Records** | `RateLimitDecision`, `RateLimitPolicy`, `RateLimitRequest` | Immutable value objects with structural equality. Thread-safe by construction — critical when the same policy instance is read concurrently by every request thread. |
| **Compact constructors** | `RateLimitPolicy`, `RateLimitRequest` | Validation at construction means an invalid policy cannot exist. Fails at startup, not at 3am on the request path. |
| **Sealed-by-enum + exhaustive `switch`** | `LuaScripts.forAlgorithm`, `RedisRateLimiter` | Arrow `switch` over an enum with no `default`: adding a third algorithm becomes a **compile error** at every site that must handle it, instead of a silent runtime fallthrough. |
| **`AtomicReference`** | `PolicyResolver` | Lock-free reads on the hottest path in the service. |
| **`AtomicLong`** | `RedisRateLimiter.sequence` | Guarantees unique sorted-set members for same-millisecond requests without synchronization. |
| **Try-with-resources on `ExecutorService`** | concurrency tests | Java 21 made `ExecutorService` `AutoCloseable`; the block now cannot exit before workers finish. |
| **`HexFormat`** | `IdentityResolver` | JDK 17+ replacement for hand-rolled hex loops. |

### OOP & SOLID

- **Single Responsibility** — `RedisRateLimiter` only marshals to Redis. It has no opinion on
  failure handling, policy selection, or HTTP. Each of those is a separate collaborator.
- **Open/Closed** — resilience was added by *wrapping* `RedisRateLimiter` in `ResilientRateLimiter`,
  not by editing it. A new algorithm is a new Lua file plus one enum constant.
- **Liskov Substitution** — every `RateLimiter` implementation honours the same contract, which is
  why the test suite can swap in a `FlakyLimiter` and the production decorator behaves identically.
- **Interface Segregation** — `RateLimiter` has exactly one method. Nothing implements more than it needs.
- **Dependency Inversion** — the filter depends on the `RateLimiter` abstraction; the composition
  root in `RateLimiterConfiguration` is the only place that knows a concrete type exists.

### Design patterns

| Pattern | Applied as |
|---|---|
| **Decorator** | `ResilientRateLimiter` wraps `RedisRateLimiter` to add circuit breaking transparently |
| **Strategy** | `Algorithm` selects the Lua script; callers are unaware which one runs |
| **Chain of Responsibility** | Servlet filter chain — reject at the edge, before any handler |
| **Factory** | Static factories (`RateLimitDecision.allow/deny`) express intent better than a 6-arg constructor |
| **Immutable snapshot** | `PolicyResolver.Snapshot` — hot reload without locking readers |

### Concurrency

- Atomicity delegated to Redis' single-threaded execution model rather than to application locks
- Lock-free configuration reads via atomic reference swap
- Bounded connection pool (`max-active: 64`, `max-wait: 100ms`) so a Redis stall cannot exhaust
  Tomcat's threads — fail fast into the breaker instead of queueing
- `CountDownLatch` start gates in tests so contention is genuinely simultaneous rather than
  trickled in by the scheduler

### Testing

| Layer | What it proves |
|---|---|
| `PolicyResolverTest` (8) | precedence and ordering — pure logic, no Spring, no I/O |
| `IdentityResolverTest` (9) | security boundary: hashing, spoofing resistance, precedence |
| `ResilientRateLimiterTest` (6) | incident behaviour — breaker opens, short-circuits, recovers |
| `TokenBucketAlgorithmTest` (8) | refill maths, capacity clamping, backwards clock safety |
| `SlidingWindowAlgorithmTest` (6) | boundary resistance, individual expiry, atomic multi-permit |
| `ConcurrencyCorrectnessTest` (3) | **exact** admission counts under 1,280 concurrent requests |
| `RateLimitFilterIntegrationTest` (8) | the HTTP contract clients actually integrate against |

Two techniques worth calling out:

- **Injected `Clock`.** Time-dependent behaviour is tested by advancing a mutable clock, so
  "after 1000 seconds of idling the bucket is still capped" runs in microseconds and is
  deterministic. No `Thread.sleep`, no flakiness.
- **Real Redis, not a mock.** The correctness claim is *"Redis executes this atomically"*. A mock
  would verify that we call a method; only a real server verifies the property.

---

## Project layout

```
src/main/java/com/portfolio/ratelimiter/
├── core/          Algorithm, RateLimiter, RateLimitDecision/Request, ResilientRateLimiter
├── redis/         RedisRateLimiter, LuaScripts
├── policy/        RateLimitPolicy, PolicyProperties, PolicyResolver
├── web/           RateLimitFilter, IdentityResolver
├── metrics/       RateLimiterMetrics
├── config/        RateLimiterConfiguration  (composition root)
└── api/           AdminController, DemoController
src/main/resources/scripts/
├── token_bucket.lua
└── sliding_window.lua
docs/ARCHITECTURE.md    diagrams, algorithm comparison, failure model, scaling path
loadtest/               k6 script + how to report numbers honestly
```

---

## Resume bullet

> Built a distributed API rate limiter (Spring Boot 3.5, Java 21, Redis, Resilience4j) enforcing
> global per-tenant quotas across horizontally scaled instances. Implemented token-bucket and
> sliding-window algorithms as atomic Lua scripts to eliminate the read-modify-write race that
> causes over-admission under load — verified by a Testcontainers test asserting exactly 100
> admissions from 1,280 concurrent requests. Added a circuit breaker with per-policy fail-open/
> fail-closed postures so a Redis outage degrades to a defined behaviour instead of exhausting the
> thread pool.

## Interview questions this project prepares you for

- Why Lua instead of `INCR`/`EXPIRE`, `WATCH`/`MULTI`, or Redlock?
- Walk me through the lost-update race and how atomicity removes it.
- Token bucket vs sliding window — memory, burst, and boundary behaviour.
- What happens when Redis goes down? Why is fail-open a *per-endpoint* decision?
- Why does the Lua script take `now` as an argument instead of calling `redis.TIME`?
- How would this behave on Redis Cluster? (Answer: `{identity}` hash tags keep each key in one slot.)
- Why is metric cardinality tagged by policy and never by tenant?
- How do you test a time-dependent algorithm without `Thread.sleep`?
