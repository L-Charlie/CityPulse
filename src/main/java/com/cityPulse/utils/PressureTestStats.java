package com.cityPulse.utils;

import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 压测统计组件 — AtomicLong 计数器，记录缓存链路与秒杀各环节调用次数。
 * <p>
 * 埋点散布在 CacheOrchestrator / RedisUtils / SeckillVoucherServiceImpl，
 * 由 StatsController 暴露快照、StatsLoggerTask 定时打印、压测前 POST /stats/reset 清零。
 * </p>
 *
 * <p>计数器开销：AtomicLong.incrementAndGet 纳秒级，相对 Redis 往返可忽略。</p>
 */
@Component
public class PressureTestStats {

    /**
     * 阶段耗时埋点默认关闭，避免正式容量测试被额外的 nanoTime/原子计数影响。
     * 定位长尾时使用 --benchmark.phase-timing-enabled=true 显式开启。
     */
    @Value("${benchmark.phase-timing-enabled:false}")
    private boolean phaseTimingEnabled;

    private final LatencyHistogram redisGetLatency = new LatencyHistogram();
    private final LatencyHistogram redisEnvelopeParseLatency = new LatencyHistogram();
    private final LatencyHistogram redisEntityParseLatency = new LatencyHistogram();
    private final LatencyHistogram dbQueryLatency = new LatencyHistogram();

    // ==================== 缓存链路（Bloom → Caffeine → Redis → DB） ====================

    /** L1 Bloom 拦截次数（不存在的 ID 被 Bloom 拒绝） */
    public final AtomicLong bloomReject = new AtomicLong();
    /** L2 Caffeine 命中次数 */
    public final AtomicLong caffeineHit = new AtomicLong();
    /** L2 Caffeine 未命中次数（当前压测轮次，可与命中数直接计算轮次命中率） */
    public final AtomicLong caffeineMiss = new AtomicLong();
    /** L3 Redis 查询次数（进入 queryWithLogicalExpire） */
    public final AtomicLong redisQuery = new AtomicLong();
    /** Redis 缓存未命中次数（json == null，进入互斥写入） */
    public final AtomicLong cacheMiss = new AtomicLong();
    /** 空值缓存命中次数（json 为空字符串，直接返回 null） */
    public final AtomicLong nullCacheHit = new AtomicLong();
    /** 空值缓存写入次数（DB 返回 null，写物理 TTL 空值） */
    public final AtomicLong nullCacheWrite = new AtomicLong();
    /** 逻辑过期次数（缓存存在但 expireTime 已过） */
    public final AtomicLong logicalExpired = new AtomicLong();
    /** 异步刷新触发次数（获取锁成功并提交线程池） */
    public final AtomicLong asyncRefresh = new AtomicLong();
    /** 异步刷新 double-check 跳过次数（其他线程已完成刷新） */
    public final AtomicLong asyncRefreshSkipped = new AtomicLong();
    /** 异步刷新任务提交失败次数（失败时会立即释放 token 锁） */
    public final AtomicLong asyncRefreshSubmitFailed = new AtomicLong();
    /** 互斥锁首次获取成功次数 */
    public final AtomicLong lockAcquired = new AtomicLong();
    /** 互斥锁重试次数（自旋退避后重试） */
    public final AtomicLong lockRetry = new AtomicLong();
    /** 互斥锁重试耗尽次数（5 次后降级直查 DB） */
    public final AtomicLong lockExhausted = new AtomicLong();
    /** DB 查询次数（dbLoader.apply 被调用）—— 验证穿透/击穿 DB 零负载的最关键指标 */
    public final AtomicLong dbLoad = new AtomicLong();

    // ==================== 入口限流 ====================

    /** 令牌桶放行请求数（仅启用限流时计数）。 */
    public final AtomicLong rateLimitAllowed = new AtomicLong();
    /** 令牌桶拒绝请求数，对应 HTTP 429。 */
    public final AtomicLong rateLimitRejected = new AtomicLong();

    // ==================== 秒杀 ====================

    /** Redis 资格判断和名额预占成功（Lua 返回 0） */
    public final AtomicLong reservationSuccess = new AtomicLong();
    /** 库存不足（Lua 返回 1） */
    public final AtomicLong seckillSoldOut = new AtomicLong();
    /** 重复购买（Lua 返回 2） */
    public final AtomicLong seckillDuplicate = new AtomicLong();
    /** MQ 发送成功 */
    public final AtomicLong mqSendOk = new AtomicLong();
    /** 已调用 MQ，但发送结果不能确定 */
    public final AtomicLong mqSendUncertain = new AtomicLong();
    /** Redis 预占成功后，本地前置步骤失败并完成回滚 */
    public final AtomicLong reservationRollbackOk = new AtomicLong();
    /** Redis 预占回滚未完成，需要对账 */
    public final AtomicLong reservationRollbackFailed = new AtomicLong();
    /** 消费者首次成功创建数据库订单 */
    public final AtomicLong orderPersisted = new AtomicLong();
    /** 消费者识别并正常结束的重复消息 */
    public final AtomicLong duplicateConsumed = new AtomicLong();
    /** 数据库订单处理失败，异常会继续交给 MQ 重试 */
    public final AtomicLong orderPersistFailed = new AtomicLong();

    // ==================== 时间戳 ====================

    /** 压测开始时间（reset 时设置） */
    public volatile long startTimeMs = 0;

    // ==================== 操作 ====================

    /** 重置所有计数器（压测前调用） */
    public void reset() {
        bloomReject.set(0);
        caffeineHit.set(0);
        caffeineMiss.set(0);
        redisQuery.set(0);
        cacheMiss.set(0);
        nullCacheHit.set(0);
        nullCacheWrite.set(0);
        logicalExpired.set(0);
        asyncRefresh.set(0);
        asyncRefreshSkipped.set(0);
        asyncRefreshSubmitFailed.set(0);
        lockAcquired.set(0);
        lockRetry.set(0);
        lockExhausted.set(0);
        dbLoad.set(0);
        rateLimitAllowed.set(0);
        rateLimitRejected.set(0);
        reservationSuccess.set(0);
        seckillSoldOut.set(0);
        seckillDuplicate.set(0);
        mqSendOk.set(0);
        mqSendUncertain.set(0);
        reservationRollbackOk.set(0);
        reservationRollbackFailed.set(0);
        orderPersisted.set(0);
        duplicateConsumed.set(0);
        orderPersistFailed.set(0);
        redisGetLatency.reset();
        redisEnvelopeParseLatency.reset();
        redisEntityParseLatency.reset();
        dbQueryLatency.reset();
        startTimeMs = System.currentTimeMillis();
    }

    /** 生成快照（有序 Map，便于 JSON 序列化输出） */
    public Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        long elapsed = startTimeMs > 0 ? System.currentTimeMillis() - startTimeMs : 0;

        m.put("elapsed_ms", elapsed);

        // 缓存链路,这样存指针？
        Map<String, Object> cache = new LinkedHashMap<>();
        cache.put("bloomReject", bloomReject.get());
        cache.put("caffeineHit", caffeineHit.get());
        cache.put("caffeineMiss", caffeineMiss.get());
        cache.put("redisQuery", redisQuery.get());
        cache.put("cacheMiss", cacheMiss.get());
        cache.put("nullCacheHit", nullCacheHit.get());
        cache.put("nullCacheWrite", nullCacheWrite.get());
        cache.put("logicalExpired", logicalExpired.get());
        cache.put("asyncRefresh", asyncRefresh.get());
        cache.put("asyncRefreshSkipped", asyncRefreshSkipped.get());
        cache.put("asyncRefreshSubmitFailed", asyncRefreshSubmitFailed.get());
        cache.put("lockAcquired", lockAcquired.get());
        cache.put("lockRetry", lockRetry.get());
        cache.put("lockExhausted", lockExhausted.get());
        cache.put("dbLoad", dbLoad.get());
        m.put("cache", cache);

        Map<String, Object> phaseLatency = new LinkedHashMap<>();
        phaseLatency.put("enabled", phaseTimingEnabled);
        if (phaseTimingEnabled) {
            phaseLatency.put("redisGet", redisGetLatency.snapshot());
            phaseLatency.put("redisEnvelopeParse", redisEnvelopeParseLatency.snapshot());
            phaseLatency.put("redisEntityParse", redisEntityParseLatency.snapshot());
            phaseLatency.put("dbQuery", dbQueryLatency.snapshot());
        }
        m.put("phaseLatency", phaseLatency);

        Map<String, Object> rateLimit = new LinkedHashMap<>();
        rateLimit.put("allowed", rateLimitAllowed.get());
        rateLimit.put("rejected", rateLimitRejected.get());
        long rateLimitTotal = rateLimitAllowed.get() + rateLimitRejected.get();
        rateLimit.put("acceptRate", rateLimitTotal == 0 ? "1.0000" :
                String.format("%.4f", (double) rateLimitAllowed.get() / rateLimitTotal));
        m.put("rateLimit", rateLimit);

        // 秒杀
        Map<String, Object> seckill = new LinkedHashMap<>();
        seckill.put("reservationSuccess", reservationSuccess.get());
        seckill.put("soldOut", seckillSoldOut.get());
        seckill.put("duplicate", seckillDuplicate.get());
        seckill.put("mqSendOk", mqSendOk.get());
        seckill.put("mqSendUncertain", mqSendUncertain.get());
        seckill.put("reservationRollbackOk", reservationRollbackOk.get());
        seckill.put("reservationRollbackFailed", reservationRollbackFailed.get());
        seckill.put("orderPersisted", orderPersisted.get());
        seckill.put("duplicateConsumed", duplicateConsumed.get());
        seckill.put("orderPersistFailed", orderPersistFailed.get());
        m.put("seckill", seckill);

        return m;
    }

    public boolean isPhaseTimingEnabled() {
        return phaseTimingEnabled;
    }

    public void recordRedisGet(long elapsedNanos) {
        if (phaseTimingEnabled) redisGetLatency.record(elapsedNanos);
    }

    public void recordRedisEnvelopeParse(long elapsedNanos) {
        if (phaseTimingEnabled) redisEnvelopeParseLatency.record(elapsedNanos);
    }

    public void recordRedisEntityParse(long elapsedNanos) {
        if (phaseTimingEnabled) redisEntityParseLatency.record(elapsedNanos);
    }

    public void recordDbQuery(long elapsedNanos) {
        if (phaseTimingEnabled) dbQueryLatency.record(elapsedNanos);
    }

    /**
     * 无第三方依赖的固定桶直方图。分位数是桶上界近似值，适合定位哪个阶段产生长尾，
     * 不替代 k6 对端到端延迟的精确统计。
     */
    private static final class LatencyHistogram {
        private static final long[] UPPER_BOUNDS_US = {
                100, 250, 500, 1_000, 2_000, 5_000, 10_000,
                20_000, 50_000, 100_000, 250_000, 500_000, 1_000_000
        };

        private final AtomicLongArray buckets = new AtomicLongArray(UPPER_BOUNDS_US.length + 1);
        private final AtomicLong count = new AtomicLong();
        private final AtomicLong totalNanos = new AtomicLong();
        private final AtomicLong maxNanos = new AtomicLong();

        void record(long elapsedNanos) {
            long micros = Math.max(0, elapsedNanos / 1_000L);
            int bucket = Arrays.binarySearch(UPPER_BOUNDS_US, micros);
            if (bucket < 0) bucket = -bucket - 1;
            buckets.incrementAndGet(bucket);
            count.incrementAndGet();
            totalNanos.addAndGet(elapsedNanos);
            maxNanos.accumulateAndGet(elapsedNanos, Math::max);
        }

        void reset() {
            for (int i = 0; i < buckets.length(); i++) buckets.set(i, 0);
            count.set(0);
            totalNanos.set(0);
            maxNanos.set(0);
        }

        Map<String, Object> snapshot() {
            long n = count.get();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("count", n);
            result.put("avgMs", n == 0 ? 0.0 : nanosToMs(totalNanos.get() / n));
            result.put("p50UpperMs", percentileUpperMs(n, 0.50));
            result.put("p90UpperMs", percentileUpperMs(n, 0.90));
            result.put("p99UpperMs", percentileUpperMs(n, 0.99));
            result.put("p999UpperMs", percentileUpperMs(n, 0.999));
            result.put("maxMs", nanosToMs(maxNanos.get()));
            result.put("percentilesAreBucketUpperBounds", true);
            return result;
        }

        private double percentileUpperMs(long n, double percentile) {
            if (n == 0) return 0.0;
            long target = (long) Math.ceil(n * percentile);
            long cumulative = 0;
            for (int i = 0; i < buckets.length(); i++) {
                cumulative += buckets.get(i);
                if (cumulative >= target) {
                    return i < UPPER_BOUNDS_US.length
                            ? UPPER_BOUNDS_US[i] / 1_000.0
                            : nanosToMs(maxNanos.get());
                }
            }
            return nanosToMs(maxNanos.get());
        }

        private static double nanosToMs(long nanos) {
            return nanos / 1_000_000.0;
        }
    }
}
