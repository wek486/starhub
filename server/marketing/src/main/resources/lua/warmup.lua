-- Idempotent warm-up. Never resets an existing stock counter, so repeated or concurrent warm-ups
-- cannot give away allocated places again.
-- KEYS: 1 meta 2 stock 3 stream
-- ARGV: 1 campaignId 2 campusId 3 startMs 4 endMs 5 total 6 expireAtMs 7 stock 8 first warm-up (1/0)
--       9 recovery epoch (V0.8; optional, default 1)
-- Reply: CREATED | KEPT | NEEDS_RECOVERY | BAD_KEY_TYPE
local function kind(key, want)
  local t = redis.call('TYPE', key)['ok']
  return t == 'none' or t == want
end
if not (kind(KEYS[1], 'hash') and kind(KEYS[2], 'string') and kind(KEYS[3], 'stream')) then
  return 'BAD_KEY_TYPE'
end
for i = 1, 7 do
  if not string.match(ARGV[i], '^[0-9]+$') then return redis.error_reply('invalid warm-up argument ' .. i) end
end
local function group()
  if redis.call('EXISTS', KEYS[3]) == 0 then
    redis.call('XGROUP', 'CREATE', KEYS[3], 'relay', '0', 'MKSTREAM')
    redis.call('PEXPIREAT', KEYS[3], ARGV[6])
  end
end
if redis.call('EXISTS', KEYS[2]) == 1 then
  group()
  return 'KEPT'
end
-- Stock vanished after an earlier warm-up: only the explicit recovery path may rebuild it.
if ARGV[8] ~= '1' or redis.call('HGET', KEYS[1], 'warmed') == '1' then return 'NEEDS_RECOVERY' end
local epoch = ARGV[9] or '1'
if not string.match(epoch, '^[1-9][0-9]*$') then return redis.error_reply('invalid warm-up epoch') end
redis.call('HSET', KEYS[1], 'id', ARGV[1], 'campus', ARGV[2], 'start', ARGV[3], 'end', ARGV[4],
  'total', ARGV[5], 'expire', ARGV[6], 'warmed', '1', 'paused', '0', 'epoch', epoch)
redis.call('SET', KEYS[2], ARGV[7])
group()
redis.call('PEXPIREAT', KEYS[1], ARGV[6])
redis.call('PEXPIREAT', KEYS[2], ARGV[6])
return 'CREATED'
