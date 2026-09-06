package com.cityPulse.service.impl;

import com.cityPulse.entity.VoucherOrder;
import com.cityPulse.mapper.VoucherOrderMapper;
import com.cityPulse.service.IVoucherOrderService.CreateResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VoucherOrderServiceImplTest {

    @Mock
    private VoucherOrderMapper voucherOrderMapper;

    private VoucherOrderServiceImpl voucherOrderService;

    @BeforeEach
    void setUp() {
        voucherOrderService = new VoucherOrderServiceImpl();
        ReflectionTestUtils.setField(voucherOrderService, "baseMapper", voucherOrderMapper);
    }

    @Test
    void shouldCreateOrderWhenItDoesNotExist() {
        VoucherOrder incoming = order(1L, 10L, 100L);
        when(voucherOrderMapper.selectById(1L)).thenReturn(null);
        when(voucherOrderMapper.insert(incoming)).thenReturn(1);

        CreateResult result = voucherOrderService.createVoucherOrderIdempotently(incoming);

        assertEquals(CreateResult.CREATED, result);
        verify(voucherOrderMapper).insert(incoming);
    }

    @Test
    void shouldAcceptRepeatedDeliveryOfTheSameOrder() {
        VoucherOrder incoming = order(1L, 10L, 100L);
        when(voucherOrderMapper.selectById(1L)).thenReturn(order(1L, 10L, 100L));

        CreateResult result = voucherOrderService.createVoucherOrderIdempotently(incoming);

        assertEquals(CreateResult.ALREADY_EXISTS, result);
        verify(voucherOrderMapper, never()).insert(incoming);
    }

    @Test
    void shouldRejectAnOrderIdUsedByDifferentBusinessData() {
        VoucherOrder incoming = order(1L, 10L, 100L);
        when(voucherOrderMapper.selectById(1L)).thenReturn(order(1L, 11L, 100L));

        assertThrows(IllegalStateException.class,
                () -> voucherOrderService.createVoucherOrderIdempotently(incoming));
        verify(voucherOrderMapper, never()).insert(incoming);
    }

    @Test
    void shouldTreatConcurrentDuplicateInsertAsIdempotent() {
        VoucherOrder incoming = order(1L, 10L, 100L);
        VoucherOrder existing = order(1L, 10L, 100L);
        when(voucherOrderMapper.selectById(1L)).thenReturn(null, existing);
        when(voucherOrderMapper.insert(incoming)).thenThrow(new DuplicateKeyException("duplicate"));

        CreateResult result = voucherOrderService.createVoucherOrderIdempotently(incoming);

        assertEquals(CreateResult.ALREADY_EXISTS, result);
    }

    private VoucherOrder order(Long orderId, Long userId, Long voucherId) {
        VoucherOrder voucherOrder = new VoucherOrder();
        voucherOrder.setId(orderId);
        voucherOrder.setUserId(userId);
        voucherOrder.setVoucherId(voucherId);
        return voucherOrder;
    }
}
