package com.cityPulse.consumer;

import com.cityPulse.service.IVoucherOrderService;
import com.cityPulse.service.IVoucherOrderService.CreateResult;
import com.cityPulse.utils.PressureTestStats;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillOrderConsumerTest {

    @Mock
    private IVoucherOrderService voucherOrderService;

    private PressureTestStats stats;
    private SeckillOrderConsumer consumer;

    @BeforeEach
    void setUp() {
        stats = new PressureTestStats();
        consumer = new SeckillOrderConsumer();
        ReflectionTestUtils.setField(consumer, "voucherOrderService", voucherOrderService);
        ReflectionTestUtils.setField(consumer, "stats", stats);
    }

    @Test
    void shouldCountFirstSuccessfulPersistence() {
        when(voucherOrderService.createVoucherOrderIdempotently(any()))
                .thenReturn(CreateResult.CREATED);

        consumer.onMessage(message());

        assertEquals(1L, stats.orderPersisted.get());
        assertEquals(0L, stats.duplicateConsumed.get());
    }

    @Test
    void shouldCountAnIdempotentlyConsumedDuplicate() {
        when(voucherOrderService.createVoucherOrderIdempotently(any()))
                .thenReturn(CreateResult.ALREADY_EXISTS);

        consumer.onMessage(message());

        assertEquals(0L, stats.orderPersisted.get());
        assertEquals(1L, stats.duplicateConsumed.get());
    }

    @Test
    void shouldRethrowPersistenceFailureForMqRetry() {
        when(voucherOrderService.createVoucherOrderIdempotently(any()))
                .thenThrow(new IllegalStateException("db unavailable"));

        assertThrows(IllegalStateException.class, () -> consumer.onMessage(message()));
        assertEquals(1L, stats.orderPersistFailed.get());
    }

    private MessageExt message() {
        MessageExt message = new MessageExt();
        message.setMsgId("msg-1");
        message.setBody(("{\"voucherId\":100,\"userId\":10,\"orderId\":1}")
                .getBytes(StandardCharsets.UTF_8));
        return message;
    }
}
