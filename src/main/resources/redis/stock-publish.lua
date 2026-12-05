-- KEYS: stock, sold-out flag, warmup marker, door, review marker. ARGV: promo ID, initial stock.
local promo = ARGV[1]
local initial = tonumber(ARGV[2])
if not promo:match('^[1-9]%d*$') or not initial or initial < 0 or initial % 1 ~= 0
        or initial > 2147483647 or redis.call('EXISTS', KEYS[5]) == 1 then
    return -1
end
local stock = redis.call('TYPE', KEYS[1]).ok
local flag = redis.call('TYPE', KEYS[2]).ok
local marker = redis.call('TYPE', KEYS[3]).ok
local door = redis.call('TYPE', KEYS[4]).ok
if stock == 'string' and marker == 'string' and door == 'string' and (flag == 'none' or flag == 'string')
        and redis.call('GET', KEYS[3]) == promo and redis.call('GET', KEYS[1]):match('^%d+$')
        and tonumber(redis.call('GET', KEYS[1])) <= 2147483647
        and redis.call('GET', KEYS[4]):match('^%d+$') and tonumber(redis.call('GET', KEYS[4])) <= 10737418235 then
    return 0
end
if stock ~= 'none' or flag ~= 'none' or marker ~= 'none' or door ~= 'none' then return -1 end
-- No earlier warmup. The first writer installs the baseline and door together.
redis.call('MSET', KEYS[1], initial, KEYS[3], promo, KEYS[4], initial * 5)
if initial == 0 then redis.call('SET', KEYS[2], 'true') end
return 1
