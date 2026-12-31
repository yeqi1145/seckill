package com.liu.seckill.controller;

import com.liu.seckill.common.Result;
import com.liu.seckill.config.AuthInterceptor;
import com.liu.seckill.service.CacheReconcileService;
import com.liu.seckill.service.OrderService;
import com.liu.seckill.service.SeckillService;
import com.liu.seckill.service.TokenBucketRateLimiter;
import com.liu.seckill.service.TokenService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class SeckillController {

    private final SeckillService seckillService;
    private final TokenBucketRateLimiter rateLimiter;
    private final OrderService orderService;
    private final CacheReconcileService reconcileService;
    private final TokenService tokenService;

    /**
     * 模拟登录：真实项目是账号密码换 token，这里按 userId 直接签发一个带签名的 token。
     * 返回值就是这个 token 字符串本身，方便 curl 里直接取用。
     * curl -X POST "http://localhost:8080/api/login?userId=999"
     */
    @PostMapping("/login")
    public String login(@RequestParam Long userId) {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 不合法");
        }
        return tokenService.issue(userId);
    }

    /** 抢券：userId 只认 token 里的，客户端再也不用（也不能）自己传 */
    @PostMapping("/seckill/{couponId}")
    public Result<String> seckill(@PathVariable Long couponId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute(AuthInterceptor.ATTR_USER_ID);
        if (couponId <= 0) {
            throw new IllegalArgumentException("couponId 不合法");
        }
        // 接口层限流：一个用户每秒最多打这么多次，超了直接拒，不让他把 Redis 和数据库刷爆
        if (!rateLimiter.tryAcquire("seckill:" + userId)) {
            return Result.fail(429, "手速太快了，稍后再试");
        }
        return Result.ok(seckillService.seckill(couponId, userId));
    }

    /** 模拟支付：订单必须是自己且还是待支付 */
    @PostMapping("/order/pay")
    public Result<String> pay(@RequestParam Long orderId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute(AuthInterceptor.ATTR_USER_ID);
        return Result.ok(orderService.payOrder(orderId, userId));
    }

    /** 主动取消待支付订单（也可以不取消，等它超时自动关单） */
    @PostMapping("/order/cancel")
    public Result<String> cancel(@RequestParam Long orderId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute(AuthInterceptor.ATTR_USER_ID);
        return Result.ok(orderService.cancelOrder(orderId, userId));
    }

    /** 查我在某张券上的订单（抢购结果 / 待支付查询都走它），没抢过返回 404 */
    @GetMapping("/order/result")
    public Result<Map<String, Object>> myOrder(@RequestParam Long couponId, HttpServletRequest request) {
        Long userId = (Long) request.getAttribute(AuthInterceptor.ATTR_USER_ID);
        Map<String, Object> order = orderService.myOrder(couponId, userId);
        if (order == null) {
            return Result.fail(404, "没有抢到这张券的订单");
        }
        return Result.ok(order);
    }

    /** 预热库存到 Redis（管理接口，需要 X-Admin-Token） */
    @PostMapping("/admin/warm/{couponId}")
    public Result<String> warm(@PathVariable Long couponId) {
        return Result.ok(seckillService.warmUp(couponId));
    }

    /** 手动触发一次对账（管理接口，需要 X-Admin-Token） */
    @PostMapping("/admin/reconcile")
    public Result<String> reconcile() {
        String summary = reconcileService.reconcileAll();
        return Result.ok(summary.isEmpty() ? "对账完成，Redis 与数据库一致" : "对账完成，已修正：" + summary);
    }
}
