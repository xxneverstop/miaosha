---
plan_id: 2026-12-05-01-order-mq-recovery
title: 秒杀下单结果、MQ 回查与库存恢复
status: completed
created_at: '2026-12-05'
updated_at: '2026-12-05'
build_log: docs/build-logs/2026-12-05-01-order-mq-recovery.md
---

# 秒杀下单结果、MQ 回查与库存恢复实施计划

> 待人工审查。按 S1、S2、S3 顺序实施，每一步验收后再进入下一步。

## 1. 先看结论（30 秒读懂）

订单提交后，发给 RocketMQ 的 `COMMIT` 通知和返回用户的 HTTP 响应可能各自丢失。现在接口会把部分未确定的结果报成失败，用户重试可能再下一单。进程在处理库存途中退出，也可能留下待补扣或待回补的库存。

改完后，接口会区分下单成功、明确失败和待确认。HTTP 响应丢失时，用户可以用原请求号查回原订单。MQ 的 `COMMIT` 通知丢失时，由 Broker 回查订单状态。应用退出留下的超时请求和库存差额由 S3 按原流水处理。

```text
改动前  下单 → MQ 和订单事务 → true / false → 超时重试可能创建新流水
改动后  原请求号 → 保存一笔下单流水 → 查同一笔结果 → 成功 / 明确失败 / 待确认
                          └─ Broker 回查或库存对账 → 按原流水处理库存
```

订单成功由 MySQL 订单事务证明。MySQL 库存是否同步，由消费凭证单独证明。两个结果可以在不同时间到达。

## 2. 现状、目标和边界

- `OrderController.createOrder()` 在线程池和直调分支都调用 `ItemServiceImpl.initStockLog()`，生成新的 `stockLogId`。随后 `MqProducer.transactionAsyncReduceStock()` 把回滚、未知和 `MQClientException` 都转成 `false`。线程池分支还会把 `Future.get()` 的执行异常转成通用错误。见 [OrderController](../../src/main/java/com/imooc/miaoshaproject/controller/OrderController.java)、[MqProducer](../../src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java) 和 [ItemServiceImpl](../../src/main/java/com/imooc/miaoshaproject/service/impl/ItemServiceImpl.java)。
- `OrderServiceImpl.createOrder()` 在一个 MySQL 事务里写订单、销量和 `stock_log.status=2`。现有回滚回调负责尝试回补 Redis。流水写成 `3` 的逻辑在 Producer 的 `BusinessException` 分支内，运行时异常可能让已回滚订单仍停在 `1`。见 [OrderServiceImpl](../../src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java) 和 [MqProducer](../../src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java)。
- 真实 Broker 上已有消费重投验证。同一 `stockLogId` 的 `stock_consume_log` 记录和 MySQL 扣库一起提交。此前实验通过主动请求重试制造重投，实际首次 `COMMIT` 通知丢失和进程退出仍待验证。见 [StockConsumeService](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockConsumeService.java) 和 [消费幂等实测](../build-logs/2026-11-22-01-mq-stock-consume-idempotency.md#用真实-rocketmq-对照旧版和新版)。

S1 对齐接口和 Broker 的事务结果，验证首个 `COMMIT` 未送达后的回查。S2 防止同一 HTTP 请求因为重试创建两笔订单。S3 关闭超时请求，恢复可核实的 Redis 预留和 MySQL 库存同步。三阶段都在 `stock-mode=lua`、`mq-async-sync=true` 路径验收，覆盖队列开启和直调。库存模式矩阵、一人一单和活动令牌改造由 [Roadmap v2](../roadmap/roadmap-v2.md#3-执行顺序与阶段门槛) 分阶段安排。

**关单和库存恢复分别选流水。** S2 开始记录请求认领时间，S3 可以关闭 S2 和 S3 留下的超时请求。自动回补和补扣只处理启用了新预留脚本的 S3 异步流水。S2 在旧扣减链路上遗留的库存差额逐笔核查。更早的历史流水可能已扣库却没有消费凭证，保留给人工核查。见 [基础 SQL](../../sql/miaosha.sql) 和 [消费凭证迁移](../../sql/upgrade-001-stock-consume-log.sql)。

## 3. 方案怎么工作

### 3.1 一笔下单如何得到结果

```mermaid
flowchart LR
  A[认证并读取 requestId] --> B{已有请求流水}
  B -- 有 --> H[返回该笔订单的状态]
  B -- 无 --> C[本次准入并认领请求]
  C -- 认领冲突 --> H
  C -- 认领成功且业务校验通过 --> D[Broker 接收半消息]
  D -- SEND_OK --> E[执行订单事务]
  E --> F[按订单流水裁决]
  F --> H
  F -- COMMIT 到达 Broker --> G[按 stockLogId 同步库存]
  D -. 未收到终态时回查 .-> F
```

`requestId` 由客户端在第一次提交前生成，用来认出同一次购买。`stockLogId` 是服务端库存流水编号，用来关联订单事务、Broker 回查和库存扣减。以买 1 件为例，订单提交后即使用户页面超时，使用原 `requestId` 仍能取回原订单。Broker 迟到的消息和 S3 补扣都使用原 `stockLogId`。

### 3.2 三个阶段的实现边界

#### S1 让接口和 Broker 各自拿到准确结果

- **事务内原子写入。** 订单、销量和流水 `1 → 2` 在同一个 MySQL 事务中提交。检查关键写入的影响行数。流水更新带 `status=1` 条件，更新不到一行就回滚整笔订单。关单与迟到订单提交都靠这条条件互斥。
- **代理退出后写失败流水。** Producer 从无外层事务的入口调用 `OrderService` 代理，并传入本次调用专用的结果对象。`OrderServiceImpl.createOrder()` 在校验前登记 `afterCompletion`，回调只把 Spring 的事务结束状态写进该对象。Redis 明确预扣成功也由该对象记录。代理退出、原连接归还后，Producer 才在独立提交中对确认 `STATUS_ROLLED_BACK` 的流水执行 `1 → 3`。如果条件更新未成功或写入结果不明，重读主库裁决并记录流水号。S1 的普通 Redis 回补也在代理退出后进行，两项证据齐备才尝试一次，即数据库明确回滚且本次预扣成功。扣减、回补响应丢失时记录流水和所处步骤，留给核查。
- **Producer 和回查共用裁决。** 订单代理正常退出且事务回调确认 `STATUS_COMMITTED` 时报告 `COMMIT`。其他路径和 Broker 回查都用主库裁决，`2` 对应 `COMMIT`，`3` 对应 `ROLLBACK`，状态未决、流水缺失或主库暂不可读对应 SDK 的 `UNKNOW`。`STATUS_UNKNOWN` 走同一套查询，读到终态后按终态处理。RocketMQ 4.3.0 的本地回调是同步执行的。首发结束后，若发送结果和本次回调进入标记共同确认订单事务未开始，可条件关闭该流水。即使 Broker 收到了半消息而发送响应丢失，后续回查也可凭 `3` 结束这条消息。
- **HTTP 映射三态。** `transactionAsyncReduceStock()` 返回三态，直调和队列共用入口及响应映射。队列提交前分配 `stockLogId`，由实际任务调用 `ItemService.initStockLog()` 提交初始流水，再发送半消息。队列满时沿用限流语义。`Future.get()` 中断时，已接纳任务继续执行。先按该流水判断结果，再恢复等待线程的中断标记。执行异常也先查流水。沿用现有 JSON 外层 `status`，新增 `pending`，在 `data` 回传 `stockLogId` 并更新页面提示。按请求号查单从 S2 开始提供。

#### S2 让客户端超时后找回原订单

- **接口认出同一笔购买。** `POST /order/createorder` 新增必填 `requestId`，由前端首次提交前生成 UUID。服务端校验并统一 UUID 格式后再查询和保存。新增 `GET /order/result`，按认证用户及 `requestId` 查询。两条路由都先认证并查原请求。查到 `2` 返回原 `orderId`，查到 `3` 返回失败，查到 `1` 返回 `pending`。查单暂未找到记录时提示用原 ID 重试原参数。待确认响应回传 `requestId`，确认关联后才返回 `stockLogId`。同一 ID 改商品、数量或规范化后的活动 ID 时返回参数冲突。
- **独立提交认领。** `stock_log` 新增 `user_id`、`request_id`、`promo_id`、`order_id` 和 `created_at`，并复用 `item_id`、`amount`。`(user_id, request_id)` 唯一约束决定由谁执行。`created_at` 在认领时用 MySQL 时间写入，历史行的新列留空。确认提交的认领者才发起下单，唯一键冲突者在认领事务退出后读原流水，认领提交结果未知时先返回 `pending`。`order_id` 和状态 `2` 在订单事务中一起提交。
- **保留原 ID 重试。** 队列和直调共用认领。获胜者再校验令牌和售罄状态，明确拒绝时执行 `1 → 3`。入队前把已认证的用户 ID 及购买参数交给任务，限流或队列拒绝时重读原流水再响应。页面按用户保存请求号和参数，刷新后用原 ID 查单或重试，并先查单再重新领令牌。同步更新两个商品页面的三个下单调用和冒烟脚本。
- **阶段交接。** 认领提交后到半消息发送前宕机时，S2 会查到 `pending`，同号重试走读原状态的路径。S3 从 S2 已写入的 `created_at` 开始扫描，负责让这类请求到期关闭。S2 独立验收同请求只成一单和已成单可找回。

#### S3 让超时请求和库存分别收敛

1. **关单以主库提交结果为准。** 扫描 S2 和 S3 带用户、请求号及 `created_at` 的 `status=1` 行。按 MySQL 时间计算到期截止值，以 `status=1` 和创建时间截止值作条件执行 `1 → 3`。订单事务以 `1 → 2` 竞争同一行。先提交的状态生效。若关闭先完成，迟到订单的写入随事务一起回滚。超时只触发竞争，更新结果未知时重读主库。S2 流水关闭后，查单返回失败。旧链路上可能已有普通 Redis 预扣，关单只改变 MySQL 状态，库存差额按原流水留给人工核查。
2. **给新预扣留下可重试的凭证。** S3 新异步 Lua 流水在初始化时写 `recovery_eligible`。Redis Lua 预先校验参数和键类型，在同一个 `MSET` 中写库存与 `stockLogId` 的预留凭证，在同一次脚本中按当前库存维护售罄标记。凭证记录商品和数量，同流水重试先核对原记录。S3 合资格流水的即时回补和定时恢复共用下述释放脚本。隔离验收期间保留预留凭证及关闭标记。在途操作结束且恢复结果核对完成后，再随本轮测试数据清理。
3. **仅释放有依据的库存。** 主库确认合资格的流水状态为 `3` 后，释放 Lua 核对同一商品和数量，并用一次 `MSET` 加回库存、写关闭标记，再按新库存修正售罄标记。若库存基线完整、尚无预留，就只写关闭标记，阻止迟到预扣。若预留赶在关闭标记之前发生，释放脚本能读到并加回。重试看到关闭标记时只校正售罄标记。Redis 确认释放或关闭后再写 `released_at`，写入失败的流水下一轮可安全复查。发现库存键异常、凭证不符或数据丢失迹象时，记录待核查并暂停受影响商品的自动回补。
4. **补扣复用已有消费事务。** 合资格的 `status=2` 流水在订单事务内写入 `committed_at`。超过正常消息同步窗口仍查无消费凭证时，核对订单、商品和数量，再调用现有 `StockConsumeService.consumeOnce()`。补扣与迟到的 MQ 消费共用唯一键，只有一笔扣库生效。关单、释放和补扣各按小批扫描，按时间与流水号排序，单轮固定扫描上界。单条失败时留流水号、原因和步骤，推进本轮游标，下一轮复查。调度默认关闭，隔离验收时显式开启。关单仅依赖 MySQL，自动库存调整需要先核验对应的库存基线。
5. **预热入口保护库存基线。** `PromoServiceImpl.publishPromo()` 复用 `ItemStockDOMapper.selectByItemId()` 读取首次预热值。Redis Lua 一次性检查库存、大闸和预热凭证，仅在首次初始化时写入这些键并设置售罄标记。预热凭证保存活动 ID。库存键存在且预热凭证匹配时，同活动重试沿用原结果，包括库存为 `0` 的情况。不同活动请求接管，或预热凭证与库存、大闸不完整时，保留现有值并返回待核查。预留和释放脚本也校验库存键与预热凭证。`generateSecondKillToken()` 只有在预热凭证匹配且大闸剩余额度为正时才原子递减，避免预热前的请求创建大闸键。

   从 S2 升级时，已存在的 Redis 库存须在停单期间核实后才可登记预热凭证。重建库存时，暂停受影响商品的下单、预热和自动恢复，结束在途操作。先完成已成单流水的 MySQL 扣库并核清失败流水的预留去向，再按可信基线重建。仍有未核清的旧流水时，库存自动调整保持关闭。

### 3.3 为什么沿用这套做法

- RocketMQ 已经会回查未完成的半消息。当前 `stock_log` 能与订单一起提交，可以继续作为回查依据。项目依赖 RocketMQ Client 4.3.0，只有首次半消息发送返回 `SEND_OK` 才运行本地回调。第二阶段走 `endTransactionOneway()`。通知失败时 SDK 仍可能返回本地的 `COMMIT`。本机指南使用 Broker 4.9.4，回查次数有上限，运行验收记录实际 Broker 版本和配置。[4.3.0 Producer 源码](https://github.com/apache/rocketmq/blob/rocketmq-all-4.3.0/client/src/main/java/org/apache/rocketmq/client/impl/producer/DefaultMQProducerImpl.java) · [4.9.4 Broker 源码](https://github.com/apache/rocketmq/blob/rocketmq-all-4.9.4/broker/src/main/java/org/apache/rocketmq/broker/transaction/queue/TransactionalMessageServiceImpl.java)
- Stripe 用客户端在首发时带上的幂等键识别网络错误后的同一次请求。本项目只借用同键重试的原则，直接用 MySQL 唯一约束及订单流水返回实时结果，适合当前已有的三态与回查流程。[Stripe 幂等请求](https://docs.stripe.com/api/idempotent_requests)
- Spring 在 `afterCompletion` 之后才清理并归还原 JDBC 连接。将失败流水写到事务代理退出后，并发回滚时每个请求可以先归还连接，再借连接写终态。Context7 未提供所需的 Spring 5.0.9 回调时序，依据固定版本源码，执行时用 Maven 核对实际 `spring-tx` 版本。 [Spring 回滚顺序](https://github.com/spring-projects/spring-framework/blob/v5.0.9.RELEASE/spring-tx/src/main/java/org/springframework/transaction/support/AbstractPlatformTransactionManager.java#L821-L879) · [JDBC 连接归还](https://github.com/spring-projects/spring-framework/blob/v5.0.9.RELEASE/spring-jdbc/src/main/java/org/springframework/jdbc/datasource/DataSourceTransactionManager.java#L362-L391)
- Context7 的 Redis 文档也回退到了现行版本。`MSET` 的写入语义用 Redis 5.0 实现核对，在验收环境验证键类型异常时库存和凭证的状态。[Redis 5.0 MSET 源码](https://github.com/redis/redis/blob/5.0/src/t_string.c#L303-L334)

## 4. 预计修改哪些文件

| 阶段 | 位置 | 计划改动 |
| --- | --- | --- |
| S1–S2 | `src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java`、`src/main/java/com/imooc/miaoshaproject/controller/OrderController.java` | 对齐三态和回查，接入请求号及结果查询，覆盖直调与队列。 |
| S1–S3 | `src/main/java/com/imooc/miaoshaproject/service/OrderService.java`、`src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java`、`src/main/java/com/imooc/miaoshaproject/service/ItemService.java`、`src/main/java/com/imooc/miaoshaproject/service/impl/ItemServiceImpl.java`、拟新增 `src/main/java/com/imooc/miaoshaproject/service/impl/StockLogService.java` | 传递本次调用的回滚证据，代理退出后独立写失败终态，接入请求认领及新库存预留。 |
| S1–S3 | `src/main/java/com/imooc/miaoshaproject/dao/StockLogDOMapper.java`、`src/main/java/com/imooc/miaoshaproject/dataobject/StockLogDO.java`、`src/main/resources/mapping/StockLogDOMapper.xml` | 增加状态条件更新、按请求查询、到期关单和库存恢复候选查询。 |
| S1–S3 | `html/getitem.html`、`html/getitemphantom.html`、`scripts/smoke-order.ps1`、`scripts/tests/verify-smoke-order.ps1` | 处理 `pending` 和 `requestId`，补同请求重试与重复预热的验收。 |
| S2–S3 | 拟新增 `sql/upgrade-002-order-request-id.sql`、`sql/upgrade-003-stock-recovery.sql`，修改 `package.bat`、`scripts/tests/verify-deployment.py` | `upgrade-002` 添加唯一键、订单关联和可空 `created_at`。`upgrade-003` 添加 `recovery_eligible`（旧行默认关闭）、`committed_at`、`released_at` 及分批查询所需索引。增量 SQL 进入部署包。 |
| S3 | `src/main/java/com/imooc/miaoshaproject/service/impl/PromoServiceImpl.java`、`src/main/java/com/imooc/miaoshaproject/service/PromoService.java`、`src/main/java/com/imooc/miaoshaproject/controller/ItemController.java` | 对已有库存执行预热保护，向调用方返回重复预热结果或核查提示。 |
| S3 | `src/main/resources/application.yml`、拟新增 `src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryService.java` 及调度入口 | 关闭 S2/S3 超时请求，按资格与凭证恢复 S3 库存。 |
| 验收 | `src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java`、`src/test/java/com/imooc/miaoshaproject/service/impl/StockConsumeMySqlIT.java`，`src/test/java/com/imooc/miaoshaproject/mq/MqConsumerTest.java`，以及拟新增的 Producer、请求幂等和恢复测试 | 扩展回滚和状态分支，复用已存在的消费回归，增加真实 MySQL / Redis 竞争和恢复验证。 |

完成验证后，在 `docs/narrative/` 留下交易结果、请求幂等与库存恢复的方案取舍和运行证据。改动涉及生产代码及测试代码时补文件级职责说明。同步更新 API 和预热操作。 [README](../../README.md) · [Windows 本机指南](../develop/本机开发运行指南-Windows后端与Docker依赖.md)

## 5. 按什么顺序实施

### 第 1 步（S1）固定故障并对齐订单结果

- [x] 按本机指南建立隔离依赖，记录 Git 基线、配置、JDK、Broker 版本及测试资源。跑通正常下单，再复现运行时异常回滚后库存流水仍为 `1`。
- [x] 先做条件更新和事务结果记录，再调整 Producer、Controller 与页面的三态映射。用事务测试记录 `回滚 → 归还连接 → 写终态` 的顺序。用小连接池和同步故障点让并发回滚占满连接池，确认各请求均能完成。另测早期校验失败、预扣后异常、提交结果未知和队列等待中断。
- [x] **重点验收。** 在真实 Broker 上切断 MySQL 提交后的首个 `COMMIT` 通知。让 Broker 回查 `stock_log=2` 并完成扣库，再复跑同一流水的消费重投。另用 SDK 结果替身验证，订单已提交且库存消息尚未消费时，HTTP 可返回下单成功。
- **完成标志** 已确认的回滚可落为 `3`，证据不足时返回待确认。并发回滚可在测试超时内结束，首次提交通知丢失后，同一流水的 MySQL 库存只扣一次。

### 第 2 步（S2）接入请求号和结果查询

- [x] 在隔离库应用 `upgrade-002`，实现请求认领、查询和订单号关联，校验新请求写 `created_at` 而历史行留空。让两种执行分支共用认领，同步更新页面、API 示例、冒烟脚本和部署包。
- [x] 对真实 HTTP 请求丢弃成功响应，再用原 ID 查询和并发重试。覆盖同 ID 改参、令牌失效、售罄、跨用户查询和还未认领的请求。
- [x] 在 S2 运行时，令进程在认领提交后、发半消息前退出。保留这条真实流水给 S3 的升级验收。同号查询应为 `pending`，同号重试仍关联原流水。
- **完成标志** 同一请求最多生成一条流水和一笔订单，成功请求可取回原 `orderId`，库存只扣一次。停在认领阶段的流水可以随 `upgrade-003` 进入 S3 的到期关闭。

### 第 3 步（S3）实现按流水恢复

- [x] 在隔离库应用 `upgrade-003`，分别实现超时关单、按凭证释放和消费事务补扣。将 S2 保留的流水带入 S3，确认到期后变成 `3` 并可查到失败，也核对 S2 无资格流水和更早的历史行都没有自动加减库存。
- [x] 把预热改成 Redis 原子初始化。验证已有库存、售罄、重复发布和另一活动争用同一商品时，已有库存、大闸及售罄标记不会被覆盖。完成 S2 存量基线核查后开启自动库存调整。
- [x] 验收提交和关单竞争、预扣后进程退出、回补响应丢失、Broker 回查与消费重试耗尽及迟到消息。用实际 Broker 配置和任务执行上界确定演示时限。
- **完成标志** S2/S3 的超时待确认请求可以关闭，已确认失败的 S3 预留只加回一次，已提交且未同步的 S3 流水只补扣一次。无法裁决或缺少可靠库存凭证的流水有可复核的编号及原因。

## 6. 如何测试、怎样算完成

真实故障测试以买 1 件为例。为本轮建立独立数据库、Redis 实例、Broker 和 Topic，记录订单及销量增量、MySQL/Redis 初始库存、`stock_log` 和 `stock_consume_log`。库存取 10 时，成功收敛为 9，明确回滚且补偿完成时回到 10。下面均为计划验收动作。

| 场景 | 操作 | 通过标准 |
| --- | --- | --- |
| 正常下单 | 在隔离环境发一笔真实请求，分别用队列和直调执行 | `status=2`、新增一单、销量加 1、两处库存各减 1、消费凭证一条。 |
| 本地事务回滚 | 在真实依赖下，于订单、销量和 `status=2` 写入后、提交前分别注入业务异常和运行时异常。另测预扣前校验失败 | 订单和销量无增量，代理退出后写出 `3`，回查 `ROLLBACK`。预扣成功的一轮只恢复一次，预扣前失败的一轮库存保持原值。 |
| 连接池占满时并发回滚 | 在隔离环境将连接池最大连接设为 `2`。从两个非事务调用并发进入真实订单事务，在两次事务各自拿到连接后、争用订单号的行锁前，用同步点同时触发回滚。设置测试等待上限 | 两个调用都结束，两条流水均为 `3`。断言归还原连接发生在写失败流水之前，两笔订单均未提交。 |
| 提交结果无法确认 | 测试替身让 Spring 报 `STATUS_UNKNOWN`，使主库先暂不可读再恢复 | 无终态证据时返回 `pending`，Redis 保持原状态。主库恢复后读到 `2` 返回成功，读到 `3` 返回失败。 |
| MySQL 已提交，首个 MQ `COMMIT` 未送达 | 在隔离 Producer 的 RocketMQ SDK `DefaultMQProducerImpl.sendMessageInTransaction()` 中，于首次 `endTransaction(...)` 调用前用断点挂起测试 JVM 的所有线程。用另一连接读到 `stock_log=2` 后结束该进程，在回查窗口内以同一 Producer Group 重启 | 重启前 MySQL 库存在初值，Broker 主动回查同一 `stockLogId` 后库存减 1。保留提交、进程退出、回查和消费凭证证据。重投原消息仍只有一条凭证。 |
| 半消息发送阶段出错 | 在隔离环境令半消息发送失败，核对 SDK 未执行本地回调；通过替身覆盖 Broker 已保存半消息、发送响应丢失 | 订单和 Redis 库存无变化。已确认回调未开始并成功关闭的流水可被回查为 `ROLLBACK`。 |
| HTTP 响应丢失与并发重试 | 丢弃已成单请求的响应，用同一用户和请求号重放并查询。在真实 MySQL 上单独验证唯一键竞争 | 一笔订单且唯一消费凭证。售罄和令牌失效后仍可查回。改参冲突，跨用户查不到原订单。 |
| S2 遗留待确认到 S3 收口 | 在 S2 将进程停在认领提交后、发送半消息前，保留原库并升级 S3。另放入更早的历史行作为对照 | S2 按原 ID 查到 `pending`。S3 到期关闭，原 ID 查到失败。两处库存保持原值，无新订单和消费凭证。更早的历史行保持原状态。 |
| S2 旧扣减不走自动回补 | 另开隔离轮次，在 S2 请求预扣 Redis 后、提交 MySQL 前退出，再将该未决流水带入 S3 | S3 可以关单，Redis 原扣减保持不变。该流水进入人工核查清单。 |
| Redis 预留后宕机和重复回补 | 新流水预留成功后在 MySQL 提交前终止进程，重启触发恢复并模拟一次释放响应丢失。另用两笔新流水分别控制提交先赢和关单先赢，覆盖键类型异常 | 失败预留只加回一次，已提交订单的库存保留扣减。关单先赢时迟到订单回滚，关闭标记挡住迟到预扣。键异常在写入前拒绝并留下核查记录。 |
| 重复预热与旧预留回补 | 商品从 `10` 预扣到 `9` 后重复请求 `/item/publishpromo`，再让失败订单回补。另测预热前领令牌、库存为 `0`、活动不一致和预热数据残缺 | 预热后仍是 `9`，回补后回到 `10`。预热前领令牌被拒并且大闸键仍缺失。库存为 `0` 时继续售罄。活动不一致或预热数据残缺时及时提示核查。 |
| 超出 MQ 回查窗口 | 在专用 Broker 缩短回查间隔及次数，截断首次 `COMMIT` 并让 Producer 保持离线。达到回查上限后重启并触发对账，再重投同一流水 | 合资格的成功订单补扣一次，迟到投递也只产生一条消费凭证。S2 或更早的成功流水以及来源不明或数据不符的流水进入核查范围。 |
| 消费重试耗尽 | 在隔离消费组缩短重试上限，持续注入扣库异常。确认消息进死信队列后撤掉故障，再开启对账 | 重试期间订单保持成功，消费凭证未提交。对账补扣后出现一条消费凭证，重投仍只扣一次。 |

现有回归命令使用 JDK 8，先用 `mvn -v` 核对实际 Java。`StockConsumeMySqlIT` 要求使用回环地址和 `miaosha_stock_consume_it` 命名的专用数据库。设置该用例要求的 `MIAOSHA_STOCK_IT_JDBC_URL`、`MIAOSHA_STOCK_IT_USERNAME` 和 `MIAOSHA_STOCK_IT_PASSWORD`，凭据保留在本机环境中。

```powershell
mvn '-DforkCount=0' clean package
mvn '-DforkCount=0' '-Dtest=OrderTransactionTest,MqConsumerTest' test
mvn '-DforkCount=0' '-Dtest=StockConsumeMySqlIT' test
.\scripts\tests\verify-smoke-order.ps1
python scripts/tests/verify-deployment.py
```

- [x] 新增测试及上述回归通过。Build Log 区分离线替身、真实依赖、手工注入和未运行的场景。
- [x] 同一轮保存 `requestId`、`stockLogId`、订单 ID、HTTP 状态、`stock_log.status`、库存差值与消费凭证。记录测试环境的写入范围及本轮资源清理结果。

## 7. 风险与回滚

- S3 验收应用进程退出与恢复，同一轮沿用 Redis 数据集。启用调度前核对 Redis 持久化、`noeviction` 与库存基线，记录存量待处理请求。重建容器或发现数据丢失时，暂停自动库存调整，核查旧流水后恢复。
- `requestId` 是下单接口变更。先应用对应的版本化迁移，再同批切换前端、冒烟脚本和其他调用方。开启 S3 关单前，确认所有下单实例均用 `status=1` 条件提交订单。开启自动库存调整前，确认 Redis 库存基线及所有预热入口均符合 S3 的保护规则。测试前记录工作树基线，保留用户已有修改。
- 回滚时先暂停新流量，登记已接纳的请求和待处理库存。用当前版本核对并收敛这些请求，再停调度并切回对应版本的应用与客户端。保留迁移后的字段和流水以供核对。

## 8. 完成后怎么用

准备独立依赖和实验期间有效的活动数据，按阶段将对应的迁移文件应用到本轮测试库。 [Windows 本机指南](../develop/本机开发运行指南-Windows后端与Docker依赖.md#4-首次创建-docker-依赖)

S2 升级到 S3 的验收沿用同一个隔离库，保留 S2 造出的待确认流水。启动前核对应用的数据源、Redis、Broker 和 Topic 都指向本轮。`scripts/smoke-order.ps1` 使用固定容器名、Redis DB 和端口。符合本轮隔离配置时运行脚本，其他配置按指南手动发起请求。S3 重复冒烟时检查原大闸仍有可用额度，重复预热只返回已有初始化结果。

正常下单从原页面进入。收到待确认或请求超时后，用原 `requestId` 查询 `GET /order/result`，或以原参数提交同一个请求号。隔离验收时查看对应 `stock_log` 和消费凭证，确认订单状态与库存同步结果。

现有冒烟脚本的替身测试通过后，在符合固定目标的专用本机环境中运行下面的命令。将示例测试库名换为本轮实际库名。

```powershell
.\scripts\smoke-order.ps1 -TestDatabase miaosha_order_recovery_it
```

预计交付代码、增量 SQL、可复跑测试、[Build Log](../build-logs/2026-12-05-01-order-mq-recovery.md) 及 [完整变更](../build-logs/2026-12-05-01-order-mq-recovery-changes.md)。

## 9. 供人工审查

- S1 以真实 Broker 的 `COMMIT` 丢失后回查和小连接池并发回滚作为发布前验收。
- S2 同批切换 `requestId` 调用方，S3 从 S2 的认领时间起为遗留待确认请求收口。自动库存恢复从建立新预留凭证的 S3 流水开始。
- S3 在已核实的库存基线上做隔离验收。记录 Broker 回查及重试配置、应用任务的超时设置，并分别校准关单时限和库存补扣等待时间。

审查记录为待审查。明确要求按本计划实施，或执行 `$my-plan execute docs/plans/2026-12-05-01-order-mq-recovery.md` 后进入实施。
