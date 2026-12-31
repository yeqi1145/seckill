package com.liu.seckill.service;

import com.liu.seckill.entity.Coupon;
import com.liu.seckill.mapper.CouponMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDateTime;

import com.liu.seckill.service.OrderWriteQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillServiceActivityTest {

    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private OrderWriteQueue orderWriteQueue;
    @Mock
    private CouponMapper couponMapper;
    @InjectMocks
    private SeckillService seckillService;

    private Coupon coupon(Long id, LocalDateTime begin, LocalDateTime end) {
        Coupon coupon = new Coupon();
        coupon.setId(id);
        coupon.setStock(100);
        coupon.setBeginTime(begin);
        coupon.setEndTime(end);
        return coupon;
    }

    @Test
    void rejectsBeforeActivityStarts() {
        when(couponMapper.selectById(1L)).thenReturn(coupon(1L, LocalDateTime.now().plusHours(1), null));
        assertEquals("活动还没开始", seckillService.checkActivity(1L));
    }

    @Test
    void rejectsAfterActivityEnds() {
        when(couponMapper.selectById(2L)).thenReturn(coupon(2L, null, LocalDateTime.now().minusMinutes(1)));
        assertEquals("活动已经结束", seckillService.checkActivity(2L));
    }

    @Test
    void allowsInsideWindow() {
        when(couponMapper.selectById(3L)).thenReturn(coupon(3L, LocalDateTime.now().minusMinutes(1), LocalDateTime.now().plusMinutes(1)));
        assertNull(seckillService.checkActivity(3L));
    }

    @Test
    void allowsWhenTimesAreNull() {
        when(couponMapper.selectById(4L)).thenReturn(coupon(4L, null, null));
        assertNull(seckillService.checkActivity(4L));
    }

    @Test
    void rejectsMissingCoupon() {
        when(couponMapper.selectById(5L)).thenReturn(null);
        assertEquals("券不存在", seckillService.checkActivity(5L));
    }
}
