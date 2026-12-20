-- RateGuard sliding-window log: one atomic trim-check-append-expire per request.
--
-- KEYS[1]  per-client sorted set, one member per accepted request still in the window:
--          score = acceptance time (epoch ms), member = "<score>:<n>" (see below)
-- ARGV[1]  limit             (integer >= 1; the Java caller caps it, as memory and trim time grow with it)
-- ARGV[2]  window length ms  (integer >= 1)
-- ARGV[3]  "now" in epoch ms, or "" to use the Redis server clock (TIME)
--
-- Returns {allowed (1|0), remaining, retry_after_ms}.
--
-- A request at time t is allowed if fewer than limit requests were accepted in
-- (t - window, t]. All arithmetic stays on integers below 2^53 (validated by the
-- Java caller), so Lua's doubles and sorted-set scores are exact. Values are
-- written with %.0f to avoid Lua's 14-digit default number formatting.

local function int(x)
  return string.format('%.0f', x)
end

local limit = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local clock
if ARGV[3] == '' then
  local t = redis.call('TIME')
  clock = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
else
  clock = tonumber(ARGV[3])
end

-- If the clock stepped backwards, continue at the newest accepted time, so that
-- the log stays ordered and no old quota is reopened.
local now = clock
local newest = redis.call('ZREVRANGE', KEYS[1], 0, 0, 'WITHSCORES')
if newest[2] then
  now = math.max(clock, tonumber(newest[2]))
end

redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', int(now - window))
local count = redis.call('ZCARD', KEYS[1])

if count >= limit then
  -- The set never holds more than limit members, so reaching this point means the
  -- trim removed nothing: rejections do not modify state or extend its lifetime.
  -- The oldest request leaves the window at oldest + window. Measured from the real
  -- clock, not from now, so the wait is right even after a backwards step.
  local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
  return {0, 0, tonumber(oldest[2]) + window - clock}
end

-- Members must be unique, or requests accepted in the same millisecond would
-- overwrite each other. Members with equal scores are only ever removed together,
-- so a millisecond holding n members holds exactly the suffixes 0..n-1, and n is
-- free. A backwards clock step doesn't change that: now is then the newest score,
-- whose members are all still present, and numbering simply continues.
local same_ms = redis.call('ZCOUNT', KEYS[1], int(now), int(now))
redis.call('ZADD', KEYS[1], int(now), int(now) .. ':' .. int(same_ms))
-- Bounded TTL: the key disappears shortly after its newest member leaves the
-- window. An expired key behaves exactly like a new client, so expiry never
-- changes a decision.
redis.call('PEXPIRE', KEYS[1], int(now + window - clock + 1000))
return {1, limit - count - 1, 0}
