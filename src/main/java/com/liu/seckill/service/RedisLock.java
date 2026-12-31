package com.liu.seckill.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * 一把最小的 Redis 分布式锁：SET key value NX EX 加锁，值是本次持有的凭证；
 * 解锁用 Lua 比较凭证再删，锁要是过期后被别人拿走了，也不会误删别人的锁。
 * 只给定时任务用（多实例部署时同一轮只让一台机器跑）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RedisLock {

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>();

    static {
        UNLOCK_SCRIPT.setLocation(new ClassPathResource("unlock.lua"));
        UNLOCK_SCRIPT.setResultType(Long.class);
    }

    private final StringRedisTemplate redisTemplate;

    /**
     * 加锁成功返回持有凭证（非空串），没抢到返回 null。
     * Redis 不可用时返回空串表示"放行"：定时任务本身是幂等的，宁可多跑一轮也别整轮不跑。
     */
    public String tryLock(String key, long ttlSeconds) {
        String token = UUID.randomUUID().toString();
        try {
            Boolean ok = redisTemplate.opsForValue().setIfAbsent(key, token, Duration.ofSeconds(ttlSeconds));
            return Boolean.TRUE.equals(ok) ? token : null;
        } catch (Exception e) {
            log.warn("加锁失败（Redis 异常），本轮不做互斥 key={}", key, e);
            return "";
        }
    }

    public void unlock(String key, String token) {
        if (token == null || token.isEmpty()) {
            return;
        }
        try {
            redisTemplate.execute(UNLOCK_SCRIPT, List.of(key), token);
        } catch (Exception e) {
            log.warn("释放锁失败 key={}", key, e);
        }
    }
}
