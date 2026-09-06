package com.cityPulse.service.impl;

import com.cityPulse.entity.VoucherOrder;
import com.cityPulse.mapper.VoucherOrderMapper;
import com.cityPulse.service.IVoucherOrderService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {

    @Override
    public CreateResult createVoucherOrderIdempotently(VoucherOrder voucherOrder) {
        VoucherOrder existingOrder = getById(voucherOrder.getId());
        if (existingOrder != null) {
            return resolveExistingOrder(existingOrder, voucherOrder);
        }

        try {
            if (!save(voucherOrder)) {
                throw new IllegalStateException("秒杀订单保存失败，orderId=" + voucherOrder.getId());
            }
            return CreateResult.CREATED;
        } catch (DuplicateKeyException duplicateKeyException) {
            // “先查再写”无法排除并发插入，最终仍由数据库主键兜底。
            VoucherOrder concurrentOrder = getById(voucherOrder.getId());
            if (concurrentOrder == null) {
                throw duplicateKeyException;
            }
            return resolveExistingOrder(concurrentOrder, voucherOrder);
        }
    }

    private CreateResult resolveExistingOrder(VoucherOrder existingOrder, VoucherOrder incomingOrder) {
        boolean sameBusinessOrder = Objects.equals(existingOrder.getUserId(), incomingOrder.getUserId())
                && Objects.equals(existingOrder.getVoucherId(), incomingOrder.getVoucherId());
        if (!sameBusinessOrder) {
            throw new IllegalStateException("订单 ID 冲突，orderId=" + incomingOrder.getId());
        }
        return CreateResult.ALREADY_EXISTS;
    }
}
