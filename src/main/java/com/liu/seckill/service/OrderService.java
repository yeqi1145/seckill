package com.liu.seckill.service;

import com.liu.seckill.entity.CouponOrder;
import com.liu.seckill.mapper.CouponMapper;
import com.liu.seckill.mapper.CouponOrderMapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class OrderService {

    private final CouponMapper couponMapper;
    private final CouponOrderMapper orderMapper;

    @Transactional(rollbackFor = Exception.class)
    public String saveOrder(Long couponId, Long userId) {
        int rows = couponMapper.update(null,
                new LambdaUpdateWrapper<com.liu.seckill.entity.Coupon>()
                        .setSql("stock = stock - 1")
                        .eq(com.liu.seckill.entity.Coupon::getId, couponId)
                        .gt(com.liu.seckill.entity.Coupon::getStock, 0));
        if (rows == 0) {
            return "抢光了";
        }
        CouponOrder order = new CouponOrder();
        order.setUserId(userId);
        order.setCouponId(couponId);
        order.setStatus(0);
        orderMapper.insert(order);
        return "抢到了";
    }
}