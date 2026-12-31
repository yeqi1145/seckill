package com.liu.seckill.service;

import com.liu.seckill.entity.Coupon;
import com.liu.seckill.entity.CouponOrder;
import com.liu.seckill.mapper.CouponMapper;
import com.liu.seckill.mapper.CouponOrderMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class OrderService {

    /** 待支付 */
    public static final int STATUS_UNPAID = 0;
    /** 已支付 */
    public static final int STATUS_PAID = 1;
    /** 超时未支付，已取消并回补库存 */
    public static final int STATUS_CANCELED = 2;

    private final CouponMapper couponMapper;
    private final CouponOrderMapper orderMapper;
    private final SeckillService seckillService;

    @Transactional(rollbackFor = Exception.class)
    public String saveOrder(Long couponId, Long userId) {
        int rows = couponMapper.update(null,
                new LambdaUpdateWrapper<Coupon>()
                        .setSql("stock = stock - 1")
                        .eq(Coupon::getId, couponId)
                        .gt(Coupon::getStock, 0));
        if (rows == 0) {
            return "抢光了";
        }
        // 之前超时被取消过的订单直接复活成待支付：唯一索引 uk_user_coupon 一人一券只允许一行
        int revived = orderMapper.update(null,
                new LambdaUpdateWrapper<CouponOrder>()
                        .set(CouponOrder::getStatus, STATUS_UNPAID)
                        .set(CouponOrder::getCreateTime, LocalDateTime.now())
                        .eq(CouponOrder::getUserId, userId)
                        .eq(CouponOrder::getCouponId, couponId)
                        .eq(CouponOrder::getStatus, STATUS_CANCELED));
        if (revived == 0) {
            CouponOrder order = new CouponOrder();
            order.setUserId(userId);
            order.setCouponId(couponId);
            order.setStatus(STATUS_UNPAID);
            orderMapper.insert(order);
        }
        return "抢到了";
    }

    /**
     * 查当前用户在某张券上的订单，没抢过返回 null。
     * 以后下单改成异步落库，前端也是靠这个接口轮询「抢到没有 + 该不该去支付」。
     */
    public Map<String, Object> myOrder(Long couponId, Long userId) {
        CouponOrder order = orderMapper.selectOne(new LambdaQueryWrapper<CouponOrder>()
                .eq(CouponOrder::getUserId, userId)
                .eq(CouponOrder::getCouponId, couponId));
        if (order == null) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("orderId", order.getId());
        result.put("couponId", order.getCouponId());
        result.put("status", order.getStatus());
        result.put("statusText", statusText(order.getStatus()));
        result.put("createTime", order.getCreateTime());
        return result;
    }

    private String statusText(int status) {
        return switch (status) {
            case STATUS_UNPAID -> "待支付";
            case STATUS_PAID -> "已支付";
            case STATUS_CANCELED -> "已超时取消";
            default -> "未知状态";
        };
    }

    /**
     * 用户主动取消：只有自己的待支付订单能取消，取消后数据库和 Redis 的库存都 +1。
     * 和超时关单一样用「UPDATE ... WHERE status = 0」抢占改状态，保证同一单只回补一次。
     */
    @Transactional(rollbackFor = Exception.class)
    public String cancelOrder(Long orderId, Long userId) {
        CouponOrder order = orderMapper.selectById(orderId);
        if (order == null || !order.getUserId().equals(userId)) {
            return "订单不存在";
        }
        if (order.getStatus() == STATUS_PAID) {
            return "订单已支付，不能取消";
        }
        if (order.getStatus() == STATUS_CANCELED) {
            return "订单已取消";
        }
        int rows = orderMapper.update(null, new LambdaUpdateWrapper<CouponOrder>()
                .set(CouponOrder::getStatus, STATUS_CANCELED)
                .eq(CouponOrder::getId, orderId)
                .eq(CouponOrder::getUserId, userId)
                .eq(CouponOrder::getStatus, STATUS_UNPAID));
        if (rows == 0) {
            // 刚好和支付 / 超时关单撞上了
            return "订单状态已变化，请刷新";
        }
        couponMapper.update(null, new LambdaUpdateWrapper<Coupon>()
                .setSql("stock = stock + 1")
                .eq(Coupon::getId, order.getCouponId()));
        try {
            seckillService.releaseStock(order.getCouponId(), userId);
        } catch (Exception e) {
            // Redis 回补失败不影响取消：数据库库存已经加回来了，Redis 那份由对账补
            log.error("取消订单回补 Redis 失败 couponId={} userId={}", order.getCouponId(), userId, e);
        }
        return "已取消，库存已回补";
    }

    /** 模拟支付：只有待支付的订单能改成已支付，支付成功就不再参与超时关单 */
    public String payOrder(Long orderId, Long userId) {
        int rows = orderMapper.update(null,
                new LambdaUpdateWrapper<CouponOrder>()
                        .set(CouponOrder::getStatus, STATUS_PAID)
                        .eq(CouponOrder::getId, orderId)
                        .eq(CouponOrder::getUserId, userId)
                        .eq(CouponOrder::getStatus, STATUS_UNPAID));
        if (rows == 1) {
            return "支付成功";
        }
        CouponOrder order = orderMapper.selectById(orderId);
        if (order == null || !order.getUserId().equals(userId)) {
            return "订单不存在";
        }
        if (order.getStatus() == STATUS_PAID) {
            return "订单已支付";
        }
        if (order.getStatus() == STATUS_CANCELED) {
            return "订单已超时取消";
        }
        return "订单状态异常";
    }
}
