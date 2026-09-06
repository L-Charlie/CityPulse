package com.cityPulse.mapper;

import com.cityPulse.entity.VoucherOrder;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * <p>
 *  Mapper 接口
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface VoucherOrderMapper extends BaseMapper<VoucherOrder> {

    @Select("SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id = #{voucherId}")
    long countByVoucherId(@Param("voucherId") Long voucherId);

    @Select("SELECT COUNT(DISTINCT user_id) FROM tb_voucher_order WHERE voucher_id = #{voucherId}")
    long countDistinctUsersByVoucherId(@Param("voucherId") Long voucherId);
}
