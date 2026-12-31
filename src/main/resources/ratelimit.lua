-- 令牌桶限流（按 key 一个桶）
-- KEYS[1] = 桶的 key
-- ARGV[1] = 每秒补充的令牌数（rate）
-- ARGV[2] = 桶容量（capacity，允许的突发量）
-- 返回 1 = 拿到令牌放行，0 = 桶空了被限流

local rate = tonumber(ARGV[1])
local capacity = tonumber(ARGV[2])

-- 用 Redis 自己的时钟，避免多个应用实例机器时间不一致
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)

local bucket = redis.call('hmget', KEYS[1], 'tokens', 'ts')
local tokens = tonumber(bucket[1])
local ts = tonumber(bucket[2])
if tokens == nil then
  -- 第一次访问这个桶：装满
  tokens = capacity
  ts = now
end

-- 按过去的时间补令牌，但补到容量就封顶
local delta = math.max(0, now - ts)
tokens = math.min(capacity, tokens + delta / 1000 * rate)

if tokens < 1 then
  -- 不够一次：把补好的令牌数写回去（保持时间戳更新，节奏才准）
  redis.call('hmset', KEYS[1], 'tokens', tokens, 'ts', now)
  -- 桶闲置一段时间后自动过期，不在 Redis 里堆一堆没人用的 key
  redis.call('pexpire', KEYS[1], math.ceil(capacity / rate * 1000) * 2)
  return 0
end

tokens = tokens - 1
redis.call('hmset', KEYS[1], 'tokens', tokens, 'ts', now)
redis.call('pexpire', KEYS[1], math.ceil(capacity / rate * 1000) * 2)
return 1
