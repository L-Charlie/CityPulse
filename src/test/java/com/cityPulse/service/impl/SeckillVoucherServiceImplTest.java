package com.cityPulse.service.impl;

import com.cityPulse.dto.Result;
import com.cityPulse.dto.UserDTO;
import com.cityPulse.entity.SeckillVoucher;
import com.cityPulse.mapper.SeckillVoucherMapper;
import com.cityPulse.utils.PressureTestStats;
import com.cityPulse.utils.RedisUtils;
import com.cityPulse.utils.UserHolder;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillVoucherServiceImplTest {

    @Mock
    private SeckillVoucherMapper seckillVoucherMapper;
    @Mock
    private RedisUtils redisUtils;
    @Mock
    private RocketMQTemplate rocketMQTemplate;
    @Mock
    private SendResult sendResult;

    private PressureTestStats stats;
    private SeckillVoucherServiceImpl service;

    @BeforeEach
    void setUp() {
        stats = new PressureTestStats();
        service = new SeckillVoucherServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", seckillVoucherMapper);
        ReflectionTestUtils.setField(service, "redisUtils", redisUtils);
        ReflectionTestUtils.setField(service, "rocketMQTemplate", rocketMQTemplate);
        ReflectionTestUtils.setField(service, "stats", stats);

        UserDTO user = new UserDTO();
        user.setId(10L);
        UserHolder.saveUser(user);
        when(seckillVoucherMapper.selectById(100L)).thenReturn(activeVoucher());
        when(redisUtils.executeSeckillScript(100L, 10L)).thenReturn(0L);
    }

    @AfterEach
    void tearDown() {
        UserHolder.removeUser();
    }

    @Test
    void shouldCountReservationAndConfirmedMqSendSeparately() {
        when(redisUtils.getNextId()).thenReturn(1L);
        when(sendResult.getSendStatus()).thenReturn(SendStatus.SEND_OK);
        when(rocketMQTemplate.syncSend(anyString(), anyMap(), anyLong())).thenReturn(sendResult);

        Result result = service.seckillVoucher(100L);

        assertTrue(result.getSuccess());
        assertEquals(1L, stats.reservationSuccess.get());
        assertEquals(1L, stats.mqSendOk.get());
        assertEquals(0L, stats.orderPersisted.get());
    }

    @Test
    void shouldRollbackWhenOrderIdGenerationFailsBeforeMqInvocation() {
        when(redisUtils.getNextId()).thenThrow(new IllegalStateException("redis unavailable"));
        when(redisUtils.rollbackSeckillReservation(100L, 10L)).thenReturn(1L);

        Result result = service.seckillVoucher(100L);

        assertFalse(result.getSuccess());
        assertEquals(1L, stats.reservationRollbackOk.get());
        verify(rocketMQTemplate, never()).syncSend(anyString(), anyMap(), anyLong());
    }

    @Test
    void shouldKeepReservationWhenMqResultIsUncertain() {
        when(redisUtils.getNextId()).thenReturn(1L);
        when(rocketMQTemplate.syncSend(anyString(), anyMap(), anyLong()))
                .thenThrow(new IllegalStateException("send timeout"));

        Result result = service.seckillVoucher(100L);

        assertFalse(result.getSuccess());
        assertEquals(1L, stats.mqSendUncertain.get());
        verify(redisUtils, never()).rollbackSeckillReservation(anyLong(), anyLong());
    }

    private SeckillVoucher activeVoucher() {
        SeckillVoucher voucher = new SeckillVoucher();
        voucher.setVoucherId(100L);
        voucher.setStock(10);
        voucher.setBeginTime(LocalDateTime.now().minusMinutes(1));
        voucher.setEndTime(LocalDateTime.now().plusMinutes(1));
        return voucher;
    }
}
