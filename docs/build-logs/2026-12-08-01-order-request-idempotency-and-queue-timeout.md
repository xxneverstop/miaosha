---
plan_id: "2026-12-08-01-order-request-idempotency-and-queue-timeout"
title: "下单请求幂等、队列限时背压与结果查询闭环 — Build Log"
status: partial
executed_at: "2026-12-08"
plan_path: "docs/plans/2026-12-08-01-order-request-idempotency-and-queue-timeout.md"
base_commit: "614f1c1"
result_commit: "ddbee8c"
---

# 下单请求幂等、队列限时背压与结果查询闭环 — 实施记录（Build Log）

> 只记录**实际发生的改动和验证结果**。本轮离线单元测试与打包全部通过；专用 MySQL 集成测试与真实联调尚未运行。

## 1. 这次做成了什么（30 秒读懂）

**结果：** 部分完成（离线单测 21/21 与打包均已通过，专用 MySQL 集成测试未运行）。

**以前怎样，现在怎样：** 以前下单不带请求号、线程池无限等待、重试会下重单。现在已验证：同请求号重试可绕过售罄返回原订单号，队列超时返回待确认且不中断后台线程，查单接口可按状态返回结果。

**最重要的改动：**

- 给 `stock_log` 增加请求号、用户号、活动号、订单号及联合唯一索引迁移脚本。
- 在 `StockLogService` 实现唯一键冲突回查，在 `OrderServiceImpl` 原子写 `status=2` 和 `order_id`。
- 在 `OrderController` 接入幂等预查、队列限时等待、独立队列满错误码及 `GET /order/result`。

**Plan：** [`docs/plans/2026-12-08-01-order-request-idempotency-and-queue-timeout.md`](../plans/2026-12-08-01-order-request-idempotency-and-queue-timeout.md) · **完整改动：** [查看](2026-12-08-01-order-request-idempotency-and-queue-timeout-changes.md)

**代码基线：** `master` 分支，起始提交 `614f1c1`（工作区含上一轮事务状态对齐底座）。执行完成后工作区由用户在外部提交为 `ddbee8c`。

## 2. 改完的流程

```text
下单请求(带requestId) → 限流 + 登录校验 → 预查 stock_log(user_id, request_id)
  ├─ 命中且参数一致 → 直接返回 SUCCESS(orderId) / PENDING / FAILED
  └─ 未命中 → 令牌 + 售罄检查 → 线程池限时等待(默认500ms)
                                ├─ 队列满 → QUEUE_BUSY(30004)
                                ├─ 等待超时 → 返回 pending(后台继续跑，不 cancel)
                                └─ 工作线程 → 唯一索引登记流水 → 发半消息 → 提交写 order_id
```

和改动前相比，重试不再穿过售罄检查或重复发 MQ，HTTP 线程也不再无限死等。

## 3. 改了什么

### 按模块说

#### 数据库迁移与手工 Mapper（`sql/upgrade-002-stock-log-request-id.sql`、`StockLogStatusMapper`）

**改了什么：** 新增升级脚本扩展 `stock_log` 表结构，并在手工 Mapper 新增 4 条 SQL。

**为什么：** 复用现有库存流水表，用数据库 `(user_id, request_id)` 唯一索引兜底并发重单，同时避免修改 MBG 自动生成的 Mapper。

**现在的行为：** `request_id` 和 `order_id` 允许为 `NULL` 兼容旧数据，`promo_id` 默认 `0`。查询、登记和 `status=1→2` 写 `order_id` 全部走手工 Mapper。

**影响：** 代码已实现；真实 MySQL 表升级和并发冲突约束尚未在本机库运行验证。

#### 流水并发防重与订单原子绑定（`StockLogServiceImpl`、`OrderServiceImpl`、`MqProducer`）

**改了什么：** 实现无外层事务的 `createOrFind` 冲突回查，并将订单成功时的流水更新改为条件写 `order_id`。

**为什么：** 防止并发穿透预查后 `DuplicateKeyException` 触发 `rollback-only`，并确保订单与 `order_id` 原子提交。

**现在的行为：** 建单撞上唯一键时在事务外回查原记录并返回 `existing`。订单提交时断言 `markCommittedIfPending` 影响 1 行，否则回滚整笔订单。

**影响：** `OrderTransactionTest` 回归通过；真实数据库唯一键并发冲突待集成测试验证。

#### 下单入口、背压与查单接口（`OrderController`、`EmBusinessError`、`GlobalExceptionHandler`）

**改了什么：** 接入必填 `requestId` 预查与参数核对、队列限时等待、独立 `QUEUE_BUSY(30004)`、配置化限流与查单接口。

**为什么：** 解决重试下重单、慢下游占满 Tomcat 线程、队列满与限流混淆以及异常堆栈刷屏问题。

**现在的行为：** 预查放在令牌和售罄之前，参数被篡改直接拒。等待超时返回 `pending + requestId` 且不调用 `cancel(true)`。业务拒绝只打 warn 日志。

**影响：** `OrderControllerIdempotencyTest` 6 项单测全部通过；旧脚本调用 `/order/createorder` 需补充 `requestId`。

#### 前端与冒烟脚本（`html/getitem.html`、`scripts/smoke-order.ps1`）

**改了什么：** 页面增加提交锁、`pendingRequestId` 复用与 `pending` 轮询；冒烟脚本传 `requestId` 并核对 `orderId`。

**为什么：** 保证浏览器连点、超时或收到待确认时持续复用同一请求号，不制造重复购买。

**现在的行为：** 仅收到明确成功或非限流业务失败才清空 `pendingRequestId`，其余情况自动轮询 `GET /order/result`。

**影响：** 代码已实现，尚未在真实浏览器和完整依赖环境联调。

### 按文件看

| 操作 | 文件 | 一句话说明 |
| --- | --- | --- |
| 新增 | `sql/upgrade-002-stock-log-request-id.sql` | 增加 4 列与 `uk_user_request` 唯一索引 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/dataobject/StockLogDO.java` | 补充 `userId`、`requestId`、`promoId`、`orderId` |
| 修改 | `src/main/java/com/imooc/miaoshaproject/dao/StockLogStatusMapper.java` | 新增查询、建流水和绑定订单号接口 |
| 修改 | `src/main/resources/mapping/StockLogStatusMapper.xml` | 实现完整字段映射与条件更新 SQL |
| 修改 | `src/main/java/com/imooc/miaoshaproject/service/StockLogService.java` | 定义 `CreateResult`、建单回查与提交绑定 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/service/impl/StockLogServiceImpl.java` | 实现唯一键冲突事务外回查与原子更新 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/service/model/OrderTransactionResult.java` | 补充 `requestId` 与 `orderId` 字段 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java` | 提交时改用条件更新写 `status=2` 和 `order_id` |
| 修改 | `src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java` | 事务消息结果透传 `requestId` 与 `orderId` |
| 修改 | `src/main/java/com/imooc/miaoshaproject/controller/OrderController.java` | 接入预查、队列限时背压与 `GET /order/result` |
| 修改 | `src/main/java/com/imooc/miaoshaproject/error/EmBusinessError.java` | 新增 `QUEUE_BUSY(30004)` 错误码 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/controller/GlobalExceptionHandler.java` | 业务拒绝改为 warn 日志，去掉 `printStackTrace()` |
| 修改 | `src/main/resources/application.yml` | 新增限流 QPS 与队列等待超时配置项 |
| 修改 | `html/getitem.html` | 维护 `pendingRequestId`、防双击与 `pending` 轮询 |
| 修改 | `scripts/smoke-order.ps1` | 下单传 `requestId` 并核对返回 `orderId` |
| 新增 | `src/test/java/com/imooc/miaoshaproject/controller/OrderControllerIdempotencyTest.java` | 6 项单测验证幂等、背压、队列满与查单 |
| 修改 | `src/test/java/com/imooc/miaoshaproject/service/impl/StockLogStatusMySqlIT.java` | 补充并发唯一键冲突与原子写 `order_id` 用例 |

完整逐行 diff 见[完整改动](2026-12-08-01-order-request-idempotency-and-queue-timeout-changes.md)。

## 4. Plan 的每一步做完了吗

| 步骤 | 状态 | 说明 |
| --- | --- | --- |
| 第 1 步：迁移脚本与手工 Mapper | 完成 | 新增迁移脚本与完整映射 SQL，编译通过 |
| 第 2 步：并发防重与原子绑定 | 完成 | 冲突回查与 `order_id` 条件更新完成，单测通过 |
| 第 3 步：入口、背压与查单 | 完成 | 预查、限时等待、查单和日志优化全部通过单测 |
| 第 4 步：前端、脚本与集成测试 | 部分 | 前端、脚本与单测完成；MySQL 集成测试缺少环境变量未跑 |

**和 Plan 不一样的地方：** `LocalTransactionListener.java` 无需改动，因为 `StockLogService.getById` 已切换为读取完整字段，原有回查逻辑自动兼容。另顺手清理了 `OrderController.init()` 中被立刻覆盖的冗余 `Executors.newFixedThreadPool(20)`。

## 5. 测试和验证

### 跑过的检查

| 检查什么 | 命令 | 结果 |
| --- | --- | --- |
| 全量离线单元测试 | `mvn -DforkCount=0 test`（JDK 8） | **PASS**：21/21 通过，0 失败，0 跳过 |
| Spring Boot 打包检查 | `mvn package -DskipTests`（JDK 8） | **PASS**：构建成功，产物 `target/miaosha-1.0-SNAPSHOT.jar` |
| 专用 MySQL 集成测试 | `mvn "-Dtest=StockLogStatusMySqlIT" -DforkCount=0 test` | **未运行**：本机未配置 `MIAOSHA_STOCK_IT_JDBC_URL` |

`mvn -DforkCount=0 test` 覆盖 5 个测试类：`ApplicationConfigurationTest`(3)、`OrderControllerIdempotencyTest`(6)、`LocalTransactionListenerTest`(5)、`MqConsumerTest`(4)、`OrderTransactionTest`(3)。

### 还没验证或没通过的

- `StockLogStatusMySqlIT` 未运行（缺少 `MIAOSHA_STOCK_IT_*` 环境变量与升级后的测试库表）。
- 真实 MySQL + Redis + RocketMQ + 浏览器端到端联调与 `smoke-order.ps1` 未运行。

### 环境和数据

本次只在本地文件系统上编译、测试和打包，没有访问外部数据库、缓存或消息队列。

## 6. 遗留问题和撤回

**已知问题：** 目前没有发现已知功能缺陷。

**残留风险：** `scripts/traffic_governance_benchmark.py` 等历史压测脚本尚未补充 `requestId` 参数，直接运行会触发参数校验拒绝。另外，进程在写 `status=1` 后、半消息到达 Broker 前宕机留下的孤儿流水仍需后续对账处理。

**怎么撤回：** 可基于提交 `ddbee8c` 单独回退本次 17 个文件，不要回退上一轮事务状态对齐底座。若已在 MySQL 执行升级脚本，手动删除 `uk_user_request` 索引与新增 4 列即可。

## 7. 你来验收

**准备：** 准备专用 MySQL 测试库，先执行 `sql/upgrade-002-stock-log-request-id.sql`，再配置 `MIAOSHA_STOCK_IT_*` 环境变量。

**步骤：**

```powershell
$env:MIAOSHA_STOCK_IT_JDBC_URL = "jdbc:mysql://127.0.0.1:3306/miaosha_stock_consume_it?useSSL=false"
$env:MIAOSHA_STOCK_IT_USERNAME = "<专用测试账号>"
$env:MIAOSHA_STOCK_IT_PASSWORD = "<专用测试密码>"
$env:JAVA_HOME = "D:\software\jdk-8"
mvn "-Dtest=StockLogStatusMySqlIT" -DforkCount=0 test
```

**怎样算通过：** `StockLogStatusMySqlIT` 全部用例通过，证明真实 MySQL 下双线程同请求号只落一行且 `order_id` 原子写入；再运行 `scripts/smoke-order.ps1` 验证真实下单与 `orderId` 一致。

**清理：** 集成测试的 `@After` 会按 `stock_log_id` 自动清理测试行；冒烟测试数据按本轮 `userId` 和 `orderId` 清理。

## 8. 现在的状态

- **怎么用：** 前端商品页自动生成并复用 `requestId`；调用 `POST /order/createorder` 须传 `requestId`，收到 `pending` 后查 `GET /order/result?requestId=...`。
- **后续验收：** 跑一次 `StockLogStatusMySqlIT` 与冒烟测试；按需给旧压测脚本补 `requestId`。
- **2026-12-09 状态更新：** 用户确认本机 `miaosha` 库已执行 `sql/upgrade-002-stock-log-request-id.sql`，无需在该库重复执行。本记录没有连接数据库复核，也不代表其他测试库已完成迁移。
- **产出：** [实施计划](../plans/2026-12-08-01-order-request-idempotency-and-queue-timeout.md)、本 Build Log、[完整改动](2026-12-08-01-order-request-idempotency-and-queue-timeout-changes.md)、`target/miaosha-1.0-SNAPSHOT.jar`。
- **Git：** 代码改动已由外部提交为 `ddbee8c`；本次新增的 Build Log 与 Plan 状态更新尚未提交。

## 9. 交稿前核对

- [x] 看过实际的 diff 和最终工作区状态
- [x] 分清了执行前已有的改动和这次的改动
- [x] 测试结果是真的：通过、失败、没跑，都如实写
- [x] Plan 的状态和 Build Log 路径已更新
- [x] 按写作规范自检过：段落、句子、表格单元格都没超限
