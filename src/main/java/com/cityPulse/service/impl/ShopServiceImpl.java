package com.cityPulse.service.impl;

import com.cityPulse.entity.Shop;
import com.cityPulse.mapper.ShopMapper;
import com.cityPulse.service.IShopService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.cityPulse.utils.RedisUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;

import static com.cityPulse.utils.RedisConstants.*;

/**
 * <p>
 * 商铺服务实现类 — 只保留 DB 操作，缓存逻辑全部委托给 {@link RedisUtils}
 * </p>
 *
 * @author Opauls
 */
@Slf4j
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {

    @Resource
    private RedisUtils redisUtils;

    // ==================== 查询 ====================

    @Override
    public Shop getById(Long id) {
        String cacheKey = CACHE_SHOP_KEY + id;
        String lockKey = LOCK_SHOP_KEY + id;

        return redisUtils.queryWithLogicalExpire(
                cacheKey, lockKey, id, Shop.class,
                super::getById,    // ← DB 查询回调
                CACHE_SHOP_TTL
        );
    }

    // ==================== 更新 ====================

    /**
     * 先改 DB，再删缓存。
     */
    @Override
    public boolean updateById(Shop shop) {
        int rows = baseMapper.updateById(shop);
        if (rows <= 0) {
            log.warn("=== [Shop] DB 更新失败 id={} ===", shop.getId());
            return false;
        }

        redisUtils.delete(CACHE_SHOP_KEY + ":" + shop.getId());
        log.info("=== [Shop] DB 更新成功 id={}，已删除缓存 ===", shop.getId());
        return true;
    }
}
