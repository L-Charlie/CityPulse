-- KEYS[1] = 库存 key     seckill:stock:{voucherId}
-- KEYS[2] = 已购用户 key seckill:order:{voucherId}
-- ARGV[1] = userId

-- 库存 key 缺失时不能凭空创建库存，交给对账处理。
if redis.call('EXISTS', KEYS[1]) == 0 then
    return -1
end

-- 已经回滚或从未预占，保持幂等。
if redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 0 then
    return 0
end

redis.call('SREM', KEYS[2], ARGV[1])
redis.call('INCR', KEYS[1])
return 1
