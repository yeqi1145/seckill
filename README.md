# seckill — 优惠券秒杀系统

一个纯后端的高并发秒杀练手项目，重点不是功能多，而是把「防超卖」这件事从并发竞态一步步做到 Redis + Lua 原子预扣，并用压测数据说话。

- 语言 / 框架：Java 17、Spring Boot 3.3.5、MyBatis-Plus 3.5.7、Lombok
- 存储：MySQL 8（订单与库存的最终落点）、Redis（库存与已抢用户集合）
- 压测：Node.js 20（`load-test.mjs`，不依赖 JMeter）

## 架构

```
          POST /api/seckill/{couponId}?userId=xxx
                       │
                       ▼
              SeckillController
                       │
                       ▼
               SeckillService
                       │
        ① Redis + Lua 原子预扣（seckill.lua）
           get stock → sismember 判重 → decr → sadd
           -1 抢光了 / -2 重复抢 / 1 预扣成功
                       │ 返回 1 才往下走
                       ▼
        ② OrderService.saveOrder(@Transactional)
           UPDATE coupon SET stock = stock - 1
            WHERE id = ? AND stock > 0        ← 受影响行数判断是否扣成功
           INSERT coupon_order                ← uk_user_coupon 唯一索引兜底
                       │
                       ▼
        ③ 落库异常 → rollback.lua 原子回补 Redis 库存与用户集合
```

## 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/seckill/{couponId}?userId=xxx` | 抢券，返回「抢到了 / 抢光了 / 一个人只能抢一张 / 下单失败，请重试」 |
| POST | `/api/admin/warm/{couponId}` | 预热：把数据库库存写进 Redis，并清空该券的已抢用户集合 |
| POST | `/api/order/pay?orderId=xxx&userId=xxx` | 模拟支付（待支付 → 已支付），支付后的订单不再被超时关单 |
| POST | `/api/admin/reconcile` | 手动触发一次缓存对账，以数据库为准修正 Redis 库存与已抢用户集合 |

## 快速开始

1. 建库建表（MySQL）：

```sql
CREATE DATABASE IF NOT EXISTS seckill DEFAULT CHARSET utf8mb4;
USE seckill;

CREATE TABLE coupon (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  name        VARCHAR(64)    NOT NULL,
  stock       INT            NOT NULL,
  price       DECIMAL(10, 2) NOT NULL,
  begin_time  DATETIME,
  end_time    DATETIME,
  create_time DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE coupon_order (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  user_id     BIGINT NOT NULL,
  coupon_id   BIGINT NOT NULL,
  status      TINYINT NOT NULL DEFAULT 0,
  create_time DATETIME DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_user_coupon (user_id, coupon_id)
);

INSERT INTO coupon (id, name, stock, price) VALUES (1, '新人 100 元券', 100, 100.00);
```

2. 启动 Redis（默认 `localhost:6379`），本地测试可用 Windows 版 Redis 5。
3. 按自己环境改 `src/main/resources/application.yml` 里的 datasource 与 redis 配置。
4. 启动应用：`SeckillApplication`，或 `mvnw.cmd spring-boot:run`。
5. 预热库存（以后不用再手敲 `SET`）：

```bash
curl -X POST "http://localhost:8080/api/admin/warm/1"
```

6. 单发验证：

```bash
curl -X POST "http://localhost:8080/api/seckill/1?userId=999"   # 抢到了
curl -X POST "http://localhost:8080/api/seckill/1?userId=999"   # 一个人只能抢一张
```

7. 超时关单验证（默认 5 分钟未支付关单，等不及就直接把 `create_time` 往前改）：

```sql
UPDATE coupon_order SET create_time = NOW() - INTERVAL 10 MINUTE WHERE status = 0;
```

等一个扫描周期（默认 30 秒）后，`status` 会变成 2，`coupon.stock` 与 Redis 库存同步 +1，该用户也能重新抢。

## 压测

重置状态（Workbench 执行 + 预热）：

```sql
TRUNCATE coupon_order;
UPDATE coupon SET stock = 100 WHERE id = 1;
```

```bash
curl -X POST "http://localhost:8080/api/admin/warm/1"
```

跑压测（1000 个不同用户、并发 100、抢 100 张券）：

```bash
node load-test.mjs 1000 100 1
# 可用 BASE_URL=http://ip:8080 覆盖服务地址
```

### 实测结果

| 版本 | 耗时 | 吞吐 | 抢到 / 抢光 / 异常 | 超卖 |
| --- | --- | --- | --- | --- |
| 仅数据库原子 UPDATE | 1089 ms | ≈ 900 QPS | 100 / 900 / 0 | 0 |
| 加 Redis + Lua 原子预扣 | 718 ms | ≈ 1393 QPS | 100 / 900 / 0 | 0 |
| 加本地售罄标记（JVM 内存挡请求） | 732 ms | ≈ 1366 QPS | 100 / 900 / 0 | 0 |
| 加接口限流（令牌桶，5/s，桶 10） | 991–1035 ms | ≈ 966–1009 QPS | 100 / 900 / 0 | 0 |

限流单独验证（同一用户连发 20 次，`node rate-test.mjs 20 777777`）：放行 11 次、被限流 9 次，第 12 次起开始返回「手速太快了，稍后再试」。放行 11 次而不是 10 次是正常的：这 11 个请求本身跨了约 200ms，按每秒 5 个的速率又补进了 1 个令牌。

注意 QPS 从 ≈1150–1366 掉到 ≈966–1009：每个请求多了一次 Redis 往返（限流脚本），而且它发生在抢光拦截之前，本地售罄标记挡不掉。这是拿吞吐换安全，真实场景下该限流还是要限流。

两次压测后均校验：`coupon_order` 100 条订单、`coupon.stock = 0`、Redis 库存为 0、按 `user_id` 分组无重复。

对账兜底验证（`/api/admin/reconcile` 手动触发，定时任务走的是同一段代码）：

- 空闲时把 Redis 库存改成 `555`（数据库是 100）：对账报「库存不一致（Redis=555 DB=100），以数据库为准」，Redis 改回 100，再对一次返回「一致」（幂等）
- 刚下完一单、10 秒内又对账：报「库存不一致但最近 10 秒内还有下单动作，可能是在途请求，本轮跳过」，Redis 保持原值不动；等 12 秒后再对账才修正
- 删掉 Redis 库存 key：对账按数据库重建
- 把 Redis 已抢用户集合删掉 / 塞进一个库里没有的用户：对账补齐 1 人、清掉 1 人
- 对账上线后重跑压测仍 100 / 900 / 0，`coupon_order` 100 条 100 个用户，`stock = 0`

超时关单验证（3 个用户抢 3 张，其中 1 人立刻支付，把另外 2 单的 `create_time` 改成 10 分钟前）：

- 已支付那单 `status = 1` 保持不动；未支付的 2 单被置为 `status = 2`，日志打印「超时关单 2 笔（5 分钟未支付），库存已回补」
- `coupon.stock` 97 → 99，Redis 库存同步 97 → 99，`seckill:users:1` 里那两个用户被移除
- 被关单的用户重新抢：成功，原订单复活成 `status = 0` 且 `create_time` 重置（不会撞 `uk_user_coupon` 唯一索引）；已支付用户再抢返回「一个人只能抢一张」
- 卖光场景（库存 1，卖完后本地售罄标记生效、下一位用户被挡）→ 超时关单回补后本地标记被清，后续用户能正常抢到

> 环境：本机单机自测（MySQL、Redis、应用同机），数字只用于同机对比，不代表线上水平。

## 关键设计

- **防超卖**：不用「先 select 再 update」，而是单条 `UPDATE ... WHERE stock > 0`，靠 InnoDB 行锁 + 受影响行数判断是否扣减成功，从根上消除 check-then-act 竞态。
- **为什么还要 Redis**：数据库虽能兜住正确性，但热点行库存的更新被行锁串行化，吞吐很快到天花板。把库存与判重挪到内存，绝大多数请求在 Redis 就被挡下，数据库只承受真正成单的那些请求。
- **Lua 原子性**：Redis 单线程执行脚本，脚本内 `get / sismember / decr / sadd` 是一整段不可被打断的操作。`KEYS[1]` 是库存 key、`KEYS[2]` 是已抢用户集合 key、`ARGV[1]` 是 userId。（如果以后上 Redis Cluster，多个 key 需要用 hash tag 落到同一个 slot。）
- **一人一单**：Redis Set 在 Lua 内先 `sismember` 再 `sadd`，同一用户并发也只会成功一次；数据库 `(user_id, coupon_id)` 唯一索引做最终兜底，兜住 Redis 丢数据或绕过 Redis 直接写库的情况，抛 `DuplicateKeyException` 时转成「一个人只能抢一张」。
- **失败回补**：Redis 预扣成功但落库失败时，用 `rollback.lua` 把库存 `+1` 并 `srem` 该用户，回补本身也是原子的，不会出现「库存多一张」的中间状态。数据库扣减返回 0 行（库已抢光）同样走回补，避免少卖。
- **本地售罄标记**：券卖光后在 JVM 里记一笔 `Set<Long>`（`ConcurrentHashMap.newKeySet()`），后续请求连 Redis 都不访问，直接返回「抢光了」。说实话这一步对 QPS 几乎没提升（1000 个请求里 900 个是抢光的，省下的只是一次本地 Redis 往返），它的价值在于 Redis 被打满或网络抖动时能挡住绝大多数无效流量。它只有一个来源（Redis 返回 -1）和两个清理点（`warmUp`、回补 Redis），漏掉清理就会把有库存的券永久挡死。
- **接口限流（令牌桶）**：`SeckillController` 在进业务前先问 `TokenBucketRateLimiter`，按用户维度一个桶（`seckill:rate:seckill:<userId>`），每秒补 5 个令牌、桶容量 10（`application.yml` 里可调）。桶的状态放在 Redis，多个实例共享同一份计数；判断与扣令牌在 `ratelimit.lua` 里原子完成，并发下不会超发；桶闲置后自动过期，不在 Redis 里堆废 key。用 Redis 自己的 `TIME` 取时间，避免多实例机器时钟不一致。超限直接返回「手速太快了，稍后再试」，不让单个用户把 Redis 和数据库刷满。
- **超时关单与库存回补**：`OrderService` 里 `status` 三态：0 待支付、1 已支付、2 超时取消。`OrderTimeoutService` 每 30 秒（`seckill.order.scan-delay-ms`）扫一遍 `status = 0 且 create_time < now - timeout-minutes` 的订单，用「`UPDATE ... WHERE id = ? AND status = 0` 抢占改状态」的方式判定归属，只有改成功的这一次才回补库存，天然防重复回补，也不会把刚支付的订单关掉。回补三步：数据库 `stock + 1` → 复用 `rollback.lua` 把 Redis 库存 `+1` 并 `srem` 用户 → 顺带清掉本地售罄标记（否则卖光过的券回补了也还是被本地挡死）。因为唯一索引是一人一券一行，被关单的用户再抢时走「复活老订单（`status = 2 → 0`、重置 `create_time`）」而不是 `INSERT`。Redis 回补失败只记 error 日志，不影响关单，因为数据库库存已经加回来了。
- **缓存与数据库对账兜底**：`CacheReconcileService` 每 60 秒（`seckill.reconcile.delay-ms`）拿数据库当唯一真相，逐张券核对 Redis：库存 key 缺失 → 按数据库重建；库存不一致 → 以数据库为准写回，并清掉本地售罄标记（标记漏清会把还有货的券永久挡死）；已抢用户集合 → 把「待支付 + 已支付」的用户补上、把「已取消 / 库里没有」的去掉。关键的一步是**在途保护**：Redis 扣了库存但订单还没落库时，Redis 库存天然小于数据库库存，此时照数据库改会把在途的那几张加回去导致超卖，所以最近 `idle-seconds`（默认 10 秒）内还有下单动作就整张券跳过本轮，只记日志。注册了 `@Scheduled`，`SeckillApplication` 上加 `@EnableScheduling`。另外给了 `/api/admin/reconcile` 手动触发接口，方便随时手动兜一次。
- **预热**：`/api/admin/warm/{id}` 在活动开始前把数据库库存写入 Redis 并清理用户集合；否则 key 不存在时 Lua 会读到 0 直接返回「抢光了」。

## 未做的部分

- 异步落库 / 消息队列削峰（现在下单仍在请求线程里同步写库）
- 对账是全量比对（每张券全查一遍订单和集合），库存和订单量大了要改成分页 / 只比对差异，且应放在低峰或有流量判断时跑
