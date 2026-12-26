-- Same-slot singleton for one durable canonical movement batch. Never dispatches World.
if #KEYS ~= 3 or #ARGV ~= 24 or ARGV[1] ~= 'gs_region_movement_pending/v1' then return -1 end
local lease, meta, pending = KEYS[1], KEYS[2], KEYS[3]
local action, token, epoch, fence, correlation = ARGV[2], ARGV[3], ARGV[4], ARGV[5], ARGV[6]
local initialization, initDigest, floor, floorBatch = ARGV[7], ARGV[8], ARGV[9], ARGV[10]
local phase, batch, tick, originalFence = ARGV[11], ARGV[12], ARGV[13], ARGV[14]
local originalCorrelation, effect, digest, count = ARGV[15], ARGV[16], ARGV[17], ARGV[18]
local floorFence, floorCorrelation, floorEffect, floorDigest, floorCount, deadline =
  ARGV[19], ARGV[20], ARGV[21], ARGV[22], ARGV[23], ARGV[24]
local function uuid(s)
  return #s == 36 and s ~= '00000000-0000-0000-0000-000000000000'
    and s:match('^[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]%-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]%-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]%-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]%-[0-9a-f]+$')
    and #s:match('[0-9a-f]+$') == 12
end
local function hex(s) return #s == 64 and s:match('^[0-9a-f]+$') end
local function rootDigest(s) return #s == 71 and s:sub(1,7) == 'sha256:' and hex(s:sub(8)) end
local function positive(s)
  return #s <= 19 and s:match('^[1-9][0-9]*$')
    and (#s < 19 or s <= '9223372036854775807')
end
local function nonnegative(s) return s == '0' or positive(s) end
local function less(a,b) return #a < #b or (#a == #b and a < b) end
-- Never increment a tick or compare a fence as a Lua double.
local function nextTick(s)
  if s == '-1' then return '0' end
  if s == '9223372036854775807' then return nil end
  local result, carry = '', 1
  for i = #s,1,-1 do
    local d = tonumber(s:sub(i,i)) + carry
    if d == 10 then d = 0 else carry = 0 end
    result = tostring(d)..result
  end
  if carry == 1 then result = '1'..result end
  return result
end
local tag = lease:match('^tick%-executor%-lease:{([^{}:]+)}$')
local tenant, game, region = (tag or ''):match('^r1%-([0-9a-f]+)%-([0-9a-f]+)%-([0-9a-f]+)$')
if not tenant or #tenant ~= 32 or #game ~= 32 or #region ~= 32
  or meta ~= 'tick:{'..tag..'}:meta' or pending ~= 'tick:{'..tag..'}:pending-movement'
  or not uuid(token) or not positive(epoch) or not positive(fence) or not hex(correlation)
  or not uuid(initialization) or not hex(initDigest)
  or (floor ~= '-1' and not nonnegative(floor))
  or (floor == '-1' and floorBatch ~= '') or (floor ~= '-1' and not uuid(floorBatch))
  or (action ~= 'READ' and action ~= 'STAGE' and action ~= 'CLEANUP')
  or not positive(deadline) or #deadline > 16 or tonumber(deadline) > 9007199254740991 then return -1 end
if floor == '-1' then
  if floorFence ~= '' or floorCorrelation ~= '' or floorEffect ~= '' or floorDigest ~= '' or floorCount ~= '' then return -1 end
else
  if not positive(floorFence) or not hex(floorCorrelation) or not uuid(floorEffect)
    or not rootDigest(floorDigest) or floorCount ~= '1' or less(fence,floorFence)
    or ((fence == floorFence) ~= (correlation == floorCorrelation)) then return -1 end
end
if phase == 'NONE' then
  if action ~= 'READ' or batch ~= '' or tick ~= '' or originalFence ~= ''
    or originalCorrelation ~= '' or effect ~= '' or digest ~= '' or count ~= '' then return -1 end
else
  if (phase ~= 'PREPARED' and phase ~= 'STAGED' and phase ~= 'COMMITTED')
    or not uuid(batch) or not nonnegative(tick) or not positive(originalFence)
    or not hex(originalCorrelation) or not uuid(effect) or not rootDigest(digest) or count ~= '1'
    or less(fence, originalFence)
    or ((fence == originalFence) ~= (correlation == originalCorrelation)) then return -1 end
  if phase == 'COMMITTED' then
    if tick ~= floor or batch ~= floorBatch or originalFence ~= floorFence
      or originalCorrelation ~= floorCorrelation or effect ~= floorEffect
      or digest ~= floorDigest or count ~= floorCount then return -1 end
  elseif tick ~= nextTick(floor) then return -1 end
  if action == 'STAGE' and (phase ~= 'PREPARED' or fence ~= originalFence) then return -1 end
  if action == 'CLEANUP' and phase ~= 'COMMITTED' then return -1 end
end
if not redis.acl_check_cmd('TIME') then return -4 end
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
if now <= 0 or now >= tonumber(deadline) then return -3 end
if redis.call('TYPE', lease).ok ~= 'string' or redis.call('GET', lease) ~= token
  or redis.call('PTTL', lease) <= 0 or redis.call('TYPE', meta).ok ~= 'hash'
  or redis.call('PTTL', meta) ~= -1 or redis.call('HGET', meta, 'region_epoch') ~= epoch
  or redis.call('HGET', meta, 'first_timeline_operation_id') ~= initialization
  or redis.call('HGET', meta, 'first_timeline_source_digest') ~= initDigest then return 0 end
local function metaGet(field) return redis.call('HGET', meta, field) end
local fields = {'batch_id','effect_id','request_digest','original_fence','original_token_correlation','effect_count'}
local values = {batch,effect,digest,originalFence,originalCorrelation,count}
local function exactMeta()
  if metaGet('current_tick_id') ~= tick then return false end
  for i, field in ipairs(fields) do
    if metaGet('current_tick_'..field) ~= values[i] then return false end
  end
  return true
end
local function appliedFloor()
  if metaGet('current_tick_id') ~= floor or metaGet('current_tick_state') ~= 'APPLIED' then return false end
  if floor == '-1' then
    if metaGet('current_tick_terminal_at_ms') then return false end
    for _, field in ipairs(fields) do if metaGet('current_tick_'..field) then return false end end
    return true
  end
  return metaGet('current_tick_batch_id') == floorBatch
    and positive(metaGet('current_tick_terminal_at_ms') or '')
    and metaGet('current_tick_effect_id') == floorEffect
    and metaGet('current_tick_request_digest') == floorDigest
    and metaGet('current_tick_original_fence') == floorFence
    and metaGet('current_tick_original_token_correlation') == floorCorrelation
    and metaGet('current_tick_effect_count') == floorCount
end
local function exactPending()
  if redis.call('TYPE', pending).ok ~= 'hash' or redis.call('PTTL', pending) ~= -1
    or redis.call('HLEN', pending) ~= 9
    or redis.call('HGET', pending, 'schema') ~= ARGV[1]
    or redis.call('HGET', pending, 'region_epoch') ~= epoch
    or redis.call('HGET', pending, 'tick_id') ~= tick then return false end
  for i, field in ipairs(fields) do
    if redis.call('HGET', pending, field) ~= values[i] then return false end
  end
  return exactMeta() and metaGet('current_tick_state') == 'STAGED' and not metaGet('current_tick_terminal_at_ms')
end
local marker = redis.call('TYPE', pending).ok
if marker == 'none' then
  if not appliedFloor() then return 0 end
  if phase == 'COMMITTED' then
    if not exactMeta() then return 0 end
    return 3 -- exact already-cleaned committed postimage
  end
  if phase == 'STAGED' then return 0 end -- durable stage missing is never empty
  if action == 'READ' then return 1 end
  if action ~= 'STAGE' then return 0 end
  local p = {'schema',ARGV[1],'region_epoch',epoch,'tick_id',tick}
  local m = {'current_tick_id',tick,'current_tick_state','STAGED'}
  for i, field in ipairs(fields) do
    p[#p+1] = field; p[#p+1] = values[i]
    m[#m+1] = 'current_tick_'..field; m[#m+1] = values[i]
  end
  -- Redis script command errors do not roll back writes. Preflight all permissions.
  if not redis.acl_check_cmd('HSET',pending,unpack(p))
    or not redis.acl_check_cmd('HSET',meta,unpack(m))
    or not redis.acl_check_cmd('HDEL',meta,'current_tick_terminal_at_ms') then return -4 end
  redis.call('HSET',pending,unpack(p))
  redis.call('HSET',meta,unpack(m))
  redis.call('HDEL',meta,'current_tick_terminal_at_ms')
  return 4 -- newly staged
end
if phase == 'NONE' or not exactPending() then return 0 end
if action ~= 'CLEANUP' then return 2 end
local terminal = string.format('%.0f',now)
if not redis.acl_check_cmd('HSET',meta,'current_tick_state','APPLIED','current_tick_terminal_at_ms',terminal)
  or not redis.acl_check_cmd('DEL',pending) then return -4 end
redis.call('HSET',meta,'current_tick_state','APPLIED','current_tick_terminal_at_ms',terminal)
redis.call('DEL',pending)
return 5 -- newly cleaned
