package com.cityPulse.controller;

import com.cityPulse.dto.Result;
import com.cityPulse.config.BenchmarkSeckillDataState;
import com.cityPulse.entity.Voucher;
import com.cityPulse.mapper.VoucherOrderMapper;
import com.cityPulse.service.IVoucherService;
import com.cityPulse.utils.PressureTestStats;
import com.cityPulse.utils.RedisUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BenchmarkSeckillControllerTest {

    private BenchmarkSeckillController controller;
    private IVoucherService voucherService;
    private VoucherOrderMapper voucherOrderMapper;
    private RedisUtils redisUtils;

    @BeforeEach
    void setUp() {
        controller = new BenchmarkSeckillController();
        voucherService = mock(IVoucherService.class);
        voucherOrderMapper = mock(VoucherOrderMapper.class);
        redisUtils = mock(RedisUtils.class);
        ReflectionTestUtils.setField(controller, "voucherService", voucherService);
        ReflectionTestUtils.setField(controller, "voucherOrderMapper", voucherOrderMapper);
        ReflectionTestUtils.setField(controller, "redisUtils", redisUtils);
        ReflectionTestUtils.setField(controller, "stats", new PressureTestStats());
        ReflectionTestUtils.setField(controller, "dataState", new BenchmarkSeckillDataState());
    }

    @Test
    void shouldCreateIsolatedVoucher() {
        Result result = controller.prepare("capacity-001", 5000);

        ArgumentCaptor<Voucher> captor = ArgumentCaptor.forClass(Voucher.class);
        verify(voucherService).addSeckillVoucher(captor.capture());
        Voucher voucher = captor.getValue();
        assertThat(voucher.getTitle()).isEqualTo("benchmark-capacity-001");
        assertThat(voucher.getStock()).isEqualTo(5000);
        assertThat(result.getSuccess()).isTrue();
    }

    @Test
    void shouldRejectUnsafeStock() {
        Result result = controller.prepare("capacity-001", 0);

        assertThat(result.getSuccess()).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldReturnRedisAndDatabaseReconciliation() {
        when(redisUtils.getSeckillStock(88L)).thenReturn(9L);
        when(redisUtils.getSeckillOrderedCount(88L)).thenReturn(11L);
        when(voucherOrderMapper.countByVoucherId(88L)).thenReturn(10L);
        when(voucherOrderMapper.countDistinctUsersByVoucherId(88L)).thenReturn(10L);

        Result result = controller.status(88L);

        Map<String, Object> data = (Map<String, Object>) result.getData();
        assertThat(data).containsEntry("redisStock", 9L)
                .containsEntry("orderedSetSize", 11L)
                .containsEntry("databaseOrders", 10L)
                .containsEntry("databaseDistinctUsers", 10L);
    }
}
