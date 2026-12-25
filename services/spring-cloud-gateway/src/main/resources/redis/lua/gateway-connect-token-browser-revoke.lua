-- KEYS: browser deny marker. ARGV: marker expiry (ms).
-- Returns 1 for a new marker, 0 after rewriting the same marker with its unchanged expiry.
local v = redis.call('GET', KEYS[1])
if not v then
  redis.call('SET', KEYS[1], '1', 'PXAT', ARGV[1])
  return 1
end
if v ~= '1' or string.format('%.0f', redis.call('PEXPIRETIME', KEYS[1])) ~= ARGV[1] then
  return redis.error_reply('REPLAY_CONFLICT the retained deny marker differs')
end
redis.call('SET', KEYS[1], '1', 'PXAT', ARGV[1])
return 0
