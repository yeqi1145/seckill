package com.liu.seckill.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.liu.seckill.entity.Coupon;
import com.liu.seckill.entity.CouponOrder;
import com.liu.seckill.mapper.CouponMapper;
import com.liu.seckill.mapper.CouponOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 缓存与数据库对账兜底：以数据库为准，修正 Redis 里的库存和已抢用户集合。
 * 能兜住的场景：Redis 重启丢 key、回补漏了一次、本地售罄标记漏清、异步落库进程挂了丢了任务、
 * 有人绕过接口直接改了库。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CacheReconcileService {

    private static final String LOCK_KEY = "seckill:lock:reconcile";
    private static final long LOCK_TTL_SECONDS = 120;
    /** 数据库分页大小（按自增 id 翻页，不用 offset） */
    private static final int PAGE_SIZE = 500;
    /** 一次 IN 查询带多少个 userId，也决定 Redis 集合扫描攒一批的大小 */
    private static final int IN_BATCH = 500;

    private final CouponMapper couponMapper;
    private final CouponOrderMapper orderMapper;
    private final StringRedisTemplate redisTemplate;
    private final SeckillService seckillService;
    private final RedisLock redisLock;

    /** 多少秒内还有下单动作就算"有在途请求"，这期间不动 Redis */
    @Value("${seckill.reconcile.idle-seconds:10}")
    private long idleSeconds;

    @Scheduled(fixedDelayString = "${seckill.reconcile.delay-ms:60000}",
            initialDelayString = "${seckill.reconcile.initial-delay-ms:60000}")
    public void scheduledReconcile() {
        // 多实例部署时同一轮只让一台机器对账，否则每台都会把同样的活干一遍
        String lockToken = redisLock.tryLock(LOCK_KEY, LOCK_TTL_SECONDS);
        if (lockToken == null) {
            return;
        }
        try {
            String summary = reconcileAll();
            if (!summary.isEmpty()) {
                log.warn("缓存对账修正：{}", summary);
            }
        } finally {
            redisLock.unlock(LOCK_KEY, lockToken);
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

        // 已抢用户集合：分两遍，都是分页 / 分批，不再把整张券的订单和整个 Redis 集合一次性拉进内存
        long added = addMissingUsers(couponId, usersKey);
        long removed = removeStaleUsers(couponId, usersKey);
        if (added > 0 || removed > 0) {
            sb.append("券").append(couponId).append(" 已抢用户集合补齐 ").append(added)
                    .append(" 人、清掉 ").append(removed).append(" 人");
        }
        return sb.toString();
    }

    /** 数据库里「待支付 + 已支付」的用户必须都在 Redis 集合里：按主键翻页查订单，整批 SADD，已存在的是 no-op，返回真正新增的人数 */
    private long addMissingUsers(Long couponId, String usersKey) {
        long added = 0;
        long lastId = 0L;
        while (true) {
            List<CouponOrder> page = orderMapper.selectList(new LambdaQueryWrapper<CouponOrder>()
                    .eq(CouponOrder::getCouponId, couponId)
                    .in(CouponOrder::getStatus, OrderService.STATUS_UNPAID, OrderService.STATUS_PAID)
                    .gt(CouponOrder::getId, lastId)
                    .orderByAsc(CouponOrder::getId)
                    .last("limit " + PAGE_SIZE));
            if (page.isEmpty()) {
                break;
            }
            List<String> userIds = new ArrayList<>(page.size());
            for (CouponOrder order : page) {
                userIds.add(String.valueOf(order.getUserId()));
            }
            Long n = redisTemplate.opsForSet().add(usersKey, userIds.toArray(new String[0]));
            added += n == null ? 0 : n;
            lastId = page.get(page.size() - 1).getId();
            if (page.size() < PAGE_SIZE) {
                break;
            }
        }
        return added;
    }

    /** Redis 集合里多余的（超时取消的 / 库里根本没这单的）清掉：SSCAN 分批扫，攒够一批去数据库问一次 */
    private long removeStaleUsers(Long couponId, String usersKey) {
        long removed = 0;
        List<String> buffer = new ArrayList<>(IN_BATCH);
        try (Cursor<String> cursor = redisTemplate.opsForSet()
                .scan(usersKey, ScanOptions.scanOptions().count(IN_BATCH).build())) {
            while (cursor.hasNext()) {
                buffer.add(cursor.next());
                if (buffer.size() >= IN_BATCH) {
                    removed += removeStaleBatch(couponId, usersKey, buffer);
                    buffer.clear();
                }
            }
        }
        if (!buffer.isEmpty()) {
            removed += removeStaleBatch(couponId, usersKey, buffer);
        }
        return removed;
    }

    private long removeStaleBatch(Long couponId, String usersKey, List<String> userIds) {
        List<Long> ids = new ArrayList<>(userIds.size());
        for (String userId : userIds) {
            ids.add(Long.valueOf(userId));
        }
        Set<Long> active = new HashSet<>();
        List<CouponOrder> orders = orderMapper.selectList(new LambdaQueryWrapper<CouponOrder>()
                .eq(CouponOrder::getCouponId, couponId)
                .in(CouponOrder::getStatus, OrderService.STATUS_UNPAID, OrderService.STATUS_PAID)
                .in(CouponOrder::getUserId, ids));
        for (CouponOrder order : orders) {
            active.add(order.getUserId());
        }
        List<Object> stale = new ArrayList<>();
        for (String userId : userIds) {
            if (!active.contains(Long.valueOf(userId))) {
                stale.add(userId);
            }
        }
        if (stale.isEmpty()) {
            return 0;
        }
        Long n = redisTemplate.opsForSet().remove(usersKey, stale.toArray());
        return n == null ? 0 : n;
    }

    /** 最近 idleSeconds 秒内有没有新下单（含还没落库完成的在途窗口） */
    private boolean hasRecentOrders(Long couponId) {
        Long count = orderMapper.selectCount(new LambdaQueryWrapper<CouponOrder>()
                .eq(CouponOrder::getCouponId, couponId)
                .gt(CouponOrder::getCreateTime, LocalDateTime.now().minusSeconds(idleSeconds)));
        return count != null && count > 0;
    }
}
