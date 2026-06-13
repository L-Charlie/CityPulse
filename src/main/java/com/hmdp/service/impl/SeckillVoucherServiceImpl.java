package com.hmdp.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.mapper.SeckillVoucherMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.service.IVoucherOrderService;
import com.hmdp.utils.RedisUtils;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;

/**
 * <p>
 * 秒杀优惠券表，与优惠券是一对一关系 服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2022-01-04
 */
@Slf4j
@Service
public class SeckillVoucherServiceImpl extends ServiceImpl<SeckillVoucherMapper, SeckillVoucher> implements ISeckillVoucherService {

    @Resource
    IVoucherOrderService voucherOrderService;
    @Resource
    private RedisUtils redisUtils;

    @Override
    public boolean seckillVoucher(Long voucherId) {

        SeckillVoucher seckillVoucher = this.getById(voucherId);
        Long userId = UserHolder.getUser().getId();

        //MybatisPlus的查询构造器
        QueryWrapper<VoucherOrder> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("user_id", userId).eq("voucher_id", voucherId);
        long count = voucherOrderService.count(queryWrapper);
        if (count > 0) {
            // 已经购买过了
            return false;
        }

        if (seckillVoucher == null){
            return false;
        }

        if(seckillVoucher.getStock() <= 0) {
            return false;
        }

        if(seckillVoucher.getBeginTime().isAfter(LocalDateTime.now())){
            return false;
        }

        if(seckillVoucher.getEndTime().isBefore(LocalDateTime.now())){
            return false;
        }

        seckillVoucher.setStock(seckillVoucher.getStock()-1);
        // 订单入库(未考虑并发版)
        boolean update = this.updateById(seckillVoucher);

        Long nextId = redisUtils.getNextId(voucherId);
        VoucherOrder voucherOrder = new VoucherOrder();
        voucherOrder.setId(nextId);
        voucherOrder.setUserId(userId);
        voucherOrder.setVoucherId(voucherId);
        voucherOrder.setCreateTime(LocalDateTime.now());
        voucherOrder.setStatus(1);

        if (update) {
            // 扣减库存成功
            voucherOrderService.save(voucherOrder);
            return true;
        }

        return false;
    }
}






























