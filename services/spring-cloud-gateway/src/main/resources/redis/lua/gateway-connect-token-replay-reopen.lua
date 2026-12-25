-- KEYS: readiness. ARGV: fence, current Redis run id. The cutoff and fence stay as they are.
-- Returns 1 when this call opened admission, 0 when the quarantine changed or has not ended.
local r = redis.call('HMGET', KEYS[1], 'state', 'replayAdmissionFence', 'quarantineUntil', 'redisRunId')
local t = redis.call('TIME')
local now = t[1] * 1000 + math.floor(t[2] / 1000)
if r[1] ~= 'QUARANTINED' or r[2] ~= ARGV[1] or r[4] ~= ARGV[2] or not tonumber(r[3])
    or now < tonumber(r[3]) then
  return 0
end
redis.call('HSET', KEYS[1], 'state', 'OPEN', 'openedAt', string.format('%.0f', now))
return 1
