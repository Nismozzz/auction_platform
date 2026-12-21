# 校园闲置物品限时竞拍与交易平台

按设计文档实施的后端项目。使用 JDK 21、Spring Boot 3.5、JdbcTemplate、MySQL 8 和 Redis 7，金额统一为整数分。当前 API 使用演示身份请求头 `X-User-Id`，它只用于本地开发，尚未接校园认证。

## 已实现

- P0：竞拍发布、校区/状态筛选、详情、出价历史；竞拍表、状态日志、请求幂等表、出价表和 Outbox 表；卖家禁止自竞拍；时间窗口和状态由数据库约束。
- P1：同一事务内执行版本 CAS、写入不可变出价事实、完成幂等结果和记录 Outbox。唯一键保障请求与竞拍版本不重复。出价必须达到当前价加最低加价幅度。重复请求 ID 且参数相同会返回已保存结果，参数不同返回冲突。
- P2：发布时将到期事件写入 Outbox；Worker 对到期竞拍进行数据库扫描，通过状态与版本条件更新裁决为 `ENDED_UNSOLD` 或 `ENDED_AWAITING_PAYMENT`，并记录状态日志和结束事件。重复/迟到扫描由终态条件自然幂等。
- P3：到期后唯一生成交易单；买家支付冻结模拟余额，买卖双方分别确认线下交接后结算；未支付订单超时关闭。账户快照和不可变账本在同一事务更新，账本业务号唯一。
- P4：竞拍详情使用 Cache Aside；Redis 写入用 Lua 校验单调版本，缓存故障回源 MySQL；Worker 周期抽样比对数据库并修复缺失或落后缓存。
- P5：接入 Actuator、Prometheus 指标和只读对账任务，覆盖钱包快照、账本平衡、结束竞拍与交易单关系及完成态一致性。发现差异只记录指标和错误日志，不自动改写业务事实。

## Docker 部署

在项目根目录启动前端、后端、MySQL 和 Redis：

```bash
docker compose up -d --build --wait
docker compose ps
```

浏览器打开 `http://localhost:5173`。Nginx 将 `/api/` 代理到后端，`http://localhost:5173/healthz` 返回应用和依赖的健康状态。各宿主机端口仅绑定到回环地址，这套配置用于本机演示。MySQL 数据保存在 `auction-mysql` 卷中，`docker compose down` 停止服务并保留数据。

## 本地开发

```bash
docker compose up -d mysql redis
mvn spring-boot:run
```

默认 MySQL 端口为 3307，应用连接配置在 `application.yml` 中。可通过 `DB_URL`、`DB_USER`、`DB_PASSWORD` 覆盖。启动时自动创建表。

另开终端启动前端：

```bash
cd frontend
npm ci
npm run dev
```

浏览器打开 `http://localhost:5173`。Vite 将 `/api` 请求代理到 `http://localhost:8080`。侧栏可切换演示用户，默认身份为卖家 `1001`。

发布示例：

```bash
curl -X POST http://localhost:8080/api/auctions \
  -H 'Content-Type: application/json' -H 'X-User-Id: 1001' \
  -d '{"campusId":1,"title":"二手显示器","description":"成色良好","startingPriceCents":10000,"minIncrementCents":500,"startAt":"2026-12-20T00:00:00Z","endAt":"2026-12-21T00:00:00Z"}'
```

出价需从详情读取 `version`，并为同一操作持久复用 UUID：

```bash
curl -X POST http://localhost:8080/api/auctions/1/bids \
  -H 'Content-Type: application/json' -H 'X-User-Id: 2001' \
  -H 'X-Request-Id: 607cb249-67df-4f46-9516-591e6f6fe6a4' \
  -d '{"amountCents":10500,"expectedVersion":0}'
```

请求结果查询：`GET /api/bid-requests/{requestId}`，同样需要 `X-User-Id`。

## 压测

使用 `bash bench/suite.sh all 32 3 100 2` 在隔离 Docker 环境中运行 S1–S6。正式基准、单场景参数及报告口径见 [压测套件说明](bench/README.md)。

启动 Docker 服务后，在项目根目录用 JDK 21 运行 `bash bench/run.sh 32 3`。两个参数分别是最高并发数、每档持续秒数。场景、指标口径和数据保留方式见 [压测说明](bench/README.md)。

## 压测复测结果

2026-12-21 在本机独立 Docker Compose 环境 `auction-bench` 复测 S3 和 S4，共 9 份报告通过。客户端使用 Java 21.0.13.1，macOS arm64，10 个逻辑 CPU。报告记录的版本是 `da6d2ef` 加当时的工作区修改。本轮实测范围为 S3、S4。

```bash
bash bench/suite.sh s3 32 3 100 2
bash bench/suite.sh s4 32 3 100 2
```

### S3 详情缓存开关对照

每组 100 个拍品，32 并发，先清理详情键并测首次读取，再预热 2 秒并采样约 3 秒。只读组的操作速率为详情 QPS，混合组的一次操作可包含详情、出价和写后详情验证。下表按本轮关闭缓存的结果计算吞吐变化。

| 负载 | 关 → 开（操作/秒） | 吞吐变化 | P99 关 → 开（ms） | 原始报告 |
| --- | --- | --- | --- | --- |
| 均匀只读 | 10,343.7 → 17,678.4 | +70.9% | 12.04 → 5.21 | [关闭](bench/reports/20261221T151701Z-922ff790.md) · [开启](bench/reports/20261221T151823Z-af7bc421.md) |
| 热点只读 | 17,326.9 → 18,267.8 | +5.4% | 4.63 → 4.18 | [关闭](bench/reports/20261221T151718Z-f4e42b4d.md) · [开启](bench/reports/20261221T151840Z-7271c433.md) |
| 均匀读写 | 9,151.5 → 8,814.6 | -3.7% | 17.99 → 20.96 | [关闭](bench/reports/20261221T151734Z-0b4b117f.md) · [开启](bench/reports/20261221T151857Z-64420a6a.md) |
| 热点读写 | 8,954.8 → 11,219.9 | +25.3% | 17.09 → 14.13 | [关闭](bench/reports/20261221T151801Z-7fb88554.md) · [开启](bench/reports/20261221T151927Z-fc66deec.md) |

四组开启缓存的预热后窗口均达到 **100% 命中、零缓存错误、零详情路径数据库回源**。均匀读写组的吞吐下降 3.7%，P99 上升至 20.96 ms。详情查询计数覆盖出价流程内部调用详情的查询，范围限于详情回源，业务事务和缓存刷新仍可能访问 MySQL。关闭缓存时没有 Redis 查找，命中率为 N/A。

**预热后完整采样**

| 负载 | 缓存 | 样本 | 耗时（秒） | 操作/秒 | HTTP 200 操作/秒 | P50（ms） | P95（ms） | P99（ms） | 启动时差（ms） | 状态计数 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 均匀只读 | 关 | 31050 | 3.002 | 10343.7 | 10343.7 | 2.27 | 6.22 | 12.04 | 0.56 | {200=31050} |
| 均匀只读 | 开 | 53057 | 3.001 | 17678.4 | 17678.4 | 1.61 | 3.27 | 5.21 | 0.44 | {200=53057} |
| 热点只读 | 关 | 52001 | 3.001 | 17326.9 | 17326.9 | 1.68 | 3.03 | 4.63 | 0.43 | {200=52001} |
| 热点只读 | 开 | 54824 | 3.001 | 18267.8 | 18267.8 | 1.62 | 2.69 | 4.18 | 0.31 | {200=54824} |
| 均匀读写 | 关 | 27490 | 3.004 | 9151.5 | 9151.5 | 2.22 | 12.59 | 17.99 | 0.40 | {200=27490} |
| 均匀读写 | 开 | 26498 | 3.006 | 8814.6 | 8814.6 | 2.16 | 13.91 | 20.96 | 0.59 | {200=26498} |
| 热点读写 | 关 | 26922 | 3.006 | 8954.8 | 8351.5 | 2.45 | 11.37 | 17.09 | 0.39 | {200=25108, 409=1814} |
| 热点读写 | 开 | 33725 | 3.006 | 11219.9 | 10432.1 | 1.97 | 9.64 | 14.13 | 0.36 | {200=31357, 409=2368} |

**首次读取**

每组 32 并发、32 个样本，全部返回 HTTP 200，操作/秒与成功/秒相同。

| 负载 | 缓存 | 耗时（秒） | 操作/秒 | 成功/秒 | P50（ms） | P95（ms） | P99（ms） | 启动时差（ms） |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 均匀只读 | 关 | 0.020 | 1632.7 | 1632.7 | 12.74 | 15.35 | 15.45 | 1.53 |
| 均匀只读 | 开 | 0.025 | 1283.2 | 1283.2 | 19.08 | 23.26 | 23.35 | 1.38 |
| 热点只读 | 关 | 0.011 | 2990.2 | 2990.2 | 7.35 | 8.61 | 9.39 | 1.36 |
| 热点只读 | 开 | 0.019 | 1658.2 | 1658.2 | 14.98 | 17.45 | 17.58 | 1.38 |
| 均匀读写 | 关 | 0.011 | 2798.2 | 2798.2 | 8.62 | 9.86 | 9.86 | 4.08 |
| 均匀读写 | 开 | 0.012 | 2768.4 | 2768.4 | 8.78 | 9.97 | 9.99 | 1.07 |
| 热点读写 | 关 | 0.012 | 2628.9 | 2628.9 | 9.07 | 10.10 | 10.29 | 2.28 |
| 热点读写 | 开 | 0.011 | 2916.4 | 2916.4 | 8.39 | 9.41 | 9.63 | 1.19 |

**缓存、数据库与出价计数**

| 负载 | 缓存 | 命中/查找 | 命中率 | 缓存失败 | 详情路径 DB 查询 | 每千次详情成功触发 DB 查询 | 详情成功 | 出价成功 | 出价冲突 | 出价成功/秒 | 写后旧版本 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 均匀只读 | 关 | 0/0 | N/A | 0 | 31050 | 1000.0 | 31050 | 0 | 0 | 0.0 | 0 |
| 均匀只读 | 开 | 53057/53057 | 100.00% | 0 | 0 | 0.0 | 53057 | 0 | 0 | 0.0 | 0 |
| 热点只读 | 关 | 0/0 | N/A | 0 | 52001 | 1000.0 | 52001 | 0 | 0 | 0.0 | 0 |
| 热点只读 | 开 | 54824/54824 | 100.00% | 0 | 0 | 0.0 | 54824 | 0 | 0 | 0.0 | 0 |
| 均匀读写 | 关 | 0/0 | N/A | 0 | 32988 | 1090.9 | 30239 | 2749 | 0 | 915.2 | 0 |
| 均匀读写 | 开 | 31798/31798 | 100.00% | 0 | 0 | 0.0 | 29148 | 2650 | 0 | 881.5 | 0 |
| 热点读写 | 关 | 0/0 | N/A | 0 | 30492 | 1096.8 | 27800 | 878 | 1814 | 292.0 | 0 |
| 热点读写 | 开 | 38103/38103 | 100.00% | 0 | 0 | 0.0 | 34730 | 1005 | 2368 | 334.4 | 0 |

八组报告均完成 100/100 的详情与 MySQL 版本复核，写后旧版本计数均为 0。混合组的 HTTP 200 操作包含读请求，实际成功出价按上表单列。

### S4 模拟资金并发

本轮在 32 峰值并发下验证重复支付、重复确认交接、共享及独立钱包的并行支付和结算、余额不足、支付与到期竞争。表内速率为各批次实测值，重复支付的 HTTP 200 含幂等返回，并行结算的一次操作含双方确认。 [S4 原始报告](bench/reports/20261221T152026Z-19f01049.md)

| 场景 | 并发 | 样本 | 耗时（秒） | 操作/秒 | HTTP 200 操作/秒 | P50（ms） | P95（ms） | P99（ms） | 启动时差（ms） | 状态计数 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 重复支付 | 32 | 32 | 0.018 | 1786.8 | 1786.8 | 12.09 | 14.36 | 14.97 | 2.20 | {200=32} |
| 同单重复交接 | 32 | 32 | 0.015 | 2080.5 | 130.0 | 10.89 | 14.68 | 15.29 | 0.81 | {200=2, 409=30} |
| 共享钱包并行支付 | 32 | 32 | 0.035 | 921.4 | 921.4 | 17.87 | 33.42 | 34.63 | 1.09 | {200=32} |
| 共享钱包并行结算 | 32 | 32 | 0.059 | 542.3 | 542.3 | 41.38 | 57.07 | 57.77 | 1.41 | {200=32} |
| 独立钱包并行支付 | 32 | 32 | 0.014 | 2218.7 | 2218.7 | 9.78 | 13.19 | 13.88 | 0.70 | {200=32} |
| 独立钱包并行结算 | 32 | 32 | 0.031 | 1023.3 | 1023.3 | 24.02 | 30.67 | 30.79 | 0.85 | {200=32} |
| 共享钱包余额不足 | 2 | 2 | 0.003 | 754.3 | 377.2 | 2.12 | 2.62 | 2.62 | 0.02 | {200=1, 409=1} |
| 支付与到期竞争 | 32 | 32 | 3.928 | 8.1 | 0.0 | 3919.62 | 3926.72 | 3927.04 | 0.60 | {409=32} |

上一轮支付与到期竞争为 32 次 HTTP 200，`funds_ledger_and_state` 有 1 条违规。本轮 32 次均返回 HTTP 409，该校验和钱包对账均为零违规。共用付款截止时间为 `2026-12-21T15:20:51.867000Z`，两个待处理订单在 `15:20:52Z` 的采样点均未完成，`15:20:53Z` 的采样点已全部进入预期终态。竞态组延迟包含客户端等待截止时间。 [上一轮 S4 报告](bench/reports/20261221T150451Z-65413c2b.md)

### SQL 校验与资源快照

以下各项为违规数，按报告运行编号核对。SQL 内按场景启用适用的检查，例如资金账本及钱包对账针对 S4。

| SQL 检查 | S3 八组 | S4 |
| --- | --- | --- |
| `seed_count` | 各组 0 | 0 |
| `leader_mismatch` | 各组 0 | 0 |
| `bid_sequence_and_cutoff` | 各组 0 | 0 |
| `bid_request_record_outbox` | 各组 0 | 0 |
| `hotspot_replay_count` | 各组 0 | 0 |
| `expiry_state_order_event` | 各组 0 | 0 |
| `funds_ledger_and_state` | 各组 0 | 0 |
| `wallet_reconciliation` | 各组 0 | 0 |

资源快照包含场景运行前后的容器 CPU 和内存、MySQL 全局计数器、Hikari 活跃和等待连接数、应用进程 CPU。快照包含造数和预热等阶段的影响。

<details>
<summary>展开 9 份报告的资源快照（运行前 → 运行后）</summary>

**均匀只读 · 缓存关**

```text
auction-bench-backend-1 1.36% 374.6MiB / 7.748GiB
auction-bench-mysql-1 4.07% 483.7MiB / 7.748GiB
auction-bench-redis-1 0.26% 9.859MiB / 7.748GiB
Com_select	2438
Questions	3317
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 0.0

---
auction-bench-backend-1 0.84% 499.3MiB / 7.748GiB
auction-bench-mysql-1 0.65% 486MiB / 7.748GiB
auction-bench-redis-1 0.21% 10.23MiB / 7.748GiB
Com_select	44981
Questions	46473
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 0.0037523452157598503
```

**均匀只读 · 缓存开**

```text
auction-bench-backend-1 1.89% 382.6MiB / 7.748GiB
auction-bench-mysql-1 1.24% 505.9MiB / 7.748GiB
auction-bench-redis-1 0.17% 10.39MiB / 7.748GiB
Com_select	226924
Questions	288754
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 0.0

---
auction-bench-backend-1 1.56% 504.5MiB / 7.748GiB
auction-bench-mysql-1 0.65% 506.6MiB / 7.748GiB
auction-bench-redis-1 0.24% 10.04MiB / 7.748GiB
Com_select	227316
Questions	289757
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 0.0026365348399246705
```

**热点只读 · 缓存关**

```text
auction-bench-backend-1 1.03% 498.7MiB / 7.748GiB
auction-bench-mysql-1 3.53% 487.7MiB / 7.748GiB
auction-bench-redis-1 0.19% 10.43MiB / 7.748GiB
Com_select	45208
Questions	46914
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 5.792400370713623E-4

---
auction-bench-backend-1 1.21% 538.3MiB / 7.748GiB
auction-bench-mysql-1 0.59% 488.3MiB / 7.748GiB
auction-bench-redis-1 0.22% 10.5MiB / 7.748GiB
Com_select	124051
Questions	126368
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 0.0018463810930576072
```

**热点只读 · 缓存开**

```text
auction-bench-backend-1 0.92% 503.8MiB / 7.748GiB
auction-bench-mysql-1 0.64% 506.6MiB / 7.748GiB
auction-bench-redis-1 0.21% 10.02MiB / 7.748GiB
Com_select	227545
Questions	290202
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 8.18330605564648E-4

---
auction-bench-backend-1 0.65% 526.4MiB / 7.748GiB
auction-bench-mysql-1 3.98% 507.3MiB / 7.748GiB
auction-bench-redis-1 0.19% 10.23MiB / 7.748GiB
Com_select	227872
Questions	291140
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 0.00150093808630394
```

**均匀读写 · 缓存关**

```text
auction-bench-backend-1 0.58% 538.2MiB / 7.748GiB
auction-bench-mysql-1 0.68% 489.5MiB / 7.748GiB
auction-bench-redis-1 0.23% 10.16MiB / 7.748GiB
Com_select	124280
Questions	126811
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 3.5373187124159886E-4

---
auction-bench-backend-1 0.84% 558.8MiB / 7.748GiB
auction-bench-mysql-1 3.90% 495.6MiB / 7.748GiB
auction-bench-redis-1 0.24% 10.77MiB / 7.748GiB
Com_select	178937
Questions	215495
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 0.0011198208286674132
```

**均匀读写 · 缓存开**

```text
auction-bench-backend-1 0.39% 526MiB / 7.748GiB
auction-bench-mysql-1 3.67% 507MiB / 7.748GiB
auction-bench-redis-1 0.23% 10.21MiB / 7.748GiB
Com_select	228117
Questions	291599
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 5.81192607230036E-4

---
auction-bench-backend-1 0.59% 545.9MiB / 7.748GiB
auction-bench-mysql-1 5.36% 512.9MiB / 7.748GiB
auction-bench-redis-1 0.19% 10.16MiB / 7.748GiB
Com_select	232211
Questions	326056
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 0.0014958863126402393
```

**热点读写 · 缓存关**

```text
auction-bench-backend-1 1.03% 554.6MiB / 7.748GiB
auction-bench-mysql-1 3.86% 499.2MiB / 7.748GiB
auction-bench-redis-1 0.19% 9.637MiB / 7.748GiB
Com_select	179198
Questions	215980
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 3.2776138970829236E-4

---
auction-bench-backend-1 0.50% 566MiB / 7.748GiB
auction-bench-mysql-1 3.68% 501.4MiB / 7.748GiB
auction-bench-redis-1 0.23% 10.59MiB / 7.748GiB
Com_select	226629
Questions	288189
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 0.0011273957158962795
```

**热点读写 · 缓存开**

```text
auction-bench-backend-1 0.89% 545.5MiB / 7.748GiB
auction-bench-mysql-1 3.99% 517.2MiB / 7.748GiB
auction-bench-redis-1 0.26% 10.23MiB / 7.748GiB
Com_select	232497
Questions	326568
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 4.286326618088298E-4

---
auction-bench-backend-1 0.71% 548.7MiB / 7.748GiB
auction-bench-mysql-1 1.58% 518.9MiB / 7.748GiB
auction-bench-redis-1 0.23% 10.09MiB / 7.748GiB
Com_select	234245
Questions	356945
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 0.001504324934185784
```

**S4 · 模拟资金并发**

```text
auction-bench-backend-1 0.51% 547MiB / 7.748GiB
auction-bench-mysql-1 0.78% 519.4MiB / 7.748GiB
auction-bench-redis-1 0.26% 9.793MiB / 7.748GiB
Com_select	234648
Questions	357679
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 5.868200222991608E-4

---
auction-bench-backend-1 0.76% 547.3MiB / 7.748GiB
auction-bench-mysql-1 3.63% 519.9MiB / 7.748GiB
auction-bench-redis-1 0.25% 10.71MiB / 7.748GiB
Com_select	235937
Questions	361993
Threads_running	2
hikaricp_connections_active{pool="HikariPool-1"} 0.0
hikaricp_connections_pending{pool="HikariPool-1"} 0.0
process_cpu_usage 0.006274181742131129
```

</details>

## 压测问题与修复

### 1. Redis 缓存命中率为 0%

- **问题**：S3 开启缓存的四组场景命中率均为 `0.00%`，每次详情查询都回源 MySQL。
- **原因**：`AuctionDetailCache.put()` 通过 `StringRedisTemplate` 执行 Lua 脚本时，直接传入了 `long`（自动装箱为 `Long`）类型的 `version` 和 `TTL`，触发 `StringRedisSerializer` 的 `ClassCastException`；异常被 `catch` 吞掉，而压测脚本未采集 `auction_cache_failure_total`，导致写入静默失败。
- **解决**：将 `redis.execute(VERSIONED_WRITE, ...)` 的数值参数显式转为 `String`（`Long.toString(...)`），并在压测指标中补充 `auction_cache_failure_total`。修复后四组开启缓存的 S3 场景命中率均为 `100.00%`，缓存失败为 `0`，详情路径 DB 查询为 `0`，版本对比 `100 / 100` 通过。

### 2. 支付截止时间存在竞态

- **问题**：S4 支付与到期竞争场景下，超过 `payment_deadline` 的支付仍可能成功，导致 `PAY_FREEZE` 账本记录的 `created_at >= payment_deadline`，`funds_ledger_and_state` 校验失败。
- **原因**：关单依赖 `AuctionExpiryWorker` 每 `1000ms` 轮询扫描，而 `TradeService.pay()` 未校验 `payment_deadline`，在关单任务尚未提交 `PAYMENT_EXPIRED` 前仍会放行扣款；同时账本使用默认 `CURRENT_TIMESTAMP(3)`，与状态更新时刻可能跨毫秒。
- **解决**：在 `TradeService.pay()` 持有 `trade_order` 行锁后，先执行 `UPDATE trade_order ... WHERE status='AWAITING_PAYMENT' AND payment_deadline>CURRENT_TIMESTAMP(3)`，再扣减钱包；将更新得到的 `updated_at` 显式写入 `wallet_ledger.created_at`，与 `expirePayment()` 共用 MySQL 时钟严格互斥。修复后 S4 压测的支付与到期竞争及全部 8 项 MySQL 不变式校验均通过。

## 当前边界

P2 的 Outbox 持久化和数据库到期扫描已实现，独立 RocketMQ 定时消息投递/消费适配器尚未接入，因此到期裁决目前依赖数据库扫描。P3 使用模拟余额，没有真实支付能力。身份和校区资格仍由演示请求头提供，不能代表校园认证或生产权限控制。

支付 API 为 `POST /api/trades/{tradeId}/pay`。买家和卖家都调用 `POST /api/trades/{tradeId}/handoff/confirm` 确认后才结算。演示钱包初始余额为 1000 元，用户 ID 为 1001、1002、2001、2002。查询钱包使用 `GET /api/me/wallet`。Prometheus 指标位于 `/actuator/prometheus`，健康检查位于 `/actuator/health`。
