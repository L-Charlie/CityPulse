package com.cityPulse.utils;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.cityPulse.entity.SeckillVoucher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.BitFieldSubCommands;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Function;

import static cn.hutool.core.util.RandomUtil.randomInt;
import static com.cityPulse.utils.RedisConstants.*;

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

    /** 异步刷新缓存线程池（I/O 密集型，Bean 注入，见 CacheThreadPoolConfig） */
    @Resource(name = "cacheRefreshExecutor")
    private ThreadPoolExecutor cacheRefreshExecutor;

    @Resource
    private PressureTestStats stats;

    // ==================== 基础读写 ====================

    /** 写入（带物理 TTL），ttlSeconds <= 0 则不设过期 */
    public void set(String key, Object value, long ttlSeconds) {
        if (ttlSeconds > 0) {
            stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(value), ttlSeconds, TimeUnit.SECONDS);
        } else {
            stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(value));
        }
    }

    /** 写入（带逻辑过期），value 会被包裹进 RedisData */
    public void setWithLogicalExpire(String key, Object value, long ttlMinutes) {
        RedisData data = new RedisData();
        data.setData(value);
        data.setExpireTime(LocalDateTime.now().plusMinutes(ttlMinutes));
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(data));
    }

    /** 压测准备：保留缓存数据，只把逻辑过期时间移到过去。 */
    public boolean forceLogicalExpiration(String key) {
        String json = stringRedisTemplate.opsForValue().get(key);
        RedisData data = parseRedisData(json);
        if (data == null || data.getExpireTime() == null || data.getData() == null) {
            return false;
        }
        data.setExpireTime(LocalDateTime.now().minusSeconds(1));
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(data));
        return true;
    }

    /** 读取原始 JSON */
    public String getRaw(String key) {
        if (!stats.isPhaseTimingEnabled()) {
            return stringRedisTemplate.opsForValue().get(key);
        }
        long startedAt = System.nanoTime();
        try {
            return stringRedisTemplate.opsForValue().get(key);
        } finally {
            stats.recordRedisGet(System.nanoTime() - startedAt);
        }
    }

    /** 删除 key */
    public void delete(String key) {
        stringRedisTemplate.delete(key);
    }

    /** 按 pattern 批量删除（如 "cache:shop:*"） */
    public void deleteByPattern(String pattern) {
        Set<String> keys = stringRedisTemplate.keys(pattern);
        if (keys != null && !keys.isEmpty()) {
            stringRedisTemplate.delete(keys);
        }
    }

    /** 设置过期时间（秒），用于 token 续期等场景 */
    public void expire(String key, long ttlSeconds) {
        stringRedisTemplate.expire(key, ttlSeconds, TimeUnit.SECONDS);
    }

    /** 反序列化 JSON → RedisData */
    public RedisData parseRedisData(String json) {
        if (json == null) {
            return null;
        }
        if (!stats.isPhaseTimingEnabled()) {
            return JSONUtil.toBean(json, RedisData.class);
        }
        long startedAt = System.nanoTime();
        try {
            return JSONUtil.toBean(json, RedisData.class);
        } finally {
            stats.recordRedisEnvelopeParse(System.nanoTime() - startedAt);
        }
    }

    /** 从 RedisData.data（Object → JSONObject）取出并转为目标类型 */
    @SuppressWarnings("unchecked")
    public <T> T extractData(RedisData cache, Class<T> clazz) {
        if (!stats.isPhaseTimingEnabled()) {
            return extractDataUntimed(cache, clazz);
        }
        long startedAt = System.nanoTime();
        try {
            return extractDataUntimed(cache, clazz);
        } finally {
            stats.recordRedisEntityParse(System.nanoTime() - startedAt);
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T extractDataUntimed(RedisData cache, Class<T> clazz) {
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

    // ==================== 分布式缓存锁（token + TTL + Lua 安全释放） ====================

    private static final long CACHE_LOCK_TTL_SECONDS = 60L;
    private static final DefaultRedisScript<Long> RELEASE_CACHE_LOCK_SCRIPT;

    static {
        RELEASE_CACHE_LOCK_SCRIPT = new DefaultRedisScript<>();
        RELEASE_CACHE_LOCK_SCRIPT.setScriptText(
                "if redis.call('get', KEYS[1]) == ARGV[1] " +
                "then return redis.call('del', KEYS[1]) else return 0 end");
        RELEASE_CACHE_LOCK_SCRIPT.setResultType(Long.class);
    }

    /**
     * 尝试获取缓存锁（非阻塞）。返回随机 token，使获取锁和释放锁可以位于不同线程。
     * 固定 TTL 是异常兜底；释放时使用 Lua 比较 token，避免误删别人的锁。
     *
     * @param lockKey 锁的 Redis key
     * @return 获取成功时返回 owner token；失败返回 null
     */
    public String tryAcquireLock(String lockKey) {
        String token = UUID.randomUUID().toString();
        Boolean acquired = stringRedisTemplate.opsForValue()
                .setIfAbsent(lockKey, token, CACHE_LOCK_TTL_SECONDS, TimeUnit.SECONDS);
        return Boolean.TRUE.equals(acquired) ? token : null;
    }

    /**
     * 释放缓存锁。Lua 保证“比较 token + 删除”是一个原子操作。
     */
    public void releaseLock(String lockKey, String token) {
        stringRedisTemplate.execute(
                RELEASE_CACHE_LOCK_SCRIPT,
                Collections.singletonList(lockKey),
                token);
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
     * @param onResult   结果回调（可为 null），每个返回点 + 异步刷新处触发，用于回写 Caffeine 等上层缓存
     * @param <T>        实体泛型
     */
    public <T> T queryWithLogicalExpire(
            String cacheKey, String lockKey, Long id, Class<T> clazz,
            Function<Long, T> dbLoader, long ttlMinutes,
            BiConsumer<Long, T> onResult) {

        String json = getRaw(cacheKey);

        // 1. 空值缓存命中（物理 TTL 防穿透）→ 直接返回 null，不查 DB
        if (json != null && json.isEmpty()) {
            stats.nullCacheHit.incrementAndGet();
            if (onResult != null) onResult.accept(id, null);
            return null;
        }

        // 2. 缓存完全不存在 → 互斥写入
        if (json == null) {
            stats.cacheMiss.incrementAndGet();
            log.info("=== [Redis] 缓存未命中 key={} ===", cacheKey);
            return queryWithMutex(cacheKey, lockKey, id, clazz, dbLoader, ttlMinutes, onResult);
        }

        // 3. 缓存存在 → 校验逻辑过期
        RedisData cache = parseRedisData(json);

        if (!isExpired(cache)) {
            T data = extractData(cache, clazz);
            if (onResult != null) onResult.accept(id, data);
            return data;
        }

        // 3. 逻辑过期 → 异步刷新，当前返回旧值
        stats.logicalExpired.incrementAndGet();
        log.info("=== [Redis] 逻辑过期 key={}，尝试异步刷新 ===", cacheKey);
        String refreshLockToken = tryAcquireLock(lockKey);
        if (refreshLockToken != null) {
            stats.asyncRefresh.incrementAndGet();
            try {
                cacheRefreshExecutor.execute(() -> {
                    try {
                        // double-check：防止多线程重复刷新。空字符串 = 空值缓存，无需刷新。
                        String freshJson = getRaw(cacheKey);
                        if (freshJson != null && !freshJson.isEmpty()) {
                            RedisData fresh = parseRedisData(freshJson);
                            if (!isExpired(fresh)) {
                                stats.asyncRefreshSkipped.incrementAndGet();
                                log.info("=== [Redis] 异步刷新已被其他线程完成 key={} ===", cacheKey);
                                return;
                            }
                        }
                        log.info("=== [Redis] 异步刷新执行 key={} ===", cacheKey);
                        stats.dbLoad.incrementAndGet();
                        T data = dbLoader.apply(id);

                        if (data != null) {
                            setWithLogicalExpire(cacheKey, data, ttlMinutes + randomInt(10));
                            // 回写上层缓存
                            if (onResult != null) onResult.accept(id, data);
                        } else {
                            stats.nullCacheWrite.incrementAndGet();
                            set(cacheKey, "", CACHE_NULL_TTL * 60);
                        }
                    } catch (RuntimeException e) {
                        log.error("=== [Redis] 异步刷新失败 key={} ===", cacheKey, e);
                    } finally {
                        releaseLock(lockKey, refreshLockToken);
                    }
                });
            } catch (RejectedExecutionException e) {
                stats.asyncRefreshSubmitFailed.incrementAndGet();
                releaseLock(lockKey, refreshLockToken);
                log.warn("=== [Redis] 异步刷新任务被拒绝，已释放锁 key={} ===", cacheKey);
            }
        }
        T oldData = extractData(cache, clazz);
        if (onResult != null) onResult.accept(id, oldData);
        return oldData;
    }

    // ==================== 互斥写入（缓存 miss 场景） ====================

    private <T> T queryWithMutex(
            String cacheKey, String lockKey, Long id, Class<T> clazz,
            Function<Long, T> dbLoader, long ttlMinutes,
            BiConsumer<Long, T> onResult) {

        long backoff = BASE_BACKOFF_MS;

        for (int retry = 0; retry < MAX_RETRY; retry++) {
            String lockToken = tryAcquireLock(lockKey);
            if (lockToken != null) {
                stats.lockAcquired.incrementAndGet();
                try {
                    // double-check：从缓存 miss 到获取锁之间，其他线程可能已写入缓存。
                    String json = getRaw(cacheKey);
                    if (json != null) {
                        if (json.isEmpty()) {
                            // 空值缓存 → 返回 null
                            if (onResult != null) onResult.accept(id, null);
                            return null;
                        }
                        T cached = extractData(parseRedisData(json), clazz);
                        if (onResult != null) onResult.accept(id, cached);
                        return cached;
                    }
                    //访问数据库
                    stats.dbLoad.incrementAndGet();
                    T data = dbLoader.apply(id);

                    // 无论 DB 返回 null 还是真实数据，都写入缓存防穿透
                    if (data != null) {
                        setWithLogicalExpire(cacheKey, data, ttlMinutes+randomInt(10));
                    } else {
                        stats.nullCacheWrite.incrementAndGet();
                        set(cacheKey, "", CACHE_NULL_TTL * 60);
                    }
                    if (onResult != null) onResult.accept(id, data);
                    return data;
                } finally {
                    releaseLock(lockKey, lockToken);
                }
            }
            stats.lockRetry.incrementAndGet();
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
        // 重试耗尽 → 降级直查 DB
        stats.lockExhausted.incrementAndGet();
        log.warn("=== [Redis] 获取锁重试耗尽 key={}，降级直查 DB ===", lockKey);
        stats.dbLoad.incrementAndGet();
        T data = dbLoader.apply(id);
        if (data != null) {
            setWithLogicalExpire(cacheKey, data, ttlMinutes+randomInt(10));
        } else {
            stats.nullCacheWrite.incrementAndGet();
            set(cacheKey, "", CACHE_NULL_TTL * 60);
        }
        if (onResult != null) onResult.accept(id, data);
        return data;
    }

    public Long getNextId(){
        long BEGIN_TIMESTAMP=1672531200L; // 2023-01-01 00:00:00
        /**
         * 高 32 位：时间戳（单位：秒，差值存储，2023-01-01 00:00:00 起）
         * 低 32 位：自增序列（每天重置，支持每天 42 亿 ID）
         * */
        long timestamp = LocalDateTime.now().toEpochSecond(ZoneOffset.UTC) - BEGIN_TIMESTAMP;

        // 所有秒杀券共享同一个每日序列。最终 ID 没有编码 voucherId，
        // 因此不能按券分别计数，否则不同券在同一秒可能生成相同 ID。
        String key="seckill:id:"+ LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy:MM:dd"));
        long count = stringRedisTemplate.opsForValue().increment(key);

        if (count == 1){
            // 设置过期时间，防止 key 无限制增长
            stringRedisTemplate.expire(key, 2, TimeUnit.DAYS);
        }

        return (timestamp << 32) | (count&0xFFFFFFFFL);
    }

    public void saveSeckillVoucherToRedis(SeckillVoucher seckillVoucher) {
        stringRedisTemplate.opsForValue().set(SECKILL_STOCK_KEY  + seckillVoucher.getVoucherId(),seckillVoucher.getStock().toString());

    }

    /** 查秒杀券实时库存（Redis GET seckill:stock:{vid}） */
    public Long getSeckillStock(Long voucherId) {
        String val = stringRedisTemplate.opsForValue().get(SECKILL_STOCK_KEY  + voucherId);
        return val == null ? null : Long.parseLong(val);
    }

    /** 查秒杀券已购用户数（Redis SCARD seckill:order:{vid}） */
    public Long getSeckillOrderedCount(Long voucherId) {
        return stringRedisTemplate.opsForSet().size(SECKILL_ORDER_KEY + voucherId);
    }

    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;
    private static final DefaultRedisScript<Long> SECKILL_ROLLBACK_SCRIPT;

    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);

        SECKILL_ROLLBACK_SCRIPT = new DefaultRedisScript<>();
        SECKILL_ROLLBACK_SCRIPT.setLocation(new ClassPathResource("seckill_rollback.lua"));
        SECKILL_ROLLBACK_SCRIPT.setResultType(Long.class);
    }

    public Long executeSeckillScript(Long voucherId, Long userId) {
        // 执行 Lua 脚本，传入 key 和 userKey作为KEYS；userId 参数作为 ARGV
        return stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Arrays.asList(SECKILL_STOCK_KEY + voucherId, SECKILL_ORDER_KEY + voucherId),
                userId.toString()
        );
    }

    /**
     * 回滚尚未进入 MQ 发送阶段的 Redis 预占。
     * 返回 1=本次已恢复，0=此前已恢复，-1=库存 key 缺失。
     */
    public Long rollbackSeckillReservation(Long voucherId, Long userId) {
        return stringRedisTemplate.execute(
                SECKILL_ROLLBACK_SCRIPT,
                Arrays.asList(SECKILL_STOCK_KEY + voucherId, SECKILL_ORDER_KEY + voucherId),
                userId.toString()
        );
    }

    // ==================== 点赞功能相关 ====================
    // 使用 Redis ZSet 存储点赞用户 ID，key 格式：blog:liked:z:blogId
    // 通过 Sismember 判断用户是否点赞过，通过 Sadd 添加点赞用户，通过 Srem 移除点赞用户
    public boolean likedRedisSismember(String key, Long userId) {
        return stringRedisTemplate.opsForZSet().score(key, userId.toString())!=null;
    }

     public void likedRedisSadd(String key, Long userId) {
        stringRedisTemplate.opsForZSet().add(key, userId.toString(),System.currentTimeMillis());
    }

     public void likedRedisSrem(String key, Long userId) {
        stringRedisTemplate.opsForZSet().remove(key, userId.toString());
    }

    public Long likedRedisScard(String key) {
        return stringRedisTemplate.opsForZSet().size(key);
    }

    public Set<String> likedRedisMembers(String key,Integer num){
        if(num<=0) return stringRedisTemplate.opsForZSet().range(key,0,-1);
        return stringRedisTemplate.opsForZSet().range(key,0,num-1);
    }

    public Set<String> getRedisCommonMembers(String keyA,String keyB){
        String destKey = COMMOM_FOLLOW_KEY + keyA + ":" + keyB;
        stringRedisTemplate.opsForZSet().intersectAndStore(keyA,keyB,destKey);
        Set<String> res=stringRedisTemplate.opsForZSet().range(destKey,0,-1);
        stringRedisTemplate.delete(destKey);
        return res;
    }

    public Set<ZSetOperations.TypedTuple<String>> getRedisPushMembers(String feedKey, Long lastId, Integer offset) {
        return stringRedisTemplate.opsForZSet().reverseRangeByScoreWithScores(feedKey,lastId,0,offset,2);
    }

    // 显式指定页大小
    public Set<ZSetOperations.TypedTuple<String>> getRedisPushMembers(String feedKey, Long lastId, Integer offset, int pageSize) {
        return stringRedisTemplate.opsForZSet()
                .reverseRangeByScoreWithScores(feedKey, lastId, 0, offset, pageSize);
    }

    //GEO功能 经度、纬度
    public void geoRedisAdd(String key,Long shopId,Long longitude,Long altitude){
        stringRedisTemplate.opsForGeo().add(key,new Point(longitude.doubleValue(),altitude.doubleValue()),shopId.toString());
    }

    public Distance geoRedisDistance(String key,Long shopId1,Long shopId2){
        return stringRedisTemplate.opsForGeo().distance(key,shopId1.toString(), shopId2.toString());
    }

    public GeoResults<RedisGeoCommands.GeoLocation<String>> geoRedisRadius(String key, Circle circle,Integer limit){
        return stringRedisTemplate.opsForGeo().radius(key,circle,RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs()
                .includeDistance()    // ← 等于 WITHDIST
                .sortAscending()      // ← 等于 ASC
                .limit(limit));
    }

    //位图签到相关

    public void signRedis(String key){
        stringRedisTemplate.opsForValue().setBit(key,LocalDate.now().getDayOfMonth()-1,true);
    }

    public Long getMonthSignCount(String key) {
        List<Long> longs = stringRedisTemplate.opsForValue().bitField(key, BitFieldSubCommands.create()
                .get(BitFieldSubCommands.BitFieldType.unsigned(LocalDate.now().getDayOfMonth()))
                .valueAt(0));
        return longs.get(0);
    }
}
