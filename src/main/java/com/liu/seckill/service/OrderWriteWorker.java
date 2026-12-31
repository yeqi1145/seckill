package com.liu.seckill.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 异步落库的消费者：后台线程从 OrderWriteQueue 里取任务，去数据库扣库存 + 写订单。
 * 写失败 / 数据库其实已经没库存 / 唯一索引撞了，都把 Redis 里预扣的那张还回去，保证「要么有订单，要么库存回来」。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderWriteWorker {

    private final OrderWriteQueue queue;
    private final OrderService orderService;
    private final SeckillService seckillService;

    @Value("${seckill.async.workers:4}")
    private int workerCount;

    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running = true;

    @PostConstruct
    public void start() {
        for (int i = 0; i < workerCount; i++) {
            Thread t = new Thread(this::loop, "order-writer-" + i);
            threads.add(t);
            t.start();
        }
        log.info("异步落库消费者已启动，线程数 {}", workerCount);
    }

    private void loop() {
        while (running) {
            OrderWriteQueue.OrderTask task;
            try {
                task = queue.take(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (task != null) {
                write(task);
            }
        }
        // 停机时先把队列里剩下的任务写完，别把已经抢到的用户丢掉
        OrderWriteQueue.OrderTask remaining;
        while ((remaining = queue.poll()) != null) {
            write(remaining);
        }
    }

    private void write(OrderWriteQueue.OrderTask task) {
        Long couponId = task.couponId();
        Long userId = task.userId();
        try {
            String result = orderService.saveOrder(couponId, userId);
            if ("抢光了".equals(result)) {
                // Redis 还有库存但数据库已经扣不动了，把预扣的这张还回去，避免少卖
                seckillService.releaseStock(couponId, userId);
                log.warn("异步落库时数据库库存已空，已回补 Redis couponId={} userId={}", couponId, userId);
            }
        } catch (DuplicateKeyException e) {
            // 唯一索引 uk_user_coupon 兜底：库里已有这个人的订单，回补并结束
            seckillService.releaseStock(couponId, userId);
            log.info("异步落库撞唯一索引，已回补 Redis couponId={} userId={}", couponId, userId);
        } catch (Exception e) {
            // 数据库抖动等异常：回补 Redis 让用户重新抢，比丢一单更安全
            log.error("异步落库失败，回补 Redis couponId={} userId={}", couponId, userId, e);
            rollbackQuietly(couponId, userId);
        }
    }

    private void rollbackQuietly(Long couponId, Long userId) {
        try {
            seckillService.releaseStock(couponId, userId);
        } catch (Exception e) {
            // 连回补都失败也没关系：缓存对账会按数据库把 Redis 修回来
            log.error("回补 Redis 也失败了，等对账兜底 couponId={} userId={}", couponId, userId, e);
        }
    }

    @PreDestroy
    public void stop() {
        // 不再接新任务后，线程退出循环时会先把队列里剩下的任务写完
        running = false;
        for (Thread t : threads) {
            try {
                t.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        log.info("异步落库消费者已停止");
    }
}
