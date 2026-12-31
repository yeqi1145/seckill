# seckill — 优惠券秒杀系统

一个纯后端的高并发秒杀练手项目，重点不是功能多，而是把「防超卖」这件事从并发竞态一步步做到 Redis + Lua 原子预扣，并把超时关单、缓存对账、接口限流、登录鉴权一路补齐，用压测数据说话。

- 语言 / 框架：Java 17、Spring Boot 3.3.5、MyBatis-Plus 3.5.7、Lombok
- 存储：MySQL 8（订单与库存的最终落点）、Redis（库存与已抢用户集合）
- 压测：Node.js 20（`load-test.mjs`，不依赖 JMeter）

## 架构

```
          POST /api/seckill/{couponId}   Header: Authorization: Bearer <token>
                       │
                       ▼
              AuthInterceptor           验签拿到 userId（不信任客户端传的用户参数）
                       │
                       ▼
              SeckillController         统一返回体 Result{code,message,data}
                       │
                       ├─① TokenBucketRateLimiter：按 userId 令牌桶限流（Lua，Redis 挂了降级放行）
                       ▼
               SeckillService
                       │
        ② Redis + Lua 原子预扣（seckill.lua）
           get stock → sismember 判重 → decr → sadd
           -1 抢光了 / -2 重复抢 / 1 预扣成功
                       │ 返回 1 才往下走
                       ▼
        ③ 预扣成功 → 丢进内存队列 OrderWriteQueue，立刻返回「抢到了，订单生成中」
           （队列满了 → rollback.lua 回补 Redis，返回「系统繁忙，请重试」）
                       │
                       ▼
        ④ OrderWriteWorker（后台 4 个线程消费队列）→ OrderService.saveOrder(@Transactional)
           UPDATE coupon SET stock = stock - 1
            WHERE id = ? AND stock > 0        ← 受影响行数判断是否扣成功
           UPDATE coupon_order SET status = 0（复活超时取消过的老订单）
           否则 INSERT coupon_order            ← uk_user_coupon 唯一索引兜底
                       │
                       ▼
        ⑤ 落库失败 / 库已抢光 / 撞唯一索引 → rollback.lua 原子回补 Redis 库存与用户集合

   后台：OrderTimeoutService（超时关单回补库存）
         CacheReconcileService（缓存对账兜底，分页比对）
         两个定时任务都用 RedisLock 抢锁，多实例时同一轮只有一台机器跑
```

## 接口

除 `/api/login` 外都返回统一 JSON：`{"code":0,"message":"success","data":"抢到了"}`。
约定 `code`：0 正常处理、400 参数不合法、401 未登录、403 没权限、429 限流、500 服务端异常。

| 方法 | 路径 | 需要什么 | 说明 |
| --- | --- | --- | --- |
| POST | `/api/login?userId=xxx` | 无 | 模拟登录，返回一个带签名的 token 字符串（真实项目是账号密码换 token） |
| POST | `/api/seckill/{couponId}` | `Authorization: Bearer <token>` | 抢券，`data` 为「抢到了，订单生成中 / 抢光了 / 一个人只能抢一张 / 系统繁忙，请重试」；拿到「抢到了」只代表 Redis 预扣成功，订单由后台异步写库 |
| POST | `/api/order/pay?orderId=xx` | `Authorization: Bearer <token>` | 模拟支付（待支付 → 已支付），只能用本人的订单 |
| POST | `/api/order/cancel?orderId=xx` | `Authorization: Bearer <token>` | 主动取消待支付的订单（待支付 → 已取消），数据库与 Redis 库存同时 +1，只能用本人的订单 |
| GET | `/api/order/result?couponId=1` | `Authorization: Bearer <token>` | 查我在该券上的订单（orderId / status / statusText / createTime），没抢过返回 `code=404` |
| POST | `/api/admin/warm/{couponId}` | `X-Admin-Token` | 预热：把数据库库存写进 Redis，并清空该券的已抢用户集合 |
| POST | `/api/admin/reconcile` | `X-Admin-Token` | 手动触发一次缓存对账，以数据库为准修正 Redis 库存与已抢用户集合 |

`seckill` 和 `pay` 不再接受客户端传 `userId`，用户身份只从 token 里取——以前 `?userId=999` 随便填，按用户限流和「一人一单」都能被换个数绕过去。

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
  UNIQUE KEY uk_user_coupon (user_id, coupon_id),
  INDEX idx_status_create_time (status, create_time),   -- 超时关单按 status + create_time 扫
  INDEX idx_coupon_status (coupon_id, status)           -- 对账按券查订单
);

-- begin_time / end_time 是活动时间窗，为空表示不限制时间
INSERT INTO coupon (id, name, stock, price, begin_time, end_time)
VALUES (1, '新人 100 元券', 100, 100.00, NOW() - INTERVAL 1 DAY, NOW() + INTERVAL 30 DAY);
```

2. 启动 Redis（默认 `localhost:6379`），本地测试可用 Windows 版 Redis 5。
3. 按自己环境改 `src/main/resources/application.yml` 里的 datasource、redis、以及 `seckill.auth.*`（token 签名密钥、管理接口令牌，支持用 `SECKILL_TOKEN_SECRET` / `SECKILL_ADMIN_TOKEN` 环境变量覆盖）。
4. 启动应用：`SeckillApplication`，或 `mvnw.cmd spring-boot:run`。
5. 预热库存（管理接口要带 `X-Admin-Token`）：

```bash
curl -X POST -H "X-Admin-Token: admin-secret-please-change" "http://localhost:8080/api/admin/warm/1"
```

6. 单发验证：

```bash
# 没登录直接抢 → 401 请先登录
curl -X POST "http://localhost:8080/api/seckill/1"

# 登录拿 token（返回值就是 token 本身）
TOKEN=$(curl -s -X POST "http://localhost:8080/api/login?userId=999")

curl -X POST -H "Authorization: Bearer $TOKEN" "http://localhost:8080/api/seckill/1"   # 抢到了，订单生成中
sleep 1   # 写库是异步的，隔一下再查订单
curl -H "Authorization: Bearer $TOKEN" "http://localhost:8080/api/order/result?couponId=1"  # 订单待支付
curl -X POST -H "Authorization: Bearer $TOKEN" "http://localhost:8080/api/seckill/1"   # 一个人只能抢一张
```

7. 活动时间窗验证（时间窗有 3 秒本地缓存，改完等 4 秒再看）：

```sql
UPDATE coupon SET begin_time = NOW() + INTERVAL 1 HOUR WHERE id = 1;  -- 抢购返回「活动还没开始」
UPDATE coupon SET begin_time = NOW() - INTERVAL 2 DAY, end_time = NOW() - INTERVAL 1 MINUTE WHERE id = 1;  -- 返回「活动已经结束」
```

8. 查订单验证：

```bash
curl -H "Authorization: Bearer $TOKEN" "http://localhost:8080/api/order/result?couponId=1"
# {"code":0,"message":"success","data":{"orderId":1,"couponId":1,"status":0,"statusText":"待支付","createTime":"..."}}
```

刚抢完（不到 1 秒）就查可能还是 `code=404`——预扣在 Redis 同步完成，写库是后台线程干的，隔一下再查就有了。

9. 主动取消验证：

```bash
curl -X POST -H "Authorization: Bearer $TOKEN" "http://localhost:8080/api/order/cancel?orderId=1"
# {"code":0,"message":"success","data":"已取消，库存已回补"}
```

取消后再查订单是「已取消」、`coupon.stock` 和 Redis 库存都 +1、该用户从 `seckill:users:1` 里移除，可以重新抢；再取消一次返回「订单已取消」，已支付的订单返回「订单已支付，不能取消」，别人的订单返回「订单不存在」。

10. 超时关单验证（默认 5 分钟未支付关单，等不及就直接把 `create_time` 往前改）：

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
curl -X POST -H "X-Admin-Token: admin-secret-please-change" "http://localhost:8080/api/admin/warm/1"
```

跑压测（1000 个不同用户、并发 100、抢 100 张券；脚本会先批量拿好 token 再同时发起，拿 token 不计入耗时）：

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
| 加超时关单 + 定时对账 | 1002–1015 ms | ≈ 985–998 QPS | 100 / 900 / 0 | 0 |
| 加登录鉴权（token 放 header） | 631 ms | ≈ 1585 QPS | 100 / 900 / 0 | 0 |
| 加活动时间窗校验（本地缓存 3 秒）+ 关掉 SQL stdout 日志 | 679 ms | ≈ 1473 QPS | 100 / 900 / 0 | 0 |
| 加异步落库（请求线程不碰数据库，内存队列 + 4 个后台线程） | 719 ms | ≈ 1391 QPS | 100 / 900 / 0 | 0 |

「加登录鉴权」那行数字变好不是鉴权带来的，主要是测量条件变了（token 预取不计入耗时、请求 URL 少了 `userId` 参数、Node 复用连接）；最后一行加了时间窗校验、关了 SQL stdout 日志后又回到 1473 QPS，同一个量级——同机波动就这么大，别把任意一行的差值当成优化收益吹。

限流单独验证（同一用户连发 20 次，`node rate-test.mjs 20 777777`）：放行 10 次、被限流 10 次，第 11 次起返回 `code=429`「手速太快了，稍后再试」。两次跑出来 11/9 和 10/10 的差别来自请求跨了多少毫秒（每秒补 5 个令牌），不是不稳定。

异步落库这一行吞吐并没有明显变好，原因很直白：压测里 1000 个请求有 900 个在 Redis 就被判「抢光了」或「重复」，真正走到写库的只有 100 个，数据库本来就不是这条链路当前的瓶颈，收益体现在「数据库慢 / 抖 / 锁住」的时候请求线程不会被拖住，而不是体现在这个数字上。异步落库后压测结束要等 1 秒左右让后台线程把订单写完，再校验数据库里正好 100 条。

每次压测后均校验：`coupon_order` 100 条订单、100 个不同用户、`coupon.stock = 0`、Redis 库存为 0。

对账兜底验证（`/api/admin/reconcile` 手动触发，定时任务走的是同一段代码）：

- 空闲时把 Redis 库存改成 `555`（数据库是 100）：对账报「库存不一致（Redis=555 DB=100），以数据库为准」，Redis 改回 100，再对一次返回「一致」（幂等）
- 刚下完一单、10 秒内又对账：报「库存不一致但最近 10 秒内还有下单动作，可能是在途请求，本轮跳过」，Redis 保持原值；等 12 秒后再对才修正
- 删掉 Redis 库存 key：对账按数据库重建
- 把 Redis 已抢用户集合删掉 / 塞进一个库里没有的用户：对账补齐 1 人、清掉 1 人
- 改成按 id 分页查订单、按 SSCAN 分批扫 Redis 集合之后，同样几组用例都又跑了一遍，结果一致
- 多实例锁：手工 `SET seckill:lock:reconcile other EX 300` 占住锁、同时把 Redis 库存改坏，等 70 秒（过了一轮定时对账）Redis 库存还是坏的，说明定时那一轮被锁挡掉了；`DEL` 掉锁后下一轮定时对账自动修回数据库的值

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
- **本地售罄标记**：券卖光后在 JVM 里记一笔 `Set<Long>`（`ConcurrentHashMap.newKeySet()`），后续请求连 Redis 都不访问，直接返回「抢光了」。说实话这一步对 QPS 几乎没提升（1000 个请求里 900 个是抢光的，省下的只是一次本地 Redis 往返），它的价值在于 Redis 被打满或网络抖动时能挡住绝大多数无效流量。它只有一个来源（Redis 返回 -1）和三个清理点（`warmUp`、回补 Redis、对账），漏掉清理就会把有库存的券永久挡死。
- **接口限流（令牌桶）**：`SeckillController` 在进业务前先问 `TokenBucketRateLimiter`，按登录后的 userId 一个桶（`seckill:rate:seckill:<userId>`），每秒补 5 个令牌、桶容量 10（`application.yml` 里可调）。桶的状态放在 Redis，多个实例共享同一份计数；判断与扣令牌在 `ratelimit.lua` 里原子完成，并发下不会超发；桶闲置后自动过期。用 Redis 自己的 `TIME` 取时间，避免多实例机器时钟不一致。**Redis 抖动时降级放行**：限流脚本抛异常只记 warn 日志、请求照过，让业务层自己去兜（Redis 真挂了那边也会返回「系统繁忙」），不会因为限流器把自己变成 500。
- **登录鉴权**：`/api/login` 按 userId 签发 token（`base64url(userId.过期时间戳)` + HMAC-SHA256 签名），服务端不存状态，`TokenService.verify` 验签、看过期就能还原 userId，改一个字符就失效。`AuthInterceptor` 挂在 `/api/**` 上（除 `/api/login`）：普通接口要 `Authorization: Bearer <token>`，验过把 userId 放进 request attribute，Controller 只认这个值；`/api/admin/**` 要 `X-Admin-Token`。验不过直接写 401 / 403 的 JSON 返回，不放请求进去。
- **统一返回与全局异常**：所有接口返回 `Result{code, message, data}`，业务结果文案在 `data` 里；`GlobalExceptionHandler` 把参数类异常归一成 400「参数不合法」，其他异常记 error 日志 + 返回 500「系统繁忙，请稍后再试」，不把堆栈甩给调用方。Redis 预扣本身也包了 try-catch，返回「系统繁忙，请重试」。
- **超时关单与库存回补**：`OrderService` 里 `status` 三态：0 待支付、1 已支付、2 超时取消。`OrderTimeoutService` 每 30 秒（`seckill.order.scan-delay-ms`）扫一遍 `status = 0 且 create_time < now - timeout-minutes` 的订单，用「`UPDATE ... WHERE id = ? AND status = 0` 抢占改状态」的方式判定归属，只有改成功的这一次才回补库存，天然防重复回补，也不会把刚支付的订单关掉。回补三步：数据库 `stock + 1` → 复用 `rollback.lua` 把 Redis 库存 `+1` 并 `srem` 用户 → 清掉本地售罄标记。Redis 回补失败只记 error 日志，不影响关单——数据库库存已经加回来了，Redis 那份由对账补。
- **缓存与数据库对账兜底**：`CacheReconcileService` 每 60 秒拿数据库当唯一真相逐张券核对 Redis：库存 key 缺失 → 按数据库重建；库存不一致 → 以数据库为准写回并清售罄标记；已抢用户集合 → 把「待支付 + 已支付」的用户补上、「已取消 / 库里没有」的去掉。关键一步是**在途保护**：Redis 扣了库存但订单还没落库时，Redis 库存天然小于数据库库存，照数据库改会把在途那几张加回去导致超卖，所以最近 `idle-seconds`（默认 10 秒）内还有下单动作就整张券跳过本轮，只记日志。
- **活动时间窗**：`coupon.begin_time / end_time` 为空表示不限时间，否则抢购第一步就判断「没开始 / 已结束」。校验卡在热路径最前面，但绝不能每个请求都查一次库，所以时间窗在 JVM 里缓存 3 秒（`WINDOW_CACHE_MS`），开始/结束 3 秒内生效；`warmUp` 时顺手清掉该券的缓存，改过时间马上生效。代价是多进程部署时各台最多差 3 秒，对秒级活动完全够用。
- **订单查询**：`GET /api/order/result?couponId=1` 按「当前 token 的 userId + couponId」查一行，把 status 转成中文文案；现在它就是异步落库之后前端轮询「抢到没有、该不该去支付」的入口。
- **异步落库**：请求线程只做 Redis 预扣，预扣成功就把 `OrderTask(couponId, userId)` 丢进内存有界队列 `OrderWriteQueue`（默认 5000），立刻返回「抢到了，订单生成中」；`OrderWriteWorker` 开 4 个后台线程（`seckill.async.workers`）消费队列去写库。所以请求路径的耗时 = Redis 预扣 + 一次入队，数据库再慢也压不到接口上。代价与兜底：①队列满了 `offer` 失败 → 回补 Redis 并返回「系统繁忙，请重试」，不让用户白等；②写库时「库已抢光 / 撞唯一索引 / 抛异常」三种情况都回补 Redis，保证「要么有订单，要么库存回来」；③这是**单机内存队列**，进程被 kill 会丢队列里没写完的任务，这时 Redis 库存比数据库小，对账在过了 10 秒在途窗口后会按数据库把它修回来，用户重新抢即可（因此对账从「可选兜底」变成了这条链路的一部分）；④停机时 `@PreDestroy` 会先把队列里剩下的任务写完再退出，别把已经抢到的人丢掉。真上生产会换 RocketMQ / Kafka 做持久化 + 重试 + 死信，这里不引消息中间件是为了不把项目启动成本抬高。
- **主动取消订单**：`POST /api/order/cancel`，和超时关单同一套写法——先校验是不是自己的单、是不是待支付，再用 `UPDATE ... WHERE id = ? AND user_id = ? AND status = 0` 抢占改状态，只有改成功的这一次才做「数据库 `stock + 1` → `rollback.lua` 回补 Redis 库存并 srem 用户」，所以用户点取消和定时关单同一毫秒撞上也不会回补两次。
- **多实例互斥**：`RedisLock` 是一个最小的 Redis 锁：`SET key value NX EX` 加锁，value 是本次持有的随机凭证，解锁用 `unlock.lua` 先比凭证再删（锁过期后被别人拿走了也不会误删别人的锁）。定时关单和定时对账在进入前各抢一把锁（`seckill:lock:timeout` / `seckill:lock:reconcile`，TTL 60s / 120s），抢不到就跳过这一轮；管理接口 `/api/admin/reconcile` 手动触发不走锁，随时可查。Redis 不可用时 `tryLock` 放行——两个定时任务本身是幂等的（关单靠抢占式 UPDATE，对账以数据库为准写回），宁可多跑一轮也别整轮不跑。
- **对账分页只比差异**：原来是每张券一次性 `selectList` 全量订单、`SMEMBERS` 整个集合再两头比；现在拆成两遍都带分页：补齐那遍按主键 id 翻页（每页 500）查「待支付 + 已支付」的订单，整批 `SADD`（已存在的成员是 no-op，返回值就是真正补上的人数，不用逐个先 isMember）；清理那遍用 `SSCAN` 分批扫 Redis 集合，攒够 500 个就拿这批 userId 去数据库 `IN` 问一次「还有没有待支付/已支付的单」，多余的人整批 `SREM`。内存占用从「一张券的全量订单 + 全部成员」降到几百条，查询次数跟着页数线性增长，也只对真正有差异的成员做写操作。没有用「集合人数一致就直接跳过」这个捷径——人数一样但成员不同的脏数据会被漏掉，宁可多扫一遍。
- **SQL 日志**：`log-impl: StdOutImpl` 打每条 SQL 特别适合调试演示，但在压测时会刷屏还带开销，所以默认注释掉，要看时再打开。
- **索引**：`(status, create_time)` 给超时关单扫表用，`(coupon_id, status)` 给对账按券查订单用；不快照全表那种事，靠 `EXPLAIN` 说话。
- **预热**：`/api/admin/warm/{id}` 在活动开始前把数据库库存写入 Redis 并清理用户集合；否则 key 不存在时 Lua 会读到 0 直接返回「抢光了」。

## 单元测试

```bash
mvnw.cmd -o test
```

- `TokenServiceTest`：签发/校验、篡改 payload、换密钥、过期、乱七八糟的串
- `OrderServiceTest`（Mockito 打桩 mapper）：新单插入、复活已取消订单不 insert、库已抢光、支付成功、已取消/别人的/不存在的订单不能支付、主动取消待支付订单并回补库存、已支付或别人的订单不能取消、查订单（没抢过返回 null、status 转中文）
- `SeckillServiceActivityTest`：没开始 / 已结束 / 在窗口内 / 时间为空不限时 / 券不存在
- `SeckillApplicationTests`：默认的上下文启动测试，会真的连本机 MySQL 和 Redis，没起服务时这条会挂

共 20 个用例，全绿。

## 未做部分

- 异步落库用的是单机内存队列，不是消息中间件：进程挂掉会丢队列里没写完的任务（靠对账把 Redis 库存修回来，那几单等于用户要重抢）；也没有重试 / 死信 / 顺序保证。正经做法是 RocketMQ / Kafka 或至少把任务先落一张本地消息表
- 对账虽然改成了分页比对，但还是每 60 秒把所有券扫一遍，缺一个「低峰才跑」或「流量大就跳过」的判断；另外集合人数一致的情况也仍然会整表扫一遍
- 分布式锁只在定时任务上用了，且没有续期（watchdog）：对账 TTL 120 秒、关单 60 秒是拍的量级，真要长时间跑就得加续期或被别的实例插进来重复跑
- 登录只是模拟：没有密码、没有 token 刷新与主动失效（token 是自包含的，签出去就等它过期）
- 取消过的订单仍可无限次重抢，没加次数限制（比如「每人最多抢 3 次」）
- 单测没覆盖 Lua 脚本和并发路径（那两个只有 mjs 脚本手工压）；没有接 Micrometer / Prometheus 做监控
- Redis Set 存已抢用户，百万级会吃内存，可以换布隆过滤器；多实例部署时本地售罄标记需要广播失效（现在靠对账兜底）
