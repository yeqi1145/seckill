package com.liu.seckill.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.liu.seckill.entity.Coupon;
import com.liu.seckill.entity.CouponOrder;
import com.liu.seckill.mapper.CouponMapper;
import com.liu.seckill.mapper.CouponOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 缓存与数据库对账兜底：以数据库为准，修正 Redis 里的库存和已抢用户集合。
 * 能兜住的场景：Redis 重启丢 key、回补漏了一次、本地售罄标记漏清、有人绕过接口直接改了库。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CacheReconcileService {

    private final CouponMapper couponMapper;
    private final CouponOrderMapper orderMapper;
    private final StringRedisTemplate redisTemplate;
    private final SeckillService seckillService;

    /** 多少秒内还有下单动作就算"有在途请求"，这期间不动 Redis */
    @Value("${seckill.reconcile.idle-seconds:10}")
    private long idleSeconds;

    @Scheduled(fixedDelayString = "${seckill.reconcile.delay-ms:60000}",
            initialDelayString = "${seckill.reconcile.initial-delay-ms:60000}")
    public void scheduledReconcile() {
        String summary = reconcileAll();
        if (!summary.isEmpty()) {
            log.warn("缓存对账修正：{}", summary);
        }
    }

    /** 对账所有券，返回修正记录（空串表示 Redis 与数据库完全一致） */
    public String reconcileAll() {
        List<Coupon> coupons = couponMapper.selectList(null);
        StringBuilder sb = new StringBuilder();
        for (Coupon coupon : coupons) {
            String fixed = reconcileOne(coupon);
            if (!fixed.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append("；");
                }
                sb.append(fixed);
            }
        }
        return sb.toString();
    }

    private String reconcileOne(Coupon coupon) {
        Long couponId = coupon.getId();
        int dbStock = coupon.getStock() == null ? 0 : coupon.getStock();
        String stockKey = SeckillService.STOCK_KEY_PREFIX + couponId;
        String usersKey = SeckillService.USERS_KEY_PREFIX + couponId;
        StringBuilder sb = new StringBuilder();

        // 库存：Redis 缺失或和数据库对不上，一律以数据库为准重建，并清掉本地售罄标记
        String cachedStock = redisTemplate.opsForValue().get(stockKey);
        if (cachedStock == null) {
            redisTemplate.opsForValue().set(stockKey, String.valueOf(dbStock));
            seckillService.clearSoldOut(couponId);
            sb.append("券").append(couponId).append(" 库存 key 缺失，按数据库重建为 ").append(dbStock);
        } else if (!cachedStock.equals(String.valueOf(dbStock))) {
            if (hasRecentOrders(couponId)) {
                // Redis 已经扣了但订单还没落库时，Redis 库存天然小于数据库库存。
                // 这时候按数据库改 Redis 等于把在途预扣的库存又加回去，会超卖，所以本轮先不动
                sb.append("券").append(couponId).append(" 库存不一致（Redis=").append(cachedStock)
                        .append(" DB=").append(dbStock).append("），但最近 ").append(idleSeconds)
                        .append(" 秒内还有下单动作，可能是在途请求，本轮跳过");
                return sb.toString();
            }
            redisTemplate.opsForValue().set(stockKey, String.valueOf(dbStock));
            seckillService.clearSoldOut(couponId);
            sb.append("券").append(couponId).append(" 库存不一致（Redis=").append(cachedStock)
                    .append(" DB=").append(dbStock).append("），以数据库为准");
        } else if (dbStock > 0) {
            // 库存一致且还有货，顺手清一次本地售罄标记，防止标记漏清把有货的券挡死
            seckillService.clearSoldOut(couponId);
        }

        if (hasRecentOrders(couponId)) {
            // 有在途请求时不同步用户集合，避免把刚 sadd 但还没落库的用户又 srem 掉
            sb.append(sb.length() > 0 ? "；" : "").append("券").append(couponId)
                    .append(" 最近有下单动作，已抢用户集合本轮跳过");
            return sb.toString();
        }

        // 已抢用户集合：数据库中待支付 + 已支付的用户应该在里面，其余（超时取消的）不应该在里面
        Set<String> dbUsers = new HashSet<>();
        List<CouponOrder> orders = orderMapper.selectList(new LambdaQueryWrapper<CouponOrder>()
                .eq(CouponOrder::getCouponId, couponId)
                .in(CouponOrder::getStatus, OrderService.STATUS_UNPAID, OrderService.STATUS_PAID));
        for (CouponOrder order : orders) {
            dbUsers.add(String.valueOf(order.getUserId()));
        }
        Set<String> cachedUsers = redisTemplate.opsForSet().members(usersKey);
        if (cachedUsers == null) {
            cachedUsers = new HashSet<>();
        }
        int added = 0;
        int removed = 0;
        for (String userId : dbUsers) {
            if (!cachedUsers.contains(userId)) {
                redisTemplate.opsForSet().add(usersKey, userId);
                added++;
            }
        }
        for (String userId : cachedUsers) {
            if (!dbUsers.contains(userId)) {
                redisTemplate.opsForSet().remove(usersKey, userId);
                removed++;
            }
        }
        if (added > 0 || removed > 0) {
            sb.append("券").append(couponId).append(" 已抢用户集合补齐 ").append(added)
                    .append(" 人、清掉 ").append(removed).append(" 人");
        }
        return sb.toString();
    }

    /** 最近 idleSeconds 秒内有没有新下单（含还没落库完成的在途窗口） */
    private boolean hasRecentOrders(Long couponId) {
        Long count = orderMapper.selectCount(new LambdaQueryWrapper<CouponOrder>()
                .eq(CouponOrder::getCouponId, couponId)
                .gt(CouponOrder::getCreateTime, LocalDateTime.now().minusSeconds(idleSeconds)));
        return count != null && count > 0;
    }
}
