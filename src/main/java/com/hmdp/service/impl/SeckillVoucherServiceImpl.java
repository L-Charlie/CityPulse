package com.hmdp.service.impl;

import com.hmdp.dto.Result;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.mapper.SeckillVoucherMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.utils.RedisUtils;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import static com.hmdp.utils.RedisConstants.SECKILL_STREAM_KEY;


/**
 * <p>
 * 秒杀优惠券表，与优惠券是一对一关系 服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2022-01-04
 */
@Slf4j
@Service
public class SeckillVoucherServiceImpl extends ServiceImpl<SeckillVoucherMapper, SeckillVoucher> implements ISeckillVoucherService {

    @Resource
    private RedisUtils redisUtils;

    @Override
    public Result seckillVoucher(Long voucherId) {
        Long userId = UserHolder.getUser().getId();

        SeckillVoucher seckillVoucherbyId = this.getById(voucherId);
        if (seckillVoucherbyId == null) {
            return Result.fail("秒杀券不存在");
        }
        if (seckillVoucherbyId.getBeginTime().isAfter(LocalDateTime.now())) {
            return Result.fail("秒杀未开始");
        }
        if (seckillVoucherbyId.getEndTime().isBefore(LocalDateTime.now())) {
            return Result.fail("秒杀已结束");
        }

        Long l = redisUtils.executeSeckillScript(voucherId, userId);

        if (l == 1) {
            // 库存不足
            return Result.fail("已抢完");
        } else if (l == 2) {
            // 已经购买过了
            return Result.fail("不能重复购买");
        }

        // XADD 发往 Redis Stream，异步落库
        Long nextId = redisUtils.getNextId(voucherId);
        Map<String, String> fields = new HashMap<>();
        fields.put("voucherId", voucherId.toString());
        fields.put("userId", userId.toString());
        fields.put("orderId", nextId.toString());
        redisUtils.streamRedisAdd(SECKILL_STREAM_KEY, fields);

        return Result.ok(nextId);
    }
}
