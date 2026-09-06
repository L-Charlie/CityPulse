package com.cityPulse.config;

import com.cityPulse.dto.UserDTO;
import com.cityPulse.entity.SeckillVoucher;
import com.cityPulse.entity.User;
import com.cityPulse.entity.Voucher;
import com.cityPulse.service.ISeckillVoucherService;
import com.cityPulse.service.IUserService;
import com.cityPulse.service.IVoucherService;
import com.cityPulse.utils.RedisUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.io.BufferedWriter;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.cityPulse.utils.RedisConstants.LOGIN_USER_KEY;
import static com.cityPulse.utils.RedisConstants.LOGIN_USER_TTL;
import static com.cityPulse.utils.RedisConstants.SECKILL_ORDER_KEY;

/**
 * 秒杀压测数据准备 — 造用户 + token + 秒杀券 + 库存预热 + 导出 token 文件。
 * <p>
 * 启动时自动执行（仅压测环境，生产应移除或加开关）：
 * <ol>
 *   <li>tb_user 不足 10000 则造数补齐</li>
 *   <li>为每个用户生成 UUID token 写 Redis，导出到 tokens.txt 供 wrk2 读取</li>
 *   <li>造 3 张秒杀券（stock=1000/5000/10000），预热 Redis 库存 + 清已购 Set</li>
 * </ol>
 * 每次重启会重新预热 Redis 库存并清理已购 Set，保证压测基线一致。
 * </p>
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "benchmark.seckill", name = "seed-enabled",
        havingValue = "true", matchIfMissing = true)
public class SeckillDataSeeder implements ApplicationRunner {

    private static final int[] STOCKS = {1000, 5000, 10000};

    @Value("${benchmark.seckill.user-target:10000}")
    private int userTarget;

    @Value("${benchmark.seckill.token-file:tokens.txt}")
    private String tokenFile;

    @Resource
    private IUserService userService;

    @Resource
    private IVoucherService voucherService;

    @Resource
    private ISeckillVoucherService seckillVoucherService;

    @Resource
    private RedisUtils redisUtils;

    @Resource
    private BenchmarkSeckillDataState dataState;

    @Override
    public void run(ApplicationArguments args) {
        dataState.reset();
        seedUsersAndTokens();
        seedSeckillVouchers();
        dataState.markReady();
    }

    // ==================== 用户 + Token ====================

    private void seedUsersAndTokens() {
        if (userTarget <= 0) {
            throw new IllegalArgumentException("benchmark.seckill.user-target 必须大于 0");
        }
        long count = userService.count();
        if (count < userTarget) {
            log.info("=== [SeckillSeeder] tb_user 仅 {} 条，造数至 {} ===", count, userTarget);
            List<User> batch = new ArrayList<>(1000);
            for (int i = 0; i < userTarget - count; i++) {
                User u = new User();
                u.setPhone(String.format("13%08d", count + i + 1));
                u.setNickName("压测用户-" + (count + i + 1));
                u.setPassword("");
                u.setCreateTime(LocalDateTime.now());
                u.setUpdateTime(LocalDateTime.now());
                batch.add(u);
                if (batch.size() >= 1000) {
                    userService.saveBatch(batch, 1000);
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                userService.saveBatch(batch, 1000);
            }
            log.info("=== [SeckillSeeder] 用户造数完成 ===");
        } else {
            log.info("=== [SeckillSeeder] tb_user 已有 {} 条，跳过造数 ===", count);
        }

        List<User> allUsers = userService.list();
        writeTokens(allUsers);
    }

    private void writeTokens(List<User> users) {
        Path projectRoot = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        Path target = projectRoot.resolve(tokenFile).normalize();
        if (!target.startsWith(projectRoot)) {
            throw new IllegalArgumentException("benchmark.seckill.token-file 必须位于项目目录内");
        }
        Path temporary = target.resolveSibling(target.getFileName() + ".tmp");
        try {
            Files.createDirectories(target.getParent());
            try (BufferedWriter writer = Files.newBufferedWriter(temporary)) {
            for (User user : users) {
                String token = UUID.randomUUID().toString();
                UserDTO dto = new UserDTO();
                dto.setId(user.getId());
                dto.setNickName(user.getNickName());
                dto.setIcon(user.getIcon());
                redisUtils.set(LOGIN_USER_KEY + token, dto, LOGIN_USER_TTL);
                writer.write(token);
                writer.newLine();
            }
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            dataState.markTokensPublished(users.size(), target.toString());
            log.info("=== [SeckillSeeder] 已写入 {} 个 token 到 {} ===", users.size(), target);
        } catch (Exception e) {
            throw new IllegalStateException("导出秒杀压测 token 文件失败: " + target, e);
        }
    }

    // ==================== 秒杀券 + 库存预热 ====================

    private void seedSeckillVouchers() {
        for (int stock : STOCKS) {
            String title = "压测秒杀券-" + stock;
            List<Voucher> existing = voucherService.query().eq("title", title).list();
            if (existing.isEmpty()) {
                Voucher v = new Voucher();
                v.setShopId(1L);
                v.setTitle(title);
                v.setSubTitle("压测用");
                v.setRules("压测规则");
                v.setPayValue(5000L);
                v.setActualValue(5000L);
                v.setType(1);
                v.setStatus(1);
                v.setStock(stock);
                v.setBeginTime(LocalDateTime.now().minusHours(1));
                v.setEndTime(LocalDateTime.now().plusDays(1));
                v.setCreateTime(LocalDateTime.now());
                v.setUpdateTime(LocalDateTime.now());
                voucherService.addSeckillVoucher(v);
                log.info("=== [SeckillSeeder] 创建秒杀券 voucherId={} stock={} ===", v.getId(), stock);
            }
        }

        resetSeckillRedis();
    }

    /**
     * 每次重启重置 Redis 库存 + 清已购 Set，保证压测基线一致。
     */
    private void resetSeckillRedis() {
        for (int stock : STOCKS) {
            String title = "压测秒杀券-" + stock;
            List<Voucher> vouchers = voucherService.query().eq("title", title).list();
            for (Voucher v : vouchers) {
                SeckillVoucher sv = seckillVoucherService.getById(v.getId());
                if (sv == null) continue;
                redisUtils.delete(SECKILL_ORDER_KEY + v.getId());
                redisUtils.saveSeckillVoucherToRedis(sv);
                log.info("=== [SeckillSeeder] 预热秒杀库存 voucherId={} stock={} 已购Set已清 ===", v.getId(), sv.getStock());
            }
        }
    }
}
