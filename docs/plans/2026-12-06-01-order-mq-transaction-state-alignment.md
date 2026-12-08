---
plan_id: "2026-12-06-01-order-mq-transaction-state-alignment"
title: "对齐下单事务回滚与 RocketMQ 本地事务状态"
status: partial
created_at: "2026-12-06"
updated_at: "2026-12-06"
build_log: "docs/build-logs/2026-12-06-01-order-mq-transaction-state-alignment.md"
---

# 对齐下单事务回滚与 RocketMQ 本地事务状态 — 实施计划（Plan）

> 状态：待人工审查。**生成本文档不会自动修改代码。**
>
> 本计划只描述实施方案，不包含生产代码、测试代码或配置修改。执行需要用户明确调用 `$my-plan execute docs/plans/2026-12-06-01-order-mq-transaction-state-alignment.md`。

## 1. 先看结论（30 秒读懂）

**要解决的问题：** 下单事务由 Spring 依据 `rollbackFor = Exception.class` 处理，当前 `MqProducer.executeLocalTransaction` 却只捕获 `BusinessException` 并直接写入 `stock_log.status = 3`。运行时异常会让数据库事务回滚，但流水仍可能停留在 `status = 1`，RocketMQ 只能继续得到 `UNKNOWN`。同时，`transactionAsyncReduceStock` 把 `COMMIT`、`ROLLBACK` 和 `UNKNOWN` 压缩成了两个布尔值。

**改完会怎样：** `stock_log.status = 3` 将由 `createOrder` 的明确回滚完成回调写入独立事务。Producer 的执行和回查逻辑都依据流水的持久化状态返回 MQ 状态。HTTP 下单链路将区分成功、明确失败和待确认，运行时异常不会再因为没有命中 `catch (BusinessException)` 而留下不一致的状态映射。

**本次主要做法：** 新增独立的流水状态服务和条件更新 Mapper，在 `OrderServiceImpl.createOrder` 的 `afterCompletion` 中处理明确回滚，在可测试的 `LocalTransactionListener` 中统一按 `stock_log.status` 映射 RocketMQ 状态，并将 `transactionAsyncReduceStock` 改为三态结果。

**改动前 / 改动后：**

```text
改动前
OrderController.initStockLog(status=1)
  → MqProducer 发半消息
  → executeLocalTransaction 调用 createOrder
      ├─ BusinessException → catch 中直接写 status=3 → ROLLBACK
      └─ RuntimeException   → Spring 回滚 → catch 未命中 → UNKNOWN，status 仍为 1
  → transactionAsyncReduceStock 把 UNKNOWN 转成 false
  → Controller 把“待确认”当成“下单失败”

改动后
OrderController.initStockLog(status=1)
  → MqProducer 发半消息
  → createOrder 注册回滚状态回调
      ├─ 明确回滚 → afterCompletion → REQUIRES_NEW 条件写 status=3
      ├─ 成功提交   → 事务内写 status=2
      └─ 提交结果未知 → 保留 status=1
  → LocalTransactionListener 按 status 映射 COMMIT / ROLLBACK / UNKNOWN
  → Controller 区分 SUCCESS / FAILED / PENDING
```

变化集中在事务完成事实和 MQ 状态映射之间。异常类型只负责触发事务完成，最终 MQ 状态由可回查的 `stock_log.status` 决定。

## 2. 现状、目标和边界

**现状（代码证据）：**

- `OrderServiceImpl.createOrder` 在 `src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java:68` 使用 `@Transactional(rollbackFor = Exception.class)`。方法先通过 `ItemService.decreaseStock` 预扣 Redis，再写订单、销量和 `stock_log.status = 2`。
- `OrderServiceImpl.java:104` 已注册 `TransactionSynchronizationManager.afterCompletion`，当前回调只在 `STATUS_ROLLED_BACK` 时尝试 3 次回补 Redis。回调注册位置在库存扣减之后。
- `MqProducer.java:64` 的 `executeLocalTransaction` 只捕获 `BusinessException`，并在 catch 中读取 `stock_log` 后无条件写入 `status = 3`。
- `MqProducer.java:88` 的 `checkLocalTransaction` 已按 `status = 1、2、其他` 映射 `UNKNOWN、COMMIT、ROLLBACK`，但“其他状态”会把未定义状态也当成回滚，且这套映射与执行回调重复维护。
- `MqProducer.java:110` 的 `transactionAsyncReduceStock` 返回 `boolean`，当前把 `UNKNOWN` 与明确回滚都转换为 `false`。
- `OrderController.java:207` 和 `OrderController.java:233` 的队列泄洪、同步直调分支都把 `false` 转成 `BusinessException("下单失败")`。
- `ItemServiceImpl.initStockLog` 在 `src/main/java/com/imooc/miaoshaproject/service/impl/ItemServiceImpl.java:174` 创建 `status = 1` 的初始流水。
- `sql/miaosha.sql:120` 已定义 `stock_log.status` 的三态含义，不需要新增表字段。
- `OrderTransactionTest` 已验证 checked exception 和 runtime exception 能触发数据库回滚及 Redis 回补，但尚未验证回滚后流水状态写入和 Producer 回查映射。

**本次要完成：**

- 明确回滚时，在事务完成回调中通过独立事务把 `stock_log.status` 从 `1` 改为 `3`。
- 使用条件更新保护 `status = 2`，避免并发回查或重复补偿把已提交流水覆盖成失败。
- 让 `executeLocalTransaction` 和 `checkLocalTransaction` 共用同一套 `status` 映射。
- 让 Producer 和 Controller 保留 `SUCCESS、FAILED、PENDING` 三种业务结果。
- 增加单元测试和 MySQL 事务测试，证明 checked exception、runtime exception、未知状态和并发条件更新的行为。
- 按仓库中文注释规范补充文件级说明、方法说明和事务边界注释。

**本次不做：**

- 不新增 `requestId`，不实现重复下单幂等。
- 不新增订单结果查询接口。`PENDING` 响应会携带 `stockLogId` 作为关联信息，查询接口留给后续请求幂等和结果查询计划。
- 不改动 `MqConsumer` 的库存消费幂等逻辑。
- 不新增后台恢复调度。进程在原事务回滚后、`afterCompletion` 写入 `status = 3` 前退出时，`status = 1` 仍需后续恢复任务或人工对账。
- 不修改 `sql/miaosha.sql` 的表结构，不执行生产数据迁移。

**约束或待确认：**

- 项目使用 Java 8、Spring Boot 2.0.5、MyBatis Spring Boot 1.3.1 和 RocketMQ 4.3.0。实现继续使用现有依赖，不新增第三方库。
- `StockLogDOMapper` 和对应 XML 是 MyBatis Generator 产物。本计划新增独立的 `StockLogStatusMapper`，避免手工改动生成文件后被重新生成覆盖。
- 当前 Git 工作区已有用户修改和未跟踪文件。执行时必须保留 `AGENTS.md`、`CLAUDE.md`、`docs/README.md` 的既有修改，以及 `docs/narrative/` 和 `docs/reference/hmdp-plus-comparison.md` 的未跟踪内容。
- 真实 Broker 在提交确认丢失后的回查实验需要 NameServer、Broker、MySQL 和 Redis。计划阶段只定义验收步骤，不假定这些服务当前可用。

## 3. 方案怎么工作

### 3.1 主流程

```mermaid
flowchart LR
    A[初始化 stock_log status=1] --> B[发送 RocketMQ 半消息]
    B --> C[executeLocalTransaction]
    C --> D[调用 createOrder 事务]
    D --> E{事务完成结果}
    E -- 提交 --> F[事务内写 status=2]
    E -- 明确回滚 --> G[afterCompletion 独立事务写 status=3]
    E -- 未知 --> H[保留 status=1]
    F --> I[COMMIT_MESSAGE]
    G --> J[ROLLBACK_MESSAGE]
    H --> K[UNKNOWN，Broker 回查]
    K --> L{读取 stock_log.status}
    L -- 2 --> I
    L -- 3 --> J
    L -- 1 --> K
```

**看图要点：** `stock_log.status` 是 Producer 执行和 Broker 回查共同读取的持久化事实。明确回滚只在 Spring 报告 `STATUS_ROLLED_BACK` 时写入 `3`，结果无法证明时保留 `1`。

**具体流程：**

1. `OrderController` 先调用 `ItemService.initStockLog`，提交一条 `status = 1` 的流水，再调用 `MqProducer.transactionAsyncReduceStock`。
2. `LocalTransactionListener.executeLocalTransaction` 调用 Spring 代理后的 `OrderService.createOrder`。成功时，`createOrder` 在原事务内写入 `status = 2`。
3. `createOrder` 在事务入口注册状态回调。事务明确回滚后，回调通过 `StockLogService` 的 `REQUIRES_NEW` 方法执行条件更新 `status = 1 → 3`。现有 Redis 回补回调继续负责 Redis 预扣库存恢复。
4. `executeLocalTransaction` 捕获本地调用异常后只读取流水状态并转换成 MQ 状态。`checkLocalTransaction` 调用相同的转换逻辑。
5. `transactionAsyncReduceStock` 将 MQ 状态转换为 `SUCCESS、FAILED、PENDING`。Controller 对 `PENDING` 返回独立的 `pending` 响应，并保留 `stockLogId`。

### 3.2 关键实现细节

#### 事务回调和独立状态写入

**作用：** 让 checked exception、runtime exception 和其他导致明确回滚的异常都走同一条状态记录路径。

**拟议修改：**

- 在 `OrderServiceImpl.createOrder` 方法开始处注册 `afterCompletion` 状态回调，位置早于商品、用户、数量和活动校验。
- 回调只处理 `TransactionSynchronization.STATUS_ROLLED_BACK`。
- 回调调用新增的 `StockLogService.markRollbackIfPending(stockLogId)`。
- `markRollbackIfPending` 使用 `@Transactional(propagation = Propagation.REQUIRES_NEW)`，因为原始下单事务已经完成，`status = 3` 需要独立提交。
- 回调捕获状态写入异常并记录 `stockLogId`。写入失败时保留 `status = 1`，让回查返回 `UNKNOWN`，不伪造明确回滚。
- 当前 Redis 回补回调保留在 Redis 扣减成功之后，避免未预扣库存时执行回补。

**边界：** 进程在原事务结束后、状态回调完成前退出时，`status` 可能保持 `1`。本计划不新增自动恢复调度，因此测试和交付文档必须记录这个边界。

#### 条件更新和状态单向流转

**作用：** 保护已经提交的 `status = 2`，并使重复的失败回调具备幂等性。

**拟议 SQL：**

```sql
UPDATE stock_log
SET status = 3
WHERE stock_log_id = #{stockLogId}
  AND status = 1
```

执行结果为 `0` 行时，服务读取当前流水状态再决定返回值。`status = 2` 只返回 `COMMIT_MESSAGE`，`status = 3` 只返回 `ROLLBACK_MESSAGE`，`status = 1`、空记录和未知状态都返回 `UNKNOW`。

#### Producer 回调和回查

**作用：** 让一次执行和后续 Broker 回查使用相同的状态判断。

**拟议修改：**

- 新增 `LocalTransactionListener`，把当前 `MqProducer.init` 中的匿名 `TransactionListener` 提取为可单元测试的组件。
- `executeLocalTransaction` 只调用 `OrderService.createOrder`，捕获异常后调用 `resolveLocalTransactionState`。它不再直接修改 `stock_log`。
- 成功日志放在本地事务调用的 `try` 块之外，避免成功提交后的日志异常被当作本地事务失败。
- `checkLocalTransaction` 解析消息中的 `stockLogId` 后调用同一个 `resolveLocalTransactionState`。
- `resolveLocalTransactionState` 只显式识别 `1、2、3`。空记录、空状态和其他值返回 `UNKNOW`。
- `MqProducer.init` 只负责创建 Producer、启动 Producer 和注册 `LocalTransactionListener`。

**边界：** `UNKNOWN` 表示当前没有足够持久化事实证明提交或回滚。它不能在 `transactionAsyncReduceStock` 中继续转换为普通失败。

#### 三态结果和 HTTP 返回

**作用：** 保留 MQ 层的三种结果，避免 Controller 把“待确认”显示为“下单失败”。

**拟议修改：**

- 新增 `OrderTransactionResult`，包含 `State` 和 `stockLogId`。`State` 只有 `SUCCESS、FAILED、PENDING`。
- `transactionAsyncReduceStock` 返回 `OrderTransactionResult`。发送异常或 MQ 返回 `UNKNOW` 时返回 `PENDING`。
- `OrderController` 的队列泄洪和同步直调分支都使用 `Future<OrderTransactionResult>` 或同类型结果处理。
- `FAILED` 继续转换为现有 `BusinessException`。
- `SUCCESS` 保持现有成功响应形状。
- `PENDING` 返回 `CommonReturnType` 的 `pending` 状态和 `stockLogId`。不在本计划中增加查询接口。
- 更新 `CommonReturnType` 的中文注释，使其准确描述 `success、fail、pending` 三种返回状态。

### 3.3 为什么选这个方案

- **选择：** 以事务完成回调记录明确回滚，以 `stock_log.status` 作为 MQ 执行和回查的共同事实来源。这样异常分类与事务完成结果分离，提交阶段结果未知时可以保留 `UNKNOWN`。
- **没有采用：** 不在 `executeLocalTransaction` 中对所有 `Exception` 无条件写入 `status = 3`。事务提交阶段抛出的异常可能无法证明数据库已经回滚，直接写失败会阻断后续正确回查。
- **没有采用：** 不把所有运行时异常统一包装为 `BusinessException`。方法体内的运行时异常可以触发回滚，但提交结果未知的异常仍需要依赖流水状态判断。
- **实现取舍：** 不修改 MyBatis Generator 生成的 `StockLogDOMapper`，新增自定义 Mapper 保存条件更新，避免下次生成代码覆盖手工修改。

## 4. 预计修改哪些文件

> 这是**计划**，不是实际 Diff。新增文件的具体包路径已按当前项目结构确定，执行前仍需核对编译入口和已有命名约定。

| 操作 | 文件路径 | 计划改什么、有什么作用 |
| --- | --- | --- |
| 修改 | `src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java` | 在 `createOrder` 事务入口注册流水回滚回调。明确回滚时调用独立状态服务写 `status = 3`。保留成功事务内写 `status = 2` 和 Redis 回补逻辑。补充类级、方法级和事务边界中文注释。 |
| 新增 | `src/main/java/com/imooc/miaoshaproject/service/StockLogService.java` | 定义读取流水和条件标记回滚的方法，供 `OrderServiceImpl`、`LocalTransactionListener` 使用。说明方法的输入、状态转换和失败返回。 |
| 新增 | `src/main/java/com/imooc/miaoshaproject/service/impl/StockLogServiceImpl.java` | 实现流水状态服务。`markRollbackIfPending` 使用 `REQUIRES_NEW`，`getById` 读取回查状态。说明独立事务的原因和更新行数含义。 |
| 新增 | `src/main/java/com/imooc/miaoshaproject/dao/StockLogStatusMapper.java` | 声明自定义 `markRollbackIfPending`，避免直接改动生成的 `StockLogDOMapper`。 |
| 新增 | `src/main/resources/mapping/StockLogStatusMapper.xml` | 实现 `status = 1` 才能更新为 `3` 的条件 SQL，并用中文 XML 注释说明状态单向流转约束。 |
| 新增 | `src/main/java/com/imooc/miaoshaproject/mq/LocalTransactionListener.java` | 承载 `executeLocalTransaction`、`checkLocalTransaction` 和统一状态解析逻辑，使 Producer 回调可独立测试。 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java` | 移除匿名监听器中的直接流水更新，注册 `LocalTransactionListener`，把 `transactionAsyncReduceStock` 的返回值改为三态结果，并保留普通异步消息方法。 |
| 新增 | `src/main/java/com/imooc/miaoshaproject/service/model/OrderTransactionResult.java` | 表达 `SUCCESS、FAILED、PENDING` 和对应 `stockLogId`，连接 Producer 和 Controller。 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/controller/OrderController.java` | 修改队列泄洪和同步直调两条分支，区分成功、明确失败和待确认。待确认响应携带 `stockLogId`。补充线程中断和 Future 失败路径的中文说明。 |
| 修改 | `src/main/java/com/imooc/miaoshaproject/response/CommonReturnType.java` | 只更新状态字段的中文注释，说明 `pending` 响应的用途。保持现有 JSON 结构。 |
| 修改 | `src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java` | 注入流水状态服务测试替身，验证事务回滚后先写失败状态再执行 Redis 回补，并覆盖回调注册前发生运行时异常的路径。 |
| 新增 | `src/test/java/com/imooc/miaoshaproject/mq/LocalTransactionListenerTest.java` | 使用动态代理替身验证执行回调和 Broker 回查对 `status = 1、2、3` 的映射，以及异常后读取持久化状态的行为。 |
| 新增 | `src/test/java/com/imooc/miaoshaproject/service/impl/StockLogStatusMySqlIT.java` | 使用现有 `MIAOSHA_STOCK_IT_*` 专用 MySQL 测试库，验证 `REQUIRES_NEW` 提交和条件更新不能覆盖 `status = 2`。 |

**不计划修改：** `src/main/java/com/imooc/miaoshaproject/dao/StockLogDOMapper.java`、`src/main/resources/mapping/StockLogDOMapper.xml`、`sql/miaosha.sql` 和 `MqConsumer`。如果执行前发现项目构建只扫描生成 Mapper XML，需先核对 MyBatis Mapper 扫描配置，再决定是否把自定义语句并入现有 XML。

## 5. 按什么顺序实施

### 第 1 步：建立基线并确认 Mapper 扫描

- [x] 记录当前分支、HEAD、工作区状态和已有修改，确保后续 Build Log 只记录本计划产生的变更。
- [x] 核对 `src/main/resources/mapping/` 的 Mapper 扫描方式，确认新增 `StockLogStatusMapper.xml` 会被 Spring Boot 2.0.5 的 MyBatis 配置加载。
- [x] 核对 `StockLogStatusMapper` 的包扫描范围，确认无需额外配置。
- **完成标志：** 能明确说明新增 Mapper 会被加载，且没有覆盖用户已有修改。

### 第 2 步：新增流水状态服务和条件更新

- [x] 新增 `StockLogStatusMapper.java` 和 `StockLogStatusMapper.xml`。
- [x] 实现 `UPDATE stock_log SET status = 3 WHERE stock_log_id = ? AND status = 1`。
- [x] 新增 `StockLogService` 和 `StockLogServiceImpl`。
- [x] 给 `markRollbackIfPending` 添加 `REQUIRES_NEW`，检查更新行数并把结果返回给调用方。
- [x] 给查询方法添加说明，明确 `null`、`status = 1、2、3` 和未知状态的含义。
- **完成标志：** Mapper 能加载，服务能在独立事务中完成 `1 → 3`，重复调用不会修改 `2` 或重复写入 `3`。

### 第 3 步：把回滚状态写入移到事务完成回调

- [x] 在 `OrderServiceImpl.createOrder` 的事务入口注册状态回调，位置早于商品和参数校验。
- [x] 在 `STATUS_ROLLED_BACK` 分支调用 `StockLogService.markRollbackIfPending`。
- [x] 保留当前 Redis 回补回调和最多三次重试逻辑，继续记录 `itemId、amount、stockLogId`。
- [x] 删除 `MqProducer` 中直接设置 `stockLogDO.status = 3` 的职责。
- [x] 更新类级和方法级中文注释，明确原始 DB 事务、Redis 预扣和独立流水状态事务的边界。
- **完成标志：** checked exception、runtime exception 和校验失败导致的回滚都能触发状态回调。成功路径仍只在原事务内写入 `status = 2`。

### 第 4 步：提取并重构 Producer 本地事务监听器

- [x] 新增 `LocalTransactionListener`，注入 `OrderService` 和 `StockLogService`。
- [x] 将当前匿名 `TransactionListener` 的参数读取、订单调用和回查逻辑迁移到新类。
- [x] `executeLocalTransaction` 捕获本地调用异常后调用统一状态解析，不直接写 `stock_log`。
- [x] 把成功日志放到本地事务调用成功之后，避免日志异常改变已提交事务的判断。
- [x] `checkLocalTransaction` 复用相同的状态解析方法，显式处理 `1、2、3` 和未知值。
- [x] 修改 `MqProducer.init` 注册新监听器，移除不再需要的 `StockLogDOMapper` 和旧异常处理 import。
- **完成标志：** 同一个 `stockLogId` 在执行回调和 Broker 回查中得到相同的 MQ 状态映射。

### 第 5 步：恢复三态结果并接入下单 Controller

- [x] 新增 `OrderTransactionResult`，包含 `State` 和 `stockLogId`，为简单 getter 保持必要的中文类级说明，避免重复注释生成式访问器。
- [x] 修改 `MqProducer.transactionAsyncReduceStock` 返回 `OrderTransactionResult`。
- [x] 将 `COMMIT_MESSAGE` 映射为 `SUCCESS`，`ROLLBACK_MESSAGE` 映射为 `FAILED`，`UNKNOW` 和结果无法确认的 `MQClientException` 映射为 `PENDING`。
- [x] 修改 `OrderController` 队列泄洪分支的 `Future<Object>` 为具体结果类型，保证 `stockLogId` 能随结果返回。
- [x] 修改同步直调分支使用相同的结果处理方法，避免两条入口行为分叉。
- [x] `FAILED` 继续抛出现有业务异常。`SUCCESS` 保持现有成功响应。`PENDING` 返回 `CommonReturnType` 的 `pending` 状态并携带 `stockLogId`。
- [x] `InterruptedException` 处理时恢复线程中断标志，再转换为当前业务异常。
- [x] 更新 `CommonReturnType` 的注释，明确三种响应状态。
- **完成标志：** `UNKNOWN` 不再被 Controller 当作普通失败，客户端响应能区分成功、失败和待确认。

### 第 6 步：补充单元测试和 MySQL 事务测试

- [x] 更新 `OrderTransactionTest` 的测试替身，验证回滚状态写入和 Redis 回补都发生。
- [x] 新增早期运行时异常场景，证明回调在库存预扣前注册也能写入 `status = 3`，且不会错误回补未扣减的 Redis 库存。
- [x] 新增 `LocalTransactionListenerTest`，覆盖 `status = 2 → COMMIT_MESSAGE`、`status = 3 → ROLLBACK_MESSAGE`、`status = 1 → UNKNOW`。
- [x] 覆盖流水不存在、空状态和未知状态，断言均返回 `UNKNOW`。
- [x] 新增 `StockLogStatusMySqlIT`，验证独立事务写入可以在原事务回滚后提交。
- [ ] 验证重复标记失败状态不会覆盖 `status = 2`，并检查更新行数为 `0` 时由回查决定最终状态。
- [x] 所有新增测试类和测试方法添加中文文件级、方法级说明，说明故障注入、测试数据和断言目的。
- **完成标志：** 单元测试证明状态映射和回调顺序，MySQL 测试证明独立事务和条件更新行为。

### 第 7 步：构建、回归和人工回查验收

- [x] 运行聚焦单元测试。
- [ ] 在具备专用 MySQL 测试库时运行 `StockLogStatusMySqlIT`，记录实际数据库连接、读写数据和清理结果。
- [x] 运行完整构建 `mvn clean package -DskipTests`。
- [ ] 在具备 NameServer、Broker、MySQL 和 Redis 的隔离环境中验证一次正常提交、一次明确回滚和一次待确认回查。
- [ ] 核对同一 `stockLogId` 的 `stock_log.status`、订单记录、Redis 库存和 MQ 回查日志。
- [x] 对比最终 Git diff 和基线，只保留本计划范围内的代码、测试和文档改动。
- **完成标志：** 构建通过，聚焦测试通过，真实环境可观察到 `status = 2、3、1` 分别对应提交、回滚和待确认。

## 6. 如何测试、怎样算完成

| 测试场景 | 执行方式 | 通过标准 |
| --- | --- | --- |
| checked exception 回滚 | 运行 `mvn -Dtest=OrderTransactionTest test` 中的业务异常用例 | DB 事务回滚，Redis 回补，状态服务尝试 `1 → 3`，监听器返回 `ROLLBACK_MESSAGE` |
| runtime exception 回滚 | 运行 `OrderTransactionTest` 的运行时异常用例 | DB 事务回滚，回调写入 `status = 3`，不依赖 `catch (BusinessException)` |
| 校验阶段异常 | 运行新增的早期异常用例 | 回调已注册，`status = 3`，未发生 Redis 回补 |
| 已提交状态回查 | 运行 `LocalTransactionListenerTest` | `status = 2` 返回 `COMMIT_MESSAGE` |
| 已回滚状态回查 | 运行 `LocalTransactionListenerTest` | `status = 3` 返回 `ROLLBACK_MESSAGE` |
| 待确认状态回查 | 运行 `LocalTransactionListenerTest` | `status = 1`、空记录和未知状态返回 `UNKNOW` |
| 条件更新保护 | 运行 `StockLogStatusMySqlIT` | `status = 2` 不会被改成 `3`，重复标记不会产生额外状态变化 |
| MQ 发送结果未知 | 在隔离 Broker 中制造发送或确认结果无法确认的场景 | Producer 返回 `PENDING`，Controller 不返回普通“下单失败” |
| 完整构建 | 运行 `mvn clean package -DskipTests` | Maven 退出码为 `0`，生成 `target/miaosha-1.0-SNAPSHOT.jar` |

**建议的聚焦命令：**

```powershell
mvn '-Dtest=OrderTransactionTest,LocalTransactionListenerTest' test
mvn '-Dtest=StockLogStatusMySqlIT' test
mvn clean package -DskipTests
```

`StockLogStatusMySqlIT` 需要与现有 `StockConsumeMySqlIT` 相同的专用测试库环境变量。没有这些环境变量时，记录为“未运行”，不能将结果写成通过。

**独立人工验收步骤：**

1. 准备隔离 MySQL、Redis、RocketMQ NameServer 和 Broker，确认使用 `stock-mode=lua`、`miaosha.mq-async-sync=true`。
2. 执行一次正常下单，记录日志中的 `stockLogId`。查询 `stock_log`，期望 `status = 2`。等待消费者完成后，再核对 MySQL 商品库存和消费记录。
3. 在隔离版本中注入订单写入后的业务异常，记录 `stockLogId`。期望订单和销量回滚、Redis 库存回补、`stock_log.status = 3`，半消息不被消费者处理。
4. 制造 Producer 提交确认丢失或进程在确认前退出的场景。重新观察 Broker 回查日志，期望 `status = 2` 时返回 `COMMIT_MESSAGE`，不重复扣 MySQL 库存。
5. 对状态标记失败的测试保留 `status = 1`，确认回查返回 `UNKNOW`，并记录后续人工处理所需的 `stockLogId`。
6. 清理本轮创建的测试订单、流水和商品库存记录。保留回查日志和状态快照供 Build Log 引用，不清理其他测试数据。

**交付验收：**

- [ ] `createOrder` 的明确回滚会独立提交 `stock_log.status = 3`。
- [ ] `status = 2` 不会被回滚回调覆盖。
- [ ] Producer 执行和回查复用统一状态映射。
- [ ] `UNKNOWN` 不再被压缩为普通失败。
- [ ] 修改文件均有准确、适量的中文注释，关键注释说明事务边界、Redis 回补和条件更新原因。
- [ ] 构建和可用环境下的测试结果已记录在对应 Build Log。

## 7. 风险与回滚

- **回调窗口风险：** 进程可能在原事务回滚后、`afterCompletion` 写入 `status = 3` 前退出，流水会保持 `status = 1`。本计划保留 `UNKNOWN`，不通过猜测写成失败。后续需要恢复任务或人工对账处理这类流水。
- **状态写入失败：** 独立事务写失败时，回调记录错误并保留 `status = 1`。Broker 会继续回查，Build Log 必须记录该场景未自动收敛。
- **HTTP 兼容性：** 新增 `pending` 状态是当前下单接口的响应语义变化。已有客户端只识别 `success` 和 `fail` 时，需要在手工验收中确认其行为。请求幂等和结果查询不在本计划范围内。
- **生成文件覆盖：** 本计划新增 `StockLogStatusMapper`，不手工改动 MyBatis Generator 生成的 `StockLogDOMapper`。执行前发现 Mapper 扫描不包含新增 XML 时，先修正扫描确认，再继续实现。
- **回滚方式：** 先停止新增下单流量和相关消费者，保留 `stock_log` 与 MQ 日志，再回退本计划新增和修改的文件。只恢复代码，不执行删除表、重置库存或清理历史流水。保护执行前已有的用户修改和未跟踪文件。

## 8. 完成后怎么用

- **使用方式：** 继续使用现有 `POST /order/createorder`。成功响应保持原有结构。明确失败返回原有 `fail` 响应。事务结果无法确认时返回 `pending` 和 `stockLogId`。
- **需要人手动做的事：** 准备专用 MySQL 测试库和 RocketMQ、Redis 依赖。真实 Broker 回查实验需要按验收步骤注入确认丢失或进程退出，不在普通单元测试中伪造为通过。
- **预计交付：** 事务状态对齐代码、条件更新 Mapper、三态下单结果、单元测试、MySQL 集成测试，以及 `docs/build-logs/2026-12-06-01-order-mq-transaction-state-alignment.md` 和对应的 `-changes.md`。

## 9. 供人工审查

- **建议重点检查：**
  1. `afterCompletion` 是否只在 `STATUS_ROLLED_BACK` 时写 `status = 3`，以及独立 Service 是否确实通过 Spring 代理调用。
  2. `executeLocalTransaction` 是否只读取状态，不再根据异常类型无条件写失败，`UNKNOWN` 是否能继续交给 Broker 回查。
  3. `PENDING` 的 HTTP 响应是否符合现有客户端兼容性要求，是否需要在执行前缩小为内部三态而暂不改变接口响应。
- **尚待确认：**
  1. 当前 MyBatis 扫描配置是否自动加载新增 `StockLogStatusMapper.xml`。默认按现有 `StockConsumeLogMapper.xml` 的加载方式执行前核对。
  2. 当前客户端是否已能处理 `CommonReturnType.status = "pending"`。如果不能，执行前可将结果状态放在 `data` 中并保持顶层 `status = "success"`，但这会降低 HTTP 层语义清晰度，默认保留 `pending` 并在验收中确认。
- **审查记录：** 已按本计划实施。代码、单元测试和构建结果见对应 Build Log，MySQL 集成测试与真实 Broker 回查仍待专用环境验收。
- **执行状态：** partial。已完成本地实现和可运行的单元验证，外部数据库、Redis、RocketMQ 组合验收尚未完成。
