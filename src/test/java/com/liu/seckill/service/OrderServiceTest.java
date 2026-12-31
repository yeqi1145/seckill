package com.liu.seckill.service;

import com.liu.seckill.entity.Coupon;
import com.liu.seckill.entity.CouponOrder;
import com.liu.seckill.mapper.CouponMapper;
import com.liu.seckill.mapper.CouponOrderMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    @Mock
    private CouponMapper couponMapper;
    @Mock
    private CouponOrderMapper orderMapper;
    @InjectMocks
    private OrderService orderService;

    @Test
    void insertsNewOrderWhenNoCanceledOneExists() {
        when(couponMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(0);
        when(orderMapper.insert(any(CouponOrder.class))).thenReturn(1);

        assertEquals("抢到了", orderService.saveOrder(1L, 1001L));
        verify(orderMapper).insert(any(CouponOrder.class));
    }

    @Test
    void revivesCanceledOrderInsteadOfInserting() {
        when(couponMapper.update(isNull(), any())).thenReturn(1);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        assertEquals("抢到了", orderService.saveOrder(1L, 1001L));
        // 唯一索引一人一券一行，复活成功就不能再 insert
        verify(orderMapper, never()).insert(any(CouponOrder.class));
    }

    @Test
    void returnsSoldOutWhenDatabaseStockRunsOut() {
        when(couponMapper.update(isNull(), any())).thenReturn(0);

        assertEquals("抢光了", orderService.saveOrder(1L, 1001L));
        verify(orderMapper, never()).insert(any(CouponOrder.class));
    }

    @Test
    void paysUnpaidOrder() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        assertEquals("支付成功", orderService.payOrder(1L, 1001L));
    }

    @Test
    void cannotPayCanceledOrForeignOrder() {
        CouponOrder canceled = new CouponOrder();
        canceled.setId(1L);
        canceled.setUserId(1001L);
        canceled.setStatus(OrderService.STATUS_CANCELED);
        when(orderMapper.update(isNull(), any())).thenReturn(0);
        when(orderMapper.selectById(1L)).thenReturn(canceled);
        assertEquals("订单已超时取消", orderService.payOrder(1L, 1001L));

        assertEquals("订单不存在", orderService.payOrder(1L, 2002L));
        assertEquals("订单不存在", orderService.payOrder(99L, 1001L));
    }
}
