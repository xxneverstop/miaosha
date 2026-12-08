---
plan_id: "2026-12-08-01-order-request-idempotency-and-queue-timeout"
title: "下单请求幂等、队列限时背压与结果查询闭环"
status: draft
created_at: "2026-12-08"
updated_at: "2026-12-08"
build_log: "docs/build-logs/2026-12-08-01-order-request-idempotency-and-queue-timeout.md"
---

# 下单请求幂等、队列限时背压与结果查询闭环 — 实施计划（Plan）

> 状态：待人工审查。**生成本文档不会自动修改代码。**

## 0. 开工前要知道的

> 执行者先读这一节。审查人从第 1 节看起，这一节是给执行者的交接说明。

### 从什么状态开始

执行前先在仓库根目录运行 `git status -sb` 和 `git rev-parse --short HEAD` 核对基线。

- 分支与提交：`master` 分支，HEAD 是 `614f1c1`。
- 工作区：已有上一轮“事务状态对齐”的未提交源码及文档改动。它们是本次改造的直接底座，**不要回退或覆盖**。
- 涉及底座：`OrderController`、`OrderServiceImpl`、`MqProducer`、`CommonReturnType`、`StockLogService`、`StockLogStatusMapper`、`LocalTransactionListener`。
- 上一步：上一份计划 [2026-12-06-01-order-mq-transaction-state-alignment.md](2026-12-06-01-order-mq-transaction-state-alignment.md) 状态为 `partial`，单元测试已通过，但专用 MySQL 集成测试和真实联调未跑，详见 [2026-12-06 Build Log](../build-logs/2026-12-06-01-order-mq-transaction-state-alignment.md)。

### 开工前必读

| 文件 | 看什么 |
| --- | --- |
| `AGENTS.md` | 项目协作规约、中文注释规范和构建方式 |
| `src/main/java/com/imooc/miaoshaproject/controller/OrderController.java` | 第 74–280 行，限流、线程池等待和三态响应 |
| `src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java` | 第 88–228 行，订单入库与流水状态更新 |
| `src/main/java/com/imooc/miaoshaproject/service/impl/StockLogServiceImpl.java` | 第 19–58 行，现有独立事务流水服务 |
| `src/main/resources/mapping/StockLogStatusMapper.xml` | 第 11–16 行，手工维护的流水条件更新 SQL |

### 执行约定

1. 以磁盘上这份 Plan 的最新内容为准，包括用户手改的部分。
2. 只做第 4、5 节列出的范围。要偏离，先停下问，不自己扩大。
3. 不自动提交、推送、部署，不执行破坏性操作。
4. 第 2 节「还没确认的事」里有待拍板的项，做到那一步先停下问。

## 1. 先看结论（30 秒读懂）

**要解决的问题：** 下单变慢时请求线程会一直死等；客户端超时重试或连点，服务端又会生成新流水并下出重复订单，用户也查不到原单结果。

**改完会怎样：** 每次购买带上客户端生成的请求号，超时后接口先返回待确认，重试和查单都关联到同一笔订单，最多只成一单。

**打算怎么做：** 在现有库存流水表 `stock_log` 加请求号与用户联合唯一索引，给线程池等待加时限，并补按请求号查结果的接口。

```text
改动前：点击下单 → 每次建新流水 → 线程死等 → 超时重试 → 下出重复订单
改动后：点击下单(带requestId) → 按(user_id,request_id)查重 → 限时等待
                                                            ↓ 超时
                                               返回 pending → 原号查单/重试只成一单
```

核心变化是：用数据库唯一索引锁死同一次购买，再放开等待超时和结果查询。

## 2. 现状、目标和边界

### 现在是什么情况

当前下单链路没有请求级防重，也没有等待超时和查单入口。

- 每次下单都无条件生成新的 `stockLogId`（`OrderController.java` 第 226、248 行调用 `ItemServiceImpl.initStockLog`）。
- 线程池任务靠 `future.get()` 无限等待，下游变慢会占满请求线程（`OrderController.java` 第 231 行）。
- 队列满和限流都抛同一个 `RATELIMIT` 错误，且异常处理器会打印完整堆栈（`OrderController.java` 第 234 行、`GlobalExceptionHandler.java` 第 25 行）。
- `stock_log` 表只有 `stock_log_id`、`item_id`、`amount`、`status` 四列，没有用户号、请求号和订单号（`sql/miaosha.sql` 第 120–126 行）。

### 这次要做成什么

- 同一个用户用相同 `requestId` 重复提交（串行、并发或售罄后重试），最多只生成一笔订单并返回原结果。
- 相同 `requestId` 但修改了商品、数量或活动参数时，接口直接拒绝。
- 入队后 HTTP 线程只等有限时间（默认 500ms），超时返回 `pending` 和 `requestId`，后台任务不中断。
- 提供 `GET /order/result?requestId=...`，仅允许当前登录用户查询自己的下单结果。
- 区分限流拒绝和队列满繁忙错误，将单机限流阈值与队列等待时长改为配置项，业务拒绝不再打印异常堆栈。

### 这次不做什么

- 不做令牌大闸 Lua 原子化和令牌一次性消费（留待下一阶段）。
- 不做 Redis 多实例全局限流和 Nginx 边缘限流（留待下一阶段）。
- 不做秒杀活动级“一人一单”约束（它限制同一活动买一次，与单次请求幂等正交）。
- 不做进程崩溃后长期停留在 `status=1` 的后台定时对账恢复。

### 还没确认的事

- **请求号是否必填。** 状态：待拍板。默认做法：`POST /order/createorder` 中 `requestId` 设为必填，同步更新前端和冒烟脚本。理由：防止调用方漏传导致幂等失效。
- **队列满是否新增独立错误码。** 状态：待拍板。默认做法：在 `EmBusinessError` 新增 `QUEUE_BUSY(30004)`，与 `RATELIMIT(30003)` 区分。理由：便于前端和压测统计区分限流与积压。
- **队列等待超时默认值。** 状态：待拍板。默认做法：`miaosha.queue-wait-timeout-ms=500`、`miaosha.rate-limit-qps=5`。理由：保留现有默认限流值，等待上限可随时通过配置调整。

## 3. 方案

### 3.1 整体怎么走

新方案在入口限流和登录校验之后增加幂等预查，在工作线程入口靠唯一索引兜底，并把超时等待与查单串成闭环。

```text
下单请求(带requestId)
  ↓
本地限流 + 登录校验
  ↓
[新增] 预查 stock_log(user_id, request_id)
  ├─ 命中 → 校验参数一致 → 按 status=1/2/3 直接返回
  └─ 未命中 → 令牌校验 → 售罄检查 → 提交线程池(限时等待)
                                       ├─ 队列满 → 返回 QUEUE_BUSY
                                       ├─ 等待超时 → 返回 pending + requestId
                                       └─ 工作线程: [新增] 建流水(唯一索引兜底) → 发半消息 → 成单写 order_id
```

看图重点：预查改在 `OrderController.java`。唯一索引建流水和查单落在 `StockLogServiceImpl.java` 与 `StockLogStatusMapper.xml`，订单绑定落在 `OrderServiceImpl.java`。

举例说明：用户 9 买活动 1 的商品 6（数量 1），前端生成 `requestId = r1`。请求通过限流和登录后，先查 `stock_log` 无记录，再过令牌和售罄检查并入队。

工作线程先插入 `status=1` 的流水，再走 RocketMQ 半消息和 `OrderServiceImpl.createOrder`。成单提交时，同一事务里把 `status` 改为 2 并写入 `order_id`。

如果 500ms 内未返回，HTTP 线程释放并返回 `pending` 和 `r1`，后台线程继续跑完。前端随后用 `r1` 调查单或重试，命中 `status=2` 直接拿回原 `order_id`，即使商品此时已售罄。

### 3.2 关键细节

#### 细节一：复用的 `stock_log` 表结构与兼容迁移

**做什么：** 给 `stock_log` 增加请求幂等和查单所需的四个字段与联合唯一索引。

- `requestId`（请求号）：客户端为单次购买意图生成的唯一标识，重试时保持不变。
- 联合唯一索引（`uk_user_request`）：由数据库强约束同一用户同一请求号最多只有一行。

**怎么做：**

1. 新增迁移脚本 `sql/upgrade-002-stock-log-request-id.sql`，增加 `user_id`、`request_id`、`promo_id`、`order_id` 四列。
2. `request_id` 和 `order_id` 允许为 `NULL`，`promo_id` 默认 `0`（Java 层把 `null` 统一转为 `0` 落库和比对）。
3. 创建 `UNIQUE KEY uk_user_request (user_id, request_id)`。

**边界：** MySQL 唯一索引允许多个 `NULL` 并存，因此历史行不会阻塞迁移。若历史库已有手工改表记录，执行前需先核对表结构。

#### 细节二：幂等预查、并发冲突回查与三态返回

**做什么：** 保证重试请求不被售罄或令牌误杀，并让并发重试安全收敛到同一条流水。

**怎么做：**

1. 入口在 `RateLimiter` 和登录校验之后、令牌与售罄检查之前，按 `(user_id, request_id)` 预查。
2. 命中后核对 `itemId`、`amount`、`promoId`（统一化后），不一致直接抛 `PARAMETER_VALIDATION_ERROR`。
3. 工作线程用独立事务插入流水。若触发唯一键冲突，在事务外回查原记录并按三态返回，不再发 MQ。

```text
status = 2 → 返回 SUCCESS（带 requestId、stockLogId、orderId）
status = 1 → 返回 PENDING（带 requestId、stockLogId）
status = 3 → 返回 FAILED（不删不覆写旧流水，新购买须换新 requestId）
```

**边界：** `status=1` 时不自动重发半消息。若进程在写入 `status=1` 后、半消息到达 Broker 前宕机，流水会停在 `status=1`，需后续人工或 S3 对账处理。

#### 细节三：订单提交时原子回写 `order_id`

**做什么：** 把“订单落库、销量增加、流水置成功并绑 `order_id`”锁在同一个 MySQL 事务里。

**怎么做：**

1. 不修改 MyBatis Generator 生成的 `StockLogDOMapper`，改为在手工维护的 `StockLogStatusMapper.xml` 新增条件更新 SQL。
2. SQL 条件为 `WHERE stock_log_id = #{stockLogId} AND status = 1`，同时写入 `status = 2, order_id = #{orderId}`。
3. 在 `OrderServiceImpl.createOrder` 中断言影响行数必须为 1，否则抛异常回滚整笔订单。

**边界：** 条件更新防止已回滚（`status=3`）的流水被误改为成功。非主路径的 `stock-mode=mysql` 不在本次改造范围内。

#### 细节四：队列限时背压、结果查询与前端复用

**做什么：** 防止慢下游拖垮 Tomcat 线程，并提供独立的查单入口和前端防重逻辑。

- 背压（Backpressure）：下游变慢时，入口限时返回或快速拒绝，不让请求线程无限堆积。

**怎么做：**

1. 给 `future.get` 加上配置化的等待上限。触发超时异常时返回 `pending + requestId`，**不要调用 `cancel(true)`**。
2. 新增 `GET /order/result?requestId=...`，仅查当前登录用户记录；查不到时返回 `pending`（说明任务可能还在排队）。
3. `html/getitem.html` 维护页面级 `pendingRequestId` 并加按钮提交锁；超时或收到 `pending` 时保留原号轮询，收到明确成功或业务失败才清空。

**边界：** 队列在应用内存中，若应用在任务排队期间重启，未开始的任务会丢失；客户端用原号重新提交可正常新建流水。

### 3.3 为什么选这个方案

| 方案 | 做法 | 好处 | 代价 |
| --- | --- | --- | --- |
| 复用 `stock_log` 唯一索引 | 加字段和 `(user_id, request_id)` 唯一键 | 与订单同事务，改动小，可查原单 | 预查会增加一次主键/索引读 |
| Redis 分布式锁 | 下单前抢锁、结束后放锁 | 并发拦截快 | 放锁后仍需持久化状态，不能替代结果表 |
| 独立请求幂等表 | 新建表维护请求状态 | 与库存流水解耦 | 多一次跨表写入与状态同步成本 |

**选择：复用 `stock_log` 唯一索引。** 当前项目每次下单本来就要写 `stock_log` 并靠它做 RocketMQ 事务回查。直接复用这张表能把请求防重、事务状态和订单号收拢到一行记录，改动最小且无跨表一致性包袱。

## 4. 预计改哪些文件

> 这是计划，不是实际改动。所有新增和修改代码均须遵守 `AGENTS.md` 中的中文注释规范。

| 操作 | 文件 | 改什么 |
| --- | --- | --- |
| 新增 | `sql/upgrade-002-stock-log-request-id.sql` | 为 `stock_log` 加 4 列和 `uk_user_request` 唯一索引 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/dataobject/StockLogDO.java` | 补充 `userId`、`requestId`、`promoId`、`orderId` 字段 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/dao/StockLogStatusMapper.java` | 新增按请求号查询、插入、绑定订单号的条件更新接口 |
| 修改 | `src/main/resources/mapping/StockLogStatusMapper.xml` | 实现上述手工 SQL，不修改 MBG 生成的映射文件 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/service/StockLogService.java` | 新增按请求号查询、创建或冲突回查、标记成功接口 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/service/impl/StockLogServiceImpl.java` | 实现 `DuplicateKeyException` 事务外回查和三态支撑 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/service/model/OrderTransactionResult.java` | 补充 `requestId`、`orderId` 字段与静态工厂方法 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java` | `createOrder` 改用条件更新写 `status=2` 和 `order_id` |
| 修改 | `src/main/java/com/imooc/miaoshaproject/mq/LocalTransactionListener.java` | 保持回查映射，按需透传或读取 `orderId` |
| 修改 | `src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java` | 成功/失败/待确认结果携带 `requestId` 和 `orderId` |
| 修改 | `src/main/java/com/imooc/miaoshaproject/controller/OrderController.java` | 接入 `requestId` 预查、限时等待、配置化参数和 `/order/result` |
| 修改 | `src/main/java/com/imooc/miaoshaproject/error/EmBusinessError.java` | 新增 `QUEUE_BUSY(30004)` 区分队列满与限流 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/controller/GlobalExceptionHandler.java` | 业务异常改为日志记录，去掉高频 `printStackTrace()` |
| 修改 | `src/main/resources/application.yml` | 新增 `rate-limit-qps` 和 `queue-wait-timeout-ms` 配置项 |
| 修改 | `html/getitem.html` | 生成并复用 `pendingRequestId`，处理 `pending` 轮询 |
| 修改 | `scripts/smoke-order.ps1` | 下单请求补充 `requestId` 参数并核对返回的 `orderId` |
| 新增 | `src/test/java/com/imooc/miaoshaproject/controller/OrderControllerIdempotencyTest.java` | 单测覆盖预查、参数篡改、队列超时和查单逻辑 |
| 修改 | `src/test/java/com/imooc/miaoshaproject/service/impl/StockLogStatusMySqlIT.java` | 集成测试验证唯一索引并发冲突与 `order_id` 原子更新 |

`ItemServiceImpl.initStockLog` 若被其他测试或旧路径引用，保留原方法或在核对所有调用点后统一收口到 `StockLogService`。`sql/miaosha.sql` 的初始化建表脚本不强行重写，仅通过增量升级脚本演进，并在文档说明执行顺序。

## 5. 按什么顺序做

### 第 1 步：完成数据库迁移脚本与手工 Mapper 层

- 新增 `sql/upgrade-002-stock-log-request-id.sql`。
- 扩展 `StockLogDO`、`StockLogStatusMapper` 及其 XML，保留 `StockLogDOMapper` 原状。
- 用本地 JDK 8 编译确认无语法与映射错误。

**做完的标志：** `mvn test-compile` 退出码为 0，新增 SQL 覆盖查询、插入和 `status=1→2` 更新。

**卡住了怎么办：** 若 `StockLogDO` 增加字段影响现有 `StockLogDOMapper` 的 `selectByPrimaryKey`，检查 `StockLogDOMapper.xml` 是否仍只映射原有 4 列；不要改动 MBG 生成的 XML，新查询统一走 `StockLogStatusMapper`。

### 第 2 步：实现 `StockLogService` 并发防重与 `OrderServiceImpl` 原子绑定

- 在 `StockLogServiceImpl` 实现创建流水并在捕获 `DuplicateKeyException` 后于事务外回查。
- 在 `OrderServiceImpl.createOrder` 用条件更新写入 `status=2` 和 `order_id`，影响行数不为 1 则抛异常回滚。
- 扩展 `OrderTransactionResult`、`MqProducer` 和 `LocalTransactionListener` 透传 `requestId` 与 `orderId`。

**做完的标志：** 现有 `OrderTransactionTest` 和 `LocalTransactionListenerTest` 适配后全部通过。

**卡住了怎么办：** 若 `DuplicateKeyException` 触发时外层已经开了 Spring 事务，会导致事务被标为 `rollback-only` 而无法回查。确保 `createOrFind` 外层不加 `@Transactional`，只让单次插入走独立事务。

### 第 3 步：改造 `OrderController` 入口、背压与异常日志

- 在 `application.yml` 增加限流阈值与队列等待超时配置；在 `EmBusinessError` 新增 `QUEUE_BUSY`。
- 改造 `OrderController.createOrder`：接入 `requestId` 预查、参数校验、限时 `future.get(timeout)`（不 `cancel(true)`）。
- 新增 `GET /order/result`，改造 `GlobalExceptionHandler` 去掉业务异常的 `printStackTrace()`。

**做完的标志：** 新增 `OrderControllerIdempotencyTest` 覆盖重试、篡改、超时、队列满和查单，全部通过。

**卡住了怎么办：** 若 `OrderController` 依赖 `HttpServletRequest` 和 `RedisTemplate` 难以直接单测，将核心校验与三态响应组装拆成包级可见方法或通过构造/字段注入测试替身。

### 第 4 步：更新前端、冒烟脚本并补充 MySQL 集成测试

- 更新 `html/getitem.html` 维护 `pendingRequestId`、按钮防连点和 `pending` 轮询。
- 更新 `scripts/smoke-order.ps1` 传入 `requestId`。
- 在 `StockLogStatusMySqlIT` 增加双线程并发插入触发唯一索引冲突、`status=1→2` 写 `order_id` 的真实 MySQL 用例。

**做完的标志：** 全部离线单元测试通过；若本机提供 `MIAOSHA_STOCK_IT_*` 环境变量，MySQL 集成测试也通过。

**卡住了怎么办：** 若本机未配置 `MIAOSHA_STOCK_IT_*` 环境变量，集成测试按现有约定跳过并在 Build Log 明确记为 `未运行` 与原因，不伪造通过记录。

## 6. 怎么测试、怎样算做完

### 要跑的命令

```powershell
# 1. 编译并运行全部离线单元测试（仓库根目录，离线，约 30 秒）
$env:JAVA_HOME = "D:\software\jdk-8"
mvn -DforkCount=0 test

# 2. 专用 MySQL 集成测试（需先在测试库执行 upgrade-002 SQL 并配置 MIAOSHA_STOCK_IT_*，约 15 秒）
$env:JAVA_HOME = "D:\software\jdk-8"
mvn "-Dtest=StockLogStatusMySqlIT" -DforkCount=0 test

# 3. 完整打包检查（仓库根目录，离线，约 30 秒）
$env:JAVA_HOME = "D:\software\jdk-8"
mvn package -DskipTests
```

- 命令 1 和命令 3 在仓库根目录离线执行；当前环境 JDK 8 需加 `-DforkCount=0`（见 `2026-12-06 Build Log` 记录）。
- 命令 2 需要连接本机专用 MySQL 测试库，执行前需先确认库名和环境变量，不操作业务库。

### 通过标准

| 场景 | 怎么验 | 算通过的结果 |
| --- | --- | --- |
| 同号串行重试 | 单测：首次成功后再用同 `requestId` 提交 | 不再发 MQ，返回原 `orderId` |
| 售罄后重试 | 单测：设售罄标记后用已成功 `requestId` 重试 | 绕过售罄检查，返回原 `SUCCESS` |
| 同号篡改参数 | 单测：同 `requestId` 改 `itemId` 或 `amount` | 返回 `PARAMETER_VALIDATION_ERROR` |
| 并发唯一键冲突 | `StockLogStatusMySqlIT` 双线程同号插入 | 仅 1 次成功，另 1 次回查到原记录 |
| 队列等待超时 | 单测：工作线程 sleep 超过等待上限 | 返回 `pending + requestId`，后台继续完成 |
| 查单接口 | 单测：分别查 `status=1/2/3` 及未落库记录 | 对应返回 `pending`、`success(orderId)`、`fail` |
| 整体回归 | `mvn -DforkCount=0 test` | 退出码 0，已有与新增单测全部通过 |

基准参考：`2026-12-06 Build Log` 中离线单测在 JDK 8 + `-DforkCount=0` 下全绿通过。MySQL 集成测试每个用例结束后按 `stock_log_id` 清理测试行，不留脏数据。

### 交付前还要确认

- [ ] 用 `git diff` 核对所有新增和修改文件均符合中文注释规范。
- [ ] 核对未触碰 `AGENTS.md`、历史 Build Log 等本次范围外的已有未提交改动。
- [ ] 确认 `GlobalExceptionHandler` 不再在限流或队列满时打印完整堆栈。
- [ ] 生成对应的 Build Log 和完整改动 diff 文档。

## 7. 风险和回滚

**最要小心的：** 强制 `requestId` 必填会影响未改造的旧脚本（如 `traffic_governance_benchmark.py`）。另外，等待超时后若误调 `cancel(true)`，会中断正在写库或发 MQ 的线程。

**怎么降低：** 同步更新前端和冒烟脚本，并在文档注明旧压测脚本需补参数。代码审查和单测显式断言超时分支不调用 `cancel(true)`。

**要撤回怎么办：** 按第 4 节清单逐一撤销本次改动的文件。**切勿执行 `git reset --hard` 或 `git checkout -- .`**，以免冲掉上一轮未提交的底座改动。数据库若已执行升级脚本，单独删除 `uk_user_request` 索引和新增 4 列即可。

## 8. 做完之后怎么用

- **怎么用：** 前端商品页自动生成并复用 `requestId`。接口调用方需传 `requestId`，收到 `pending` 后轮询 `GET /order/result?requestId=...`。
- **需要手动做的：** 在目标 MySQL 库执行 `sql/upgrade-002-stock-log-request-id.sql`；若使用 JMeter 或 `scripts/traffic_governance_benchmark.py`，需补充 `requestId` 参数。
- **会产出：** 本计划第 4 节列出的代码、SQL 迁移与测试文件，以及实施记录 `docs/build-logs/2026-12-08-01-order-request-idempotency-and-queue-timeout.md` 和对应 `-changes.md`。

## 9. 请你审查

**建议重点看：**
1. 第 3.1 节的入口顺序：幂等预查放在限流/登录之后、令牌/售罄之前，确保售罄后重试仍能拿回原单。
2. 第 3.2 节的超时策略：`Future.get(timeout)` 到时只释放 HTTP 线程，不中断后台工作线程。
3. 第 4 节的改动范围：本次只闭环请求幂等、背压和查单，不包含令牌 Lua 原子化与多实例全局限流。

**需要你拍板的：**
1. `requestId` 是否在 `/order/createorder` 设为必填？（推荐：必填，同步改前端和 `smoke-order.ps1`）
2. 队列满是否新增独立错误码 `QUEUE_BUSY(30004)`？（推荐：新增，与 `RATELIMIT(30003)` 区分）
3. 默认配置 `miaosha.queue-wait-timeout-ms=500`、`miaosha.rate-limit-qps=5` 是否合适？（推荐：采用）

**审查记录：** 待填写

**怎么开始执行：** 你明确说「按这个 Plan 执行」或调用 `$my-plan execute docs/plans/2026-12-08-01-order-request-idempotency-and-queue-timeout.md`。只改上面的 `status` 不算授权。

> 换会话或换 Agent 工具执行时，直接把这份文件交给它，并说「按这个 Plan 执行」。执行约定见第 0 节。
