-- Removes one ended admission's region session binding. The exact session and generation select
-- it, so no region lease is needed and a successor's binding is never touched.
if #KEYS ~= 1 or #ARGV ~= 2 then return -1 end
local bindingKey, sessionId, generation = KEYS[1], ARGV[1], ARGV[2]

local function positive(value)
  return type(value) == 'string' and #value <= 128 and string.match(value, '^[1-9][0-9]*$') ~= nil
end

local function uuid(value)
  if type(value) ~= 'string' or #value ~= 36
      or string.sub(value, 9, 9) ~= '-' or string.sub(value, 14, 14) ~= '-'
      or string.sub(value, 19, 19) ~= '-' or string.sub(value, 24, 24) ~= '-'
      or value == '00000000-0000-0000-0000-000000000000' then return false end
  local hex = string.gsub(value, '%-', '')
  return #hex == 32 and string.match(hex, '^[0-9a-f]+$') ~= nil
end

if not string.match(bindingKey, '^tick:{r1%-[0-9a-f]+%-[0-9a-f]+%-[0-9a-f]+}:session%-binding:[1-9][0-9]*$')
    or not uuid(sessionId) or not positive(generation) then return -1 end

local kind = redis.call('TYPE', bindingKey).ok
if kind == 'none' then return 2 end
if kind ~= 'hash' or redis.call('PTTL', bindingKey) ~= -1
    or redis.call('HLEN', bindingKey) ~= 2 then return 0 end
local currentSession = redis.call('HGET', bindingKey, 'session_id')
local currentGeneration = redis.call('HGET', bindingKey, 'binding_generation')
if currentSession == sessionId and currentGeneration == generation then
  redis.call('DEL', bindingKey)
  return 1
end
-- A later generation of the same actor proves that this one is already gone.
if uuid(currentSession) and currentSession ~= sessionId and positive(currentGeneration)
    and (#currentGeneration > #generation
      or (#currentGeneration == #generation and currentGeneration > generation)) then return 2 end
return 0
