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

在本机隔离 Docker 环境 `auction-bench` 运行，压测客户端与应用、MySQL 和 Redis 共用宿主机。以下为各场景的最近一次实测。

- **S1 热点出价裁决**。128 / 500 / 1,000 / 2,000 并发各测三轮，每轮所有买家对同一拍品提交同一版本。12 轮均通过，2,000 并发档每轮服务端收齐并完成全部请求，仅 1 笔成功，另外 1,999 笔返回业务冲突。MySQL 校验零违规，2,000 并发档三轮 P99 为 601–1,037 ms。 [S1 报告](bench/reports/20261221T154402Z-1c9501f0.md)
- **S2 列表容量**。固定每次返回 500 个拍品，50 / 100 / 200 / 400 / 800 并发各跑三轮，每档采样 60 秒。累计 **862,853 次请求均返回 HTTP 200**，各档成功吞吐约 831–1,080 QPS。50 并发三轮 P99 为 76.18 / 76.85 / 125.54 ms，800 并发三轮 P99 为 1.18–1.69 秒。按 P99 ≤ 100 ms、非 200 比例 ≤ 1% 的标准，本轮没有连续三轮达标的并发档位。 [S2 报告](bench/reports/20261221T154438Z-2616dbb5.md)
- **S4 模拟资金并发**。32 并发重复支付仅扣款一次，重复交接仅结算一次。支付截止竞态复测中，32 次请求均返回 HTTP 409，账本与钱包对账零违规。 [S4 报告](bench/reports/20261221T152026Z-19f01049.md)

### S3 详情缓存开关对照

32 并发、100 个拍品，预热 2 秒后采样约 3 秒。开启缓存后，四组采样均为 **100% Redis 命中、零详情回源查询**，且未观察到写后旧版本。只读组吞吐为详情 QPS，读写组吞吐为业务操作/秒。

| 负载 | 关闭 → 开启吞吐 | 变化 | P99 关闭 → 开启（ms） | 报告 |
|---|---:|---:|---:|---|
| 均匀只读 | 10,344 → 17,678 | +70.9% | 12.04 → 5.21 | [关](bench/reports/20261221T151701Z-922ff790.md) · [开](bench/reports/20261221T151823Z-af7bc421.md) |
| 热点只读 | 17,327 → 18,268 | +5.4% | 4.63 → 4.18 | [关](bench/reports/20261221T151718Z-f4e42b4d.md) · [开](bench/reports/20261221T151840Z-7271c433.md) |
| 均匀读写 | 9,152 → 8,815 | −3.7% | 17.99 → 20.96 | [关](bench/reports/20261221T151734Z-0b4b117f.md) · [开](bench/reports/20261221T151857Z-64420a6a.md) |
| 热点读写 | 8,955 → 11,220 | +25.3% | 17.09 → 14.13 | [关](bench/reports/20261221T151801Z-7fb88554.md) · [开](bench/reports/20261221T151927Z-fc66deec.md) |

### 可能的瓶颈

- **列表全量查询与响应生成**。S2 吞吐在约千级 QPS 附近趋平，尾延迟随并发上升。列表每次从 MySQL 查询并返回全部 500 条匹配记录，行映射、JSON 序列化和响应传输均可能增加单请求成本。复测时可固定数据集，对比全量返回和分页返回，并用 `EXPLAIN ANALYZE` 核对扫描行数和排序成本。
- **应用 CPU 与数据库连接等待**。S2 资源采样中后端容器 CPU 峰值约 412%（约 4.1 个逻辑核心的用量），Hikari 活跃连接一度达到 10 个，等待线程峰值为 104。CPU 开销和取连接排队都可能推高 P99，仍需结合 CPU 剖析、连接获取耗时和 SQL 执行耗时定位。 [S2 资源时序](bench/reports/20261221T154438Z-2616dbb5.resources.txt)
- **热点写入竞争**。同一拍品的 CAS 更新集中在一行，2,000 并发尖峰的 P99 超过 600 ms。均匀读写开启缓存后，详情回源降到零，操作速率仍下降 3.7%。写事务、热点行锁等待和提交后同步刷新缓存的成本可分别测量。

复跑使用 `bash bench/suite.sh s1-spike` 和 `bash bench/suite.sh s2-capacity`。其他场景及参数见 [压测套件说明](bench/README.md)。

## 当前边界

P2 的 Outbox 持久化和数据库到期扫描已实现，独立 RocketMQ 定时消息投递/消费适配器尚未接入，因此到期裁决目前依赖数据库扫描。P3 使用模拟余额，没有真实支付能力。身份和校区资格仍由演示请求头提供，不能代表校园认证或生产权限控制。

支付 API 为 `POST /api/trades/{tradeId}/pay`。买家和卖家都调用 `POST /api/trades/{tradeId}/handoff/confirm` 确认后才结算。演示钱包初始余额为 1000 元，用户 ID 为 1001、1002、2001、2002。查询钱包使用 `GET /api/me/wallet`。Prometheus 指标位于 `/actuator/prometheus`，健康检查位于 `/actuator/health`。
