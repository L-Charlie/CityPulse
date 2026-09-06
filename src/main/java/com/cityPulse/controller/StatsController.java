package com.cityPulse.controller;

import com.cityPulse.dto.Result;
import com.cityPulse.config.CacheLayerProperties;
import com.cityPulse.utils.LocalCacheManager;
import com.cityPulse.utils.PressureTestStats;
import com.cityPulse.utils.RedisUtils;
import com.cityPulse.utils.TokenBucketRateLimiter;
import org.springframework.web.bind.annotation.*;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettucePoolingClientConfiguration;

import javax.annotation.Resource;
import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 压测统计端点 — 暴露缓存链路与秒杀各环节实时计数。
 * <p>
 * 压测前 POST /stats/reset 清零；压测后 GET /stats/snapshot 取最终报告；
 * 秒杀期间 GET /stats/seckill/{vid} 轮询实时库存与已购数。
 * </p>
 *
 * <p>不计入 LoginInterceptor 拦截路径，压测客户端可直接访问。</p>
 * opaul 未看
 */
@RestController
@RequestMapping("/stats")
public class StatsController {

    @Resource
    private PressureTestStats stats;

    @Resource
    private LocalCacheManager caffeine;

    @Resource(name = "cacheRefreshExecutor")
    private ThreadPoolExecutor cacheRefreshExecutor;

    @Resource
    private RedisUtils redisUtils;

    @Resource
    private TokenBucketRateLimiter rateLimiter;

    @Resource
    private CacheLayerProperties cacheLayerProperties;

    @Resource
    private RedisConnectionFactory redisConnectionFactory;

    /** 重置所有计数器（每轮压测前调用） */
    @PostMapping("/reset")
    public Result reset() {
        stats.reset();
        rateLimiter.reset();
        return Result.ok("计数器已清零");
    }

    /** 清空所有缓存：Caffeine + Redis（击穿验证前调用） */
    @PostMapping("/clear-cache")
    public Result clearCache() {
        caffeine.invalidateAll();
        redisUtils.deleteByPattern("cache:shop:*");
        redisUtils.deleteByPattern("cache:blog:*");
        return Result.ok("缓存已清空");
    }

    /** 只清 Caffeine，保留 Redis（过期雪崩测试用：Redis key 存在但逻辑过期） */
    @PostMapping("/clear-caffeine")
    public Result clearCaffeine() {
        caffeine.invalidateAll();
        return Result.ok("Caffeine 已清空，Redis 保留");
    }

    /** 全量快照：缓存链路 + Caffeine 命中率 + 线程池 + 秒杀计数 */
    @GetMapping("/snapshot")
    public Result snapshot() {
        Map<String, Object> m = new LinkedHashMap<>(stats.snapshot());
        m.put("caffeine", caffeine.aggregateStats());
        m.put("threadPool", threadPoolStats());
        m.put("cacheLayerConfig", cacheLayerConfig());
        m.put("redisConnection", redisConnectionConfig());
        m.put("benchmarkJvm", benchmarkJvmConfig());
        m.put("rateLimitConfig", rateLimiter.snapshot());
        return Result.ok(m);
    }

    /** 秒杀券实时状态：Redis 库存 + 已购 Set 大小 + 成功/失败计数 */
    @GetMapping("/seckill/{voucherId}")
    public Result seckill(@PathVariable Long voucherId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("voucherId", voucherId);
        m.put("redisStock", redisUtils.getSeckillStock(voucherId));
        m.put("orderedSetSize", redisUtils.getSeckillOrderedCount(voucherId));
        m.put("reservationSuccess", stats.reservationSuccess.get());
        m.put("seckillSoldOut", stats.seckillSoldOut.get());
        m.put("seckillDuplicate", stats.seckillDuplicate.get());
        m.put("mqSendOk", stats.mqSendOk.get());
        m.put("mqSendUncertain", stats.mqSendUncertain.get());
        m.put("reservationRollbackOk", stats.reservationRollbackOk.get());
        m.put("reservationRollbackFailed", stats.reservationRollbackFailed.get());
        m.put("orderPersisted", stats.orderPersisted.get());
        m.put("duplicateConsumed", stats.duplicateConsumed.get());
        m.put("orderPersistFailed", stats.orderPersistFailed.get());
        return Result.ok(m);
    }

    private Map<String, Object> threadPoolStats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("corePoolSize", cacheRefreshExecutor.getCorePoolSize());
        m.put("maxPoolSize", cacheRefreshExecutor.getMaximumPoolSize());
        m.put("activeCount", cacheRefreshExecutor.getActiveCount());
        m.put("queueSize", cacheRefreshExecutor.getQueue().size());
        m.put("completedTaskCount", cacheRefreshExecutor.getCompletedTaskCount());
        m.put("taskCount", cacheRefreshExecutor.getTaskCount());
        return m;
    }

    private Map<String, Object> cacheLayerConfig() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bloom", cacheLayerProperties.isBloom());
        m.put("caffeine", cacheLayerProperties.isCaffeine());
        m.put("redis", cacheLayerProperties.isRedis());
        return m;
    }

    private Map<String, Object> redisConnectionConfig() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("factory", redisConnectionFactory.getClass().getSimpleName());
        if (redisConnectionFactory instanceof LettuceConnectionFactory) {
            LettuceConnectionFactory factory = (LettuceConnectionFactory) redisConnectionFactory;
            m.put("shareNativeConnection", factory.getShareNativeConnection());
            m.put("poolConfigured",
                    factory.getClientConfiguration() instanceof LettucePoolingClientConfiguration);
            m.put("clientConfiguration",
                    factory.getClientConfiguration().getClass().getSimpleName());
            m.put("meaning", factory.getShareNativeConnection()
                    ? "普通 GET 复用共享 native connection；池参数不代表热路径使用多连接"
                    : "普通 GET 从 Lettuce 连接池借还连接；max-active/max-idle 对热路径生效");
        }
        return m;
    }

    private Map<String, Object> benchmarkJvmConfig() {
        Map<String, Object> m = new LinkedHashMap<>();
        String tieredStopAtLevel = ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(arg -> arg.startsWith("-XX:TieredStopAtLevel="))
                .map(arg -> arg.substring(arg.indexOf('=') + 1))
                .findFirst()
                .orElse("default");
        boolean launchOptimizationDetected = "1".equals(tieredStopAtLevel);
        m.put("tieredStopAtLevel", tieredStopAtLevel);
        m.put("intellijLaunchOptimizationDetected", launchOptimizationDetected);
        m.put("suitableForCapacityTest", !launchOptimizationDetected);
        m.put("meaning", launchOptimizationDetected
                ? "检测到 IntelliJ 开发启动优化（仅 C1 一级编译），禁止用于正式容量结论"
                : "未检测到 TieredStopAtLevel=1，可进入容量测试");
        return m;
    }
}
