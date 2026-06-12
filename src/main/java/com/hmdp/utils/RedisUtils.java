package com.hmdp.utils;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.hmdp.utils.RedisConstants.*;

/**
 * Redis 缓存工具 — 逻辑过期 + 互斥防击穿
 * <p>
 * 只负责 Redis 层面的读写与锁控制，不耦合任何 DAO/Mapper。
 * DB 查询通过 {@link Function} 回调交给调用方注入，保持工具类的通用性。
 * </p>
 *
 * @author Opauls
 */
@Slf4j
@Component
public class RedisUtils {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /** 异步刷新缓存线程池（守护线程） */
    /** todo 线程池升级 */
    private static final ExecutorService REFRESH_EXECUTOR = Executors.newFixedThreadPool(2, new ThreadFactory() {
        private int count = 0;

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "cache-refresh-" + (++count));
            t.setDaemon(true);
            return t;
        }
    });

    // ==================== 基础读写 ====================

    /** 写入（带物理 TTL），用于简单缓存 */
    public void set(String key, Object value, long ttlSeconds) {
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(value), ttlSeconds, TimeUnit.SECONDS);
    }

    /** 写入（带逻辑过期），value 会被包裹进 RedisData */
    public void setWithLogicalExpire(String key, Object value, long ttlMinutes) {
        RedisData data = new RedisData();
        data.setData(value);
        data.setExpireTime(LocalDateTime.now().plusMinutes(ttlMinutes));
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(data));
    }

    /** 读取原始 JSON */
    public String getRaw(String key) {
        return stringRedisTemplate.opsForValue().get(key);
    }

    /** 删除 key */
    public void delete(String key) {
        stringRedisTemplate.delete(key);
    }

    /** 反序列化 JSON → RedisData */
    public RedisData parseRedisData(String json) {
        if (json == null) {
            return null;
        }
        return JSONUtil.toBean(json, RedisData.class);
    }

    /** 从 RedisData.data（Object → JSONObject）取出并转为目标类型 */
    @SuppressWarnings("unchecked")
    public <T> T extractData(RedisData cache, Class<T> clazz) {
        Object raw = cache.getData();
        if (raw == null) {
            return null;
        }
        if (clazz.isInstance(raw)) {
            return (T) raw;
        }
        if (raw instanceof JSONObject) {
            return JSONUtil.toBean((JSONObject) raw, clazz);
        }
        return null;
    }

    /** 检查是否逻辑过期 */
    public boolean isExpired(RedisData cache) {
        return cache.getExpireTime().isBefore(LocalDateTime.now());
    }

    // ==================== 分布式锁 ====================

    /** SETNX + TTL */
    public boolean tryAcquireLock(String lockKey) {
        return Boolean.TRUE.equals(
                stringRedisTemplate.opsForValue()
                        .setIfAbsent(lockKey, "1", LOCK_SHOP_TTL, TimeUnit.SECONDS));
    }

    public void releaseLock(String lockKey) {
        stringRedisTemplate.delete(lockKey);
    }

    // ==================== 互斥自旋退避 ====================

    private static final int MAX_RETRY = 5;
    private static final long BASE_BACKOFF_MS = 20;

    // ==================== 核心：逻辑过期 + 互斥防击穿 ====================

    /**
     * 逻辑过期 + 互斥防击穿的通用缓存查询。
     *
     * @param cacheKey   Redis 缓存 key
     * @param lockKey    分布式锁 key
     * @param id         实体 ID（透传给 dbLoader）
     * @param clazz      实体类型
     * @param dbLoader   DB 查询回调（调用方注入：{@code id -> super.getById(id)}）
     * @param ttlMinutes 逻辑过期时长（分钟）
     * @param <T>        实体泛型
     */
    public <T> T queryWithLogicalExpire(
            String cacheKey, String lockKey, Long id, Class<T> clazz,
            Function<Long, T> dbLoader, long ttlMinutes) {

        String json = getRaw(cacheKey);

        // 1. 缓存完全不存在 → 互斥写入
        if (json == null) {
            log.info("=== [Redis] 缓存未命中 key={} ===", cacheKey);
            return queryWithMutex(cacheKey, lockKey, id, clazz, dbLoader, ttlMinutes);
        }

        // 2. 缓存存在 → 校验逻辑过期
        RedisData cache = parseRedisData(json);

        if (!isExpired(cache)) {
            return extractData(cache, clazz);
        }

        // 3. 逻辑过期 → 异步刷新，当前返回旧值
        log.info("=== [Redis] 逻辑过期 key={}，尝试异步刷新 ===", cacheKey);
        if (tryAcquireLock(lockKey)) {
            REFRESH_EXECUTOR.execute(() -> {
                try {
                    // double-check
                    String freshJson = getRaw(cacheKey);
                    if (freshJson != null) {
                        RedisData fresh = parseRedisData(freshJson);
                        if (!isExpired(fresh)) {
                            log.info("=== [Redis] 异步刷新已被其他线程完成 key={} ===", cacheKey);
                            return;
                        }
                    }
                    log.info("=== [Redis] 异步刷新执行 key={} ===", cacheKey);
                    T data = dbLoader.apply(id);
                    if (data != null) {
                        setWithLogicalExpire(cacheKey, data, ttlMinutes);
                    }
                } finally {
                    releaseLock(lockKey);
                }
            });
        }
        return extractData(cache, clazz);
    }

    // ==================== 互斥写入（缓存 miss 场景） ====================

    private <T> T queryWithMutex(
            String cacheKey, String lockKey, Long id, Class<T> clazz,
            Function<Long, T> dbLoader, long ttlMinutes) {

        long backoff = BASE_BACKOFF_MS;

        for (int retry = 0; retry < MAX_RETRY; retry++) {
            if (tryAcquireLock(lockKey)) {
                try {
                    // double-check
                    String json = getRaw(cacheKey);
                    if (json != null) {
                        return extractData(parseRedisData(json), clazz);
                    }
                    T data = dbLoader.apply(id);
                    if (data != null) {
                        setWithLogicalExpire(cacheKey, data, ttlMinutes);
                    }
                    return data;
                } finally {
                    releaseLock(lockKey);
                }
            }
            // 指数退避 + 随机抖动：20±→40±→80±→160±→320± ms
            try {
                long jitter = ThreadLocalRandom.current().nextLong(1, 6);
                Thread.sleep(backoff + jitter);
                backoff <<= 1;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        // 重试耗尽 → 降级直查 DB（牺牲一次防击穿保护，好过永远不返回）
        log.warn("=== [Redis] 获取锁重试耗尽 key={}，降级直查 DB ===", lockKey);
        T data = dbLoader.apply(id);
        if (data != null) {
            setWithLogicalExpire(cacheKey, data, ttlMinutes);
        }
        return data;
    }
}
