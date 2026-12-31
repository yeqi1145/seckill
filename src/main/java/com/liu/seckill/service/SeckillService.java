package com.liu.seckill.service;

import com.liu.seckill.entity.Coupon;
import com.liu.seckill.mapper.CouponMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class SeckillService {

    public static final String STOCK_KEY_PREFIX = "seckill:stock:";
    public static final String USERS_KEY_PREFIX = "seckill:users:";

    private final StringRedisTemplate redisTemplate;
    private final OrderService orderService;
    private final CouponMapper couponMapper;
    private final Set<Long> soldOutCoupons = ConcurrentHashMap.newKeySet();

    /** 活动时间窗本地缓存，3 秒过期：校验必须放在抢购热路径最前面，但不能每个请求都去查一次库 */
    private static final long WINDOW_CACHE_MS = 3000;
    private final Map<Long, CachedWindow> windowCache = new ConcurrentHashMap<>();

    private record CachedWindow(long beginMs, long endMs, long loadedAt) {
    }

    /** 预扣：查库存 + 判重 + 扣减 + 记录用户，在 Redis 里一次性原子完成 */
    private static final DefaultRedisScript<Long> SECKILL_SCRIPT = new DefaultRedisScript<>();
    /** 回补：库存 +1 并移除该用户，同样用 Lua 保证原子，回补期间不会被别的请求看到中间状态 */
    private static final DefaultRedisScript<Long> ROLLBACK_SCRIPT = new DefaultRedisScript<>();

    static {
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
        ROLLBACK_SCRIPT.setLocation(new ClassPathResource("rollback.lua"));
        ROLLBACK_SCRIPT.setResultType(Long.class);
    }

    public String seckill(Long couponId, Long userId) {
        String activityError = checkActivity(couponId);
        if (activityError != null) {
            return activityError;
        }
        if (soldOutCoupons.contains(couponId)) {
            return "抢光了";
        }
        String stockKey = STOCK_KEY_PREFIX + couponId;
        String usersKey = USERS_KEY_PREFIX + couponId;

        Long r;
        try {
            r = redisTemplate.execute(SECKILL_SCRIPT, List.of(stockKey, usersKey), String.valueOf(userId));
        } catch (Exception e) {
            // Redis 挂了不能让异常直接冒到接口上，转成一句能看懂的提示
            log.error("Redis 预扣执行失败 couponId={} userId={}", couponId, userId, e);
            return "系统繁忙，请重试";
        }
        if (r == null) {
            return "系统繁忙，请重试";
        }
        if (r == -1) {
            soldOutCoupons.add(couponId);
            return "抢光了";
        }
        if (r == -2) {
            return "一个人只能抢一张";
        }

        try {
            String result = orderService.saveOrder(couponId, userId);
            if ("抢光了".equals(result)) {
                // Redis 还有库存但数据库已经扣不动了，把预扣的这张还回去，避免少卖
                rollbackRedis(stockKey, usersKey, userId, couponId);
            }
            return result;
        } catch (DuplicateKeyException e) {
            // 唯一索引 uk_user_coupon 兜底：库里已有这个人的订单，回补并转成重复抢购提示
            rollbackRedis(stockKey, usersKey, userId, couponId);
            return "一个人只能抢一张";
        } catch (Exception e) {
            rollbackRedis(stockKey, usersKey, userId, couponId);
            return "下单失败，请重试";
        }
    }

    /**
     * 活动时间窗校验：没开始、已结束都不让抢；通过返回 null。
     * 时间窗取 coupon 表的 begin_time / end_time 转成毫秒时间戳，本地缓存几秒，
     * 既不牺牲热路径性能（不会每个请求多打一次库），开始/结束又能在一两秒内生效。
     * 两个字段为空表示不限制时间。
     */
    public String checkActivity(Long couponId) {
        long now = System.currentTimeMillis();
        CachedWindow cached = windowCache.get(couponId);
        if (cached == null || now - cached.loadedAt() > WINDOW_CACHE_MS) {
            Coupon coupon = couponMapper.selectById(couponId);
            if (coupon == null) {
                return "券不存在";
            }
            long begin = coupon.getBeginTime() == null ? Long.MIN_VALUE : toMillis(coupon.getBeginTime());
            long end = coupon.getEndTime() == null ? Long.MAX_VALUE : toMillis(coupon.getEndTime());
            cached = new CachedWindow(begin, end, now);
            windowCache.put(couponId, cached);
        }
        if (now < cached.beginMs()) {
            return "活动还没开始";
        }
        if (now > cached.endMs()) {
            return "活动已经结束";
        }
        return null;
    }

    private long toMillis(LocalDateTime time) {
        return time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    /** 预热：活动开始前把数据库库存写进 Redis，并清掉上次活动留下的已抢用户集合 */
    public String warmUp(Long couponId) {
        Coupon coupon = couponMapper.selectById(couponId);
        if (coupon == null) {
            return "券不存在";
        }
        redisTemplate.opsForValue().set(STOCK_KEY_PREFIX + couponId, String.valueOf(coupon.getStock()));
        redisTemplate.delete(USERS_KEY_PREFIX + couponId);
        soldOutCoupons.remove(couponId);
        windowCache.remove(couponId); // 预热顺手让时间窗缓存失效，改过活动时间的券马上生效
        return "预热成功，库存 " + coupon.getStock();
    }

    /** 清掉本地售罄标记（对账发现 Redis 其实还有库存时用） */
    public void clearSoldOut(Long couponId) {
        soldOutCoupons.remove(couponId);
    }

    /** 订单超时关单后的回补：Redis 库存 +1、把用户从已抢集合移除，并清掉本地售罄标记 */
    public void releaseStock(Long couponId, Long userId) {
        rollbackRedis(STOCK_KEY_PREFIX + couponId, USERS_KEY_PREFIX + couponId, userId, couponId);
    }

    private void rollbackRedis(String stockKey, String usersKey, Long userId, Long couponId) {
        redisTemplate.execute(ROLLBACK_SCRIPT, List.of(stockKey, usersKey), String.valueOf(userId));
        soldOutCoupons.remove(couponId);
    }

}
