package com.liu.seckill.service;

import com.liu.seckill.entity.Coupon;
import com.liu.seckill.entity.CouponOrder;
import com.liu.seckill.mapper.CouponMapper;
import com.liu.seckill.mapper.CouponOrderMapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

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
