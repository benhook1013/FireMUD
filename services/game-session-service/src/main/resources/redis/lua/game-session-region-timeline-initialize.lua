-- Proves a truly absent timeline, then initializes its complete baseline with the first lease.
-- The caller may instead name one earlier start that never got an owner. Its untouched baseline,
-- and nothing else, is then replaced once no lease is left.
-- Redis TIME refuses PROBE/INITIALIZE after the caller's frozen operation deadline.
local leaseKey = KEYS[1]
local metaKey = KEYS[2]
if #KEYS ~= 2 or #ARGV ~= 13 or ARGV[1] ~= 'gs_region_timeline_init/v5' then return -1 end
local action = ARGV[2]
local token = ARGV[3]
local expectedEpoch = ARGV[4]
local operationId = ARGV[5]
local sourceDigest = ARGV[6]
local ttl = ARGV[7]
local minimumCommittedTickId = ARGV[8]
local replacedOperationId = ARGV[9]
local replacedSourceDigest = ARGV[10]
local absoluteLeaseExpiryMillis = ARGV[11]
local mayCreate = ARGV[12]
local absoluteDeadlineMillis = ARGV[13]
local replaces = replacedOperationId ~= ''

local function validUuid(value)
  return string.len(value) == 36
    and string.sub(value, 9, 9) == '-'
    and string.sub(value, 14, 14) == '-'
    and string.sub(value, 19, 19) == '-'
    and string.sub(value, 24, 24) == '-'
    and string.match(string.gsub(value, '%-', ''), '^[0-9a-f]+$')
    and value ~= '00000000-0000-0000-0000-000000000000'
end

local function positiveInt64(value)
  return string.match(value, '^[1-9][0-9]*$')
    and string.len(value) <= 19
    and not (string.len(value) == 19 and value > '9223372036854775807')
end

local function nonnegativeInt64(value)
  return (value == '0' or string.match(value, '^[1-9][0-9]*$'))
    and string.len(value) <= 19
    and not (string.len(value) == 19 and value > '9223372036854775807')
end

local function validTimelineMeta(expectedOperationId, expectedSourceDigest)
  if redis.call('TYPE', metaKey).ok ~= 'hash'
    or redis.call('PTTL', metaKey) ~= -1
    or redis.call('HGET', metaKey, 'region_epoch') ~= expectedEpoch
    or redis.call('HGET', metaKey, 'first_timeline_operation_id') ~= expectedOperationId
    or redis.call('HGET', metaKey, 'first_timeline_source_digest') ~= expectedSourceDigest then return false end
  local tickId = redis.call('HGET', metaKey, 'current_tick_id')
  local state = redis.call('HGET', metaKey, 'current_tick_state')
  local terminalAt = redis.call('HGET', metaKey, 'current_tick_terminal_at_ms')
  if not tickId then return false end
  if tickId == '-1' then
    return minimumCommittedTickId == '-1' and state == 'APPLIED' and not terminalAt
  end
  if not nonnegativeInt64(tickId) then return false end
  -- Tick IDs are int64. Compare canonical decimal strings without losing Lua number precision.
  if minimumCommittedTickId ~= '-1'
    and (string.len(tickId) < string.len(minimumCommittedTickId)
      or (string.len(tickId) == string.len(minimumCommittedTickId)
        and tickId < minimumCommittedTickId)) then return false end
  if state == 'STAGED' or state == 'RESOLVING' then
    -- SQL can durably commit this exact tick before fenced Redis cleanup.
    return not terminalAt
  end
  if state == 'ABANDONED' and tickId == minimumCommittedTickId then return false end
  if state == 'APPLIED' or state == 'ABANDONED' then return positiveInt64(terminalAt or '') end
  return false
end

-- The named start's own baseline, before any tick. The movement script refuses a tick `-1` that
-- carries any of these fields, so replacing one would leave a region that can't move.
local function replaceableMeta()
  for _, field in ipairs({'batch_id', 'effect_id', 'request_digest', 'original_fence',
    'original_token_correlation', 'effect_count'}) do
    if redis.call('HGET', metaKey, 'current_tick_' .. field) then return false end
  end
  return redis.call('HGET', metaKey, 'current_tick_id') == '-1'
    and validTimelineMeta(replacedOperationId, replacedSourceDigest)
end

local tag1 = string.match(leaseKey, '^tick%-executor%-lease:{([^{}:]+)}$')
local tag2 = string.match(metaKey, '^tick:{([^{}:]+)}:meta$')
local tagTenant, tagGame, tagRegion =
  string.match(tag1 or '', '^r1%-([0-9a-f]+)%-([0-9a-f]+)%-([0-9a-f]+)$')
local function positiveExactMillis(value)
  return positiveInt64(value) and string.len(value) <= 16
    and (string.len(value) < 16 or value <= '9007199254740991')
end

if not tag1 or tag1 ~= tag2
  or string.len(tag1) ~= 101
  or not tagTenant or string.len(tagTenant) ~= 32
  or string.len(tagGame) ~= 32 or string.len(tagRegion) ~= 32
  or (action ~= 'PROBE' and action ~= 'INITIALIZE' and action ~= 'VERIFY')
  or not validUuid(token)
  or expectedEpoch ~= '1'
  or not validUuid(operationId)
  or not string.match(sourceDigest, '^[0-9a-f]+$') or string.len(sourceDigest) ~= 64
  or (replaces and (action == 'VERIFY'
    or not validUuid(replacedOperationId) or replacedOperationId == operationId
    or not string.match(replacedSourceDigest, '^[0-9a-f]+$')
    or string.len(replacedSourceDigest) ~= 64))
  or (not replaces and replacedSourceDigest ~= '')
  or not positiveInt64(ttl)
  or (minimumCommittedTickId ~= '-1'
    and (action ~= 'VERIFY' or not nonnegativeInt64(minimumCommittedTickId)))
  or (mayCreate ~= '0' and mayCreate ~= '1')
  or not positiveExactMillis(absoluteDeadlineMillis)
  or (absoluteLeaseExpiryMillis == '0' and action == 'INITIALIZE')
  or (absoluteLeaseExpiryMillis ~= '0' and action == 'VERIFY')
  or (absoluteLeaseExpiryMillis ~= '0' and
    (not positiveExactMillis(absoluteLeaseExpiryMillis)
      or tonumber(absoluteLeaseExpiryMillis) > tonumber(absoluteDeadlineMillis)))
  then return -1 end

-- VERIFY only reads the exact retained grant. Redis expiry and its positive
-- PTTL establish liveness without a separate TIME sample.
if action ~= 'VERIFY' then
  -- A permission change after PROBE still produces a definite no-write refusal.
  if not redis.acl_check_cmd('TIME') then return -4 end
  local redisTime = redis.call('TIME')
  local redisNowMillis = tonumber(redisTime[1]) * 1000 + math.floor(tonumber(redisTime[2]) / 1000)
  if redisNowMillis >= tonumber(absoluteDeadlineMillis) then return -3 end
  if absoluteLeaseExpiryMillis ~= '0' then
    local leaseRemainingMillis = tonumber(absoluteLeaseExpiryMillis) - redisNowMillis
    -- A backward time step must not extend the originally requested lease duration.
    if leaseRemainingMillis <= 0 or leaseRemainingMillis > tonumber(ttl) then return -3 end
  end
end

local leaseType = redis.call('TYPE', leaseKey).ok
local metaType = redis.call('TYPE', metaKey).ok
if (leaseType ~= 'none' and leaseType ~= 'string')
  or (metaType ~= 'none' and metaType ~= 'hash') then return -2 end

local function canCreateMeta()
  return redis.acl_check_cmd('HSET', metaKey,
    'region_epoch', expectedEpoch,
    'current_tick_id', '-1',
    'current_tick_state', 'APPLIED',
    'first_timeline_operation_id', operationId,
    'first_timeline_source_digest', sourceDigest)
end

local function canCreateLease()
  -- Preliminary absence probes have no frozen lease expiry and cannot write.
  local expiry = absoluteLeaseExpiryMillis == '0' and absoluteDeadlineMillis or absoluteLeaseExpiryMillis
  return redis.acl_check_cmd('SET', leaseKey, token, 'PXAT', expiry, 'NX')
end

if action == 'PROBE' then
  -- A named start that is missing was lost. It never counts as absence.
  local free = metaType == 'none' and not replaces
    or metaType == 'hash' and replaces and replaceableMeta()
  if leaseType ~= 'none' or not free then return 0 end
  if not canCreateMeta() or not canCreateLease() then return -4 end
  return replaces and 5 or 4
end

if action == 'VERIFY' then
  if not validTimelineMeta(operationId, sourceDigest)
    or leaseType ~= 'string'
    or redis.call('PTTL', leaseKey) <= 0
    or redis.call('GET', leaseKey) ~= token then return 0 end
  return 3
end

local replacing = metaType == 'hash' and replaces and leaseType == 'none' and mayCreate == '1'
  and replaceableMeta()
if metaType == 'none' or replacing then
  if leaseType ~= 'none' or mayCreate ~= '1' or (replaces and not replacing) then return 0 end
  -- Validate both writes before either key changes.
  if not canCreateMeta() or not canCreateLease() then return -4 end
  redis.call('HSET', metaKey,
    'region_epoch', expectedEpoch,
    'current_tick_id', '-1',
    'current_tick_state', 'APPLIED',
    'first_timeline_operation_id', operationId,
    'first_timeline_source_digest', sourceDigest)
elseif not validTimelineMeta(operationId, sourceDigest) or leaseType == 'none' then
  -- Existing metadata without its original live lease cannot authorize a different grant.
  return 0
end

if leaseType == 'string' then
  local pttl = redis.call('PTTL', leaseKey)
  if pttl <= 0 then return 0 end
  if redis.call('GET', leaseKey) == token then return 2 end
  return 0
end

local result = redis.call('SET', leaseKey, token, 'PXAT', absoluteLeaseExpiryMillis, 'NX')
if result and result.ok == 'OK' then return 1 end
return 0
