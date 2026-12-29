package com.liu.seckill.controller;

import com.liu.seckill.service.SeckillService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class SeckillController {

    private final SeckillService seckillService;

    /** 抢券：curl -X POST "http://localhost:8080/api/seckill/1?userId=999" */
    @PostMapping("/seckill/{couponId}")
    public String seckill(@PathVariable Long couponId, @RequestParam Long userId) {
        return seckillService.seckill(couponId, userId);
    }

    /** 预热库存到 Redis：curl -X POST "http://localhost:8080/api/admin/warm/1" */
    @PostMapping("/admin/warm/{couponId}")
    public String warm(@PathVariable Long couponId) {
        return seckillService.warmUp(couponId);
    }
}
