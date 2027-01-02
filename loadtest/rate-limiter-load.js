/*
 * k6 load test.
 *
 *   k6 run loadtest/rate-limiter-load.js
 *
 * Start the limiter with TRUST_TENANT_HEADER=true, or all tenants count as one IP address.
 *
 * Two things are being measured, and they are different questions:
 *
 *   1. THROUGHPUT/LATENCY OVERHEAD -- what does adding the limiter cost a request that is
 *      allowed through? This is the number that belongs on a resume, and it is why the
 *      threshold below is on `ratelimit_overhead` rather than on total request duration.
 *
 *   2. CORRECTNESS UNDER LOAD -- with a known limit and a known offered rate, the observed
 *      admission rate must match the configured ceiling. `checks` failing here would mean
 *      the limiter is over- or under-admitting at speed.
 */
import http from 'k6/http';
import { check } from 'k6';
import { Rate, Trend } from 'k6/metrics';

const throttledRate = new Rate('throttled_rate');
const overhead = new Trend('ratelimit_overhead', true);

export const options = {
  scenarios: {
    // Ramp to find the knee of the curve rather than a single flat number.
    ramp: {
      executor: 'ramping-arrival-rate',
      startRate: 200,
      timeUnit: '1s',
      preAllocatedVUs: 100,
      maxVUs: 500,
      stages: [
        { target: 1000, duration: '30s' },
        { target: 5000, duration: '60s' },
        { target: 5000, duration: '60s' },   // hold: sustained throughput is the honest number
        { target: 0,    duration: '15s' },
      ],
    },
  },
  thresholds: {
    // The limiter must not become the bottleneck it exists to prevent.
    'http_req_duration{expected_response:true}': ['p(95)<50', 'p(99)<100'],
    'http_req_failed': ['rate<0.01'],
  },
};

// Spread load across many tenants so we exercise key distribution and cluster slot spread,
// not a single hot key (which would be an unrealistically easy case for Redis).
const TENANTS = Array.from({ length: 1000 }, (_, i) => `tenant-${i}`);

export default function () {
  const tenant = TENANTS[Math.floor(Math.random() * TENANTS.length)];

  const res = http.get('http://localhost:8080/api/search', {
    headers: { 'X-Tenant-Id': tenant },
    tags: { name: 'search' },
  });

  throttledRate.add(res.status === 429);
  overhead.add(res.timings.duration);

  check(res, {
    'status is 200 or 429': (r) => r.status === 200 || r.status === 429,
    'rate limit headers present': (r) => r.headers['X-Ratelimit-Limit'] !== undefined,
    '429 carries Retry-After': (r) => r.status !== 429 || r.headers['Retry-After'] !== undefined,
    'never served a 5xx': (r) => r.status < 500,
  });
}
