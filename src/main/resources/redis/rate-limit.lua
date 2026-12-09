-- 全部下单实例共享一个桶。以千分之一令牌计数，保留毫秒级补充量。
local key = KEYS[1]
local rate = tonumber(ARGV[1])
local capacity = tonumber(ARGV[2]) * 1000
local refill_ms = math.ceil(capacity / rate)

local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
local state = redis.call('HMGET', key, 'tokens', 'last_refill_ms')
local tokens = capacity
local last = now
if state[1] or state[2] then
    tokens = assert(tonumber(state[1]), 'invalid token bucket tokens')
    last = assert(tonumber(state[2]), 'invalid token bucket timestamp')
end

-- 回拨时保留已有时间戳。过期时间也要覆盖回拨差值，避免提前重置为满桶。
local effective_now = math.max(now, last)
local elapsed = math.min(effective_now - last, refill_ms)
tokens = math.min(capacity, tokens + elapsed * rate)
local allowed = 0
if tokens >= 1000 then
    tokens = tokens - 1000
    allowed = 1
end

redis.call('HSET', key, 'tokens', tokens, 'last_refill_ms', effective_now)
redis.call('PEXPIRE', key, refill_ms + effective_now - now)
return allowed
