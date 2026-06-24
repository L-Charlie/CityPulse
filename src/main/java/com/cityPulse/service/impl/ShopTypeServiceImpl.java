package com.cityPulse.service.impl;

import cn.hutool.json.JSONUtil;
import com.cityPulse.entity.ShopType;
import com.cityPulse.mapper.ShopTypeMapper;
import com.cityPulse.service.IShopTypeService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.List;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author opauls
 * @since 2021-12-22
 */
@Slf4j
@Service
public class ShopTypeServiceImpl extends ServiceImpl<ShopTypeMapper, ShopType> implements IShopTypeService {
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    private static final String SHOP_CACHE_KEY = "shop:type:list";

    @Override
    public List<ShopType> queryTypeList() {
        // 1. 查 Redis 缓存
        String resultOfCache = stringRedisTemplate.opsForValue().get(SHOP_CACHE_KEY);
        if (resultOfCache == null) {
            log.info("=== [ShopType] 缓存未命中，查询数据库 ===");
            // 2. 查数据库
            List<ShopType> typeList = query().orderByAsc("sort").list();
            log.info("=== [ShopType] DB 返回 {} 条记录 ===", typeList.size());
            // 3. 写入缓存
            stringRedisTemplate.opsForValue().set(SHOP_CACHE_KEY, JSONUtil.toJsonStr(typeList));
            log.info("=== [ShopType] 已写入 Redis, key={} ===", SHOP_CACHE_KEY);
            return typeList;
        }
        // 4. 缓存命中
        log.info("=== [ShopType] 缓存命中！直接返回 ===");
        return JSONUtil.toList(resultOfCache, ShopType.class);
    }
}
