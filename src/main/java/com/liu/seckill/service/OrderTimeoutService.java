package com.liu.seckill.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.liu.seckill.entity.Coupon;
import com.liu.seckill.entity.CouponOrder;
import com.liu.seckill.mapper.CouponMapper;
import com.liu.seckill.mapper.CouponOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/** 超时未支付关单：定时扫待支付订单，过期的置为已取消，库存同时回补到数据库和 Redis */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderTimeoutService {

    private static final int BATCH = 200;

    private static final String LOCK_KEY = "seckill:lock:timeout";
    private static final long LOCK_TTL_SECONDS = 60;

    private final CouponOrderMapper orderMapper;
    private final CouponMapper couponMapper;
    private final SeckillService seckillService;
    private final RedisLock redisLock;

    @Value("${seckill.order.timeout-minutes:5}")
    private long timeoutMinutes;

    @Scheduled(fixedDelayString = "${seckill.order.scan-delay-ms:30000}")
    public void closeExpiredOrders() {
        // 多实例部署时同一轮只让一台机器扫，抢不到锁的这一轮直接跳过（关单本身靠抢占式 UPDATE 也是正确的，加锁只是省掉重复扫描）
        String lockToken = redisLock.tryLock(LOCK_KEY, LOCK_TTL_SECONDS);
        if (lockToken == null) {
            return;
        }
        try {
            doCloseExpiredOrders();
        } finally {
            redisLock.unlock(LOCK_KEY, lockToken);
        }
    }

    private void doCloseExpiredOrders() {
        LocalDateTime deadline = LocalDateTime.now().minusMinutes(timeoutMinutes);
        List<CouponOrder> expired = orderMapper.selectList(new LambdaQueryWrapper<CouponOrder>()
                .eq(CouponOrder::getStatus, OrderService.STATUS_UNPAID)
                .lt(CouponOrder::getCreateTime, deadline)
                .last("limit " + BATCH));
        int closed = 0;
        for (CouponOrder order : expired) {
            // 抢占式改状态：只有把"待支付"改成"已取消"成功的那一次才回补库存，防止重复扫描或和支付打架
            int rows = orderMapper.update(null, new LambdaUpdateWrapper<CouponOrder>()
                    .set(CouponOrder::getStatus, OrderService.STATUS_CANCELED)
                    .eq(CouponOrder::getId, order.getId())
                    .eq(CouponOrder::getStatus, OrderService.STATUS_UNPAID));
            if (rows == 0) {
                continue;
            }
            couponMapper.update(null, new LambdaUpdateWrapper<Coupon>()
                    .setSql("stock = stock + 1")
                    .eq(Coupon::getId, order.getCouponId()));
            try {
                seckillService.releaseStock(order.getCouponId(), order.getUserId());
            } catch (Exception e) {
                // Redis 回补失败不影响关单，数据库库存已经加回来了
                log.error("超时关单回补 Redis 失败 couponId={} userId={}", order.getCouponId(), order.getUserId(), e);
            }
            closed++;
        }
        if (closed > 0) {
            log.info("超时关单 {} 笔（{} 分钟未支付），库存已回补", closed, timeoutMinutes);
        }
    }
}
