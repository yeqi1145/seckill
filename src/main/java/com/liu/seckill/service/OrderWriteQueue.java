package com.liu.seckill.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 下单任务的内存队列（有界）。
 * 请求线程只做 Redis 预扣，预扣成功就把写库任务丢进来立刻返回；写库由 OrderWriteWorker 在后台消费。
 * 注意这是单机内存队列，进程挂掉队列里没写完的任务会丢，由缓存对账兜底（Redis 库存比数据库小，对账会按数据库修正）。
 */
@Component
public class OrderWriteQueue {

    public record OrderTask(Long couponId, Long userId) {
    }

    private final BlockingQueue<OrderTask> queue;

    public OrderWriteQueue(@Value("${seckill.async.queue-capacity:5000}") int capacity) {
        this.queue = new LinkedBlockingQueue<>(capacity);
    }

    /** 队列满了返回 false，调用方要把预扣的库存回补掉 */
    public boolean offer(OrderTask task) {
        return queue.offer(task);
    }

    /** 取一个任务（没有就最多等 timeoutMs），没有任务返回 null */
    public OrderTask take(long timeoutMs) throws InterruptedException {
        return queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
    }

    public OrderTask poll() {
        return queue.poll();
    }

    public int size() {
        return queue.size();
    }
}
