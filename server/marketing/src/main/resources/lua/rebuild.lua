-- Recovery after key loss (V0.8). Only for a paused campaign whose pipeline was checked empty by the
-- caller (MySQL, RabbitMQ ready/unacked, busy workers). The Redis-side conditions are re-checked here
-- atomically, so nothing can be admitted or left undelivered between the check and the rebuild:
-- admission must be paused (or the metadata gone) and the relay group must have no pending and no
-- undelivered entries. Rebuilds metadata, stock and holders from MySQL, the source of truth, raises
-- the recovery epoch (late events of the old epoch are fenced off by the consumer) and stays paused
-- until an administrator resumes. Requests that only existed in Redis are marked LOST so the student
-- is told to claim again; they are never recreated.
-- KEYS: 1 meta 2 stock 3 users 4 stream 5 reqs 6 released(counter of places closed without return)
-- ARGV: 1 campaignId 2 campusId 3 startMs 4 endMs 5 total 6 expireAtMs 7 stock 8 epoch 9 holderCount
--       then holderCount userId/requestId pairs, then request ids to mark LOST
-- Reply: REBUILT | BAD_KEY_TYPE | NOT_PAUSED | STREAM_PENDING | STREAM_UNDELIVERED
local want = {'hash', 'string', 'hash', 'stream', 'hash', 'string'}
for i, key in ipairs(KEYS) do
  local t = redis.call('TYPE', key)['ok']
  if t ~= 'none' and t ~= want[i] then return 'BAD_KEY_TYPE' end
end
for i = 1, 9 do
  if not string.match(ARGV[i], '^[0-9]+$') then return redis.error_reply('invalid rebuild argument ' .. i) end
end
if redis.call('EXISTS', KEYS[1]) == 1 then
  local paused = redis.call('HGET', KEYS[1], 'paused')
  if (not paused) or paused == '0' then return 'NOT_PAUSED' end
end
if redis.call('EXISTS', KEYS[4]) == 1 then
  for _, group in ipairs(redis.call('XINFO', 'GROUPS', KEYS[4])) do
    local fields = {}
    for j = 1, #group, 2 do fields[group[j]] = group[j + 1] end
    if fields['name'] == 'relay' then
      if tonumber(fields['pending']) > 0 then return 'STREAM_PENDING' end
      local after = redis.call('XRANGE', KEYS[4], '(' .. fields['last-delivered-id'], '+', 'COUNT', 1)
      if #after > 0 then return 'STREAM_UNDELIVERED' end
    end
  end
end
local holders = tonumber(ARGV[9])
redis.call('HSET', KEYS[1], 'id', ARGV[1], 'campus', ARGV[2], 'start', ARGV[3], 'end', ARGV[4],
  'total', ARGV[5], 'expire', ARGV[6], 'warmed', '1', 'paused', 'REBUILT', 'epoch', ARGV[8])
redis.call('SET', KEYS[2], ARGV[7])
redis.call('DEL', KEYS[3], KEYS[6])
for i = 10, 9 + holders * 2, 2 do redis.call('HSET', KEYS[3], ARGV[i], ARGV[i + 1]) end
for i = 10 + holders * 2, #ARGV do
  local raw = redis.call('HGET', KEYS[5], ARGV[i])
  if raw and string.sub(raw, 1, 11) == 'PROCESSING|' then
    redis.call('HSET', KEYS[5], ARGV[i], 'LOST|' .. string.sub(raw, 12))
  end
end
if redis.call('EXISTS', KEYS[4]) == 0 then redis.call('XGROUP', 'CREATE', KEYS[4], 'relay', '0', 'MKSTREAM') end
for _, key in ipairs(KEYS) do
  if redis.call('EXISTS', key) == 1 then redis.call('PEXPIREAT', key, ARGV[6]) end
end
return 'REBUILT'
