-- KEYS: stock, sold-out flag, warmup marker, door, review marker. ARGV: promo ID.
if redis.call('EXISTS', KEYS[5]) == 1 or redis.call('EXISTS', KEYS[2]) == 1
        or redis.call('TYPE', KEYS[1]).ok ~= 'string' or redis.call('TYPE', KEYS[3]).ok ~= 'string'
        or redis.call('TYPE', KEYS[4]).ok ~= 'string' then
    return 0
end
local stock = redis.call('GET', KEYS[1])
local door = redis.call('GET', KEYS[4])
if redis.call('GET', KEYS[3]) ~= ARGV[1] or not stock:match('^[1-9]%d*$')
        or not door:match('^[1-9]%d*$') or tonumber(door) > 10737418235 then
    return 0
end
redis.call('DECR', KEYS[4])
return 1
