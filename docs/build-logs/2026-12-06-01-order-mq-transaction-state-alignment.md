---
plan_id: "2026-12-06-01-order-mq-transaction-state-alignment"
title: "对齐下单事务回滚与 RocketMQ 本地事务状态 — Build Log"
status: partial
executed_at: "2026-12-06"
plan_path: "docs/plans/2026-12-06-01-order-mq-transaction-state-alignment.md"
base_commit: "614f1c1b84d3338fc59995e71c4f2d8a02c0ad66"
result_commit: "not-created"
---

# 对齐下单事务回滚与 RocketMQ 本地事务状态 — 实施记录（Build Log）

> 本记录只描述本次执行实际产生的代码改动和验证结果。

## 1. 这次实际做成了什么（30 秒读懂）

**执行结果：** 部分完成

**功能变化：** 明确回滚的流水状态现在由 `OrderServiceImpl.createOrder` 的事务完成回调交给独立事务服务写入 `status=3`。Producer 首次执行和 Broker 回查都读取同一条 `stock_log` 状态，并保留 `SUCCESS`、`FAILED`、`PENDING` 三种业务结果。

本地 JDK 8 编译、完整单元测试和打包均已通过。专用 MySQL 集成测试因本机未配置 `MIAOSHA_STOCK_IT_*` 环境变量停止，真实 Redis、RocketMQ 和 HTTP 联调尚未执行。

**最重要的改动：**

- 新增 `StockLogService`、条件更新 Mapper 和 `REQUIRES_NEW` 状态标记方法。
- 提取 `LocalTransactionListener`，统一 `status=1、2、3` 到 RocketMQ 状态的映射。
- 将 Controller 从布尔结果改为处理 `SUCCESS`、`FAILED`、`PENDING`，待确认响应携带 `stockLogId`。

**关联 Plan：** [docs/plans/2026-12-06-01-order-mq-transaction-state-alignment.md](../plans/2026-12-06-01-order-mq-transaction-state-alignment.md)

**代码基线：** `master` 分支，基线提交为 `614f1c1b84d3338fc59995e71c4f2d8a02c0ad66`。执行前已存在的修改包括 `AGENTS.md`、`CLAUDE.md`、`docs/README.md`、历史 Build Log，以及 `docs/narrative/` 和 `docs/reference/` 下的未跟踪资料。它们未参与本次实现。

## 2. 实际流程图

```text
initStockLog(status=1)
        ↓
发送 RocketMQ 半消息
        ↓
LocalTransactionListener.executeLocalTransaction
        ↓
OrderService.createOrder 原始事务
   ┌────┼───────────────┐
提交   明确回滚          结果待确认
 ↓       ↓                  ↓
status=2 afterCompletion   status=1
 ↓       ↓                  ↓
COMMIT  REQUIRES_NEW       UNKNOWN / PENDING
         写 status=3         Broker 后续回查
```

明确回滚的 `status=3` 和 Redis 回补都发生在原始事务结束后。状态标记使用条件更新，只允许 `status=1` 变成 `status=3`，因此已提交的 `status=2` 不会被该回调覆盖。

## 3. 具体改动与完整 diff

> 本次完整 Diff 见 [2026-12-06-01-order-mq-transaction-state-alignment-changes.md](2026-12-06-01-order-mq-transaction-state-alignment-changes.md)。该文件以基线提交为比较起点，排除了执行前已有的用户修改。

| 文件 | 操作 | 实际改动和影响 |
| --- | --- | --- |
| `src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java` | 修改 | 在 `createOrder` 事务入口注册 `afterCompletion`。明确回滚时调用流水状态服务，现有 Redis 回补仍在 Redis 预扣后注册。 |
| `src/main/java/com/imooc/miaoshaproject/service/StockLogService.java` | 新增 | 定义流水读取和 `status=1 → 3` 条件标记接口。 |
| `src/main/java/com/imooc/miaoshaproject/service/impl/StockLogServiceImpl.java` | 新增 | 使用 `REQUIRES_NEW` 提交独立流水状态事务。 |
| `src/main/java/com/imooc/miaoshaproject/dao/StockLogStatusMapper.java` | 新增 | 声明手工维护的条件更新 Mapper。 |
| `src/main/resources/mapping/StockLogStatusMapper.xml` | 新增 | 实现 `status=1` 才能更新为 `status=3` 的 SQL。 |
| `src/main/java/com/imooc/miaoshaproject/mq/LocalTransactionListener.java` | 新增 | 承载本地事务执行、回查和统一状态映射。异常不再直接写流水失败状态。 |
| `src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java` | 修改 | 注册新监听器，事务发送方法返回 `OrderTransactionResult`，MQ 异常返回 `PENDING`。 |
| `src/main/java/com/imooc/miaoshaproject/service/model/OrderTransactionResult.java` | 新增 | 表达 `SUCCESS`、`FAILED`、`PENDING` 和 `stockLogId`。 |
| `src/main/java/com/imooc/miaoshaproject/controller/OrderController.java` | 修改 | 队列泄洪和同步直调都接收三态结果，待确认时返回 `pending`。 |
| `src/main/java/com/imooc/miaoshaproject/response/CommonReturnType.java` | 修改 | 补充 `pending` 响应契约注释，JSON 结构保持现有模型。 |
| `src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java` | 修改 | 增加早期校验失败、流水状态标记事件，验证 checked exception 和 runtime exception 的回滚回调顺序及 Redis 回补边界。 |
| `src/test/java/com/imooc/miaoshaproject/mq/LocalTransactionListenerTest.java` | 新增 | 验证首次执行和 Broker 回查的统一映射。 |
| `src/test/java/com/imooc/miaoshaproject/service/impl/StockLogStatusMySqlIT.java` | 新增 | 准备真实 MySQL 的 `REQUIRES_NEW`、状态保护和幂等验证。当前环境未执行数据库写入。 |

所有本次涉及的生产代码、测试代码和 XML 都补充了文件职责、方法契约、事务边界、Redis 回补、MQ UNKNOWN 和条件更新原因的中文说明。

## 4. 按步骤完成了多少

| 计划步骤 | 完成情况 | 实际产出或阻碍 |
| --- | --- | --- |
| 建立基线并确认 Mapper 扫描 | 完成 | 确认 `@MapperScan("com.imooc.miaoshaproject.dao")` 和 `classpath:mapping/*.xml` 会加载新增 Mapper。记录基线提交和执行前工作区。 |
| 新增流水状态服务和条件更新 | 完成 | 新增 Service、Mapper 和 XML。主代码编译通过，JAR 中能看到新增 class 和 XML。真实 MySQL 提交行为待集成环境验证。 |
| 把回滚状态写入事务完成回调 | 完成 | `createOrder` 明确回滚后调用 `REQUIRES_NEW` 服务。`OrderTransactionTest` 验证早期校验失败、checked exception 和 runtime exception 的事件顺序。 |
| 提取并重构 Producer 本地事务监听器 | 完成 | 新增 `LocalTransactionListener`，执行和回查共用 `resolveLocalTransactionState`，单元测试通过。 |
| 恢复三态结果并接入 Controller | 完成 | Producer 和 Controller 已使用 `SUCCESS`、`FAILED`、`PENDING`。代码编译和打包通过。客户端实际兼容性待 HTTP 验收。 |
| 测试和构建 | 部分完成 | 完整本地测试和 JAR 打包通过。订单事务测试现在覆盖早期校验失败路径。MySQL 集成测试、Redis 联调、RocketMQ Broker 回查未完成。 |

**与 Plan 不同的地方：**

- Plan 中的普通 Maven 测试命令在本机 JDK 8 下使用 Surefire fork 时启动失败，测试数为 0。为获得实际断言证据，使用同一 JDK 8 加 `-DforkCount=0` 在 Maven 进程内运行，完整测试通过。
- 首次使用本机 JDK 21 编译时，旧版 Lombok 与 `maven-compiler-plugin 3.7.0` 因 `jdk.compiler` 模块封装失败。项目配置声明 Java 8，本次切换到本机已有的 JDK 8 完成编译和测试。

## 5. 测试结果与验收证据

所有 Maven 命令均在 PowerShell 中执行。通过的 Maven 命令使用 `JAVA_HOME=D:\software\jdk-8`。

| 实际命令或操作 | 结果 | 证据与说明 |
| --- | --- | --- |
| `mvn -DskipTests compile`，默认 JDK 21 | FAIL | 编译阶段失败，旧版注解处理器访问 `jdk.compiler` 内部字段被模块系统拒绝。 |
| `mvn '-Dtest=OrderTransactionTest,LocalTransactionListenerTest' test`，JDK 8 | FAIL | Surefire fork 启动失败，测试数为 0，未进入测试断言。 |
| `mvn '-Dtest=OrderTransactionTest,LocalTransactionListenerTest' -DforkCount=0 test`，JDK 8 | PASS | 8 个测试通过，0 failures，0 errors。 |
| `mvn -DforkCount=0 test`，JDK 8 | PASS | 15 个测试通过，包含配置测试、Producer 状态测试、订单事务测试和已有 Consumer 测试。运行时异常注入产生预期 WARN 日志，断言全部通过。 |
| `mvn '-Dtest=StockLogStatusMySqlIT' -DforkCount=0 test`，JDK 8 | 未运行 | 测试类在连接前因 `MIAOSHA_STOCK_IT_JDBC_URL` 未设置而停止，未创建连接、未写入 MySQL。 |
| `mvn clean package -DskipTests`，JDK 8 | PASS | 生成 `target/miaosha-1.0-SNAPSHOT.jar`。 |
| `mvn package -DskipTests`，JDK 8 | PASS | 最终工作区代码重新编译并成功打包。 |
| `jar tf target/miaosha-1.0-SNAPSHOT.jar` | PASS | 能看到 `StockLogStatusMapper.class`、`StockLogStatusMapper.xml`、`LocalTransactionListener.class`、`StockLogService.class` 和 `OrderTransactionResult.class`。 |
| `git diff --check` | PASS | 本次代码 Diff 没有空白错误。Git 对执行前已有历史 Build Log 的行尾给出转换提示。 |

- **已通过的验收项：**
  - checked exception 和 runtime exception 都能触发事务回滚后的流水状态回调，且 Redis 回补事件位于状态标记之后。
  - `status=1、2、3`、空状态和未知状态具有明确的本地事务映射。
  - `UNKNOWN` 在 Producer 业务结果中保留为 `PENDING`。
  - Controller 的队列泄洪和同步直调代码均能编译，三态结果携带 `stockLogId`。
  - 新增 Mapper XML 已进入构建产物。

- **尚未验证或未通过：**
  - `REQUIRES_NEW` 对真实 MySQL 的独立提交以及 `status=2` 条件保护尚未运行。
  - Redis 预扣、订单事务回滚、状态回补和 MQ Consumer 的真实联动尚未运行。
  - Producer 提交确认丢失后的真实 Broker 回查尚未运行。
  - 现有客户端是否接受顶层 `status="pending"` 尚未通过 HTTP 联调确认。

### 验证环境、下游操作和清理

| 资源或系统 | 隔离方式及实际操作 | 写入或读取了什么 | 恢复、清理或保留结果 |
| --- | --- | --- | --- |
| 本地 JDK 和 Maven | 使用 `D:\software\jdk-8`、Maven 3.9.12 执行编译、测试和打包 | 读取源码和依赖，写入 Maven `target/` 构建目录 | `target/` 为构建产物，未纳入 Git。未修改全局 Java 配置。 |
| JUnit 单元测试 | 使用动态代理和内存事件列表，不连接外部服务 | 只读取测试类和编译产物，未写 MySQL、Redis 或 MQ | 测试替身随进程结束释放，无外部数据残留。 |
| MySQL | 显式执行集成测试命令，但缺少 `MIAOSHA_STOCK_IT_JDBC_URL`，在建立数据源前停止 | 未连接、未读取、未写入数据库 | 无数据库数据需要清理。 |
| Redis、RocketMQ、HTTP | 本轮未启动服务，未执行联调 | 未读取或写入外部服务 | 无外部资源需要恢复。 |

## 6. 风险、遗留问题和撤回方式

- **已知问题：** 本地 Maven 默认 Surefire fork 在当前 JDK 8 工具链下无法启动测试 JVM，可靠的本地验证命令需要加 `-DforkCount=0`。JDK 21 也无法直接编译当前项目的旧版 Lombok 组合。
- **残留风险：** `afterCompletion` 执行进程可能在原事务结束后、`status=3` 独立事务提交前退出，流水会保留 `status=1`。本次范围没有新增后台恢复调度。`pending` 顶层响应的客户端兼容性、真实 Broker 回查和数据库独立提交仍需人工验收。
- **安全撤回：** 只撤回本次列出的生产代码、测试代码、Mapper XML 和计划状态改动，保留执行前已有的文档修改和未跟踪资料。撤回过程不删除表、不重置库存、不清理历史流水。

## 7. 人工验收与交付

- **人工验收准备** 准备隔离 MySQL、Redis、RocketMQ NameServer、Broker 和应用配置。主路径使用 `stock-mode=lua`、`miaosha.mq-async-sync=true`。MySQL 集成测试使用专用库名 `miaosha_stock_consume_it` 或其允许的后缀。

- **执行步骤**

  1. 在专用 MySQL 测试库准备 `stock_log` 表，设置以下环境变量，值使用本地专用测试库配置。

     ```powershell
     $env:MIAOSHA_STOCK_IT_JDBC_URL = "jdbc:mysql://127.0.0.1:3306/miaosha_stock_consume_it?useSSL=false"
     $env:MIAOSHA_STOCK_IT_USERNAME = "<专用测试账号>"
     $env:MIAOSHA_STOCK_IT_PASSWORD = "<专用测试密码>"
     $env:JAVA_HOME = "D:\software\jdk-8"
     mvn '-Dtest=StockLogStatusMySqlIT' -DforkCount=0 test
     ```

  2. 运行一次正常下单，记录 `stockLogId`。查询 `stock_log`，观察状态为 `2`，等待 Consumer 完成后核对 `item_stock` 和 `stock_consume_log`。

  3. 在隔离环境临时启用 `OrderServiceImpl` 中已有的订单写入后故障注入，执行一笔测试下单。观察订单和销量回滚、Redis 库存回补、`stock_log.status=3`，并确认半消息没有被 Consumer 处理。测试结束后关闭故障注入。

  4. 在隔离环境制造 Producer 提交确认丢失或进程在确认前退出。等待 Broker 回查同一 `stockLogId`，观察 `status=2` 返回 `COMMIT_MESSAGE`，并确认 Consumer 的 MySQL 库存只扣一次。

  5. 制造状态写入失败或保留 `status=1` 的场景，观察回查返回 `UNKNOW`，并记录流水编号供后续对账。

  6. 使用专用流水编号清理本轮测试订单、流水和库存记录，保留回查日志与状态快照，避免触碰其他测试数据。

- **通过条件及清理** 明确回滚必须同时满足数据库订单回滚、Redis 回补、`status=3` 和消息不投递。提交确认丢失场景必须由 Broker 回查推进消息，Consumer 对同一流水只能成功扣库一次。集成测试结束后按本轮流水编号清理测试数据。

- **现在如何使用：** 继续调用 `POST /order/createorder`。成功和明确失败沿用原有入口，待确认时响应状态为 `pending`，响应数据包含 `stockLogId`。
- **还需要人工完成：** MySQL 集成测试、Redis 和 RocketMQ 联调、真实 Broker 回查、客户端 `pending` 响应兼容性确认。
- **文档及产物：** [Plan](../plans/2026-12-06-01-order-mq-transaction-state-alignment.md)、本 Build Log、[完整 Diff](2026-12-06-01-order-mq-transaction-state-alignment-changes.md)、`target/miaosha-1.0-SNAPSHOT.jar`。
- **Git 提交：** 未创建提交。

## 8. 收尾核对

- [x] 已审阅实际 Diff 和最终工作区状态。
- [x] 已区分执行前已有改动和本次改动。
- [x] 已核对实际 Git 改动，Build Log 和完整改动 Markdown 可独立阅读。
- [x] 已记录真实的测试通过、失败和未运行情况。
- [x] 已记录下游资源的实际操作、影响、清理或遗留。
- [x] 已写明可独立执行的人工验收步骤和预期结果。
- [x] 已记录重大偏差和环境原因。
- [x] 已同步 Plan 状态和 Build Log 路径。
