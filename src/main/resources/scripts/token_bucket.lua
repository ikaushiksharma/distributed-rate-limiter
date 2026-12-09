--[[
  Atomic token bucket.

  WHY LUA: the read-modify-write cycle (read tokens -> compute refill -> decide -> write back)
  must be a single atomic unit. Doing this with GET/SET from the client is a classic lost-update
  race: two app instances read the same token count and both allow a request that should have
  exhausted the bucket. Redis executes a Lua script as one indivisible operation on a single
  thread, so the whole cycle is serialized without any distributed lock.

  WHY NOT INCR + EXPIRE: that yields a *fixed* window. It permits 2x the intended rate across a
  window boundary (N requests at t=0.999s and N more at t=1.001s), and the TTL is set on first
  write so the window start drifts per key.

  KEYS[1] - bucket hash key
  ARGV[1] - capacity            (max burst size)
  ARGV[2] - refill tokens       (tokens added per refill period)
  ARGV[3] - refill period ms    (how long it takes to add refill tokens)
  ARGV[4] - requested permits
  ARGV[5] - now (epoch millis, supplied by caller -- see note below)

  Returns: { allowed(0|1), remaining, retry_after_ms, reset_at_ms }
]]

local key            = KEYS[1]
local capacity       = tonumber(ARGV[1])
local refill_tokens  = tonumber(ARGV[2])
local refill_period  = tonumber(ARGV[3])
local requested      = tonumber(ARGV[4])
local now            = tonumber(ARGV[5])

-- Clock source: we take `now` from the caller rather than redis TIME so the script stays
-- deterministic and therefore replica-safe under legacy verbatim replication, and so tests can
-- inject a virtual clock. All app instances read wall-clock from NTP-synced hosts; the bucket
-- state itself lives in one place, so only skew *between* successive calls matters, and the
-- max(0, ...) elapsed guard below makes a backwards jump harmless rather than a free refill.

local bucket = redis.call('HMGET', key, 'tokens', 'last_refill')
local tokens = tonumber(bucket[1])
local last_refill = tonumber(bucket[2])

if tokens == nil then
  -- Cold bucket: a new identity starts full so a first-time caller is never penalised.
  tokens = capacity
  last_refill = now
end

-- Lazy refill. We never run a background timer per bucket -- with millions of keys that would be
-- ruinous. Instead we compute how much *should* have accrued since the last touch. Buckets that
-- are never touched again simply expire.
local elapsed = math.max(0, now - last_refill)
if elapsed > 0 then
  local accrued = (elapsed / refill_period) * refill_tokens
  tokens = math.min(capacity, tokens + accrued)
  last_refill = now
end

local allowed = 0
local retry_after_ms = 0

if tokens >= requested then
  tokens = tokens - requested
  allowed = 1
else
  -- Time until the deficit is covered, rounded up so the client never retries a millisecond early.
  local deficit = requested - tokens
  retry_after_ms = math.ceil((deficit / refill_tokens) * refill_period)
end

-- Time for the bucket to return to full capacity, reported as the reset hint.
local to_full = capacity - tokens
local reset_at = now + math.ceil((to_full / refill_tokens) * refill_period)

redis.call('HSET', key, 'tokens', tokens, 'last_refill', last_refill)

-- TTL: how long an idle bucket needs to refill completely, plus a safety margin. Once a bucket is
-- full, deleting it is indistinguishable from keeping it (a cold bucket starts full), so expiring
-- is free and bounds memory to the *active* identity set rather than the all-time set.
local ttl_ms = math.ceil((capacity / refill_tokens) * refill_period) + refill_period
redis.call('PEXPIRE', key, ttl_ms)

return { allowed, math.floor(tokens), retry_after_ms, reset_at }
