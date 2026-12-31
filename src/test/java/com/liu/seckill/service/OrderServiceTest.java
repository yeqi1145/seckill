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

import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    @Mock
    private SeckillService seckillService;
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
    void myOrderReturnsNullWhenNotParticipated() {
        when(orderMapper.selectOne(any())).thenReturn(null);
        assertNull(orderService.myOrder(1L, 1001L));
    }

    @Test
    void myOrderMapsStatusText() {
        CouponOrder order = new CouponOrder();
        order.setId(7L);
        order.setUserId(1001L);
        order.setCouponId(1L);
        order.setStatus(OrderService.STATUS_UNPAID);
        order.setCreateTime(LocalDateTime.now());
        when(orderMapper.selectOne(any())).thenReturn(order);

        Map<String, Object> result = orderService.myOrder(1L, 1001L);
        assertEquals(7L, result.get("orderId"));
        assertEquals("待支付", result.get("statusText"));
    }

    @Test
    void cancelsUnpaidOrderAndReleasesStock() {
        CouponOrder order = new CouponOrder();
        order.setId(5L);
        order.setUserId(1001L);
        order.setCouponId(1L);
        order.setStatus(OrderService.STATUS_UNPAID);
        when(orderMapper.selectById(5L)).thenReturn(order);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(couponMapper.update(isNull(), any())).thenReturn(1);

        assertEquals("已取消，库存已回补", orderService.cancelOrder(5L, 1001L));
        verify(couponMapper).update(isNull(), any());
        verify(seckillService).releaseStock(1L, 1001L);
    }

    @Test
    void cannotCancelPaidOrForeignOrder() {
        CouponOrder paid = new CouponOrder();
        paid.setId(6L);
        paid.setUserId(1001L);
        paid.setCouponId(1L);
        paid.setStatus(OrderService.STATUS_PAID);
        when(orderMapper.selectById(6L)).thenReturn(paid);
        assertEquals("订单已支付，不能取消", orderService.cancelOrder(6L, 1001L));

        assertEquals("订单不存在", orderService.cancelOrder(6L, 2002L));
        verify(orderMapper, never()).update(any(), any());
        verify(seckillService, never()).releaseStock(any(), any());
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
