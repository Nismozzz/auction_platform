# 校园闲置物品限时竞拍与交易平台

按设计文档实施的后端项目。使用 JDK 21、Spring Boot 3.5、JdbcTemplate、MySQL 8 和 Redis 7，金额统一为整数分。当前 API 使用演示身份请求头 `X-User-Id`，它只用于本地开发，尚未接校园认证。

## 已实现

- P0：竞拍发布、校区/状态筛选、详情、出价历史；竞拍表、状态日志、请求幂等表、出价表和 Outbox 表；卖家禁止自竞拍；时间窗口和状态由数据库约束。
- P1：同一事务内执行版本 CAS、写入不可变出价事实、完成幂等结果和记录 Outbox。唯一键保障请求与竞拍版本不重复。出价必须达到当前价加最低加价幅度。重复请求 ID 且参数相同会返回已保存结果，参数不同返回冲突。
- P2：发布时将到期事件写入 Outbox；启用 RocketMQ 后，到期前由投递器发送定时消息，数据库扫描负责兜底。消费者和扫描任务通过同一个事务裁决为 `ENDED_UNSOLD` 或 `ENDED_AWAITING_PAYMENT`，并记录状态日志和结束事件。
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

## RocketMQ 拍品到期

`docker compose up -d --build` 会启动 RocketMQ NameServer、带 gRPC Proxy 的 Broker 和初始化容器，创建 `auction-expiry` 延迟主题及 `auction-expiry-workers` 消费组。服务端默认通过内部地址 `rocketmq:8081` 连接，管理和消息端口仅在 Compose 网络内使用。可以用 `docker compose logs rocketmq-init backend` 检查初始化和投递。

投递器扫描一小时内到期的 `AUCTION_END`，使用 `available_at` 作为定时送达时间，收到 Broker 确认后将 Outbox 标为 `SENT`。应用在确认后、更新 Outbox 前退出可能产生重复投递。消费者按 MySQL 的截止时间、状态和版本裁决，已结束的拍品直接确认消息，过早到达或处理失败的消息交给 RocketMQ 重试。到期扫描仍会兜底，Compose 默认每 5 秒扫描一次，付款超时扫描仍使用原配置。

从宿主机直接运行后端时，默认关闭 RocketMQ。接入已有 Broker 时，先创建上述主题和消费组，再设置 `AUCTION_ROCKETMQ_ENABLED=true` 和 `AUCTION_ROCKETMQ_ENDPOINTS=<Proxy 地址:端口>`，需要 TLS 时设置 `AUCTION_ROCKETMQ_SSL=true`。仅启动 MySQL 扫描模式可以运行 `AUCTION_ROCKETMQ_ENABLED=false docker compose up -d --build backend frontend`。压测 Compose 环境默认使用数据库扫描。

## 压测

以下数据来自本机隔离 Docker 环境，客户端、应用和依赖服务共用宿主机。

### 列表分页优化前后对比

列表接口使用同一校区的 500 条拍品，采用 `hey` 闭环模型，50 / 100 / 200 / 400 / 800 并发各跑三轮，每档预热 15 秒、采样 60 秒。成功 QPS 按 HTTP 200 数除以实测时间计算，P99 为响应耗时分位数。

优化前调用全量接口 `GET /api/auctions?campusId=...`，每次返回 500 条。优化后调用 `GET /api/auctions/page?campusId=...&limit=24`，使用 `(end_at, auction_id)` 游标分页，仅返回卡片所需字段和最多 80 个字符的摘要。

| 并发 | 优化前 QPS | 优化后 QPS | 吞吐提升 | 优化前 P99 | 优化后 P99 | P99 降幅 |
|---:|---:|---:|---:|---:|---:|---:|
| 50 | 804.1 | 9,066.6 | **11.28 倍** | 160.5 ms | 19.6 ms | **87.8%** |
| 100 | 597.6 | 7,093.1 | **11.87 倍** | 270.8 ms | 53.8 ms | **80.1%** |
| 200 | 608.8 | 7,184.6 | **11.80 倍** | 465.4 ms | 117.4 ms | **74.8%** |
| 400 | 624.6 | 7,312.4 | **11.71 倍** | 916.6 ms | 192.5 ms | **79.0%** |
| 800 | 625.4 | 7,306.2 | **11.68 倍** | 2,008.4 ms | 265.9 ms | **86.8%** |

优化前 JSON 响应为 171,387 字节，优化后首屏为 5,963 字节，响应体减少 **96.52%**。MySQL `EXPLAIN ANALYZE` 显示，全量查询读取并排序 500 行，分页首屏沿联合索引读取 25 行，其中 1 行用于判断是否还有下一页。

五档的优化前后请求均没有 HTTP 非 200 响应。高并发阶段出现了 `hey` 客户端连接错误，优化前累计更多，优化后在 800 并发第三轮仍有 4,685 条客户端错误。这些请求没有进入 HTTP 状态统计，因此不能把它们当作业务成功。结果说明分页显著降低了单请求成本，但 400–800 并发仍受本机 CPU、连接池和客户端连接能力约束。

[完整三轮 A/B 原始结果](bench/reports/20261222T051012Z-list-comparison/README.md)

### 我的交易与我的竞拍索引优化

在同一套包含 20 万个拍品和 20 万笔订单的 MySQL 8.4 数据上对照。每个接口以 8 个并发长连接测三轮，每轮预热 1 秒、采样 3 秒。HTTP 指标取各轮中位数，底表读取行数来自 `EXPLAIN ANALYZE`。

| 场景 | 接口 P95 | P95 降幅 | 请求/秒 | MySQL 底表读取行数 |
|---|---:|---:|---:|---:|
| 我的交易，同样全量返回 677 笔 | 83.85 → 11.23 ms | **86.6%** | 124 → 1,112 | 200,000 → 707 |
| 我的交易，原全量 → 新首屏 24 笔 | 83.85 → 1.64 ms | **98.0%** | 124 → 7,652 | 200,000 → 52 |
| 我的竞拍，同为首屏 24 条 | 77.39 → 1.80 ms | **97.7%** | 112 → 7,225 | 18,000 → 56 |

两条查询分别按用户身份拆分，使用对应的联合索引查找，再合并去重。交易首屏还受益于游标分页，未压缩响应从 144,105 字节降到 5,166 字节。分页结果拼接后与优化前逐条一致。8 并发持续切换领先买家的短测中，成功出价从 2,053 到 2,096 笔/秒，P95 从 5.36 到 5.00 ms。本轮未观察到写入退化，测试无法单独量化新索引的维护成本。 [完整索引对照报告](bench/reports/20261224-user-list-indexes.md)

### RocketMQ 到期裁决对照

使用单 Broker RocketMQ 5.3.3，每轮 200 件拍品同时到期，每组两轮。延迟按 MySQL 状态日志时间减去拍品截止时间计算。

| 配置 | P50 | P95 | P99 |
|---|---:|---:|---:|
| 仅 MySQL，每 1 秒扫描 | 968 ms | 2,123 ms | 2,142 ms |
| 仅 MySQL，每 5 秒扫描 | 4,157 ms | 9,419 ms | 9,441 ms |
| RocketMQ + MySQL 每 5 秒兜底 | 510 ms | 1,219 ms | **1,240 ms** |

相比每秒扫描 MySQL，到期裁决 P99 降低 **42.1%**。RocketMQ 组的 400 件拍品均由消费者完成裁决，数据库校验未发现提前裁决、漏单或重复订单。128 并发热点出价的尖峰 P99 中位数从 90.05 ms 到 86.47 ms，各轮波动范围重叠。Broker（含 Proxy）与 NameServer 内存快照合计为 1,069–1,070 MiB。 [完整 RocketMQ 对照报告](bench/reports/20261223-rocketmq-expiry.md)

### 其他关键场景

- **热点出价裁决**。128 / 500 / 1,000 / 2,000 并发各测三轮，12 轮均只有 1 次成功出价。2,000 并发每轮服务端收齐并完成全部请求，1 笔成功、1,999 笔返回业务冲突，MySQL 校验零违规。 [S1 报告](bench/reports/20261221T154402Z-1c9501f0.md)
- **模拟资金并发**。32 并发重复支付仅扣款一次，重复交接仅结算一次。支付截止竞态复测中 32 次请求均返回 HTTP 409，账本与钱包对账零违规。 [S4 报告](bench/reports/20261221T152026Z-19f01049.md)

### 详情缓存开关对照

32 并发、100 个拍品，预热 2 秒后采样约 3 秒。四组开启缓存的采样均为 **100% Redis 命中、零详情回源查询**，且未观察到写后旧版本。

| 负载 | 关闭 → 开启吞吐 | 变化 | P99 关闭 → 开启 |
|---|---:|---:|---:|
| 均匀只读 | 10,344 → 17,678 QPS | +70.9% | 12.04 → 5.21 ms |
| 热点只读 | 17,327 → 18,268 QPS | +5.4% | 4.63 → 4.18 ms |
| 均匀读写 | 9,152 → 8,815 操作/秒 | −3.7% | 17.99 → 20.96 ms |
| 热点读写 | 8,955 → 11,220 操作/秒 | +25.3% | 17.09 → 14.13 ms |

### 可能的瓶颈

- **高并发连接与 CPU**。分页后 400–800 并发的客户端错误和 P99 上升表明，瓶颈已经从单请求数据量转向并发连接处理、应用 CPU、Hikari 获取连接排队和本机资源竞争。
- **分页关键词搜索**。当前关键词使用 `LOCATE` 匹配标题和描述，无法直接利用普通 B-Tree 索引。搜索流量增大后应单独评估全文索引或搜索服务。
- **热点出价行竞争**。同一拍品的 CAS 更新集中在一行，2,000 并发尖峰的 P99 为 601–1,037 ms。写事务、行锁等待和提交后缓存刷新需要分别剖析。

复跑正式对照使用 `python3 /tmp/auction-list-compare.py`，其他场景及参数见 [压测套件说明](bench/README.md)。


## 当前边界

RocketMQ 单 Broker 的 Compose 配置用于本地开发。P3 使用模拟余额，没有真实支付能力。身份和校区资格仍由演示请求头提供，不能代表校园认证或生产权限控制。

支付 API 为 `POST /api/trades/{tradeId}/pay`。买家和卖家都调用 `POST /api/trades/{tradeId}/handoff/confirm` 确认后才结算。演示钱包初始余额为 1000 元，用户 ID 为 1001、1002、2001、2002。查询钱包使用 `GET /api/me/wallet`。Prometheus 指标位于 `/actuator/prometheus`，健康检查位于 `/actuator/health`。
