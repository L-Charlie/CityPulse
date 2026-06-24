
  -- KEYS[1] = 库存 key      "seckill:stock:{voucherId}"
  -- KEYS[2] = 已购用户 key    "seckill:order:{voucherId}"
  -- ARGV[1] = userId

  -- 1. 查库存
  local stock = redis.call('GET',KEYS[1])
  if not stock or tonumber(stock) <=0 then
      -- 库存不足
      return 1
  end

  -- 2. 查一人一单
  if redis.call('SISMEMBER',KEYS[2],ARGV[1]) == 1 then
      -- 已购买过了
      return 2
  end

  -- 3. 扣库存
  redis.call('DECR',KEYS[1])

  -- 4. 记录购买用户
  redis.call('SADD',KEYS[2],ARGV[1])

  return 0
