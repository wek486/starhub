-- Atomic claim admission for one campaign. Every key shares the {campaignId} hash tag.
-- KEYS: 1 meta(hash) 2 stock(string) 3 users(hash userId->requestId) 4 reqs(hash requestId->state)
--       5 idem(hash userId:key->requestId) 6 stream
-- ARGV: 1 userId 2 campusId 3 idempotency key 4 new requestId 5 traceId 6 campaignId
-- Reply: {outcome, requestId|detail, state|acceptedAtMs}
-- Nothing is written before every type and argument check passed. Redis does not roll back a
-- script that fails half-way, so the first write is XADD: when memory is refused it fails before
-- any other change. The later writes target keys whose types were verified above.
local function kind(key, want)
  local t = redis.call('TYPE', key)['ok']
  return t == 'none' or t == want
end
if not (kind(KEYS[1], 'hash') and kind(KEYS[2], 'string') and kind(KEYS[3], 'hash')
    and kind(KEYS[4], 'hash') and kind(KEYS[5], 'hash') and kind(KEYS[6], 'stream')) then
  return {'UNAVAILABLE', 'BAD_KEY_TYPE'}
end
local user, campus, key, request, trace, campaign = ARGV[1], ARGV[2], ARGV[3], ARGV[4], ARGV[5], ARGV[6]
if not (string.match(user, '^[1-9][0-9]*$') and string.match(campus, '^[1-9][0-9]*$')
    and string.match(campaign, '^[1-9][0-9]*$') and #key > 0 and #key <= 128
    and string.match(request, '^[1-9][0-9]*%.[0-9a-f]+$') and #trace <= 64) then
  return {'INVALID', ''}
end

-- 1. The original request: same user and same idempotency key.
local slot = user .. ':' .. key
local prior = redis.call('HGET', KEYS[5], slot)
if prior then return {'EXISTING', prior, redis.call('HGET', KEYS[4], prior) or ''} end
-- 2. One reservation per user, whatever key is used.
local owned = redis.call('HGET', KEYS[3], user)
if owned then return {'DUPLICATE', owned, redis.call('HGET', KEYS[4], owned) or ''} end

-- 3. Campaign, trusted time, eligibility and stock.
if redis.call('EXISTS', KEYS[1]) == 0 then return {'UNAVAILABLE', 'META_MISSING'} end
local meta = redis.call('HMGET', KEYS[1], 'id', 'campus', 'start', 'end', 'paused', 'expire', 'epoch')
if meta[1] ~= campaign then return {'UNAVAILABLE', 'META_MISMATCH'} end
if meta[5] and meta[5] ~= '0' then return {'UNAVAILABLE', meta[5]} end
local start, finish, expire = tonumber(meta[3]), tonumber(meta[4]), tonumber(meta[6])
if not (start and finish and expire) then return {'UNAVAILABLE', 'META_INVALID'} end
if meta[2] ~= campus then return {'FORBIDDEN', ''} end
local clock = redis.call('TIME')
local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
if now < start then return {'NOT_STARTED', ''} end
if now >= finish then return {'ENDED', ''} end
local stock = tonumber(redis.call('GET', KEYS[2]))
if not stock then
  redis.call('HSET', KEYS[1], 'paused', 'STOCK_MISSING')
  return {'UNAVAILABLE', 'STOCK_MISSING'}
end
if stock <= 0 then return {'SOLD_OUT', ''} end

-- 4. Reserve exactly once.
local at = string.format('%d', now)
-- epoch (V0.8): the recovery generation the request was admitted under; V0.7 keys have none = 1.
redis.call('XADD', KEYS[6], '*', 'requestId', request, 'campaignId', campaign, 'userId', user,
  'campusId', campus, 'acceptedAt', at, 'traceId', trace, 'epoch', meta[7] or '1')
redis.call('DECR', KEYS[2])
redis.call('HSET', KEYS[3], user, request)
redis.call('HSET', KEYS[4], request, 'PROCESSING|' .. user .. '|' .. at)
redis.call('HSET', KEYS[5], slot, request)
for i = 3, 5 do
  if redis.call('PTTL', KEYS[i]) == -1 then redis.call('PEXPIREAT', KEYS[i], expire) end
end
return {'ACCEPTED', request, at}
