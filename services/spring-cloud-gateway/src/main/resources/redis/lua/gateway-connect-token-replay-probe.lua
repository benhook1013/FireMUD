-- KEYS: readiness, disposable probe marker. ARGV: fence, current Redis run id, ttl (ms), mode.
-- WRITE creates the marker and CLEAN removes it, only while this exact finished quarantine stands.
local r = redis.call('HMGET', KEYS[1], 'state', 'replayAdmissionFence', 'quarantineUntil', 'redisRunId')
local t = redis.call('TIME')
if r[1] ~= 'QUARANTINED' or r[2] ~= ARGV[1] or r[4] ~= ARGV[2] or not tonumber(r[3])
    or t[1] * 1000 + math.floor(t[2] / 1000) < tonumber(r[3]) then
  return 0
end
if ARGV[4] == 'CLEAN' then return redis.call('DEL', KEYS[2]) end
if redis.call('SET', KEYS[2], ARGV[1], 'NX', 'PX', ARGV[3]) then return 1 end
return 0
