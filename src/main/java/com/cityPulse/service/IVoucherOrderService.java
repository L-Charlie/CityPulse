package com.cityPulse.service;

import com.cityPulse.entity.VoucherOrder;
import com.baomidou.mybatisplus.extension.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IVoucherOrderService extends IService<VoucherOrder> {

    enum CreateResult {
        CREATED,
        ALREADY_EXISTS
    }

    /**
     * 幂等创建秒杀订单。
     * 同一订单重复投递返回 ALREADY_EXISTS；订单 ID 对应的业务内容不一致时抛出异常。
     */
    CreateResult createVoucherOrderIdempotently(VoucherOrder voucherOrder);
}
