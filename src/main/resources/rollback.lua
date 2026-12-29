redis.call('incr', KEYS[1])
redis.call('srem', KEYS[2], ARGV[1])
return 1
