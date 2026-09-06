package com.cityPulse.service.impl;

import com.cityPulse.dto.Result;
import com.cityPulse.entity.SeckillVoucher;
import com.cityPulse.mapper.SeckillVoucherMapper;
import com.cityPulse.service.ISeckillVoucherService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.cityPulse.utils.RedisUtils;
import com.cityPulse.utils.UserHolder;
import com.cityPulse.utils.PressureTestStats;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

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

    @Resource
    private RocketMQTemplate rocketMQTemplate;

    @Resource
    private PressureTestStats stats;

    private static final String TOPIC_SECKILL_ORDER = "seckill-order";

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

        // Lua 原子校验：库存 + 一人一单 + 扣库存
        Long result = redisUtils.executeSeckillScript(voucherId, userId);

        if (result == 1) {
            stats.seckillSoldOut.incrementAndGet();
            return Result.fail("已抢完");
        } else if (result == 2) {
            stats.seckillDuplicate.incrementAndGet();
            return Result.fail("不能重复购买");
        }

        stats.reservationSuccess.incrementAndGet();

        // 生成全局 ID → 发送到 RocketMQ，异步落库
        Long nextId;
        try {
            nextId = redisUtils.getNextId();
        } catch (RuntimeException exception) {
            rollbackReservation(voucherId, userId, exception);
            return Result.fail("系统繁忙，请重试");
        }
        Map<String, String> fields = new HashMap<>();
        fields.put("voucherId", voucherId.toString());
        fields.put("userId", userId.toString());
        fields.put("orderId", nextId.toString());

        SendResult sendResult;
        try {
            sendResult = rocketMQTemplate.syncSend(TOPIC_SECKILL_ORDER, fields, 3000);
        } catch (RuntimeException exception) {
            // 调用 MQ 后的异常不能证明消息未送达，直接回滚可能造成超卖。
            stats.mqSendUncertain.incrementAndGet();
            log.error("=== [秒杀] RocketMQ 发送结果不确定 orderId={} ===", nextId, exception);
            return Result.fail("下单结果确认中，请勿重复提交");
        }
        if (sendResult == null || sendResult.getSendStatus() != SendStatus.SEND_OK) {
            stats.mqSendUncertain.incrementAndGet();
            log.error("=== [秒杀] RocketMQ 发送结果不确定 orderId={} status={} ===",
                    nextId, sendResult == null ? null : sendResult.getSendStatus());
            return Result.fail("下单结果确认中，请勿重复提交");
        }
        stats.mqSendOk.incrementAndGet();

        return Result.ok(nextId);
    }

    private void rollbackReservation(Long voucherId, Long userId, RuntimeException cause) {
        try {
            Long rollbackResult = redisUtils.rollbackSeckillReservation(voucherId, userId);
            if (Long.valueOf(1L).equals(rollbackResult)) {
                stats.reservationRollbackOk.incrementAndGet();
                log.warn("=== [秒杀] 订单 ID 生成失败，已回滚预占 voucherId={} userId={} ===",
                        voucherId, userId, cause);
                return;
            }
            stats.reservationRollbackFailed.incrementAndGet();
            log.error("=== [秒杀] 订单 ID 生成失败，预占回滚异常 voucherId={} userId={} result={} ===",
                    voucherId, userId, rollbackResult, cause);
        } catch (RuntimeException rollbackException) {
            stats.reservationRollbackFailed.incrementAndGet();
            rollbackException.addSuppressed(cause);
            log.error("=== [秒杀] 订单 ID 生成失败，预占回滚执行异常 voucherId={} userId={} ===",
                    voucherId, userId, rollbackException);
        }
    }
}
