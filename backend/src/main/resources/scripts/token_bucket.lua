-- Atomic token bucket in Redis (the same algorithm as TokenBucket.java).
-- KEYS[1]  bucket key, e.g. "rl:llm:user:42"
-- ARGV[1]  capacity (max tokens = burst size)
-- ARGV[2]  refill rate in tokens per millisecond
-- Returns  {allowed (1|0), remaining tokens (floor), retry_after_ms}
-- Uses the Redis server clock (TIME) so all app replicas agree on "now" even if their clocks drift.
local key = KEYS[1]
local capacity = tonumber(ARGV[1])
local refill_per_ms = tonumber(ARGV[2])
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local state = redis.call('HMGET', key, 'tokens', 'ts')
local tokens = tonumber(state[1])
local ts = tonumber(state[2])
if tokens == nil or ts == nil then
  tokens = capacity
  ts = now
end

local elapsed = math.max(0, now - ts)
tokens = math.min(capacity, tokens + elapsed * refill_per_ms)

local allowed = 0
local retry_after = 0
if tokens >= 1 then
  tokens = tokens - 1
  allowed = 1
else
  retry_after = math.ceil((1 - tokens) / refill_per_ms)
end

redis.call('HSET', key, 'tokens', tostring(tokens), 'ts', tostring(now))
-- Expire idle buckets once they would be full again (plus slack) so Redis memory stays bounded.
redis.call('PEXPIRE', key, math.ceil(capacity / refill_per_ms) + 60000)
return {allowed, math.floor(tokens), retry_after}
