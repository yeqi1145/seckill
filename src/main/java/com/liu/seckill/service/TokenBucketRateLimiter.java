package com.liu.seckill.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 令牌桶限流器：每个 key 一个桶，rate 令牌/秒，桶容量 capacity 决定允许的突发量。
 * 桶的状态放 Redis，多个应用实例共享同一份计数；判断和扣令牌在 Lua 里原子完成，并发下不会超发。
 */
@Slf4j
@Component
public class TokenBucketRateLimiter {

    private static final DefaultRedisScript<Long> RATE_LIMIT_SCRIPT = new DefaultRedisScript<>();

    static {
        RATE_LIMIT_SCRIPT.setLocation(new ClassPathResource("ratelimit.lua"));
        RATE_LIMIT_SCRIPT.setResultType(Long.class);
    }

    private final StringRedisTemplate redisTemplate;
    private final int rate;
    private final int capacity;

    public TokenBucketRateLimiter(StringRedisTemplate redisTemplate,
                                  @Value("${seckill.rate-limit.rate:5}") int rate,
                                  @Value("${seckill.rate-limit.capacity:10}") int capacity) {
        this.redisTemplate = redisTemplate;
        this.rate = rate;
        this.capacity = capacity;
    }

    /** 拿不到令牌返回 false，调用方直接拒绝这次请求 */
    public boolean tryAcquire(String key) {
        try {
            Long r = redisTemplate.execute(RATE_LIMIT_SCRIPT, List.of("seckill:rate:" + key),
                    String.valueOf(rate), String.valueOf(capacity));
            return r != null && r == 1L;
        } catch (Exception e) {
            // 限流是保护手段，不是核心链路：Redis 抖动时放行，让请求自己去业务层碰，别在这里把接口变成 500
            log.warn("限流脚本执行失败，本次放行 key={}", key, e);
            return true;
        }
    }
}
