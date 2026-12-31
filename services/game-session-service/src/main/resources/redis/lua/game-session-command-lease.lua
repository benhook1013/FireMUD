-- The command epoch and fence live in PostgreSQL. This one key proves possession only.
if #KEYS ~= 1 or #ARGV ~= 4 or ARGV[1] ~= 'gs_command_lease/v2' then return -1 end
local key, action, token, ttl = KEYS[1], ARGV[2], ARGV[3], ARGV[4]
if not string.match(key, '^tick%-executor%-lease:{r1%-%x+%-%x+%-%x+}$')
  or string.len(token) ~= 36 or not string.match(token, '^%x+%-%x+%-%x+%-%x+%-%x+$')
  or not string.match(ttl, '^[1-9][0-9]*$') or string.len(ttl) > 10
  or tonumber(ttl) > 2147483647 then return -1 end
if action == 'ACQUIRE' then
  if redis.call('SET', key, token, 'PX', ttl, 'NX') then return 1 end
  return 0
end
if action ~= 'READ' and action ~= 'RENEW' and action ~= 'RELEASE' then return -1 end
if redis.call('GET', key) ~= token then return 0 end
-- Immediate expiry uses the same permission as a renewal. The token was checked above.
if action == 'RELEASE' then return redis.call('PEXPIRE', key, 0) end
local remaining = redis.call('PTTL', key)
if remaining <= 0 then return 0 end
if action == 'READ' then return remaining end
-- A transfer may have extended this token beyond the scheduler's own period. Never shorten it.
if remaining >= tonumber(ttl) then return 1 end
return redis.call('PEXPIRE', key, ttl)
