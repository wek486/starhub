-- Administrator decision "close without returning" (V0.8): frees the user's one-per-campaign
-- mapping so the student may claim again, but leaves the stock counter untouched. Used when Redis
-- admitted more than MySQL could issue (stock was overstated): returning the place would overstate
-- it further. At most once per request, sharing the once-only marker hash with compensate.lua.
-- Invariant kept with compensate.lua and claim.lua: stock + HLEN(users) + released == total.
-- KEYS: 1 users 2 reqs 3 returned(hash requestId -> time or released:time) 4 released(counter)
-- ARGV: 1 userId 2 requestId 3 nowMs
-- Reply: RELEASED | ALREADY | NOT_HELD | MISMATCH | BAD_KEY_TYPE
local want = {'hash', 'hash', 'hash', 'string'}
for i, key in ipairs(KEYS) do
  local t = redis.call('TYPE', key)['ok']
  if t ~= 'none' and t ~= want[i] then return 'BAD_KEY_TYPE' end
end
if redis.call('HEXISTS', KEYS[3], ARGV[2]) == 1 then return 'ALREADY' end
local owner = redis.call('HGET', KEYS[1], ARGV[1])
if not owner then return 'NOT_HELD' end
if owner ~= ARGV[2] then return 'MISMATCH' end
redis.call('HSET', KEYS[3], ARGV[2], 'released:' .. ARGV[3])
redis.call('HDEL', KEYS[1], ARGV[1])
redis.call('INCR', KEYS[4])
redis.call('HSET', KEYS[2], ARGV[2], 'FAILED|' .. ARGV[1] .. '|' .. ARGV[3])
local ttl = redis.call('PTTL', KEYS[1])
if ttl > 0 then
  for i = 3, 4 do
    if redis.call('PTTL', KEYS[i]) == -1 then redis.call('PEXPIRE', KEYS[i], ttl) end
  end
end
return 'RELEASED'
