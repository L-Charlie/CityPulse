package com.hmdp.utils;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.BitFieldSubCommands;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static cn.hutool.core.util.RandomUtil.randomInt;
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

    /** 设置过期时间（秒），用于 token 续期等场景 */
    public void expire(String key, long ttlSeconds) {
        stringRedisTemplate.expire(key, ttlSeconds, TimeUnit.SECONDS);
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

    private static final ThreadLocal<String> LOCK_TOKEN = new ThreadLocal<>();

    private String getThreadToken() {
        String token = LOCK_TOKEN.get();
        if (token == null) {
            token = UUID.randomUUID().toString()+":"+Thread.currentThread().getId();
            LOCK_TOKEN.set(token);
        }
        return token;
    }

    /** SETNX + TTL */
    public boolean tryAcquireLock(String lockKey) {
        //存入线程标识,不设过时间,由业务控制锁的释放,防止误删其他线程的锁
        return Boolean.TRUE.equals(
                stringRedisTemplate.opsForValue()
                        .setIfAbsent(lockKey, getThreadToken(), LOCK_SHOP_TTL, TimeUnit.SECONDS));
    }

    public void releaseLock(String lockKey) {
        //判断当前线程是否持有锁（可选，需存储线程标识）
        String script = "if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('DEL',KEYS[1]) else return 0 end";
        stringRedisTemplate.execute(
                new DefaultRedisScript<>(script,Long.class),
                Collections.singletonList(lockKey), getThreadToken());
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
                    // double-check：防止多线程重复刷新。
                    // - freshJson==null         → 缓存被删？继续刷新以恢复
                    // - freshJson!=null && 未过期 → 已被其他线程刷新，跳过
                    // - freshJson!=null && 已过期 → 极端并发下刚又过期了，继续刷新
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

                    // 无论 DB 返回 null 还是真实数据，都写入缓存防穿透
                    // 空值使用较短 TTL（CACHE_NULL_TTL），避免阻塞新数据太久
                    if (data != null) {
                        setWithLogicalExpire(cacheKey, data, ttlMinutes+randomInt(10));
                    } else {
                        setWithLogicalExpire(cacheKey, data, CACHE_NULL_TTL);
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
                    // double-check：从缓存 miss 到获取锁之间，其他线程可能已写入缓存。
                    // 由于本方法仅在缓存完全不存在时被调用，故无需校验逻辑过期——
                    // 此时缓存中的任何值（包括空值）都是刚写入的，直接返回即可。
                    String json = getRaw(cacheKey);
                    if (json != null) {
                        return extractData(parseRedisData(json), clazz);
                    }
                    //访问数据库
                    T data = dbLoader.apply(id);

                    // 无论 DB 返回 null 还是真实数据，都写入缓存防穿透
                    // 空值使用较短 TTL（CACHE_NULL_TTL），避免阻塞新数据太久
                    if (data != null) {
                        setWithLogicalExpire(cacheKey, data, ttlMinutes+randomInt(10));
                    } else {
                        setWithLogicalExpire(cacheKey, data, CACHE_NULL_TTL);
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
            setWithLogicalExpire(cacheKey, data, ttlMinutes+randomInt(10));
        } else {
            setWithLogicalExpire(cacheKey, data, CACHE_NULL_TTL);
        }
        return data;
    }

    public Long getNextId(Long voucherId){
        long BEGIN_TIMESTAMP=1672531200L; // 2023-01-01 00:00:00
        /**
         * 高 32 位：时间戳（单位：秒，差值存储，2023-01-01 00:00:00 起）
         * 低 32 位：自增序列（每天重置，支持每天 42 亿 ID）
         * */
        long timestamp = LocalDateTime.now().toEpochSecond(ZoneOffset.UTC) - BEGIN_TIMESTAMP;

        String key="seckill:id:"+ LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy:MM:dd"))+":"+voucherId;
        long count = stringRedisTemplate.opsForValue().increment(key);

        if (count == 1){
            // 设置过期时间，防止 key 无限制增长
            stringRedisTemplate.expire(key, 2, TimeUnit.DAYS);
        }

        return (timestamp << 32) | (count&0xFFFFFFFFL);
    }

    public void saveSeckillVoucherToRedis(SeckillVoucher seckillVoucher) {
        stringRedisTemplate.opsForValue().set("seckill:stock:" + seckillVoucher.getVoucherId(),seckillVoucher.getStock().toString());

    }

    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;

    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    public Long executeSeckillScript(Long voucherId, Long userId) {
        // 执行 Lua 脚本，传入 key 和 userKey作为KEYS；userId 参数作为 ARGV
        return stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Arrays.asList("seckill:stock:" + voucherId, "seckill:order:" + voucherId),
                userId.toString()
        );
    }

    public String streamRedisAdd(String streamKey, Map<String,String> fields) {
        StringRecord entries = StreamRecords.newRecord().ofStrings(fields).withStreamKey(streamKey);
        RecordId id = stringRedisTemplate.opsForStream().add(entries);
        return id.getValue();
    }

    public void streamRedisCreateGroup(String streamKey, String groupName) {
        try {
            stringRedisTemplate.opsForStream().createGroup(streamKey, groupName);
        } catch (Exception e) {
            log.error("=== [Redis] 创建 Stream 消息队列已存在 streamKey={} groupName={} ===", streamKey, groupName, e);
        }
    }

    public List<MapRecord<String, Object, Object>> streamRedisGetGroup(String streamKey,String groupName,String consumerName, int count) {
        try {
            List<MapRecord<String, Object, Object>> records = stringRedisTemplate.opsForStream().read(
                    Consumer.from(groupName, consumerName),
                    StreamReadOptions.empty().count(count).block(Duration.ofSeconds(2)),
                    StreamOffset.create(streamKey,ReadOffset.lastConsumed())
            );
            return records;
        } catch (Exception e) {
            log.error("=== [Redis] 读取 Stream 消息队列失败 streamKey={} groupName={} consumerName={} ===", streamKey, groupName, consumerName, e);
            return Collections.emptyList();
        }

    }

    public Long streamRedisAck(String key, String group, String... ids) {
        return stringRedisTemplate.opsForStream().acknowledge(key, group, ids);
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
