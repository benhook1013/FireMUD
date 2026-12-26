-- KEYS: readiness. ARGV: expected fence or '' when absent, current Redis run id, window (ms).
-- Starts a full new quarantine under a higher fence. Returns 1, or 0 when the record changed.
local fence = redis.call('HGET', KEYS[1], 'replayAdmissionFence')
if (fence or '') ~= ARGV[1] or (not fence and redis.call('EXISTS', KEYS[1]) == 1) then return 0 end
local t = redis.call('TIME')
local now = t[1] * 1000 + math.floor(t[2] / 1000)
-- Clock milliseconds keep a fence written after total loss above every earlier one.
local next = now
if fence and tonumber(fence) >= next then next = tonumber(fence) + 1 end
if next >= 9007199254740991 then return redis.error_reply('REPLAY_FENCE_EXHAUSTED') end
redis.call('DEL', KEYS[1])
redis.call('HSET', KEYS[1], 'state', 'QUARANTINED',
  'replayAdmissionFence', string.format('%.0f', next),
  'quarantineStartedAt', string.format('%.0f', now),
  'quarantineCutoffIat', t[1],
  'quarantineUntil', string.format('%.0f', now + tonumber(ARGV[3])),
  'redisRunId', ARGV[2])
return 1
