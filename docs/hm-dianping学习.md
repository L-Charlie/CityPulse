# hm-dianping 项目学习与面试手册

> 2026-09-06 范围与实现更新：先读[两条链路与实验目标](两条链路与实验目标.md)。商铺缓存压测与秒杀下单是独立链路；秒杀定位为 Redis 名额控制与 MQ 异步落单演示。当前已修复跨券订单 ID 碰撞，增加消费幂等、阶段指标和确定未发消息时的预占回滚；真实 Redis、MQ、MySQL 联调和新压测尚未执行。

> 目标岗位：Java 后端开发
>
> 使用目标：帮助你快速回忆项目、理解关键机制，并能在面试中把“做了什么、为什么这样做、结果如何、还有什么边界”讲清楚。
>
> 审计日期：2026-08-28。本文以当前代码和 `docs/benchmark-results` 中保存的正式证据为准，不把历史数字、计划方案或未完成能力写成已验证成果。

---

## 零、现在脑子转不动，应该怎么读

如果只剩 10 分钟，按这个顺序读：

1. 先看“一、项目总述”，重新建立全貌。
2. 再看“三、多级缓存”，这是项目最有价值的部分。
3. 然后背“七、可信压测结论”中的四组数字。
4. 最后读“十一、60 秒项目介绍”和“十二、面试追问”。

你需要先记住的一句话是：

> 这是一个本地生活点评和优惠券秒杀项目。我真正做深的不是普通 CRUD，而是把商铺热点查询改造成 Bloom + Caffeine + Redis + MySQL 的可观测多级缓存，并用 k6 找容量拐点、定位 Lettuce 连接模型问题，再用令牌桶验证过载保护和恢复能力。

---

## 一、项目总述

hm-dianping 是一个类似大众点评的本地生活后端，技术栈以 Java 11、Spring Boot 2.4.13、MyBatis-Plus、MySQL、Redis、Caffeine、Guava Bloom Filter 和 RocketMQ 为主。

业务可以分成四组：

| 业务 | 主要能力 | 关键技术 |
|---|---|---|
| 用户 | 验证码/密码登录、Token 会话、签到 | Redis String、TTL、Bitmap、ThreadLocal |
| 商铺 | 商铺详情、分类、更新 | Bloom、Caffeine、Redis 逻辑过期、MySQL |
| 社交 | 博客、点赞、关注、共同关注、Feed | Redis ZSet、MySQL、滚动分页 |
| 秒杀 | 库存判断、一人一单、异步下单 | Redis Lua、INCR、RocketMQ |

### 1.1 系统全景

```text
客户端
  ↓ HTTP
Spring MVC
  ├─ TokenBucketRateLimitInterceptor：可选的本地限流
  ├─ RefreshTokenInterceptor：Token 查 Redis、注入 ThreadLocal、续期
  └─ LoginInterceptor：需要登录的接口检查身份
  ↓
Controller
  ↓
Service
  ├─ 普通 CRUD → MyBatis-Plus → MySQL
  ├─ 商铺/博客详情 → CacheOrchestrator
  ├─ 点赞/关注/Feed/签到 → Redis 数据结构
  └─ 秒杀 → Redis Lua → RocketMQ → Consumer → MySQL
```

### 1.2 两条最重要的调用链

商铺热点读：

```text
GET /shop/{id}
  → ShopController
  → ShopServiceImpl.getById()
  → CacheOrchestrator.query()
  → Bloom → Caffeine → Redis → MySQL
```

秒杀：

```text
秒杀请求
  → 校验活动时间
  → Redis Lua 原子检查库存和一人一单
  → Redis INCR 生成订单 ID
  → RocketMQ 同步发送消息
  → SeckillOrderConsumer 消费
  → 保存 VoucherOrder
```

### 1.3 项目真正适合突出的亮点

1. 缓存不是散落的 `GET/SET`，而是由 `CacheOrchestrator` 统一编排。
2. 各层具备配置开关，已用它们组成纯 DB、Redis-only、全缓存三种正式实验组。
3. 缓存链路有业务埋点，可以核对请求到底命中了哪一层。
4. 压测使用固定到达率、预热、三轮中位数和联合 SLO，而不是只贴一个最大 QPS。
5. 遇到 Redis-only 比纯 DB 慢时没有掩盖，而是继续做连接模型 A/B 并解释环境边界。
6. 限流实验明确区分 200、429 和真正的意外错误，证明的是恢复能力，而不是伪造吞吐提升。

---

## 二、代码地图

### 2.1 缓存核心

| 文件 | 职责 |
|---|---|
| `utils/CacheOrchestrator.java` | 编排 Bloom → Caffeine → Redis → DB，统一驱逐和预热 |
| `utils/BloomFilterManager.java` | 按实体类型维护本地 Bloom，并记录是否完成全量预热 |
| `utils/LocalCacheManager.java` | 按实体类型维护 Caffeine，提供命中统计 |
| `utils/RedisUtils.java` | Redis 基础操作、逻辑过期、互斥回源、token 锁、Lua 解锁及其他数据结构 |
| `config/CacheLayerProperties.java` | 控制 Bloom、Caffeine、Redis 三层是否开启 |
| `config/CacheConfig.java` | 配置本地缓存参数 |
| `config/CacheThreadPoolConfig.java` | 配置缓存异步刷新线程池 |
| `config/DataSeeder.java` | 启动时补齐压测商铺并全量预热 Shop Bloom |

### 2.2 压测和保护

| 文件 | 职责 |
|---|---|
| `utils/PressureTestStats.java` | 统计各缓存层、DB、锁、限流和秒杀指标 |
| `controller/StatsController.java` | 暴露快照、重置和清缓存接口，仅适合压测环境 |
| `utils/TokenBucketRateLimiter.java` | 单 JVM、非阻塞、连续补充型令牌桶 |
| `utils/TokenBucketRateLimitInterceptor.java` | 在 Spring MVC 拦截器中返回 HTTP 429 |
| `bench/k6_shop_capacity.js` | 固定 RPS 容量测试 |
| `bench/k6_shop_overload.js` | 连续过载和恢复测试，分开统计 200 与 429 |
| `bench/run_capacity_matrix.sh` | 自动预热、清零、运行、采集快照和汇总 |

### 2.3 秒杀

| 文件 | 职责 |
|---|---|
| `resources/seckill.lua` | 原子判断库存、重复购买并扣减 Redis 库存 |
| `service/impl/SeckillVoucherServiceImpl.java` | 调 Lua、生成 ID、发送 RocketMQ 消息 |
| `consumer/SeckillOrderConsumer.java` | 消费订单消息并保存订单 |

---

## 三、多级缓存：项目核心

### 3.1 先用餐厅类比理解

- Bloom 是门口名单：能说“这个编号肯定不存在”，但说“可能存在”不代表一定存在。
- Caffeine 是服务员手边的小本子：最快，不走网络，但每台 JVM 各有一份。
- Redis 是所有实例共享的储物柜：比数据库轻，还能保存逻辑过期时间和分布式锁。
- MySQL 是最终账本：可靠，但不应该让每次热点读取都翻账本。

### 3.2 一次查询到底怎么走

`ShopServiceImpl.getById()` 没有自己写缓存细节，只调用：

```java
cache.query(
    Shop.class,
    id,
    CACHE_SHOP_KEY,
    LOCK_SHOP_KEY,
    CACHE_SHOP_TTL,
    super::getById
);
```

`CacheOrchestrator.query()` 的真实顺序是：

```text
1. Bloom 已就绪且判断“肯定不存在” → 返回 null
2. Caffeine 命中 → 直接返回
3. Redis 开启 → queryWithLogicalExpire()
4. Redis 关闭 → 直接查 MySQL；当前这个分支不会把结果回填 Caffeine
```

这里有一个很容易忽略的实现边界：这些开关足以支撑已经验证的纯 DB、Redis-only、全缓存组合，但不代表任意组合都已形成完整链路。例如只开 Caffeine、关闭 Redis 时，首次未命中会一直查询 MySQL，因为 DB 结果没有回填本地缓存。面试时应说“支持三种压测模式”，不要泛化成“所有缓存层都能任意组合并正常回填”。

Redis 内部再分四种情况：

| Redis 状态 | 行为 | 解决的问题 |
|---|---|---|
| 空字符串 | 直接返回 null | 空值缓存，防穿透 |
| key 不存在 | 抢 token 锁，锁赢家查 DB 并回填 | 缓存 miss 时合并并发回源 |
| 数据未逻辑过期 | 直接返回并回填 Caffeine | 正常共享缓存命中 |
| 数据逻辑过期 | 先返回旧值，锁赢家异步刷新 | 热点过期时避免大量请求等待 DB |

### 3.3 为什么逻辑过期不是普通 TTL

普通物理 TTL 到期后，Redis 会删除 key。大量请求同时到来时，第一个请求正在查 DB，其他请求也可能发现 key 不存在，形成缓存击穿。

逻辑过期把“过期时间”放进 value：

```text
Redis key 仍然存在
value = {
  data: 商铺数据,
  expireTime: 逻辑过期时间
}
```

过期后的普通请求仍可立即拿到旧值，只有一个锁赢家在后台刷新。它用短时间的数据旧值换稳定延迟和高可用，适合商铺详情，不适合余额、库存等强一致数据。

### 3.4 为什么锁要用 token + TTL + Lua

当前缓存锁获取过程等价于：

```text
SET lockKey randomToken NX EX 60
```

释放使用 Lua：只有 Redis 中保存的 token 与自己一致才删除。

不能直接 `DEL lockKey`，因为可能发生：

```text
线程 A 获得锁 → A 执行太久 → 锁 TTL 到期
线程 B 获得同一个锁
线程 A 执行结束，直接 DEL
→ A 错删了 B 的锁
```

Lua 把“比较 token”和“删除”作为一个原子操作，避免误删。这里也修复了旧实现中“请求线程拿 Redisson RLock、异步线程释放”的线程所有权错误。

### 3.5 缓存完全 miss 时怎样防重复回源

`queryWithMutex()` 使用：

1. 尝试获取锁。
2. 获得锁后再次读取 Redis，防止等待期间别人已经写入。
3. 仍不存在才查 DB。
4. 回填 Redis，并通过回调回填 Caffeine、更新 Bloom。
5. 未获得锁则按 20、40、80、160、320ms 指数退避，并加少量随机抖动。
6. 5 次耗尽后降级直查 DB。

这是一种有界等待，不会无限自旋。但它也意味着极端竞争下仍可能出现 `lockExhausted` 后的 DB 放大，因此必须用同一个热点 key 实验验证，而不能只靠代码推断。

### 3.6 空值缓存与 Bloom 怎样配合

Bloom 有两种结果：

- `false`：这个值没有被当前 Bloom 记录；只有确认数据库全集已经完成预热时，才能进一步推断数据不存在并拒绝。
- `true`：数据可能存在，也可能是误判，仍要继续查缓存或 DB。

当前实现专门维护 `readyFilters`。只有 `markReady(clazz)` 后，Bloom 的否定结果才会真正拦截请求。这样避免 Blog 没有全量预热时把真实数据误拒绝。

如果 Bloom 误判“可能存在”，请求继续到 Redis/DB；DB 返回 null 后，Redis 写入 120 秒空字符串，后续请求不再反复打 DB。

### 3.7 更新时怎样尽量保持缓存一致性

商铺更新采用 Cache Aside：

```text
先更新 MySQL
  → 成功后删除本机 Caffeine
  → 删除 Redis key
```

下一次读取会重新回源并回填。

这是最终一致性方案，不是强一致性保证。极端并发时仍可能出现旧查询覆盖新缓存的竞态；当前没有延迟双删、版本号、订阅数据库变更或多实例失效广播。

为什么不是先删缓存再更新 DB？因为先删后写之间可能有请求读到旧 DB，并把旧数据重新放入缓存。

当前边界：多实例时只能立即清理当前 JVM 的 Caffeine，其他实例的本地缓存要等 TTL。生产上应通过 MQ、Redis Pub/Sub 或版本号广播失效事件。

### 3.8 Caffeine 为什么能明显提高容量

Redis 仍然需要：网络调用、Lettuce、连接模型、Redis 服务端处理、JSON 反序列化。

Caffeine 命中只需要 JVM 内存查找。因此 100 个已预热热点 ID 的正式测试中，所有成功请求均为：

```text
caffeineHit = requests
caffeineMiss = 0
redisQuery = 0
dbLoad = 0
```

全缓存容量提高，核心来源是绕过了跨进程访问，而不是 Bloom 本身把正常请求变快。

### 3.9 本地缓存不能忽略的边界

1. JVM 重启后 Caffeine 和 Bloom 都会丢失。
2. 当前 `DataSeeder` 会在启动时把 `tb_shop` 补到 10000 条，属于压测辅助逻辑，不应原样进入生产。
3. Caffeine 按实体类型分片，但没有跨实例一致性广播。
4. Shop 完成 Bloom 全量预热，Blog 当前没有，因此两者的 Bloom 能力不同。
5. `ShopType` 还有独立的简单 Redis 缓存链路，不具备相同的 TTL、统一驱逐和可观测能力。

---

## 四、Redis 在项目中的完整用途

| 数据结构/能力 | 项目用途 | 需要会解释的点 |
|---|---|---|
| String + TTL | 验证码、Token、空值缓存 | 自动过期、续期、缓存穿透 |
| String 逻辑过期封装 | 商铺/博客缓存 | 旧值返回 + 异步刷新 |
| `SET NX EX` | 缓存刷新锁 | 原子加锁、异常 TTL 兜底 |
| Lua | 安全解锁；秒杀资格和库存 | 多命令原子执行 |
| INCR | 秒杀订单 ID 低 32 位 | 单线程原子递增 |
| ZSet | 点赞顺序、关注、Feed | score 保存时间，支持排序和滚动分页 |
| Bitmap | 月度签到 | 每天一位，空间小 |
| GEO | 商铺距离接口 | 地理位置查询能力，目前不是压测主线 |
| Set | 秒杀已购用户 | 一人一单判断 |

### 4.1 Token 登录链路

```text
登录成功
  → 生成 UUID Token
  → Redis: login:token:{token} = UserDTO，TTL 3600 秒

后续请求
  → RefreshTokenInterceptor 从 authorization 头取 token
  → Redis 查 UserDTO
  → 放进 UserHolder(ThreadLocal)
  → 刷新 TTL
  → LoginInterceptor 对受保护接口做最终认证判断
  → 请求结束清理 ThreadLocal
```

为什么拆成两个拦截器？刷新拦截器拦所有请求但永远放行，负责尽可能恢复身份；登录拦截器只保护需要认证的接口，职责更清楚。

### 4.2 签到 Bitmap

每个用户每个月一个 key：

```text
sign:{userId}:{yyyyMM}
```

某天签到就把对应 offset 设为 1。Bitmap 比“每天一行签到记录”节省空间。

但当前连续签到计算从高位向低位遍历，和常见的“从今天对应的最低位开始连续右移”写法不一致，需要补单元测试确认；面试中不要声称该算法已经被充分验证。

---

## 五、秒杀链路

### 5.1 请求进入 Lua 前还做了什么

当前 `seckillVoucher()` 会先通过 MyBatis-Plus `getById(voucherId)` 查询 MySQL，判断优惠券是否存在以及活动是否开始、结束，然后才执行 Redis Lua。因此当前入口并不是“全程只访问 Redis”：即使 Lua 能扛住库存竞争，每个请求仍有一次活动信息查库，极端流量下 MySQL 可能先成为瓶颈。

生产化可以把活动起止时间和状态预热到 Redis，并由 Lua 一并校验，或者为活动元数据增加可靠缓存；改造后仍要处理活动变更时的缓存一致性。

### 5.2 Lua 为什么能防并发超卖

Lua 在 Redis 单线程执行环境中一次完成：

```text
GET 库存
  → 库存不足返回 1
SISMEMBER 已购用户集合
  → 已购买返回 2
DECR 库存
SADD 用户
  → 返回 0
```

如果这些命令分开执行，两个请求可能同时看到库存为 1，然后都扣减。Lua 将判断和修改放在一个原子脚本中，避免 Redis 侧超卖，并实现一人一单。

### 5.3 为什么使用 RocketMQ

Redis Lua 已经完成资格判断，用户不必同步等待数据库写订单。生产者发送订单消息，消费者异步落库，可以缩短请求链路并削峰。

当前发送使用 `syncSend`，它仍会等待 Broker 确认，优点是能知道发送是否成功，代价是请求链路还包含一次 MQ 往返。

### 5.4 订单 ID 怎么生成

ID 由两部分组成：

```text
高 32 位：相对 2023-01-01 的秒级时间差
低 32 位：Redis INCR 当日序列
```

这样比数据库自增更适合分布式场景，按时间大致有序，并通过“日期 + voucherId”拆分自增 key。

### 5.5 当前秒杀链路的关键未完成项

这是面试时必须诚实说明的地方：

1. 秒杀入口在执行 Lua 前仍会查询 MySQL 活动记录；活动元数据尚未缓存，入口没有完全与 DB 隔离。
2. 当前消费者只调用 `voucherOrderService.save(voucherOrder)`，没有找到同步扣减 MySQL `tb_seckill_voucher.stock` 的逻辑。
3. 当前建表 SQL 中没有找到 `(user_id, voucher_id)` 联合唯一索引。
4. 消费者没有显式按业务键做幂等；MQ 重试可能重复执行保存，主键 `orderId` 能阻止同一消息重复插入，但异常处理和幂等语义没有完整设计。
5. Lua 成功后如果 MQ 最终发送失败，Redis 库存和已购集合没有补偿。
6. 已有秒杀压测没有完成 Redis、MQ、MySQL 最终库存和订单数的完整对账。

因此可以说“Redis 侧原子资格判断和异步消息链路已实现”，不能说“端到端无超卖、无少卖、消息绝不丢失已经验证”。

如果继续完善，优先顺序是：

```text
数据库联合唯一索引
  → 消费事务中条件扣减 DB 库存并插订单
  → 消费幂等
  → MQ 失败补偿/事务消息
  → Redis、MQ、DB 端到端对账压测
```

---

## 六、令牌桶限流

### 6.1 算法怎么工作

本地桶容量为：

```text
capacity = permitsPerSecond × burstSeconds
```

每次请求到来时按距离上次补充的时间计算新增令牌，再尝试消费 1 个。`tryAcquire()` 使用 `synchronized`，保证单 JVM 内对 `storedTokens` 和 `lastRefillNanos` 的修改是串行的。

没有令牌时不等待，拦截器直接返回：

```http
HTTP/1.1 429 Too Many Requests
Retry-After: 1
```

### 6.2 为什么限流不是“提高 QPS”

限流是在系统安全容量附近主动拒绝超量流量。它会减少进入业务链路的 200 数量，所以不能说“限流提高了原始吞吐”。正确表述是：

> 用可预测的 429 换取被接纳请求的尾延迟、线程池稳定和过载后的恢复速度。

### 6.3 当前实现的边界

1. 这是单 JVM 本地桶，多实例各自有独立额度，不是全局限流。
2. 拦截器位于 Spring MVC 内部，请求已经经过网络和 Tomcat，无法消除入口前排队。
3. 生产应把第一层限流前移到 Nginx/API Gateway；应用内限流可作为第二层保护。
4. 当前只保护配置的 `/shop/**` 路径，不是全站统一策略。

---

## 七、可信压测结论

### 7.1 先理解测试规则

正式容量测试使用 k6 `constant-arrival-rate`，即固定“每秒计划发出多少请求”，而不是固定并发连接数。

联合 SLO：

```text
目标 RPS 达成率 ≥ 98%
P99 ≤ 100ms
非预期错误率 ≤ 0.1%
每个档位三轮中至少两轮通过
```

为什么不能只看 QPS？因为系统可能“看起来吞吐很高”，但大量请求已经排队几百毫秒。容量拐点通常先表现为 P99、P99.9 和 dropped 恶化，而不是立刻返回 500。

### 7.2 四组容量结论

| 模式 | 最后通过档位 | 首次失败档位 | 结论性质 |
|---|---:|---:|---|
| 纯 DB | 3000 RPS | 3200 RPS | 三轮正式容量结论 |
| Redis-only，共享连接 | 1400 RPS | 1600 RPS | 三轮正式容量结论 |
| Redis-only，20 连接池 | 2400 RPS | 2800 RPS | 三轮正式容量结论 |
| 全缓存 | 5500 RPS | 6000 RPS | 三轮正式容量结论 |

### 7.3 全缓存相对纯 DB

最后通过档位从 3000 提升到 5500 RPS：

```text
(5500 - 3000) / 3000 = 83.3%
```

相同 3000 RPS、60 秒、三轮中位数：

| 指标 | 纯 DB | 全缓存 | 变化 |
|---|---:|---:|---:|
| 实际 QPS | 2998.067 | 3000.017 | 基本一致 |
| P50 | 1.696ms | 0.945ms | -44.3% |
| P90 | 2.287ms | 1.954ms | -14.6% |
| P99 | 65.190ms | 23.318ms | -64.2% |
| P99.9 | 246.482ms | 134.816ms | -45.3% |
| dropped | 117 | 0 | -100% |
| DB load | 179884 | 0 | -100% |

这组数据同时证明：相同流量下典型延迟、尾延迟、计划吞吐达成和 DB 隔离都有改善。

不能夸大：全缓存 P99.9 仍有 134.816ms，说明 Windows/WSL/Docker 或宿主调度带来的极端暂停没有完全消失。

### 7.4 为什么 Redis-only 反而低于纯 DB

这是最容易被面试官追问的地方。

先说事实：完整 JIT 下，池化 Redis-only 拐点 2400～2800 RPS，纯 DB 是 3000～3200 RPS。

原因不是“Redis 没用”，而是这个微基准的特殊条件：

1. 只查询很小的热点集合，MySQL 索引和数据页已经进入内存。
2. Redis 位于 Windows、WSL、Docker 的跨进程链路。
3. Redis 还要经历 Lettuce 调用、网络往返和 JSON 反序列化。
4. MySQL 热页单点查询在这台机器上非常便宜。

Redis 已验证的价值是把 DB 回源压到极低，并提供跨实例共享缓存；Caffeine 再省掉 Redis 网络往返，才把容量推到 5500 RPS。

### 7.5 Lettuce 共享连接为什么是关键发现

最初虽然配置了 `max-active=20`，但 Spring Data Redis 默认 `shareNativeConnection=true`，普通 GET 仍走共享 native connection，并不等于每次都从池中借连接。

同为 1600 RPS 的三轮中位数：

| 指标 | 共享连接 | 20 连接池 | 变化 |
|---|---:|---:|---:|
| P99 | 159.47ms | 40.03ms | -74.9% |
| P99.9 | 349.88ms | 376.16ms | +7.5% |
| dropped | 283 | 35 | -87.6% |

池化显著改善 P99 和稳定容量，但 P99.9 没有改善。因此正确结论是“共享连接通道是主要排队点之一”，不能说“所有分位全面改善”。

### 7.6 限流开关 A/B

负载依次为：

```text
2500 → 4500 → 7500 → 10000 → 2500 RPS
```

开启组使用 5000/s、1 秒突发容量的本地令牌桶。

| 场景 | 不限流 | 限流 | 变化 |
|---|---:|---:|---:|
| 7500 RPS，200 请求 P99 | 222.108ms | 69.211ms | -68.8% |
| 7500 RPS，200 请求 P99.9 | 1779.078ms | 138.135ms | -92.2% |
| 全程 dropped | 6725 | 2806 | -58.3% |
| 恢复段 P99 | 67.100ms | 4.655ms | -93.1% |
| 意外响应 | 187 次超时 | 0 | 完全消除 |

限流组在 7500 RPS 将 65,581 个超量请求变成 429；在 10000 RPS 返回 142,652 个 429。所有放行成功请求仍是 Caffeine 命中，Redis 和 DB 回源为 0。

这是一轮连续过载 A/B 演示，不是三轮容量中位数。主容量结论仍应引用 3000、2400、5500 等正式矩阵。

### 7.7 为什么 k6 的 `http_req_failed` 不能直接用

k6 默认把 HTTP 429 也记为 failed response。限流组如果有大量正常 429，内置失败率会显得很高。

因此脚本自定义：

- `accepted_requests`：HTTP 200。
- `rejected_requests`：HTTP 429。
- `unexpected_responses`：既不是 200 也不是 429。
- `accepted_latency` 和 `rejected_latency`：分别统计两类延迟。

这避免快速 429 把总体 P99“冲漂亮”，也避免把设计内拒绝误报为系统异常。

---

## 八、压测过程中的问题与修复

| 原问题 | 修复 | 学到什么 |
|---|---|---|
| IntelliJ 带 `-XX:TieredStopAtLevel=1` | 增加 JVM 门禁，完整 JIT 重测 | 启动参数会改变容量结论 |
| 配了 Lettuce pool 但 GET 仍共享连接 | 显式 A/B `shareNativeConnection` | “配置存在”不等于“热路径生效” |
| Redisson RLock 跨线程释放 | token 锁 + Lua 比较删除 | 锁有所有权和生命周期 |
| 热点击穿脚本随机 10000 个 key | 新增固定单热点脚本 | 冷缓存不等于热点击穿 |
| wrk 随机种子重复 | 每线程独立种子 | 压测客户端也会制造假象 |
| Docker Desktop 中途关闭 | 作废受污染结果并重测 | 基础设施中断的数据不能保留 |
| 只看 P99 | 增加 P99.9、dropped、错误、回源和恢复 | 性能评价必须是矩阵 |
| 429 混入失败率和总体延迟 | 自定义 accepted/rejected 指标 | 限流实验必须分流统计 |

面试价值不只在最终数字，而在于你能说明如何发现错误实验、作废数据、控制变量并重新验证。

---

## 九、当前真实缺陷和生产化边界

### 9.1 高优先级

1. 秒杀消费者没有完成 MySQL 库存扣减、业务幂等和端到端一致性闭环。
2. `application.yaml` 存在默认 MySQL/Redis 密码，生产必须使用环境变量或密钥服务，且不能把真实密码提交仓库。
3. 验证码接口直接返回验证码，只适合演示；生产应接短信服务并永不把验证码放在响应中。
4. `LOGIN_CODE_TTL=2` 传给以“秒”为单位的 `RedisUtils.set()`，当前实际 TTL 是 2 秒，需要统一单位或改为 120 秒。
5. `/stats/**` 能重置统计和清缓存，没有鉴权，只能在隔离压测环境开放。

### 9.2 中优先级

1. 多实例 Caffeine/Bloom 缺少失效广播和统一重建机制。
2. `DataSeeder` 启动时自动向业务表造数，必须改为 benchmark profile 或独立脚本。
3. 缓存核心和秒杀闭环缺少系统性的自动化测试；当前 `utils` 测试主要覆盖 Bloom 和令牌桶。
4. 签到连续天数算法需要补边界测试。
5. ShopType 的独立 Redis 缓存没有纳入统一编排。
6. Spring Boot 2.4.13、MySQL Connector/J 5.1.47 等版本较旧，面试中可说明这是历史项目，生产升级需要单独做兼容性测试。

### 9.3 Nginx 能不能当亮点

当前仓库没有可核验的 Nginx/OpenResty 缓存配置，因此不能说已经实现“Nginx + Caffeine + Redis”三级缓存。

可以说：生产方案会把第一层限流前移到网关；但如果没有配置和 A/B 证据，不要把 Nginx 缓存写成已完成成果。

---

## 十、核心设计决策

### 10.1 为什么要有 CacheOrchestrator

如果每个 Service 都手写 Bloom、Caffeine、Redis、锁和回填，逻辑容易不一致，也很难做独立开关和压测对照。

编排器把缓存策略集中起来，Service 只提供实体类型、key 和 DB loader。代价是编排器需要足够通用，还要防止变成职责过多的“万能类”。

### 10.2 为什么 Redis 逻辑过期还需要 Caffeine TTL

Redis 逻辑过期负责共享缓存的新鲜度和异步重建；Caffeine TTL 防止本机近缓存永久保存旧值。两层 TTL 解决的是不同问题。

### 10.3 为什么更新后删除缓存，而不是更新缓存

更新多个缓存副本容易出现部分成功、部分失败。先写 DB 再删缓存更简单；下一次读取自然回填。它提供最终一致性，而不是强一致性。

### 10.4 为什么容量拐点用固定 RPS，而不是只扫并发数

固定并发时，请求变慢会自动减少发送速率，无法区分“系统扛住了”还是“客户端发不动了”。固定到达率能明确要求每秒计划到达多少请求，更适合定位容量拐点。

### 10.5 为什么最后通过档位不是“最大 QPS”

因为通过条件同时约束达成率、P99 和错误率。6000 RPS 虽然实际 QPS 仍接近目标，但只有 1/3 轮满足 P99，所以判为失败。这比选择一轮最好成绩更可信。

---

## 十一、面试项目介绍

### 11.1 30 秒版本

“这是一个本地生活点评和优惠券秒杀项目。我重点改造了商铺热点读链路，把缓存统一编排为 Bloom、Caffeine、Redis 逻辑过期和 MySQL，并加入 token 锁、Lua 安全释放、空值缓存和业务埋点。通过 k6 三轮固定到达率测试，纯 DB 稳定档位是 3000 RPS，全缓存是 5500 RPS，容量提高约 83.3%。我还通过 A/B 定位了 Lettuce 默认共享连接问题，并用令牌桶验证了持续过载后的恢复保护。”

### 11.2 60 秒版本

“这是一个类似大众点评的 Spring Boot 项目，包含登录、商铺、博客、点赞、关注、Feed、签到和优惠券秒杀。我做深的是高并发读和秒杀链路。商铺详情先经过已完成预热的本地 Bloom，再查 Caffeine；本地未命中才查 Redis。Redis 使用逻辑过期，过期请求先返回旧值，只有拿到 token 锁的线程异步刷新；完全 miss 时通过 double-check 和有界退避合并回源，不存在数据使用空值缓存。更新则先写 MySQL，再删除 Caffeine 和 Redis。完整 JIT 的三轮压测中，纯 DB 拐点为 3000 到 3200 RPS，全缓存为 5500 到 6000 RPS；相同 3000 RPS 下 P99 从 65.2ms 降到 23.3ms。Redis-only 曾低于纯 DB，我定位到普通 GET 默认走 Lettuce 共享连接，改为真正池化后，1600 RPS 的 P99 从 159.5ms 降到 40.0ms。最后用 5000/s 令牌桶做过载 A/B，7500 RPS 下被接纳请求 P99 从 222ms 降到 69ms，过载后恢复阶段也消除了 187 次连接超时。”

### 11.3 3 分钟展开顺序

1. 20 秒：项目业务和技术栈。
2. 60 秒：Bloom → Caffeine → Redis → DB 查询链。
3. 30 秒：逻辑过期、token 锁和安全解锁。
4. 30 秒：压测方法和容量数字。
5. 20 秒：Lettuce 连接模型排查。
6. 20 秒：限流 A/B。
7. 最后主动说边界：多实例一致性、网关限流、秒杀 DB 闭环仍需完善。

---

## 十二、面试追问精选

### Q1：为什么本地缓存放在 Redis 前面？

**可口述回答：**

本地缓存命中不需要网络往返，适合少量高频热点；Redis 作为所有实例共享的二级缓存，解决共享和容量问题。代价是本地缓存多实例一致性更复杂，所以当前只提供 TTL 和本机驱逐，生产还要做失效广播。

**追问：Caffeine 会不会把 Redis 架空？**

热点命中时会绕过 Redis，这是设计目的；Redis 仍负责重启后的共享兜底、跨实例数据、逻辑过期和缓存重建。

### Q2：Bloom 为什么放在 Caffeine 前面？

它主要拦截恶意或随机不存在 ID，避免无效请求创建后续缓存访问。正常热点查询中它不是提速主力。只有全量预热完成后才能根据 Bloom 的否定结果拒绝，否则可能造成真实数据假阴性。

### Q3：Bloom 会误判吗？

会把“不存在”误判为“可能存在”，不会把已插入的数据判断为不存在。误判请求继续到 Redis/DB，再由空值缓存保护。真正危险的是 Bloom 没有全量构建，所以代码增加 ready 门禁，未就绪时直接放行。

### Q4：逻辑过期和互斥锁有什么区别？

逻辑过期用于缓存已有旧值的场景，请求立即返回旧值，锁赢家异步刷新；互斥回源用于 key 完全不存在的场景，请求需要等待锁赢家把数据写回。两者都防击穿，但用户等待策略不同。

### Q5：为什么不能用 Redisson RLock 跨线程解锁？

RLock 有线程所有权。请求线程拿锁、异步刷新线程释放，所有者不是同一线程。当前使用随机 token 的 Redis 锁，Lua 只比较 token，不依赖 Java 线程身份，因此适合跨线程刷新。

### Q6：锁过期后任务还没执行完怎么办？

固定 TTL 只是故障兜底，长任务可能出现锁提前释放并触发重复刷新。当前缓存刷新预计短于 60 秒，但生产应监控刷新耗时，并考虑看门狗、任务超时或按业务设置合理 TTL。Lua 只能防误删，不能防锁提前过期。

### Q7：为什么 Redis-only 比纯 DB 慢？

这个实验只读很小的热点集，MySQL 热页和索引已在内存；Redis 要跨 Windows、WSL、Docker，并经过 Lettuce 和 JSON 解析。它不能代表所有生产环境。Redis 的价值是隔离 DB 和提供共享缓存；本地 Caffeine 再省掉 Redis 往返后，才体现出明显容量提升。

### Q8：Lettuce 连接池为什么配置了却没生效？

Spring Data Redis 默认共享 native connection。配置 pool 只说明池存在，不代表普通 GET 一定借还池连接。通过 `shareNativeConnection=false` 的单变量 A/B，才让普通命令真正走池，并观察到 P99 和容量拐点改善。

### Q9：你怎么定义容量拐点？

不是选一轮最高 QPS，而是提前定义联合 SLO，固定 RPS 每档跑三轮，至少两轮满足达成率、P99 和错误率才通过。最后通过档位与首次失败档位之间就是当前口径下的拐点区间。

### Q10：为什么还要看 P99.9？

P99 会漏掉最慢的千分之一请求。连接池 A/B 中 P99 明显改善，但 P99.9 反而略差；如果只看 P99，就会错误宣称全面提升。

### Q11：限流为什么能减少 dropped？

不限流时大量请求进入网络、Tomcat 和业务线程，客户端需要越来越多 VU 才能维持到达率，最终发不出计划请求。限流把超量请求快速变成 429，缩短一部分请求占用时间，因此压测端 dropped 和过载后的积压减少。

### Q12：为什么限流后 10000 RPS 的 P99 仍然高？

限流器在 Spring MVC 拦截器中，请求到达它之前已经经过网络和 Tomcat 队列。它保护业务逻辑和缓存链路，但保护不了入口前排队。生产上要把第一层限流前移到 Nginx 或 API Gateway。

### Q13：Lua 一定能保证秒杀无超卖吗？

Lua 能保证 Redis 侧库存检查、扣减和一人一单原子执行，但端到端还包括 MQ 和 MySQL。当前消费者没有完成 DB 库存扣减与业务幂等，因此只能说 Redis 侧原子控制已实现，不能说端到端一致性已经验证。

### Q14：缓存一致性怎么保证？

当前是先写 DB 再删 Caffeine 和 Redis，属于最终一致性。单实例可以较快收敛，多实例还要增加本地缓存失效广播。涉及余额或库存等强一致数据时，不应直接复用这套旧值返回策略。

### Q15：如果重新做一次，你先改什么？

第一，补完秒杀数据库库存、唯一索引、消费幂等和补偿；第二，把 DataSeeder、StatsController 和压测开关放进 benchmark profile；第三，移除默认密码和验证码回显；第四，增加缓存 miss、逻辑过期、单热点和 MQ 端到端自动化测试；第五，再做多实例缓存失效广播和网关限流。

---

## 十三、面试说法红线

### 可以说

- 我实现了 Bloom → Caffeine → Redis → MySQL 的可编排缓存链路。
- 完整 JIT 三轮测试中，纯 DB 最后通过 3000 RPS，全缓存最后通过 5500 RPS。
- 相同 3000 RPS 下，全缓存 P99 相对纯 DB 下降 64.2%。
- Lettuce 连接模型 A/B 中，1600 RPS 的 P99 从 159.47ms 降到 40.03ms。
- 5000/s 本地令牌桶改善了连续过载后的尾延迟和恢复能力。
- Redis Lua 实现了 Redis 侧库存和一人一单的原子判断。

### 不要说

- “Redis 在任何场景一定比 MySQL 快。”
- “P99、P99.9 和所有延迟全面下降。”
- “限流把系统容量从 5500 提高到了 10000 RPS。”
- “Nginx 是当前已经验证的缓存层。”
- “秒杀端到端已经证明绝不超卖、绝不丢消息。”
- “当前缓存是生产级强一致多实例方案。”

---

## 十四、数字速记卡

```text
纯 DB：3000 通过，3200 失败
Redis-only 共享：1400 通过，1600 失败
Redis-only 池化：2400 通过，2800 失败
全缓存：5500 通过，6000 失败

容量：3000 → 5500，+83.3%
同 3000 RPS P99：65.190ms → 23.318ms，-64.2%

Lettuce 同 1600 RPS P99：159.47ms → 40.03ms，-74.9%
但 P99.9：349.88ms → 376.16ms，没有改善

限流 7500 RPS P99：222.108ms → 69.211ms
恢复段 P99：67.100ms → 4.655ms
意外响应：187 → 0
```

---

## 十五、自测清单

如果下面问题能脱稿回答，这个项目基本可以去面试：

- [ ] 能在 60 秒内介绍项目，不从“这是黑马点评”开始背八股。
- [ ] 能画出 Bloom → Caffeine → Redis → DB。
- [ ] 能区分 Redis 未命中、逻辑过期和空值缓存。
- [ ] 能解释 token 锁为什么不会误删别人的锁。
- [ ] 能解释为什么 Redisson RLock 不能由异步线程释放。
- [ ] 能说明更新为什么先写 DB 再删缓存。
- [ ] 能解释本地缓存多实例一致性边界。
- [ ] 能解释 Redis-only 为什么低于纯 DB，而不是回避结果。
- [ ] 能说出 Lettuce 共享连接与连接池 A/B。
- [ ] 能说出容量拐点的联合 SLO 和三轮规则。
- [ ] 能区分 P99、P99.9、dropped、429 和 unexpected。
- [ ] 能说明限流保护恢复能力，不提高原始容量。
- [ ] 能说明 Lua 只保证 Redis 侧原子性，不等于端到端一致性。
- [ ] 能主动说出当前秒杀、鉴权配置和压测端点的不足。

---

## 十六、证据索引

| 结论 | 证据位置 |
|---|---|
| 项目通俗介绍与历史复盘 | `docs/面试项目通俗介绍与缓存压测复盘.md` |
| 压测评价规则 | `docs/缓存性能评价矩阵与限流实验执行计划.md` |
| 纯 DB 3000～3200 | `docs/benchmark-results/20260824-puredb-resolved-knee-jit-formal/README.md` |
| Redis-only 2400～2800 和连接模型 A/B | `docs/benchmark-results/20260824-redis-only-pooled20-2400-formal/README.md` |
| 全缓存 5500～6000 和同 3000 RPS A/B | `docs/benchmark-results/20260824-fullcache-knee-jit-formal/README.md` |
| 令牌桶连续过载 A/B | `docs/benchmark-results/20260824-fullcache-rate-limit-ab/README.md` |

本文中的正式容量数字只来自上述保存了原始 summary、运行时快照和测试门禁的报告。历史 wrk 数字用于解释实验演进，不再用于最终提升百分比。
