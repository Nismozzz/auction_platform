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

## 当前边界

P2 的 Outbox 持久化和数据库到期扫描已实现，独立 RocketMQ 定时消息投递/消费适配器尚未接入，因此到期裁决目前依赖数据库扫描。P3 使用模拟余额，没有真实支付能力。身份和校区资格仍由演示请求头提供，不能代表校园认证或生产权限控制。

支付 API 为 `POST /api/trades/{tradeId}/pay`。买家和卖家都调用 `POST /api/trades/{tradeId}/handoff/confirm` 确认后才结算。演示钱包初始余额为 1000 元，用户 ID 为 1001、1002、2001、2002。查询钱包使用 `GET /api/me/wallet`。Prometheus 指标位于 `/actuator/prometheus`，健康检查位于 `/actuator/health`。
