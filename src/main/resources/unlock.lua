-- 只删自己加的锁：值对得上才删，对不上说明锁已经过期被别人拿走了
if redis.call('get', KEYS[1]) == ARGV[1] then
  return redis.call('del', KEYS[1])
end
return 0
