package com.cityPulse.controller;

import com.cityPulse.dto.Result;
import com.cityPulse.utils.RedisUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;

import static com.cityPulse.utils.RedisConstants.CACHE_SHOP_KEY;

/** Benchmark-only cache state preparation endpoints. */
@RestController
@RequestMapping("/stats/cache-runs")
@ConditionalOnProperty(prefix = "benchmark", name = "admin-enabled", havingValue = "true")
public class BenchmarkCacheController {

    @Resource
    private RedisUtils redisUtils;

    @PostMapping("/expire-shop/{shopId}")
    public Result expireShop(@PathVariable Long shopId) {
        boolean updated = redisUtils.forceLogicalExpiration(CACHE_SHOP_KEY + shopId);
        return updated ? Result.ok("逻辑过期时间已移到过去") : Result.fail("商铺缓存不存在或格式无效");
    }
}
