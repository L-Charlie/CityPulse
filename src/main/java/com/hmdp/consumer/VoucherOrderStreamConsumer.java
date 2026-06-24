package com.hmdp.consumer;


import com.hmdp.entity.VoucherOrder;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.RedisUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static com.hmdp.utils.RedisConstants.SECKILL_ORDER_GROUP;
import static com.hmdp.utils.RedisConstants.SECKILL_STREAM_KEY;

@Slf4j
@Component
public class VoucherOrderStreamConsumer {
    @Resource
    RedisUtils redisUtils;

    @Resource
    IVoucherOrderService voucherOrderService;

    private static final String CONSUMER = "consumer-" + UUID.randomUUID().toString().substring(0, 8);

    @PostConstruct()
    public void init() {
        // 创建消费者组
        try {
            redisUtils.streamRedisCreateGroup(SECKILL_STREAM_KEY, SECKILL_ORDER_GROUP);
        } catch (Exception e) {
            // 组已存在
        }
        // 启动消费者线程
        new Thread(this::consume).start();
    }

    private void consume() {
        while (true) {
            try {
                // 从Redis Stream中读取消息
                List<MapRecord<String, Object, Object>> mapRecords = redisUtils.streamRedisGetGroup(SECKILL_STREAM_KEY, SECKILL_ORDER_GROUP, CONSUMER, 1);
                if (mapRecords == null || mapRecords.isEmpty()) {
                    // 没有消息，继续等待
                    continue;
                }
                for (MapRecord<String, Object, Object> record : mapRecords) {
                    // 处理订单逻辑
                    String orderId = (String) record.getValue().get("orderId");
                    String voucherId = (String) record.getValue().get("voucherId");
                    String userId = (String) record.getValue().get("userId");
                    VoucherOrder voucherOrder = new VoucherOrder();
                    voucherOrder.setId(Long.valueOf(orderId));
                    voucherOrder.setVoucherId(Long.valueOf(voucherId));
                    voucherOrder.setUserId(Long.valueOf(userId));
                    voucherOrder.setStatus(1);
                    voucherOrder.setCreateTime(LocalDateTime.now());
                    // 这里可以调用订单服务的逻辑来处理订单
                    voucherOrderService.save(voucherOrder);
                    // 处理完成后，确认消息已被消费
                    redisUtils.streamRedisAck(SECKILL_STREAM_KEY, SECKILL_ORDER_GROUP, String.valueOf(record.getId()));
                }
            } catch (Exception e) {
                // 处理异常，可能是连接问题等
                log.error(e.getMessage());
            }
        }
    }
}
