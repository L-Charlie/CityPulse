package com.cityPulse.controller;

import com.cityPulse.dto.Result;
import com.cityPulse.config.BenchmarkSeckillDataState;
import com.cityPulse.entity.Voucher;
import com.cityPulse.mapper.VoucherOrderMapper;
import com.cityPulse.service.IVoucherService;
import com.cityPulse.utils.PressureTestStats;
import com.cityPulse.utils.RedisUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 压测专用秒杀批次管理接口。
 *
 * <p>仅在 benchmark.admin-enabled=true 时注册。每轮只创建新的优惠券，
 * 不提供删除或重置历史订单的能力，避免压测工具误删业务数据。</p>
 */
@RestController
@RequestMapping("/stats/seckill-runs")
@ConditionalOnProperty(prefix = "benchmark", name = "admin-enabled", havingValue = "true")
public class BenchmarkSeckillController {

    private static final int MAX_STOCK = 1_000_000;

    @Resource
    private IVoucherService voucherService;

    @Resource
    private VoucherOrderMapper voucherOrderMapper;

    @Resource
    private RedisUtils redisUtils;

    @Resource
    private PressureTestStats stats;

    @Resource
    private BenchmarkSeckillDataState dataState;

    @GetMapping("/readiness")
    public Result readiness() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", dataState.isReady());
        result.put("tokenCount", dataState.getTokenCount());
        result.put("tokenFile", dataState.getTokenFile());
        return Result.ok(result);
    }

    @PostMapping
    public Result prepare(@RequestParam String runId, @RequestParam int stock) {
        validateRunId(runId);
        if (stock <= 0 || stock > MAX_STOCK) {
            return Result.fail("stock 必须位于 1 到 " + MAX_STOCK + " 之间");
        }

        LocalDateTime now = LocalDateTime.now();
        Voucher voucher = new Voucher();
        voucher.setShopId(1L);
        voucher.setTitle("benchmark-" + runId);
        voucher.setSubTitle("isolated benchmark run");
        voucher.setRules("benchmark only");
        voucher.setPayValue(5000L);
        voucher.setActualValue(5000L);
        voucher.setType(1);
        voucher.setStatus(1);
        voucher.setStock(stock);
        voucher.setBeginTime(now.minusMinutes(1));
        voucher.setEndTime(now.plusHours(6));
        voucher.setCreateTime(now);
        voucher.setUpdateTime(now);
        voucherService.addSeckillVoucher(voucher);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("runId", runId);
        result.put("voucherId", voucher.getId());
        result.put("initialStock", stock);
        result.put("databaseOrders", 0L);
        return Result.ok(result);
    }

    @GetMapping("/{voucherId}")
    public Result status(@PathVariable Long voucherId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("voucherId", voucherId);
        result.put("redisStock", redisUtils.getSeckillStock(voucherId));
        result.put("orderedSetSize", redisUtils.getSeckillOrderedCount(voucherId));
        result.put("databaseOrders", voucherOrderMapper.countByVoucherId(voucherId));
        result.put("databaseDistinctUsers", voucherOrderMapper.countDistinctUsersByVoucherId(voucherId));
        result.put("reservationSuccess", stats.reservationSuccess.get());
        result.put("reservationRollbackOk", stats.reservationRollbackOk.get());
        result.put("reservationRollbackFailed", stats.reservationRollbackFailed.get());
        result.put("mqSendOk", stats.mqSendOk.get());
        result.put("mqSendUncertain", stats.mqSendUncertain.get());
        result.put("orderPersisted", stats.orderPersisted.get());
        result.put("duplicateConsumed", stats.duplicateConsumed.get());
        result.put("orderPersistFailed", stats.orderPersistFailed.get());
        return Result.ok(result);
    }

    private void validateRunId(String runId) {
        if (runId == null || !runId.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("runId 只能包含字母、数字、点、下划线和连字符，长度 1 到 64");
        }
    }
}
