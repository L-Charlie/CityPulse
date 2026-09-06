package com.cityPulse.controller;

import com.cityPulse.dto.Result;
import com.cityPulse.utils.RedisUtils;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BenchmarkCacheControllerTest {

    @Test
    void shouldExpireOnlyTheRequestedShopCache() {
        RedisUtils redisUtils = mock(RedisUtils.class);
        when(redisUtils.forceLogicalExpiration("cache:shop:7")).thenReturn(true);
        BenchmarkCacheController controller = new BenchmarkCacheController();
        ReflectionTestUtils.setField(controller, "redisUtils", redisUtils);

        Result result = controller.expireShop(7L);

        assertThat(result.getSuccess()).isTrue();
        verify(redisUtils).forceLogicalExpiration("cache:shop:7");
    }
}
