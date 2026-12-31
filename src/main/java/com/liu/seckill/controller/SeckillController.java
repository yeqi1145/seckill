package com.liu.seckill.controller;

import com.liu.seckill.service.CacheReconcileService;
import com.liu.seckill.service.OrderService;
import com.liu.seckill.service.SeckillService;
import com.liu.seckill.service.TokenBucketRateLimiter;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class SeckillController {

    private final SeckillService seckillService;
    private final OrderService orderService;
    private final CacheReconcileService reconcileService;
    private final TokenBucketRateLimiter rateLimiter;

    /** 抢券：curl -X POST "http://localhost:8080/api/seckill/1?userId=999" */
    @PostMapping("/seckill/{couponId}")
    public String seckill(@PathVariable Long couponId, @RequestParam Long userId) {
        // 接口层限流：一个用户每秒最多打这么多次，超了直接拒，不让他把 Redis 和数据库刷爆
        if (!rateLimiter.tryAcquire("seckill:" + userId)) {
            return "手速太快了，稍后再试";
        }
        return seckillService.seckill(couponId, userId);
    }

    /** 手动触发一次对账：curl -X POST "http://localhost:8080/api/admin/reconcile" */
    @PostMapping("/admin/reconcile")
    public String reconcile() {
        String summary = reconcileService.reconcileAll();
        return summary.isEmpty() ? "对账完成，Redis 与数据库一致" : "对账完成，已修正：" + summary;
    }

    /** 模拟支付，支付后订单不再被超时关单：curl -X POST "http://localhost:8080/api/order/pay?orderId=1&userId=999" */
    @PostMapping("/order/pay")
    public String pay(@RequestParam Long orderId, @RequestParam Long userId) {
        return orderService.payOrder(orderId, userId);
    }

    /** 预热库存到 Redis：curl -X POST "http://localhost:8080/api/admin/warm/1" */
    @PostMapping("/admin/warm/{couponId}")
    public String warm(@PathVariable Long couponId) {
        return seckillService.warmUp(couponId);
    }
}
