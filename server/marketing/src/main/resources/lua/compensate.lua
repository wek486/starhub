-- Return one reservation of a request that failed without a voucher. At most once per request:
-- the marker in KEYS[4] is the first write. Only when the user mapping still names this request.
-- KEYS: 1 users 2 stock 3 reqs 4 returned(hash requestId->time)
-- ARGV: 1 userId 2 requestId 3 nowMs
-- Reply: RETURNED | ALREADY | MISMATCH | STOCK_MISSING | BAD_KEY_TYPE
local function kind(key, want)
  local t = redis.call('TYPE', key)['ok']
  return t == 'none' or t == want
end
if not (kind(KEYS[1], 'hash') and kind(KEYS[2], 'string') and kind(KEYS[3], 'hash') and kind(KEYS[4], 'hash')) then
  return 'BAD_KEY_TYPE'
end
if redis.call('HEXISTS', KEYS[4], ARGV[2]) == 1 then return 'ALREADY' end
if redis.call('HGET', KEYS[1], ARGV[1]) ~= ARGV[2] then return 'MISMATCH' end
if not tonumber(redis.call('GET', KEYS[2])) then return 'STOCK_MISSING' end
redis.call('HSET', KEYS[4], ARGV[2], ARGV[3])
redis.call('INCR', KEYS[2])
redis.call('HDEL', KEYS[1], ARGV[1])
redis.call('HSET', KEYS[3], ARGV[2], 'FAILED|' .. ARGV[1] .. '|' .. ARGV[3])
local ttl = redis.call('PTTL', KEYS[2])
if ttl > 0 and redis.call('PTTL', KEYS[4]) == -1 then redis.call('PEXPIRE', KEYS[4], ttl) end
return 'RETURNED'
