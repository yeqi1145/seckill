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

import java.util.List;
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

    /** 预热：活动开始前把数据库库存写进 Redis，并清掉上次活动留下的已抢用户集合 */
    public String warmUp(Long couponId) {
        Coupon coupon = couponMapper.selectById(couponId);
        if (coupon == null) {
            return "券不存在";
        }
        redisTemplate.opsForValue().set(STOCK_KEY_PREFIX + couponId, String.valueOf(coupon.getStock()));
        redisTemplate.delete(USERS_KEY_PREFIX + couponId);
        soldOutCoupons.remove(couponId);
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
