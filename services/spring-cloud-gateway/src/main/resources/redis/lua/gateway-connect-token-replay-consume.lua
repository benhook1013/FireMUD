-- KEYS: readiness, jti marker, browser deny marker (one literal hash tag).
-- ARGV: signed fence, signed iat (seconds), marker expiry (ms), current Redis run id.
-- Returns 1 when this call spent the token, 0 when it was already spent, -1 when it was revoked.
local r = redis.call('HMGET', KEYS[1], 'state', 'replayAdmissionFence', 'quarantineCutoffIat', 'redisRunId')
if r[1] ~= 'OPEN' or r[2] ~= ARGV[1] or r[4] ~= ARGV[4] or not tonumber(r[3]) or tonumber(ARGV[2]) <= tonumber(r[3]) then
  return redis.error_reply('REPLAY_NOT_READY readiness does not admit this token')
end
if redis.call('EXISTS', KEYS[3]) == 1 then return -1 end
if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end
local t = redis.call('TIME')
if tonumber(ARGV[3]) <= t[1] * 1000 + math.floor(t[2] / 1000) then
  return redis.error_reply('REPLAY_NOT_READY the marker would already have expired')
end
redis.call('SET', KEYS[2], '1', 'PXAT', ARGV[3])
return 1
