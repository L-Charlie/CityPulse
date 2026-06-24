package com.cityPulse.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.cityPulse.dto.Result;
import com.cityPulse.entity.Voucher;
import com.cityPulse.mapper.VoucherMapper;
import com.cityPulse.entity.SeckillVoucher;
import com.cityPulse.service.ISeckillVoucherService;
import com.cityPulse.service.IVoucherService;
import com.cityPulse.utils.RedisUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.List;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class VoucherServiceImpl extends ServiceImpl<VoucherMapper, Voucher> implements IVoucherService {

    @Resource
    private ISeckillVoucherService seckillVoucherService;

    @Resource
    private RedisUtils redisUtils;

    @Override
    public Result queryVoucherOfShop(Long shopId) {
        // 查询优惠券信息
        List<Voucher> vouchers = getBaseMapper().queryVoucherOfShop(shopId);
        // 返回结果
        return Result.ok(vouchers);
    }

    @Override
    @Transactional
    public void addSeckillVoucher(Voucher voucher) {
        // 保存优惠券
        save(voucher);
        // 保存秒杀信息到数据库
        SeckillVoucher seckillVoucher = new SeckillVoucher();
        seckillVoucher.setVoucherId(voucher.getId());
        seckillVoucher.setStock(voucher.getStock());
        seckillVoucher.setBeginTime(voucher.getBeginTime());
        seckillVoucher.setEndTime(voucher.getEndTime());
        seckillVoucherService.save(seckillVoucher);

        //保存秒杀信息到Redis
        redisUtils.saveSeckillVoucherToRedis(seckillVoucher);
    }

}
