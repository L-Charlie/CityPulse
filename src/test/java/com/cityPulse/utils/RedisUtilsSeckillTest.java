package com.cityPulse.utils;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisUtilsSeckillTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    private RedisUtils redisUtils;

    @BeforeEach
    void setUp() {
        redisUtils = new RedisUtils();
        ReflectionTestUtils.setField(redisUtils, "stringRedisTemplate", stringRedisTemplate);
    }

    @Test
    void shouldUseOneDailySequenceForAllSeckillOrders() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.increment(anyString())).thenReturn(1L, 2L);

        Long firstId = redisUtils.getNextId();
        Long secondId = redisUtils.getNextId();

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOperations, times(2)).increment(keyCaptor.capture());
        List<String> keys = keyCaptor.getAllValues();

        assertEquals(keys.get(0), keys.get(1));
        assertTrue(keys.get(0).startsWith("seckill:id:"));
        assertNotEquals(firstId, secondId);
    }

    @Test
    void shouldExecuteAtomicReservationRollbackScript() {
        when(stringRedisTemplate.execute(
                org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                anyList(), anyString())).thenReturn(1L);

        Long result = redisUtils.rollbackSeckillReservation(100L, 10L);

        assertEquals(1L, result);
        verify(stringRedisTemplate).execute(
                org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                org.mockito.ArgumentMatchers.eq(java.util.Arrays.asList(
                        "seckill:stock:100", "seckill:order:100")),
                org.mockito.ArgumentMatchers.eq("10"));
    }
}
