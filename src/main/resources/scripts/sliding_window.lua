--[[
  Atomic sliding window log.

  Keeps one sorted-set member per request, scored by timestamp. Trims anything older than the
  window, then counts what remains. This gives an exact rolling count -- unlike a fixed window it
  cannot be gamed by straddling the boundary, and unlike a sliding-window *counter* it does not
  approximate via weighted interpolation.

  COST: O(log N) per insert and memory proportional to the limit per key. That is the deliberate
  trade for exactness; use the token bucket when limits are large or bursts are acceptable.

  IMPORTANT: the trim happens before the count, and the whole thing is atomic, so concurrent
  callers can never both observe a stale count and both be admitted.

  KEYS[1] - window sorted set key
  ARGV[1] - limit
  ARGV[2] - window size ms
  ARGV[3] - requested permits
  ARGV[4] - now (epoch millis)
  ARGV[5] - unique member seed (caller-supplied; avoids Math.random inside the script)

  Returns: { allowed(0|1), remaining, retry_after_ms, reset_at_ms }
]]

local key       = KEYS[1]
local limit     = tonumber(ARGV[1])
local window    = tonumber(ARGV[2])
local requested = tonumber(ARGV[3])
local now       = tonumber(ARGV[4])
local seed      = ARGV[5]

local window_start = now - window

-- Drop everything that has aged out of the window. This is what makes the window "slide".
redis.call('ZREMRANGEBYSCORE', key, '-inf', window_start)

local current = redis.call('ZCARD', key)

if current + requested > limit then
  -- Denied. Retry becomes possible when the oldest surviving entry leaves the window.
  local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
  local retry_after_ms = window
  if oldest[2] ~= nil then
    retry_after_ms = math.max(1, math.ceil((tonumber(oldest[2]) + window) - now))
  end
  -- Refresh TTL even on denial so a key under sustained overload does not expire mid-window.
  redis.call('PEXPIRE', key, window)
  return { 0, 0, retry_after_ms, now + retry_after_ms }
end

-- Admit: one member per permit. Members must be unique or ZADD would overwrite rather than append,
-- silently under-counting. Seed comes from the caller (request id + counter) to guarantee that.
for i = 1, requested do
  redis.call('ZADD', key, now, seed .. ':' .. i)
end

redis.call('PEXPIRE', key, window)

local remaining = limit - (current + requested)
return { 1, remaining, 0, now + window }
