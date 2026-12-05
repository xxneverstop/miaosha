-- Standalone Redis. KEYS: stock, sold-out flag, warmup marker, reservation, review marker.
-- ARGV: operation (reserve/release/check), item ID, amount, expected promo ID (empty for a regular order).
local function read(key)
    local value = redis.pcall('GET', key)
    if type(value) == 'table' then return nil end
    return value
end

local function review(reason)
    redis.call('SET', KEYS[5], reason)
    return -3
end

local function stockFlag(stock)
    if stock == 0 then
        redis.call('SET', KEYS[2], 'true')
    else
        redis.call('DEL', KEYS[2])
    end
end

local operation = ARGV[1]
local item = ARGV[2]
local amount = tonumber(ARGV[3])
if not item:match('^[1-9]%d*$') or not amount or amount < 1 or amount > 99 or amount % 1 ~= 0
        or (operation ~= 'reserve' and operation ~= 'release' and operation ~= 'check') then
    return -3
end
if redis.call('EXISTS', KEYS[5]) == 1 then return -3 end

local receipt = read(KEYS[4])
local savedStock = read(KEYS[1])
local promo = read(KEYS[3])
local flag = read(KEYS[2])
if not promo or not savedStock then
    if promo == false and savedStock == false and receipt == false and flag == false and operation ~= 'check' then
        return -2
    end
    return review('incomplete stock baseline')
end
if not promo:match('^[1-9]%d*$') then return review('invalid warmup marker') end
if ARGV[4] ~= '' and promo ~= ARGV[4] then return -2 end
local door = read('promo_door_count_' .. promo)
local stock = tonumber(savedStock)
if flag == nil or not door or not door:match('^%d+$') or not savedStock:match('^%d+$')
        or tonumber(door) > 10737418235 or not stock or stock > 2147483647 then
    return review('invalid stock baseline')
end

local payload = item .. ':' .. tostring(amount)
local reserved = 'R:' .. payload
local closed = 'C:' .. payload
if receipt ~= false and receipt ~= reserved and receipt ~= closed then
    return review('invalid reservation receipt')
end
if operation == 'check' then
    if receipt ~= reserved then return review('committed order has no matching reservation') end
    return 1
end
if operation == 'reserve' then
    if receipt == closed then return -1 end
    if receipt == reserved then
        stockFlag(stock)
        return 1
    end
    if stock < amount then return 0 end
    stock = stock - amount
    redis.call('MSET', KEYS[1], stock, KEYS[4], reserved)
else
    if receipt == reserved then
        stock = stock + amount
        if stock > 2147483647 then return review('restored stock exceeds INT range') end
        redis.call('MSET', KEYS[1], stock, KEYS[4], closed)
    elseif receipt == false then
        -- Fence a request which was closed before its Redis command could arrive.
        redis.call('SET', KEYS[4], closed)
    end
end
stockFlag(stock)
return 1
