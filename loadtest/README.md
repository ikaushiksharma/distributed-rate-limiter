# Load testing

## Running

```bash
docker compose up -d --build          # limiter + redis + prometheus + grafana
k6 run loadtest/rate-limiter-load.js
```

## What to record

Do not quote a single throughput number without its conditions. The honest form is:

> Sustained **X req/s** at **p99 Y ms** limiter overhead, on `<CPU/RAM>`, single app instance,
> single Redis instance, N distinct tenant keys, over a 60s hold.

## Reading the result

| Signal | Meaning |
|---|---|
| `http_req_duration` p99 rising while throughput is flat | Redis connection pool saturated — raise `max-active` or shard |
| `throttled_rate` far above expectation | offered load genuinely exceeds the configured ceiling; correct behaviour |
| `throttled_rate` near zero at high load | limits are too loose to be a meaningful test |
| any 5xx | a real bug — the limiter must degrade to allow/deny, never to an error |
| `ratelimiter_degraded_total` climbing | the circuit breaker opened; Redis could not keep up |

## Interpreting the trade-off

Sliding window costs more than token bucket at the same limit: it stores one sorted-set member per
request instead of two hash fields per key. Run the test against `/api/orders` (sliding window) and
`/api/search` (token bucket) and compare `ratelimit_overhead` to quantify it on your own hardware
rather than repeating a number from a blog post.
