# 自动压测工具

2026-09-06～07 的完整执行结论见 [`docs/压测结果分析-20260906.md`](../docs/压测结果分析-20260906.md)。该报告记录纯 DB 与全缓存拐点、三轮右侧过载限流 A/B，以及百万级一人一单与 10 万条持久化失败证据。

主入口是 `run_autonomous_benchmark.ps1`。它使用独立端口 18081 管理自己启动的 Java 进程，不会关闭 IntelliJ 中的 8081 进程。

依赖启动器是 `start_project_dependencies.ps1`。它复用现有环境：WSL Redis、Windows `MySQL80`、Windows Nginx，以及 Docker Desktop 中名为 `rmqnameserver`、`rmqbroker` 的已有容器，不创建新的服务镜像。

```powershell
# 只统一启动项目依赖
.\bench\start_project_dependencies.ps1
```

## 三种模式

```powershell
# 只做 Maven、Python、Shell 和 k6 静态验证，不启动服务
.\bench\run_autonomous_benchmark.ps1 -Suite Validate

# 自动启动依赖和应用，执行小流量端到端验证
.\bench\run_autonomous_benchmark.ps1 -Suite Smoke

# 自动执行完整矩阵；预计耗时较长
.\bench\run_autonomous_benchmark.ps1 -Suite Full

# 在已有结果目录上继续正确性矩阵，失败用例会重跑
.\bench\run_autonomous_benchmark.ps1 -Suite CorrectnessResume -ResumeResultRoot '.\docs\benchmark-results\20260906-205109-autonomous'

# 只重跑限流三轮 A/B；默认高压为基线容量的 6 倍
.\bench\run_autonomous_benchmark.ps1 -Suite LimitOnly -RateLimitCapacity 5500 -RateLimitHighFactor 6
```

Full 模式自动完成：

1. 调用依赖启动器，按真实部署位置拉起 WSL Redis、MySQL80、Nginx 和已有 RocketMQ 容器。
2. 执行测试、构建 JAR，并检查应用真实启动快照。
3. 自动探测 WSL 访问 Windows 应用的可达地址，再切换 DB、Redis-shared、Redis-pool、Full 配置并重启脚本拥有的应用。
4. 自适应寻找各读取链路拐点，并执行 1000 RPS 共同负载 A/B。
5. 执行穿透、单热点冷启动和逻辑过期刷新实验。
6. 根据本轮 Full 容量自动配置令牌桶，执行三轮过载与恢复 A/B，并分别统计 200 与 429。
7. 原子生成足量 Token，为每轮创建独立秒杀券，执行有限库存正确性和有效订单容量扫描。
8. 等待 Redis 已购人数与 MySQL 订单数追平，输出逐轮对账结果。

百万级重复请求和最高 10 万条持久化属于独立的 `Correctness` / `CorrectnessResume` 矩阵，不由普通 `Full` 自动执行，避免一次常规全量测试意外延长十几分钟。

所有输出保存在 `docs/benchmark-results/<时间>-autonomous/`。异常轮次也会保留原始 k6 输出、应用日志、启动快照和最终状态。

## 安全边界

- 压测管理接口只有 `--benchmark.admin-enabled=true` 时才注册。
- 工具只创建新的测试券和订单，不自动删除历史数据库记录。
- Full 模式可能把测试用户补充到 100000，并产生较多测试券和订单；这是有意保留的可审计数据。
- 如果找不到现有容器或 3306、6379、9876、10911 未就绪，工具会在正式请求前停止。
- Nginx 默认使用 `C:\workspace4vscode\hm\nginx-1.18.0\nginx.exe`；如位置变化，可给依赖启动器传入 `-NginxExecutable`。
- `-SkipDockerDesktopStart` 可禁止脚本主动启动 Docker Desktop。
- 独立端口如有遗留进程，只会在命令行同时匹配本项目 JAR 与压测管理开关时自动清理；其他占用者会触发停止保护。
- 正常结束或异常退出都会再次检查并清理脚本启动的压测应用，不影响 IntelliJ 的 8081 实例。

## 单项调试入口

- `adaptive_capacity.py`：商铺读取自适应拐点。
- `k6_shop_ramp_steady.js`：渐进预热后只统计独立稳态窗口。
- `k6_seckill.js`：唯一 Token、业务响应分类。
- `run_seckill_case.sh`：创建独立券、执行请求、等待落库、生成 `result.json`。
- `adaptive_seckill.py`：三轮制有效订单容量拐点。
- `run_overload_case.sh`：限流开启/关闭的连续过载场景。
- `summarize_rate_limit.py`：汇总每轮各阶段数据并计算三轮中位数。

正式执行前先运行 Validate，再运行 Smoke。只有 Smoke 的 Redis、MQ、MySQL 三方对账通过，才运行 Full。
