---
plan_id: 2026-12-05-01-order-mq-recovery
status: completed
executed_at: '2026-12-05'
---

# 秒杀下单结果、MQ 回查与库存恢复构建记录

## 1. 实际结果

S1 至 S3 已完成，使用真实 MySQL、Redis 和 RocketMQ 跑通故障恢复。接口按原请求返回 `success`、`fail` 或 `pending`。当 HTTP 响应丢失时，客户端能找回原订单。首次 MQ `COMMIT` 丢失时，Broker 能回查订单。超时关单、Redis 回补与库存补扣各自留下持久依据。

[实施计划](../plans/2026-12-05-01-order-mq-recovery.md) · [完整变更](2026-12-05-01-order-mq-recovery-changes.md) · [设计复盘](../narrative/order-mq-recovery.md)

比较起点为分支 `master` 的执行前工作树，`HEAD` 为 `ead2af6c8fd1981b24885e874495776876481096`。README、Windows 指南和计划使用执行前的文件快照。已有的路线图、历史计划和其他工作区改动保留在各自文件中。

## 2. 实际流程

```text
已认证请求和 requestId → 查原流水或独立提交认领 → 半消息 → 本地订单事务
                                                        ↓
                                           MySQL 流水 1 → 2 / 3
                                             ↙                 ↘
                       HTTP 查回同一笔订单                 Broker 回查
                                                                 ↓
                                                  Consumer 写凭证并扣库存
```

`stock_log=2` 证明订单已提交。消费凭证证明 MySQL 库存已同步。恢复任务按两类证据分别决定何时关单、释放和补扣。

## 3. 逐文件改动

| 文件 | 操作 | 交付内容 |
| --- | --- | --- |
| [docs/plans/2026-12-05-01-order-mq-recovery.md](../../docs/plans/2026-12-05-01-order-mq-recovery.md) | 修改 | 记录 S1 至 S3 的验收状态。 |
| [README.md](../../README.md) | 修改 | 更新下单结果、调用示例、迁移、首次预热和恢复配置。 |
| [docs/develop/本机开发运行指南-Windows后端与Docker依赖.md](../../docs/develop/本机开发运行指南-Windows后端与Docker依赖.md) | 修改 | 补齐本机增量迁移、查单、重复预热和库存核对步骤。 |
| [docs/narrative/order-mq-recovery.md](../../docs/narrative/order-mq-recovery.md) | 新增 | 记录方案取舍、运行证据和旧库存的处理边界。 |
| [src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java](../../src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java) | 修改 | 依据事务回调和主库流水裁决三态。半消息未触发订单时关闭流水。回查保留原库存流水号。 |
| [src/main/java/com/imooc/miaoshaproject/service/OrderService.java](../../src/main/java/com/imooc/miaoshaproject/service/OrderService.java) | 修改 | 在订单事务调用中传入独立的执行结果对象。 |
| [src/main/java/com/imooc/miaoshaproject/service/model/OrderTransactionOutcome.java](../../src/main/java/com/imooc/miaoshaproject/service/model/OrderTransactionOutcome.java) | 新增 | 记录 Spring 事务结束状态和旧路径已确认的 Redis 扣减。 |
| [src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java](../../src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java) | 修改 | 校验订单和序列写入，条件提交订单流水，按资格执行 Redis 预留。事务回调只记录结果。 |
| [src/main/java/com/imooc/miaoshaproject/service/ItemService.java](../../src/main/java/com/imooc/miaoshaproject/service/ItemService.java) | 修改 | 迁出库存流水初始化职责。 |
| [src/main/java/com/imooc/miaoshaproject/service/impl/ItemServiceImpl.java](../../src/main/java/com/imooc/miaoshaproject/service/impl/ItemServiceImpl.java) | 修改 | 移除旧的流水初始化，校验销量更新行数。 |
| [src/main/java/com/imooc/miaoshaproject/controller/OrderController.java](../../src/main/java/com/imooc/miaoshaproject/controller/OrderController.java) | 修改 | 按用户和请求号认领与查单。队列和直调共用结果映射，中断时保留已接纳任务。 |
| [src/main/java/com/imooc/miaoshaproject/service/impl/StockLogService.java](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockLogService.java) | 新增 | 通过独立事务提交认领，处理请求查询和条件关单。 |
| [src/main/java/com/imooc/miaoshaproject/dataobject/StockLogDO.java](../../src/main/java/com/imooc/miaoshaproject/dataobject/StockLogDO.java) | 修改 | 增加请求、订单关联、时间和库存恢复资格字段。 |
| [src/main/java/com/imooc/miaoshaproject/dao/StockLogDOMapper.java](../../src/main/java/com/imooc/miaoshaproject/dao/StockLogDOMapper.java) | 修改 | 增加请求唯一认领、两条条件状态更新和对账批次查询。 |
| [src/main/resources/mapping/StockLogDOMapper.xml](../../src/main/resources/mapping/StockLogDOMapper.xml) | 修改 | 实现按请求查询、MySQL 时间计算、状态条件更新和按时间及 ID 翻页。 |
| [sql/upgrade-002-order-request-id.sql](../../sql/upgrade-002-order-request-id.sql) | 新增 | 给旧表新增可空请求字段和 `(user_id, request_id)` 唯一键。 |
| [sql/upgrade-003-stock-recovery.sql](../../sql/upgrade-003-stock-recovery.sql) | 新增 | 增加恢复资格、时间凭证和分批扫描索引，旧行自动库存调整保持关闭。 |
| [src/main/java/com/imooc/miaoshaproject/service/impl/StockReservation.java](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockReservation.java) | 新增 | 用 Spring Redis 脚本调用预留、释放、预热和令牌准入。 |
| [src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryService.java](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryService.java) | 新增 | 按持久状态关闭超时请求、按 Redis 凭证释放，并复用消费事务补扣。 |
| [src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryJob.java](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryJob.java) | 新增 | 按配置启用定时恢复，并验证超时参数。 |
| [src/main/resources/application.yml](../../src/main/resources/application.yml) | 修改 | 新增默认关闭的恢复开关、关单时限、补扣等待时间和扫描间隔。 |
| [src/main/resources/redis/stock-reservation.lua](../../src/main/resources/redis/stock-reservation.lua) | 新增 | 用库存及凭证的原子写入实现预留、释放和关闭。发现不可信数据时记录核查原因。 |
| [src/main/resources/redis/stock-publish.lua](../../src/main/resources/redis/stock-publish.lua) | 新增 | 只初始化完整缺失的基线及大闸。重复预热保持已有库存。 |
| [src/main/resources/redis/stock-token.lua](../../src/main/resources/redis/stock-token.lua) | 新增 | 按预热凭证和正库存验证令牌准入，原子扣减大闸。 |
| [src/main/java/com/imooc/miaoshaproject/service/PromoService.java](../../src/main/java/com/imooc/miaoshaproject/service/PromoService.java) | 修改 | 定义活动预热结果。 |
| [src/main/java/com/imooc/miaoshaproject/service/impl/PromoServiceImpl.java](../../src/main/java/com/imooc/miaoshaproject/service/impl/PromoServiceImpl.java) | 修改 | 首次预热直读 MySQL 库存，活动校验与大闸操作使用新脚本。 |
| [src/main/java/com/imooc/miaoshaproject/controller/ItemController.java](../../src/main/java/com/imooc/miaoshaproject/controller/ItemController.java) | 修改 | 发布接口返回初始化、沿用原值或待核查状态。 |
| [src/main/java/com/imooc/miaoshaproject/controller/UserController.java](../../src/main/java/com/imooc/miaoshaproject/controller/UserController.java) | 修改 | 登录增加可跨域读取的用户 ID 响应头，供页面持久化原请求。 |
| [html/login.html](../../html/login.html) | 修改 | 保存已认证的用户 ID，供重新登录后按原账号查单。 |
| [html/getitem.html](../../html/getitem.html) | 修改 | 活动和验证码入口使用共享请求处理，并显示原请求结果。 |
| [html/getitemphantom.html](../../html/getitemphantom.html) | 修改 | 先加载商品与活动参数，再使用共享请求处理。 |
| [html/order-request.js](../../html/order-request.js) | 新增 | 首次提交前保存请求号，刷新和重试时先查结果，继续使用原购买参数。 |
| [scripts/smoke-order.ps1](../../scripts/smoke-order.ps1) | 修改 | 检查同请求重试、订单流水、消费凭证和重复预热结果。 |
| [scripts/tests/verify-smoke-order.ps1](../../scripts/tests/verify-smoke-order.ps1) | 修改 | 用替身验证先待确认后查回原单，以及拒绝目标 Redis 不匹配。 |
| [package.bat](../../package.bat) | 修改 | 校验并打包两份新增 SQL。 |
| [scripts/tests/verify-deployment.py](../../scripts/tests/verify-deployment.py) | 修改 | 验证 SQL 包含关系及缺任一迁移时保留旧部署包。 |
| [scripts/tests/verify-stock-redis.py](../../scripts/tests/verify-stock-redis.py) | 新增 | 通过隔离 Redis 验证重复预热、售罄、迟到预扣和异常键隔离。 |
| [src/test/java/com/imooc/miaoshaproject/controller/OrderControllerTest.java](../../src/test/java/com/imooc/miaoshaproject/controller/OrderControllerTest.java) | 新增 | 验证等待线程中断会返回待确认，并保留工作任务。 |
| [src/test/java/com/imooc/miaoshaproject/mq/MqProducerTest.java](../../src/test/java/com/imooc/miaoshaproject/mq/MqProducerTest.java) | 新增 | 验证发送失败、确认提交和主库不可读后的三态裁决。 |
| [src/test/java/com/imooc/miaoshaproject/mq/OrderRecoveryMySqlIT.java](../../src/test/java/com/imooc/miaoshaproject/mq/OrderRecoveryMySqlIT.java) | 新增 | 用真实 MySQL 验证两连接池回滚、请求唯一键、全部写入后回滚和关单竞争。 |
| [src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java](../../src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java) | 修改 | 验证事务代理回滚报告、清理顺序和 Redis 扣减证据。 |

## 4. 各阶段验收

| 阶段 | 实际证据 |
| --- | --- |
| S1 事务三态 | 触发真实 MySQL 异常后，旧版流水 `9ec5d68110fb4d9eb8078154e233fe2e` 留在 `1`。新版同类故障的流水 `577f51f584f54a038a1d07d2d9bb8e07` 变为 `3`，订单、销量、库存和消费凭证都没有额外增量。两连接池并发回滚、提交结果未知和 HTTP 等待中断也通过对应测试。 |
| S1 Broker 回查 | 从另一 JDBC 连接看到订单 `2026120500004800` 与流水 `43e7a6d299d943d28bac931c58b86f4a` 的 `status=2` 后，在 SDK 首次 `endTransaction` 入口结束 JVM。此时 Redis 已减库存，MySQL 仍为 `8`。同组重启后日志记录 `Broker transaction check` 与 `COMMIT_MESSAGE`，MySQL `8 → 7` 并留下唯一消费凭证。真实 Broker 重投后仍只有一条凭证。冻结测试 Broker 时另验证了半消息发送失败，`callbackEntered=false` 且流水关闭。 |
| S2 结果查询 | 丢弃初始 HTTP 响应后，用 `895fbcad-ce25-45f6-b037-a9db3833861f` 查回订单 `2026120500005000`，随后删除本轮活动令牌并设置售罄，仍能查回和重试。对另一请求发出 8 个并发同号请求，仅新增一笔订单和一条消费凭证。改数量、跨账号、无记录和未登录分支均检查。 |
| S2 升级到 S3 | 分别在发半消息前和旧 Redis 已扣库存后结束进程，留下 `f5d26dc9b05e4e198f15f766928bf39d` 和 `80911ffba5b44e72bf67b651c95d0577`。S2 重启后读到同一 `pending` 流水。S3 原库升级后两条都转为 `3`，资格仍为 `0`。Redis 保持 `3`，旧差额没有自动加回。两个更早的无认领时间待确认行未被关闭。 |
| S3 预留、竞争和回补 | 暂停于预留前或预留后，让关单先赢。两轮均变为 `3`，Redis 和 MySQL 回到本轮初值。另在预留后结束进程，在下一次恢复的 Redis 释放成功后、写 `released_at` 前再次结束进程。重启对同一关闭标记补记时间，库存保持 `3`。真实 Redis 回复截断轮次对 `0a20789243534499a237b217b7698719` 丢弃首次 Lua 释放的成功回复，库存 `9 → 10` 一次，后续补记完成。 |
| S3 MQ 回查或消费重试耗尽 | 隔离 Broker 将回查上限改为 `3`，离线等待流水 `61ba8c7d387d4dc0822796d82f1de994` 的半消息被丢弃，再由对账补扣 `3 → 2`。另一轮把隔离消费者重试设为 `1` 并注入持续扣库异常，Broker 的 `%DLQ%stock_consumer_group` 按键查到流水 `1cd289ba8dfa43ee8c42bae89c0c4336`。撤掉故障后对账 `2 → 1`。两轮都重投原消息，库存与消费凭证保持原结果。 |
| S3 重复预热 | 预热前领令牌失败，且大闸键仍不存在。隔离应用从 `4` 扣到 `3` 后重复发布，库存保持 `3` 且大闸保持 `19`。真实冒烟将库存 `1 → 0` 后重复发布，库存和售罄标记均保持。独立 Lua 用例覆盖活动不匹配、缺失键、错误类型与凭证不符。 |

阶段 S1 先在独立实现中把流水号分配到队列之外。最终 S2 把认领归入 `StockLogService` 的独立提交，沿用 S1 的状态裁决。S3 的 Lua 单独放在资源目录，使 Redis 可以直接用生产脚本做集成测试。商品页共用一个请求处理脚本。登录增加可跨域读取的用户 ID 响应头，登录响应体继续返回原 token 形式。

## 5. 命令和下游操作

| 命令或操作 | 结果 |
| --- | --- |
| `mvn -v`，使用 `D:/software/jdk-8` | Maven 3.9.12，Java 8u202。 |
| `mvn -o '-DforkCount=0' clean package` | 最终构建通过，13 个常规测试。JAR 内为 `spring-tx-5.0.9.RELEASE` 和 `rocketmq-client-4.3.0`，包含三个 Lua 脚本。 |
| `mvn -o '-DforkCount=0' '-Dtest=OrderRecoveryMySqlIT,StockConsumeMySqlIT,MqProducerTest,OrderControllerTest,OrderTransactionTest,MqConsumerTest' test` | 21 个测试通过。其中 11 个使用真实 MySQL，并删除其自身的测试流水及库存夹具。两个异常用例在真实 SQL 的订单、销量和成功流水写完后注入失败。该用例用计数器替代 Redis。 |
| `python -X utf8 scripts/tests/verify-stock-redis.py` | Redis 5.0.14 上通过。校验重复释放、晚到预扣、库存为零、错误键隔离以及活动不一致。 |
| `./scripts/tests/verify-smoke-order.ps1` | 替身通过，覆盖 `pending` 后按原请求查单，以及本机 Redis 不匹配时停止预热。 |
| `python -X utf8 scripts/tests/verify-deployment.py`，使用 Git Bash | 31 项通过。模拟构建、打包和 Compose 配置检查，包含缺失各迁移文件的守护用例。 |
| 临时 HTTP 与 JDI 验收脚本 | 真实依赖验证见第 4 节。脚本定位确定的进程退出点，用只读查询核对状态。最终 JAR 用临时调整端口、容器名和隔离 Redis 鉴权的冒烟脚本复跑，`requestId=030872b5-6b2e-4dea-afc9-4ed33174b841`，订单 `2026120500005600`，流水 `f7e1776c8ca64c638fc2e8f386c71c1a`，Redis 与 MySQL `10 → 9`，销量 `151 → 152`。 |
| `node --check html/order-request.js`，三处页面内联脚本语法检查，Node VM 页面逻辑替身 | 均通过。替身覆盖网络失败、刷新、重新登录、先查单再领令牌、跨账号和恢复后清理。真实 HTTP 已核对跨域登录会暴露该响应头。 |
| 构建与环境配置中的失败尝试 | MySQL 首次启动用默认 SQL mode，种子表的旧日期默认值触发 `ERROR 1067`。使用项目现有 `NO_ENGINE_SUBSTITUTION` 重建隔离实例后通过。临时验收脚本修正了两处 Python 模块名遮蔽，Java 编译修正了活动异常声明和 MyBatis 测试参数类型，相关命令均已复跑。 |

真实浏览器点击流程、其他库存模式组合、生产部署和性能压测未运行。页面代码以真实 HTTP 配合同步状态替身验证。本轮执行结果基于 `lua + mq-async-sync=true`，覆盖队列与直调。

| 资源 | 写入及读回证据 | 清理 |
| --- | --- | --- |
| MySQL 5.7.44 | `127.0.0.1:23306` 上的 `miaosha-recovery-it-mysql`，数据库 `miaosha_stock_consume_it`。由容器导入基础和 `upgrade-001`，隔离验证过程中分阶段用文件应用 `upgrade-002`、`upgrade-003`。写入合成用户、订单、流水和消费数据。临时 SQL 文件修改夹具库存、安装销量及库存异常触发器。所有观察使用查询，旧请求状态在同一测试库完成升级。 | 停止 `--rm` 容器并核对匿名卷已释放。首次启动失败的容器另外执行过 `docker rm -v`。 |
| Redis 5.0.14 | `127.0.0.1:26379` 上的 `miaosha-recovery-it-redis`，DB 10。只写隔离用户的登录态、测试商品的库存、令牌及预留。核对 S2 差额后，在停单状态清除本轮三个旧库存键并重建基线。仅一次真实回复丢失通过回环代理 `26489` 注入。 | 随 `--rm` 容器清理。独立 Lua 验证也清理了自己生成的测试键。 |
| RocketMQ Broker 4.9.4 | NameServer `127.0.0.1:29876`，Broker `21911`、`21909`。隔离 Topic `order_recovery_it`，同组 Producer 重启。回查间隔与事务超时取 `3000ms`，初始回查上限 `12`，耗尽实验改为 `3`。用 JDI 将一个测试 JVM 的消费者重试上限设为 `1`。 | 停止专用 Broker、NameServer，移除 `miaosha-recovery-it-net`。事务半消息、DLQ 和位点随隔离实例清理。 |
| 本地文件和服务 | 应用 HTTP 端口 `28091`，JDI 端口 `25006`。临时目录保存阶段 JAR、测试夹具、故障注入脚本和原工作树快照。部署检查使用模拟 Maven、Docker 和凭证。 | 已结束测试 JVM，核对隔离端口空闲。保留工作区最终 JAR、构建记录和差异文档。工具策略拒绝删除本机临时目录。已去除隔离密码、已认证请求和应用日志中的测试 OTP。保留 `%TEMP%/miaosha-order-recovery-01` 的脱敏日志与阶段夹具，以及 `%TEMP%/miaosha deploy verify oead9wj8` 的模拟部署文件。 |

## 6. 使用范围和撤回顺序

已有库先手动应用缺少的迁移。`upgrade-002` 与 `upgrade-003` 各应用一次。所有下单客户端带上 `requestId`。检查所有实例的订单事务都使用条件提交，并核对 Redis 基线后，再启用默认关闭的定时任务。

Redis 全量数据丢失后需要重新核对库存和在途流水。旧预扣没有逐流水凭证，S2 失败流水需人工核查。每实例的 5 QPS 限制用于接纳新请求，原请求查询先读 MySQL。数据库、Redis 和 Broker 的生产配置及容量仍需按部署环境验证。

回退时先停新流量与定时任务，登记待确认流水和欠缺的消费凭证。用当前版本收敛后，同步切回旧应用与旧页面。保留数据库字段和记录供核查。 [升级和恢复边界](../narrative/order-mq-recovery.md)

## 7. 独立复验

1. 用 JDK 8 启动隔离环境。空测试库使用 `sql/miaosha.sql` 与三个增量文件。使用独立 Redis、Broker、Topic 和应用端口。既有数据库可在 Navicat 核对目标库后逐份应用缺少的迁移。 [Windows 指南](../develop/本机开发运行指南-Windows后端与Docker依赖.md)
2. 用测试账号预热活动 1 和商品 6，再领活动令牌。填写 `itemId=6&promoId=1&amount=1`，生成 UUID 作为 `requestId`。通过 `/order/createorder` 提交。用同一账号和 UUID 调用 `GET /order/result`，并原样重试 POST。三处应返回相同的 `orderId` 与 `stockLogId`。 [请求示例](../../README.md#接口与调用示例)
3. 重点复现真实 Broker 回查时，在回环地址以 `-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:25006` 启动 JDK 8 应用。用 `jdb -attach 127.0.0.1:25006`，执行 `stop in org.apache.rocketmq.client.impl.producer.DefaultMQProducerImpl.endTransaction`，再发一笔购买。断点命中后，从另一个连接确认 `stock_log.status=2`、已关联订单、MySQL 库存未变。结束隔离应用并在回查上限内以同组重启。日志应出现同一 `stockLogId` 的 `COMMIT_MESSAGE`。等待 MySQL 库存只减一次，消费凭证只有一行。
4. 复查释放时，在 `OrderServiceImpl.createOrder()` 的 `stockLogDOMapper.commitPending(...)` 处暂停，确认 Redis 库存从 `10` 到 `9` 后结束测试应用。确认本轮的基线和 Redis 数据集仍完整，用 `--miaosha.stock-recovery.enabled=true --miaosha.stock-recovery.close-after-seconds=2 --miaosha.stock-recovery.sync-after-seconds=2 --miaosha.stock-recovery.interval-ms=400` 重启专用应用。购买应变为失败并写出 `released_at`，库存回到 `10`。再次扫描后库存仍为 `10`。短阈值用于本次隔离复验。
5. 对照 `stock_log`、`stock_consume_log`、`item_stock` 及 Redis 库存。任一重复订单、重复扣库或旧流水自动调整库存均视为失败。复验结束后停止专用容器并清理其数据卷。

```sql
SELECT stock_log_id, status, order_id, recovery_eligible, released_at
FROM stock_log WHERE user_id = 42 AND request_id = 'f0740103-371c-49ef-8cdb-b2e03e8431ff';
SELECT stock_log_id, item_id, amount FROM stock_consume_log
WHERE stock_log_id = 'f7e1776c8ca64c638fc2e8f386c71c1a';
SELECT stock FROM item_stock WHERE item_id = 6;
```

示例中的用户 ID、请求号和流水号替换为本轮测试值。库存恢复资格仅适用于带新 Redis 凭证的异步 Lua 路径。

## 8. 收尾核对

- [x] 实际改动已和原工作树比较，41 个文件的变更列入完整差异。两份构建文档分别提供分阶段证据和逐文件差异。
- [x] 迁移以文件交付。数据库写入与故障注入限定在隔离环境。
- [x] 已记录实际验证、执行失败后复跑、未运行的场景以及隔离资源清理。作用范围内的 `git diff --check` 通过，原 `HEAD` 保持在执行前的提交。
- [x] 本轮计划设为 `completed`，并保留原设计和审查记录。

Git 未创建提交。发布与正式环境迁移按第 6 节执行。
