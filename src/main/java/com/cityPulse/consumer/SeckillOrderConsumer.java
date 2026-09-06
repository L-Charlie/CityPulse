package com.cityPulse.consumer;

import com.cityPulse.entity.VoucherOrder;
import com.cityPulse.service.IVoucherOrderService;
import com.cityPulse.service.IVoucherOrderService.CreateResult;
import com.cityPulse.utils.PressureTestStats;
import lombok.extern.slf4j.Slf4j;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

/**
 * 秒杀订单消费者（RocketMQ）
 * <p>
 * 消费 seckill-order 消息，异步落库。
 * 消费失败 → MQ 自动重试（默认 3 次，通过 maxReconsumeTimes 配置）→ 仍失败则转入死信队列。
 * </p>
 */
@Slf4j
@Component
@RocketMQMessageListener(
        topic = "seckill-order",
        consumerGroup = "seckill-order-consumer-group",
        maxReconsumeTimes = 3
)
public class SeckillOrderConsumer implements RocketMQListener<MessageExt> {

    @Resource
    private IVoucherOrderService voucherOrderService;

    @Resource
    private PressureTestStats stats;

    @Override
    public void onMessage(MessageExt message) {
        // 1. 解析消息体
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        JSONObject json = JSONUtil.parseObj(body);

        Long voucherId = json.getLong("voucherId");
        Long userId    = json.getLong("userId");
        Long orderId   = json.getLong("orderId");

        log.info("=== [秒杀] 消费消息 orderId={} userId={} voucherId={} msgId={} ===",
                orderId, userId, voucherId, message.getMsgId());

        // 2. 组装订单 → 落库
        VoucherOrder voucherOrder = new VoucherOrder();
        voucherOrder.setId(orderId);
        voucherOrder.setVoucherId(voucherId);
        voucherOrder.setUserId(userId);
        voucherOrder.setStatus(1);
        voucherOrder.setCreateTime(LocalDateTime.now());

        // 3. 幂等落库（抛异常 = 消费失败 → MQ 自动重试）
        try {
            CreateResult result = voucherOrderService.createVoucherOrderIdempotently(voucherOrder);
            if (result == CreateResult.CREATED) {
                stats.orderPersisted.incrementAndGet();
            } else {
                stats.duplicateConsumed.incrementAndGet();
                log.info("=== [秒杀] 重复消息已幂等处理 orderId={} msgId={} ===",
                        orderId, message.getMsgId());
            }
        } catch (RuntimeException exception) {
            stats.orderPersistFailed.incrementAndGet();
            throw exception;
        }
    }
}
