# 秒杀下单结果、MQ 回查与库存恢复完整变更

分支 `master` 的原始提交为 `ead2af6c8fd1981b24885e874495776876481096`。比较起点是执行前的工作树。README、Windows 指南和计划使用执行前的文件快照。其他文件使用该提交的内容，新增文件与空文件比较。

差异包括本轮业务代码、迁移、测试、前端、部署脚本和项目文档。构建记录与这份差异页由本轮生成，互相链接。

[返回构建记录](2026-12-05-01-order-mq-recovery.md)

## docs/plans/2026-12-05-01-order-mq-recovery.md

[修改](../../docs/plans/2026-12-05-01-order-mq-recovery.md)。记录 S1 至 S3 的验收状态。

<details>
<summary>查看差异</summary>

````diff
--- a/docs/plans/2026-12-05-01-order-mq-recovery.md
+++ b/docs/plans/2026-12-05-01-order-mq-recovery.md
@@ -1,7 +1,7 @@
 ---
 plan_id: 2026-12-05-01-order-mq-recovery
 title: 秒杀下单结果、MQ 回查与库存恢复
-status: draft
+status: completed
 created_at: '2026-12-05'
 updated_at: '2026-12-05'
 build_log: docs/build-logs/2026-12-05-01-order-mq-recovery.md
@@ -107,23 +107,23 @@
 
 ### 第 1 步（S1）固定故障并对齐订单结果
 
-- [ ] 按本机指南建立隔离依赖，记录 Git 基线、配置、JDK、Broker 版本及测试资源。跑通正常下单，再复现运行时异常回滚后库存流水仍为 `1`。
-- [ ] 先做条件更新和事务结果记录，再调整 Producer、Controller 与页面的三态映射。用事务测试记录 `回滚 → 归还连接 → 写终态` 的顺序。用小连接池和同步故障点让并发回滚占满连接池，确认各请求均能完成。另测早期校验失败、预扣后异常、提交结果未知和队列等待中断。
-- [ ] **重点验收。** 在真实 Broker 上切断 MySQL 提交后的首个 `COMMIT` 通知。让 Broker 回查 `stock_log=2` 并完成扣库，再复跑同一流水的消费重投。另用 SDK 结果替身验证，订单已提交且库存消息尚未消费时，HTTP 可返回下单成功。
+- [x] 按本机指南建立隔离依赖，记录 Git 基线、配置、JDK、Broker 版本及测试资源。跑通正常下单，再复现运行时异常回滚后库存流水仍为 `1`。
+- [x] 先做条件更新和事务结果记录，再调整 Producer、Controller 与页面的三态映射。用事务测试记录 `回滚 → 归还连接 → 写终态` 的顺序。用小连接池和同步故障点让并发回滚占满连接池，确认各请求均能完成。另测早期校验失败、预扣后异常、提交结果未知和队列等待中断。
+- [x] **重点验收。** 在真实 Broker 上切断 MySQL 提交后的首个 `COMMIT` 通知。让 Broker 回查 `stock_log=2` 并完成扣库，再复跑同一流水的消费重投。另用 SDK 结果替身验证，订单已提交且库存消息尚未消费时，HTTP 可返回下单成功。
 - **完成标志** 已确认的回滚可落为 `3`，证据不足时返回待确认。并发回滚可在测试超时内结束，首次提交通知丢失后，同一流水的 MySQL 库存只扣一次。
 
 ### 第 2 步（S2）接入请求号和结果查询
 
-- [ ] 在隔离库应用 `upgrade-002`，实现请求认领、查询和订单号关联，校验新请求写 `created_at` 而历史行留空。让两种执行分支共用认领，同步更新页面、API 示例、冒烟脚本和部署包。
-- [ ] 对真实 HTTP 请求丢弃成功响应，再用原 ID 查询和并发重试。覆盖同 ID 改参、令牌失效、售罄、跨用户查询和还未认领的请求。
-- [ ] 在 S2 运行时，令进程在认领提交后、发半消息前退出。保留这条真实流水给 S3 的升级验收。同号查询应为 `pending`，同号重试仍关联原流水。
+- [x] 在隔离库应用 `upgrade-002`，实现请求认领、查询和订单号关联，校验新请求写 `created_at` 而历史行留空。让两种执行分支共用认领，同步更新页面、API 示例、冒烟脚本和部署包。
+- [x] 对真实 HTTP 请求丢弃成功响应，再用原 ID 查询和并发重试。覆盖同 ID 改参、令牌失效、售罄、跨用户查询和还未认领的请求。
+- [x] 在 S2 运行时，令进程在认领提交后、发半消息前退出。保留这条真实流水给 S3 的升级验收。同号查询应为 `pending`，同号重试仍关联原流水。
 - **完成标志** 同一请求最多生成一条流水和一笔订单，成功请求可取回原 `orderId`，库存只扣一次。停在认领阶段的流水可以随 `upgrade-003` 进入 S3 的到期关闭。
 
 ### 第 3 步（S3）实现按流水恢复
 
-- [ ] 在隔离库应用 `upgrade-003`，分别实现超时关单、按凭证释放和消费事务补扣。将 S2 保留的流水带入 S3，确认到期后变成 `3` 并可查到失败，也核对 S2 无资格流水和更早的历史行都没有自动加减库存。
-- [ ] 把预热改成 Redis 原子初始化。验证已有库存、售罄、重复发布和另一活动争用同一商品时，已有库存、大闸及售罄标记不会被覆盖。完成 S2 存量基线核查后开启自动库存调整。
-- [ ] 验收提交和关单竞争、预扣后进程退出、回补响应丢失、Broker 回查与消费重试耗尽及迟到消息。用实际 Broker 配置和任务执行上界确定演示时限。
+- [x] 在隔离库应用 `upgrade-003`，分别实现超时关单、按凭证释放和消费事务补扣。将 S2 保留的流水带入 S3，确认到期后变成 `3` 并可查到失败，也核对 S2 无资格流水和更早的历史行都没有自动加减库存。
+- [x] 把预热改成 Redis 原子初始化。验证已有库存、售罄、重复发布和另一活动争用同一商品时，已有库存、大闸及售罄标记不会被覆盖。完成 S2 存量基线核查后开启自动库存调整。
+- [x] 验收提交和关单竞争、预扣后进程退出、回补响应丢失、Broker 回查与消费重试耗尽及迟到消息。用实际 Broker 配置和任务执行上界确定演示时限。
 - **完成标志** S2/S3 的超时待确认请求可以关闭，已确认失败的 S3 预留只加回一次，已提交且未同步的 S3 流水只补扣一次。无法裁决或缺少可靠库存凭证的流水有可复核的编号及原因。
 
 ## 6. 如何测试、怎样算完成
@@ -156,8 +156,8 @@
 python scripts/tests/verify-deployment.py
 ```
 
-- [ ] 新增测试及上述回归通过。Build Log 区分离线替身、真实依赖、手工注入和未运行的场景。
-- [ ] 同一轮保存 `requestId`、`stockLogId`、订单 ID、HTTP 状态、`stock_log.status`、库存差值与消费凭证。记录测试环境的写入范围及本轮资源清理结果。
+- [x] 新增测试及上述回归通过。Build Log 区分离线替身、真实依赖、手工注入和未运行的场景。
+- [x] 同一轮保存 `requestId`、`stockLogId`、订单 ID、HTTP 状态、`stock_log.status`、库存差值与消费凭证。记录测试环境的写入范围及本轮资源清理结果。
 
 ## 7. 风险与回滚
 
````

</details>

## README.md

[修改](../../README.md)。更新下单结果、调用示例、迁移、首次预热和恢复配置。

<details>
<summary>查看差异</summary>

````diff
--- a/README.md
+++ b/README.md
@@ -73,7 +73,7 @@
 
 ```text
 发布活动：GET /item/publishpromo?id={promoId}
-  └─ MySQL 库存写入 Redis，清除售罄标记，大闸初始化为库存 × 5
+  └─ 首次发布写预热凭证、Redis 库存和大闸。重复发布沿用已有结果
 
 用户登录，取得登录 token
   ├─ GET /order/generateverifycode?token=...（启用验证码时）
@@ -81,61 +81,48 @@
   │    └─ 登录 → 可选验证码校验 → 售罄检查 → 活动时间与商品/用户检查
   │       → 大闸计数减 1 → 发放用户维度 promoToken
   └─ POST /order/createorder?token=...
-       └─ RateLimiter → 登录 → 可选活动令牌校验 → 可选售罄检查
-          → 线程池提交并等待结果 → 初始化 stock_log → RocketMQ 事务消息
-```
-
-当前 `RateLimiter.create(5)` 固定在代码中，表示**每实例每秒 5 个许可**。队列开启时使用 20 个工作线程、容量 100 的 `LinkedBlockingQueue` 和 `AbortPolicy`；拒绝时返回业务错误 `30003`。HTTP 线程调用 `Future.get()` 等待，因此接口会等待下单处理结果，成功响应的 `data` 为 `null`。
+       └─ 登录 → 按 requestId 查原流水
+          → 新请求限流并认领 → 令牌与售罄检查 → 队列或直调 → RocketMQ 事务消息
+```
+
+当前 `RateLimiter.create(5)` 固定在代码中，表示**每实例每秒 5 个许可**。队列开启时使用 20 个工作线程、容量 100 的 `LinkedBlockingQueue` 和 `AbortPolicy`；拒绝时返回业务错误 `30003`。HTTP 线程调用 `Future.get()` 等待，因此接口通常等待本地订单结果，成功响应含 `requestId`、`stockLogId` 和 `orderId`。
 
 登录 token 与秒杀 `promoToken` 是两类凭证：前者保存在 Redis 中，有效期 1 小时；后者按活动、用户、商品组合保存，有效期 30 分钟。当前秒杀令牌可重复使用，重复申请会覆盖该用户原来的令牌并再次消耗大闸计数。
 
 ### Lua 库存扣减
 
-[ItemServiceImpl](src/main/java/com/imooc/miaoshaproject/service/impl/ItemServiceImpl.java) 使用 `DefaultRedisScript<Long>` 执行如下核心逻辑：
-
-```lua
-local stock = redis.call('GET', KEYS[1])
-if not stock then return -1 end
-stock = tonumber(stock)
-local amount = tonumber(ARGV[1])
-if stock < amount then return -2 end
-local newStock = stock - amount
-redis.call('SET', KEYS[1], newStock)
-if newStock == 0 then redis.call('SET', KEYS[2], 'true') end
-return newStock
-```
-
-脚本在一个原子操作中完成判库存、扣库存和归零售罄标记。返回 `-1` 表示未预热，`-2` 表示库存不足，非负值表示扣减后的剩余库存。库存不足时不会修改库存，避免 INCR 方案先扣成负数再回补的窗口。该原子性覆盖 Redis 脚本内部操作，跨 Redis、MySQL、MQ 的恢复仍依赖下述流程。
+默认 `lua + mq-async-sync=true` 使用 Lua 同时判库存、预扣和保存流水凭证。库存足够时，Redis 用同一个 `MSET` 写入库存与 `promo_stock_reservation_{stockLogId}`。同一流水的释放先核对商品、数量和预热凭证，再恢复库存并写关闭标记。关闭标记挡住迟到的预扣。库存为零时设置售罄标记。 [预留脚本](src/main/resources/redis/stock-reservation.lua)
 
 ### 事务消息与库存流水
 
 ```mermaid
 sequenceDiagram
-    participant C as 下单任务
-    participant MQ as RocketMQ
-    participant S as OrderService
+    participant P as Producer
+    participant MQ as Broker
     participant R as Redis
     participant DB as MySQL
-    participant W as MqConsumer
-    C->>DB: 初始化 stock_log，status=1
-    C->>MQ: 发送半消息，包含 stockLogId
-    MQ->>S: executeLocalTransaction
-    S->>R: Lua 扣库存
-    S->>DB: 订单、销量、stock_log=2
-    alt 本地事务成功
-        S-->>MQ: COMMIT_MESSAGE
+    participant W as Consumer
+    P->>DB: 独立提交请求认领，stock_log=1
+    P->>MQ: 发送半消息，包含 stockLogId
+    MQ-->>P: SEND_OK
+    P->>R: 预留库存并写凭证
+    P->>DB: 同一事务写订单、销量和 stock_log=2
+    alt 订单已提交
+        P->>MQ: 单向发送 COMMIT
         MQ->>W: 投递库存同步消息
-        W->>DB: 同一事务写 stock_consume_log 并条件扣减 item_stock
-        W-->>MQ: 提交后确认消费，失败时请求重试
-    else 本地事务实际回滚
-        S->>R: afterCompletion 回补库存，最多尝试 3 次
-        S-->>MQ: 业务异常分支返回 ROLLBACK_MESSAGE
+        W->>DB: 消费凭证与扣库一同提交
+    else 确认回滚
+        P->>DB: 订单事务退出后尝试把流水更新为 3
+        P->>R: 确认流水失败后按凭证释放
+        P->>MQ: 返回 ROLLBACK 或待回查
     end
-```
-
-Broker 回查 `stock_log` 时，`2` 返回 COMMIT，`1` 或记录不存在返回 UNKNOWN，其他状态返回 ROLLBACK。生产者捕获 `BusinessException` 时将流水更新为 `3`。消费者核对消息与已下单的 `stock_log`，再以 `stock_consume_log.stock_log_id` 主键区分首次扣库与重投。
-
-消费记录和库存更新一起提交。重复消息的商品与数量和已提交的消费记录一致时，消费者直接确认。扣库更新 0 行或其他事务失败时回滚并请求重试。超出重试上限的消息需要从死信队列核查。 [当前实现边界](#当前实现边界)
+    MQ-->>P: 首次完成通知缺失时回查
+    P->>DB: 查询原流水状态
+```
+
+`stock_log.status=2` 表示订单已提交，`3` 表示明确失败，`1` 表示待确认。缺少终态证据时，Producer 向 Broker 返回 SDK 的 `UNKNOW`。接口可以用原请求号重新查询。首次 MQ `COMMIT` 缺失时，Broker 回查 `stockLogId` 后继续投递。
+
+MySQL 库存以已提交的 `stock_consume_log` 为凭证。Consumer 和恢复任务共用同一个消费事务，重复消息根据该流水号判重。恢复任务默认关闭，启用后按主库状态关闭超时请求，并对符合条件的新流水执行库存恢复。 [恢复边界和运行证据](docs/narrative/order-mq-recovery.md)
 
 ## 快速开始
 
@@ -185,7 +172,7 @@
 bash scripts/status.sh
 ```
 
-MySQL 会在新数据卷中依次导入 [基础 SQL](sql/miaosha.sql) 和 [消费记录表增量 SQL](sql/upgrade-001-stock-consume-log.sql)。基础 SQL 含 `DROP TABLE` 和演示数据，适用于允许重建的测试库。已有库升级前核对数据库、旧消费位点、延迟重试、半消息和死信，单独执行增量 SQL。旧 Redis 标记和 `stock_log.status=2` 无法证明某笔 MySQL 库存已经扣减，历史消息须先核查再决定是否重放。Dockerfile 的构建输入是根目录 `miaosha.jar`，每次修改 Java 代码后都需要重新打包并复制。
+MySQL 会在新数据卷中依次导入 [基础 SQL](sql/miaosha.sql)、[消费记录迁移](sql/upgrade-001-stock-consume-log.sql)、[请求号迁移](sql/upgrade-002-order-request-id.sql) 和 [库存恢复迁移](sql/upgrade-003-stock-recovery.sql)。基础 SQL 含 `DROP TABLE` 和演示数据，适用于允许重建的测试库。已有库升级前核对数据库、旧消费位点、延迟重试、半消息和死信，单独执行增量 SQL。旧 Redis 标记和 `stock_log.status=2` 无法证明某笔 MySQL 库存已经扣减，历史消息须先核查再决定是否重放。Dockerfile 的构建输入是根目录 `miaosha.jar`，每次修改 Java 代码后都需要重新打包并复制。
 
 | 服务 | 宿主机端口 | 容器端口 |
 | --- | --- | --- |
@@ -223,7 +210,7 @@
 
 ### 4. 本机 Maven 运行
 
-先准备 MySQL、Redis、RocketMQ。在全新隔离测试库中依次执行 `sql/miaosha.sql` 和 `sql/upgrade-001-stock-consume-log.sql`。本机访问分服务脚本启动的依赖时，MySQL 使用 `127.0.0.1:13306`、Redis 使用 `127.0.0.1:16379`、NameServer 使用 `127.0.0.1:19876`，Broker 通告地址还须能从本机访问。
+先准备 MySQL、Redis、RocketMQ。全新隔离测试库依次使用 `sql/miaosha.sql` 和 `sql/upgrade-001` 至 `upgrade-003` 三份迁移。已有库按版本补齐缺少的迁移。本机访问分服务脚本启动的依赖时，MySQL 使用 `127.0.0.1:13306`、Redis 使用 `127.0.0.1:16379`、NameServer 使用 `127.0.0.1:19876`，Broker 通告地址还须能从本机访问。
 
 先检查 `.env` 中本机使用的 `SPRING_DATASOURCE_URL`、Redis 地址及 MQ 地址；`MYSQL_HOST` / `MYSQL_PORT` 用于 Compose，不能直接视为本机数据库地址。Bash 中手动导出配置后运行：
 
@@ -269,10 +256,11 @@
 | POST | `/item/create` | `title, description, price, stock, imgUrl` |
 | GET | `/item/list` | 商品列表 |
 | GET | `/item/get` | `id`；商品详情与活动信息 |
-| GET | `/item/publishpromo` | `id` 是活动 ID；初始化 Redis 库存与大闸 |
+| GET | `/item/publishpromo` | `id` 是活动 ID。返回 `INITIALIZED`、`EXISTING` 或待核查 `REVIEW` |
 | GET / POST | `/order/generateverifycode` | `token`；返回 JPEG 验证码图片 |
 | POST | `/order/generatetoken` | `token, itemId, promoId, verifyCode`；返回秒杀令牌 |
-| POST | `/order/createorder` | `token, itemId, amount`；活动下单再传 `promoId, promoToken` |
+| POST | `/order/createorder` | `token, requestId, itemId, amount`。活动下单再传 `promoId, promoToken` |
+| GET | `/order/result` | `token, requestId`。查询登录用户的原请求结果 |
 
 ¹ `/user/get` 的映射未限制 HTTP 方法，此处以 GET 展示。当前没有活动创建 API，演示活动由 SQL 导入；新增活动需自行维护 `promo` 表。
 
@@ -280,7 +268,7 @@
 
 1. 通过 `/user/getotp` 和 `/user/register` 创建测试账号，或使用自己已知密码的账号登录。OTP 只打印在日志，尚未接入短信服务。
 2. 确认演示活动 `promo.id=1`、商品 `item.id=6` 存在且正在进行。种子 SQL 的活动时间固定，必要时在测试库更新 `start_date` / `end_date`，并在预热缓存之前完成。
-3. 在没有在途订单和库存同步消息时发布活动。发布会用 MySQL 库存覆盖 Redis，不应在交易过程中反复调用。
+3. 在新环境首次发布活动，记录预热结果。重复发布返回 `EXISTING`。旧库存或预热数据残缺时返回 `pending/REVIEW`，先在停单窗口核对原流水和库存。
 
 ```bash
 # 以下示例使用默认 verify-code=false；把占位凭证替换为接口真实返回值
@@ -294,22 +282,28 @@
   -d 'itemId=6&promoId=1&verifyCode=42'
 
 curl -X POST 'http://localhost:18091/order/createorder?token=<登录token>' \
-  -d 'itemId=6&amount=1&promoId=1&promoToken=<秒杀令牌>'
-```
-
-`verifyCode` 在 Spring 参数绑定层仍是必填项，关闭验证码时也应传入。启用验证码后，先获取图片并填写实际字符；当前 `getitem.html` 的下单按钮采用跳过验证码的演示流程，需同时切回页面中保留的验证码交互。活动下单数量范围为 1～99。
+  -d 'itemId=6&amount=1&promoId=1&promoToken=<秒杀令牌>&requestId=f0740103-371c-49ef-8cdb-b2e03e8431ff'
+
+curl 'http://localhost:18091/order/result?token=<登录token>&requestId=f0740103-371c-49ef-8cdb-b2e03e8431ff'
+```
+
+`verifyCode` 在 Spring 参数绑定层仍是必填项，关闭验证码时也应传入。启用验证码后，先获取图片并填写实际字符；当前 `getitem.html` 的下单按钮采用跳过验证码的演示流程。启用验证码时要同时打开页面的填码交互。活动下单数量范围为 1～99。客户端为每次新购买生成 UUID。请求超时后沿用原请求号和原购买参数。
 
 ### 响应格式
 
 ```json
-{"status":"success","data":null}
+{"status":"success","data":{"requestId":"f0740103-371c-49ef-8cdb-b2e03e8431ff","stockLogId":"43e7a6d299d943d28bac931c58b86f4a","orderId":"2026120500004800"}}
+```
+
+```json
+{"status":"pending","data":{"requestId":"f0740103-371c-49ef-8cdb-b2e03e8431ff","found":false}}
 ```
 
 ```json
 {"status":"fail","data":{"errCode":30003,"errMsg":"活动太火爆，请稍后再试"}}
 ```
 
-业务异常通常仍以 HTTP 200 返回，调用方和压测工具应检查 JSON 的 `status`，并按 `data.errCode` 区分库存不足 `30001`、限流 `30003`、未登录 `20003`、参数错误 `10001` 等。验证码接口直接返回图片，不使用此 JSON 包装。
+业务异常通常以 HTTP 200 返回，调用方须检查 JSON 的 `status`。`found=false` 表示暂未查到原请求，可用同一个 UUID 和原参数重试。若 `pending` 带库存流水号，原请求已认领，后续用 `/order/result` 查询。同一用户以原 UUID 提交不同商品、数量或活动会报参数冲突。
 
 ## 配置开关
 
@@ -324,6 +318,8 @@
 | `miaosha.queue-discharge` | `true` | 开启线程池排队；关闭后在请求线程中直接执行 |
 | `miaosha.mq-async-sync` | `true` | 开启由消费者同步 DB 库存；关闭则在订单事务中同步扣 DB 库存 |
 | `miaosha.verify-code` | `false` | 控制发令牌时验证码校验；Java 注入默认值为 `true` |
+| `miaosha.stock-recovery.enabled` | `false` | 启用到期关单和库存恢复。核实 Redis 基线后开启 |
+| `miaosha.stock-recovery.close-after-seconds` / `sync-after-seconds` | 各 `120` | 请求关单时限和 MySQL 补扣等待时间 |
 
 **库存开关并非任意组合都可用。** 默认 `lua + mq-async-sync=true` 执行一次 Redis 扣减、一次消费者 DB 扣减；`lua + false` 执行 Redis 扣减、订单事务内 DB 扣减。当前 `mysql` 模式本身已经扣过数据库库存，后续同步或异步分支还会再尝试扣一次，不能直接把它当作正确的 MySQL 基线。切换实验模式前需梳理重复扣减和补偿分支。
 
@@ -337,7 +333,7 @@
 | `item` / `item_stock` | 商品、销量与库存；`item_stock.item_id` 有唯一索引 |
 | `promo` | 商品活动、起止时间与活动价格 |
 | `order_info` | 用户、商品、活动、购买数量与成交金额 |
-| `stock_log` | UUID 库存流水；1 初始、2 下单成功、3 失败标记 |
+| `stock_log` | 1 待确认、2 下单成功、3 已失败。按用户与请求号唯一认领，成功流水关联订单号 |
 | `stock_consume_log` | 已提交的异步库存扣减凭证，`stock_log_id` 为主键，记录商品、数量和时间 |
 | `sequence_info` | 订单号序列，查询使用 `SELECT ... FOR UPDATE` |
 
@@ -350,7 +346,10 @@
 | `promo_token_{promoId}_userid_{uid}_itemid_{iid}` | 秒杀令牌，30 分钟 |
 | `promo_door_count_{promoId}` | 令牌大闸，发布时库存 × 5，无显式 TTL |
 | `promo_item_stock_{iid}` | Redis 可售库存，无显式 TTL |
-| `promo_item_stock_invalid_{iid}` | 售罄标记，回补或发布时清除，无显式 TTL |
+| `promo_item_stock_invalid_{iid}` | 售罄标记，由 Lua 按可售库存维护 |
+| `promo_item_stock_baseline_{iid}` | 预热凭证，保存拥有该库存的活动 ID |
+| `promo_stock_reservation_{stockLogId}` | 保留该流水的预留或关闭凭证，包含商品与数量 |
+| `promo_item_stock_review_{iid}` | 库存数据异常时记录原因，并暂停该商品的自动库存调整 |
 | `item_{iid}` | 商品详情，30 分钟；Caffeine 同名 Key 为 300 秒 |
 | `item_validate_{iid}` | 下单商品校验缓存，10 分钟 |
 | `user_calidate_{uid}` | 当前源码实际读写的用户校验 Key；TTL 存在拼写错误，见下文 |
@@ -393,16 +392,16 @@
 | 项目 | 当前行为与限制 |
 | --- | --- |
 | 消费幂等 | 异步消费者以 `stock_log_id` 判重，与 MySQL 库存扣减同事务。已提交的消费记录需保留到允许重放的窗口之后 |
-| DB 库存同步 | 异步消费者检查更新行数并对失败请求重试。同步分支仍有行数检查和库存模式组合的边界；积压和死信仍需核查 |
-| 事务回滚 | `createOrder` 声明 `rollbackFor = Exception.class`，覆盖受检业务异常。Redis 补偿回调在本地事务明确回滚时执行 |
-| Redis 补偿 | `increaseStock` 的 INCR 与删除售罄标记分开执行；重试缺少补偿幂等记录，进程崩溃或重试也有恢复窗口。补偿失败只记录日志，尚无自动对账任务 |
-| 一人一单与请求幂等 | 尚未实现；秒杀令牌不会在下单后消费，允许同一用户重复下单；大闸限制令牌发放次数，不能限制令牌被使用的总次数 |
+| DB 库存同步 | Consumer 提交后确认。恢复任务复用消费事务补扣符合条件的超时流水。历史积压和死信逐笔核查 |
+| 事务回滚 | `createOrder` 声明 `rollbackFor = Exception.class`，覆盖受检业务异常。Producer 在订单事务退出后根据证据落失败状态 |
+| Redis 补偿 | 默认异步 Lua 路径使用预留和关闭凭证。旧扣减路径的差额需要核查。启用定时恢复前确认持久化、`noeviction` 和库存基线 |
+| 请求幂等 | 同一用户同一 `requestId` 只认领一次。新请求号可购买新一单。一次性资格令牌和一人一单按路线图另行处理 |
 | 缓存一致性 | 没有主动失效和跨实例本地缓存广播；库存、销量、活动状态可能在 TTL 内陈旧。用户缓存读写 `user_calidate_`，过期设置却使用 `user_validate_`，实际 Key 未被设置 TTL |
-| 订单号事务 | `generateOrderNo` 是私有方法并在同类内部调用，不能把其 `REQUIRES_NEW` 注解视作已生效的独立事务 |
+| 订单号事务 | 序列更新在订单事务中持有 `FOR UPDATE` 行锁，订单回滚时序列调整随之回滚 |
 | 登录与管理入口 | 密码使用 MD5 + Base64；发布活动、创建商品等接口尚无管理员鉴权；OTP 仅日志模拟。适合隔离的学习与演示环境 |
-| 构建与部署 | JDK 8 代码使用 `sun.misc.BASE64Encoder`；Compose 仅包含 App / MySQL，运行仍依赖可达的 Redis / MQ；尚未提供端到端自动化验证 |
-
-[一人一单方案](docs/backup/一人一单-方案设计.md)和[项目完善方案](docs/my-docs/Miaosha_高并发后端_简历项目完善方案.md)中的扩展设计应与已实现代码区分阅读。本轮结构整理只统一配置、脚本与文档入口，没有实现这些业务改造。
+| 构建与部署 | JDK 8 代码使用 `sun.misc.BASE64Encoder`；Compose 仅包含 App / MySQL，运行仍依赖可达的 Redis / MQ。本地端到端验证见构建记录 |
+
+[一人一单方案](docs/backup/一人一单-方案设计.md)和[项目完善方案](docs/my-docs/Miaosha_高并发后端_简历项目完善方案.md)中的扩展设计应与已实现代码区分阅读。交易恢复的验证步骤和证据见[构建记录](docs/build-logs/2026-12-05-01-order-mq-recovery.md)。
 
 ## 代码导航与文档
 
````

</details>

## docs/develop/本机开发运行指南-Windows后端与Docker依赖.md

[修改](../../docs/develop/本机开发运行指南-Windows后端与Docker依赖.md)。补齐本机增量迁移、查单、重复预热和库存核对步骤。

<details>
<summary>查看差异</summary>

````diff
--- a/docs/develop/本机开发运行指南-Windows后端与Docker依赖.md
+++ b/docs/develop/本机开发运行指南-Windows后端与Docker依赖.md
@@ -29,7 +29,7 @@
     M --> A
 ```
 
-日常改 Java，只需要在 IDEA 中重启后端；修改 HTML，刷新页面即可。数据库和消息队列可以继续运行。完整容器方案需要额外打包 JAR、构建镜像和重建应用容器，更适合部署演示。项目 [Roadmap](../roadmap/roadmap.md#32-推荐的默认布局) 也采用这一日常开发布局。
+日常改 Java，只需要在 IDEA 中重启后端；修改 HTML，刷新页面即可。数据库和消息队列可以继续运行。完整容器方案需要额外打包 JAR、构建镜像和重建应用容器，更适合部署演示。项目 [Roadmap v2](../roadmap/roadmap-v2.md) 的 S0 也把日常开发和容器部署分开安排。
 
 ### 1.2 Ubuntu 是否必须安装
 
@@ -190,16 +190,18 @@
 
 应能看到商品 `6`、`7`，以及活动 `1`。`sql/miaosha.sql` **包含 DROP TABLE，只用于可重建的测试库**。自动导入仅在 MySQL 数据目录首次初始化时发生；已有命名卷不会重新导入，修改密码变量也不会自动修改已有库的密码。
 
-项目的 `sql/` 目录被挂载到 MySQL 容器的 `/docker-entrypoint-initdb.d/`。MySQL 首次初始化空数据目录时，先运行 `miaosha.sql` 建基础表，再运行 `upgrade-001-stock-consume-log.sql` 增加消费记录表。已有数据目录要手动执行增量 SQL。
+项目的 `sql/` 目录被挂载到 MySQL 容器的 `/docker-entrypoint-initdb.d/`。MySQL 首次初始化空数据目录时，先运行 `miaosha.sql` 建基础表，再按顺序执行 `upgrade-001` 至 `upgrade-003`。已有数据目录手动应用缺少的版本。
 
 如果按本节启动了本机测试容器 `miaosha-mysql`，用 PowerShell 执行 `docker exec -it miaosha-mysql mysql -uroot -p miaosha`。输入本机测试库的密码后，在 `mysql>` 提示符中先执行 `SELECT DATABASE();`，确认结果是本次要升级的测试库，再执行下列命令。
 
 ```sql
 SOURCE /docker-entrypoint-initdb.d/upgrade-001-stock-consume-log.sql
+SOURCE /docker-entrypoint-initdb.d/upgrade-002-order-request-id.sql
+SOURCE /docker-entrypoint-initdb.d/upgrade-003-stock-recovery.sql
 SHOW CREATE TABLE stock_consume_log;
 ```
 
-`SOURCE` 由 MySQL 命令行客户端读取文件。客户端在容器内运行时用上面的容器路径，从 Windows 直接运行 `mysql.exe` 时用项目里的 SQL 文件路径，例如 `SOURCE D:/workspace/dianshangmiaosha/sql/upgrade-001-stock-consume-log.sql`。看到 `ENGINE=InnoDB` 和 `PRIMARY KEY (stock_log_id)` 表示建表符合预期。已有测试库只运行增量文件。 [MySQL SOURCE 文档](https://dev.mysql.com/doc/refman/8.4/en/mysql-commands.html)
+`SOURCE` 由 MySQL 命令行客户端读取文件。客户端在容器内运行时用上面的容器路径，从 Windows 直接运行 `mysql.exe` 时用项目里的 SQL 文件路径，例如 `SOURCE D:/workspace/dianshangmiaosha/sql/upgrade-001-stock-consume-log.sql`。看到 `ENGINE=InnoDB` 和 `PRIMARY KEY (stock_log_id)` 表示建表符合预期。使用 `SHOW CREATE TABLE stock_log;` 核对请求号唯一键、恢复资格和时间字段。`upgrade-002` 和 `upgrade-003` 各应用一次。 [MySQL SOURCE 文档](https://dev.mysql.com/doc/refman/8.4/en/mysql-commands.html)
 
 `miaosha_stock_consume_it` 是给 JUnit 用例单独建的本机 MySQL 5.7 库。`MIAOSHA_STOCK_IT_JDBC_URL`、`MIAOSHA_STOCK_IT_USERNAME`、`MIAOSHA_STOCK_IT_PASSWORD` 只供测试进程使用。测试会核对目标库，写入和清理自己建立的 `item_stock`、`stock_log` 和 `stock_consume_log` 记录。可以按构建记录从空库搭建、运行并核对七个结果。 [人工验收步骤](../build-logs/2026-11-22-01-mq-stock-consume-idempotency.md#7-人工测试与验收)
 
@@ -419,13 +421,13 @@
 Invoke-RestMethod 'http://localhost:18091/item/publishpromo?id=1' | ConvertTo-Json -Depth 5
 ```
 
-这里 `id=1` 是**活动 ID**。该操作将 MySQL 库存写入 Redis，并初始化大闸；交易过程中反复调用会覆盖 Redis 库存，因此首次下单前做一次即可。
+这里 `id=1` 是**活动 ID**。首次发布返回 `INITIALIZED`。重复发布返回 `EXISTING`，保留当前库存、大闸和售罄标记。`pending/REVIEW` 时先停单，核对原库存和未收敛的订单。旧版本的 Redis 库存没有预热凭证，升级操作见[方案和恢复条件](../narrative/order-mq-recovery.md)。
 
 ### 7.3 下单并确认结果
 
 1. 在商品列表进入商品 `6`。当前页面固定每次购买 `1` 件，先点击一次下单。
 2. 保持默认 `stock-mode=lua`、`mq-async-sync=true`、`verify-code=false`。现有页面已按关闭图形验证码的演示流程发送参数。
-3. 观察页面结果和后端日志。当前每实例限流固定为 5 QPS，快速重复点击可能返回 `30003`，先验证单次业务流程。
+3. 观察页面结果和后端日志。页面在首次提交前保存请求号。遇到超时或待确认时刷新页面，查询原请求。命令行客户端用同一个 `requestId` 调 `/order/result`。每实例新请求限流固定为 5 QPS。
 4. 等待 MQ 消费后，再对比本轮 Redis 库存、MySQL 库存、销量和成功订单购买数量的增量。种子数据已经包含历史订单，不用全表订单数充当本轮新增数。
 
 查询 Redis 库存：
@@ -439,6 +441,7 @@
 ```text
 GET promo_item_stock_6
 GET promo_door_count_1
+GET promo_item_stock_baseline_6
 exit
 ```
 
@@ -451,7 +454,7 @@
 FROM order_info WHERE item_id = 6 AND promo_id = 1;
 ```
 
-服务成功启动和单次下单成功只覆盖正常路径。验证异步 MySQL 扣库时，从本轮 `stock_log` 取库存流水号，再核对 `stock_consume_log` 中的一条消费记录及 `item_stock` 的库存变化。补偿和重复下单等业务边界见 [根 README](../../README.md#当前实现边界)。
+服务成功启动和单次下单成功只覆盖正常路径。验证异步 MySQL 扣库时，从本轮 `stock_log` 取库存流水号，再核对 `stock_consume_log` 中的一条消费记录及 `item_stock` 的库存变化。定时恢复默认关闭。确认所有下单实例完成升级并核对 Redis 库存后，再启用任务。故障注入和结果核对见[构建记录](../build-logs/2026-12-05-01-order-mq-recovery.md)。
 
 ## 8. 以后每天怎么运行
 
@@ -544,7 +547,7 @@
 仓库依据：
 
 - [项目 README](../../README.md)：本机 Maven 入口、接口、当前实现边界。
-- [项目 Roadmap](../roadmap/roadmap.md)：本机开发与云端部署分开。
+- [项目 Roadmap v2](../roadmap/roadmap-v2.md)：阶段划分与验收标准。
 - [基础 application.yml](../../src/main/resources/application.yml)：连接环境变量、端口、Redis DB 10 和功能开关。
 - [MySQL 启动脚本](../../scripts/start-mysql.sh)、[Redis 启动脚本](../../scripts/start-redis.sh)、[RocketMQ 启动脚本](../../scripts/start-rocketmq.sh)：镜像、网络、容器名和基础参数来源。
 - [MqProducer](../../src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java)：两个 Producer 未关闭 VIP 通道。
````

</details>

## docs/narrative/order-mq-recovery.md

[新增](../../docs/narrative/order-mq-recovery.md)。记录方案取舍、运行证据和旧库存的处理边界。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/docs/narrative/order-mq-recovery.md
@@ -0,0 +1,35 @@
+# 下单结果丢失后怎样找回订单和库存
+
+订单在 MySQL 提交后，客户端可能收不到 HTTP 响应，Broker 也可能收不到 Producer 的单向 `COMMIT`。前者用原 `requestId` 找回结果，后者用 `stockLogId` 回查订单。两处都读取 MySQL 的订单流水。异步扣库完成后会留下自己的消费凭证。
+
+## 订单结果从哪里来
+
+| 能查到的证据 | 下单接口 | Broker 回查 |
+| --- | --- | --- |
+| `stock_log.status=2`，请求已关联订单号 | `success` 与原 `orderId` | `COMMIT_MESSAGE` |
+| `stock_log.status=3` | `fail` | `ROLLBACK_MESSAGE` |
+| 流水缺失、仍待处理或主库暂时不可读 | `pending` | `UNKNOW` |
+
+RocketMQ 客户端在半消息返回 `SEND_OK` 之后同步调用本地事务。`endTransactionOneway` 没有 Broker 应答。Producer 根据 Spring 的事务结束状态和主库记录裁决。确认回滚时，先从订单事务退出并归还连接，再以 `status=1` 为条件落失败状态。在两连接池测试中，两笔订单同时进入事务并触发回滚，两条流水随后都变为 `3`。 [Producer](../../src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java) · [连接池用例](../../src/test/java/com/imooc/miaoshaproject/mq/OrderRecoveryMySqlIT.java)
+
+成熟支付 API 使用幂等键识别网络错误后的同一次购买。这里沿用客户端生成并保留请求号的做法，用现有 MySQL 流水持久化用户、购买参数和订单号。唯一键裁决谁执行，同号重试读当前的订单结果。原请求没查到时保留原 ID 重试。页面按账号与商品保存这笔请求，新登录凭证仍能读取同一账号的记录。 [请求认领迁移](../../sql/upgrade-002-order-request-id.sql) · [页面请求处理](../../html/order-request.js)
+
+## 库存从哪些状态恢复
+
+- `1 → 2` 由订单事务写入，`1 → 3` 可由超时关单写入。两条更新竞争同一行。关单先提交时，迟到订单的 MySQL 写入会一起回滚。
+- 新异步 Lua 请求把库存和预留凭证一起写入 Redis。关单后先读到 `3`，释放脚本才可对这笔预留加回一次并写入关闭标记。还没有预留时也可写关闭标记，阻止迟到的扣减。
+- 已成单并且超过正常消息同步窗口的流水要核对订单和 Redis 凭证。缺少 MySQL 消费凭证时调用已有的 `consumeOnce()`。补扣与迟到 MQ 共享唯一消费凭证。 [恢复任务](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryService.java) · [消费事务](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockConsumeService.java)
+
+S2 已记录认领时间，升级后能关闭这批超时请求。S2 的 Redis 扣减没有逐流水预留凭证，库存差额须人工核对。更早的流水可从 `created_at IS NULL` 识别。应用关闭调度时仍会在确认回滚后尝试立即释放新预留。
+
+## 升级和重新预热的顺序
+
+1. 暂停受影响商品的下单、预热和恢复任务，核对并结束在途操作。在目标库按版本应用缺少的迁移，所有下单实例切换到支持条件提交的版本。页面、脚本和调用方同时带上 `requestId`。 [数据库迁移](../../sql/upgrade-002-order-request-id.sql) · [恢复迁移](../../sql/upgrade-003-stock-recovery.sql)
+2. 核对已成单流水与消费凭证，逐笔处理旧预扣差额。按可信库存重建基线后调用发布接口。完整的重复预热返回 `EXISTING`，库存为零也算已预热。旧缓存缺少凭证或存在不同活动时，返回 `pending/REVIEW` 并保留现有库存。
+3. 核对 Redis 持久化、`noeviction` 和当前活动的库存基线。启用 `miaosha.stock-recovery.enabled` 前分别确认关单时限与补扣等待时间。保留可能仍有迟到操作或库存恢复的流水凭证。Redis 数据丢失时暂停恢复，核对旧流水后再重建基线。
+
+MySQL 关单不依赖 Redis。Redis 状态不完整时，自动释放和补扣会留下待核查日志。若收到 `Stock recovery review`，按其中的 `stockLogId` 查看订单状态、预留凭证、关闭标记与 `stock_consume_log`。`promo_item_stock_review_{itemId}` 记录该商品的异常原因。查清异常及相关流水后，在隔离维护窗口恢复库存。定时任务的验证范围是单机 Redis 和 `lua + mq-async-sync=true`。
+
+## 本地故障验收
+
+真实 Broker 在断开首次 `COMMIT` 后回查已提交订单。Broker 回查耗尽和消费者进入死信队列各跑了一轮，对账补扣后重投同一流水都只保留一条消费凭证。另在 Redis 执行释放后截断真实网络响应，库存从 `9` 恢复到 `10`，重试只补写 `released_at`。 [构建与故障记录](../build-logs/2026-12-05-01-order-mq-recovery.md)
````

</details>

## src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java

[修改](../../src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java)。依据事务回调和主库流水裁决三态。半消息未触发订单时关闭流水。回查保留原库存流水号。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java
+++ b/src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java
@@ -1,11 +1,17 @@
 package com.imooc.miaoshaproject.mq;
 
 import com.alibaba.fastjson.JSON;
-import com.imooc.miaoshaproject.dao.StockLogDOMapper;
+import com.fasterxml.jackson.databind.JsonNode;
+import com.fasterxml.jackson.databind.ObjectMapper;
 import com.imooc.miaoshaproject.dataobject.StockLogDO;
 import com.imooc.miaoshaproject.error.BusinessException;
+import com.imooc.miaoshaproject.service.ItemService;
 import com.imooc.miaoshaproject.service.OrderService;
+import com.imooc.miaoshaproject.service.impl.StockLogService;
+import com.imooc.miaoshaproject.service.impl.StockRecoveryService;
+import com.imooc.miaoshaproject.service.impl.StockReservation;
 import com.imooc.miaoshaproject.service.model.OrderModel;
+import com.imooc.miaoshaproject.service.model.OrderTransactionOutcome;
 import org.apache.rocketmq.client.exception.MQBrokerException;
 import org.apache.rocketmq.client.exception.MQClientException;
 import org.apache.rocketmq.client.producer.*;
@@ -19,17 +25,17 @@
 import org.springframework.stereotype.Component;
 
 import javax.annotation.PostConstruct;
-import java.nio.charset.Charset;
+import java.io.IOException;
+import java.nio.charset.StandardCharsets;
 import java.util.HashMap;
 import java.util.Map;
 
-/**
- * Created by hzllb on 2019/2/23.
- */
+/** Sends stock messages and resolves RocketMQ transactions from the local order verdict. */
 @Component
 public class MqProducer {
 
     private static final Logger LOGGER = LoggerFactory.getLogger(MqProducer.class);
+    private static final ObjectMapper JSON_READER = new ObjectMapper();
 
     private DefaultMQProducer producer;
 
@@ -46,100 +52,163 @@
     private OrderService orderService;
 
     @Autowired
-    private StockLogDOMapper stockLogDOMapper;
+    private StockLogService stockLogs;
+
+    @Autowired
+    private ItemService itemService;
+
+    @Autowired
+    private StockReservation reservations;
+
+    @Autowired
+    private StockRecoveryService recovery;
+
+    final TransactionListener orderTransactions = new TransactionListener() {
+        @Override
+        public LocalTransactionState executeLocalTransaction(Message msg, Object arg) {
+            OrderAttempt attempt = (OrderAttempt) arg;
+            attempt.entered = true;
+            return executeLocalOrder(attempt.userId, attempt.itemId, attempt.promoId, attempt.amount, attempt.stockLogId);
+        }
+
+        @Override
+        public LocalTransactionState checkLocalTransaction(MessageExt msg) {
+            return checkOrderMessage(msg);
+        }
+    };
 
     @PostConstruct
     public void init() throws MQClientException {
-        //做mq producer的初始化
         producer = new DefaultMQProducer("producer_group");
         producer.setNamesrvAddr(nameAddr);
         producer.start();
 
         transactionMQProducer = new TransactionMQProducer("transaction_producer_group");
         transactionMQProducer.setNamesrvAddr(nameAddr);
+        transactionMQProducer.setTransactionListener(orderTransactions);
         transactionMQProducer.start();
-
-        transactionMQProducer.setTransactionListener(new TransactionListener() {
-            @Override
-            public LocalTransactionState executeLocalTransaction(Message msg, Object arg) {
-                //真正要做的事  创建订单
-                Integer itemId = (Integer) ((Map)arg).get("itemId");
-                Integer promoId = (Integer) ((Map)arg).get("promoId");
-                Integer userId = (Integer) ((Map)arg).get("userId");
-                Integer amount = (Integer) ((Map)arg).get("amount");
-                String stockLogId = (String) ((Map)arg).get("stockLogId");
-                try {
-                    OrderModel order = orderService.createOrder(userId,itemId,promoId,amount,stockLogId);
-                    LOGGER.info("Order committed, userId={}, orderId={}, stockLogId={}",
-                            userId, order.getId(), stockLogId);
-                } catch (BusinessException e) {
-                    e.printStackTrace();
-                    //设置对应的stockLog为回滚状态
-                    // 创建订单失败 → 回滚，设置 stockLog 状态为 3
-                    StockLogDO stockLogDO = stockLogDOMapper.selectByPrimaryKey(stockLogId);
-                    stockLogDO.setStatus(3);
-                    stockLogDOMapper.updateByPrimaryKeySelective(stockLogDO);
-                    return LocalTransactionState.ROLLBACK_MESSAGE;
-                }
+    }
+
+    LocalTransactionState executeLocalOrder(Integer userId, Integer itemId, Integer promoId,
+                                           Integer amount, String stockLogId) {
+        OrderTransactionOutcome outcome = new OrderTransactionOutcome();
+        try {
+            OrderModel order = orderService.createOrder(userId, itemId, promoId, amount, stockLogId, outcome);
+            if (outcome.isCommitted()) {
+                LOGGER.info("Order committed, userId={}, orderId={}, stockLogId={}", userId, order.getId(), stockLogId);
                 return LocalTransactionState.COMMIT_MESSAGE;
             }
-
-            @Override
-            public LocalTransactionState checkLocalTransaction(MessageExt msg) {
-                // 根据是否扣减库存成功，来判断要返回 COMMIT、ROLLBACK 还是 UNKNOWN
-                String jsonString = new String(msg.getBody());
-                Map<String, Object> map = JSON.parseObject(jsonString, Map.class);
-                String stockLogId = (String) map.get("stockLogId");
-                StockLogDO stockLogDO = stockLogDOMapper.selectByPrimaryKey(stockLogId);
-                if (stockLogDO == null) {
-                    return LocalTransactionState.UNKNOW;
-                }
-                if (stockLogDO.getStatus().intValue() == 2) {
-                    return LocalTransactionState.COMMIT_MESSAGE;   // 成功了，投递消息
-                } else if (stockLogDO.getStatus().intValue() == 1) {
-                    return LocalTransactionState.UNKNOW;           // 还在处理中，继续回查
-                }
-                return LocalTransactionState.ROLLBACK_MESSAGE;     // 失败了，回滚
-            }
-        });
-    }
-
-    //事务型同步库存扣减消息
-    //事务型消息（transactionAsyncReduceStock）：发一条半消息，
-    //然后执行本地事务（创建订单），根据结果决定 commit 还是 rollback
-    public boolean transactionAsyncReduceStock(Integer userId,Integer itemId,Integer promoId,Integer amount,String stockLogId){
-        // 消息体（发给消费者扣库存的）
-        Map<String,Object> bodyMap = new HashMap<>();
-        bodyMap.put("itemId",itemId);
-        bodyMap.put("amount",amount);
-        bodyMap.put("stockLogId",stockLogId);
-
-        // 参数（传给 executeLocalTransaction 用的）
-        Map<String,Object> argsMap = new HashMap<>();
-        argsMap.put("itemId",itemId);
-        argsMap.put("amount",amount);
-        argsMap.put("userId",userId);
-        argsMap.put("promoId",promoId);
-        argsMap.put("stockLogId",stockLogId);
-
-        Message message = new Message(topicName,"increase",
-                JSON.toJSON(bodyMap).toString().getBytes(Charset.forName("UTF-8")));
-        TransactionSendResult sendResult = null;
-        try {
-
-            sendResult = transactionMQProducer.sendMessageInTransaction(message,argsMap);
-        } catch (MQClientException e) {
-            e.printStackTrace();
-            return false;
-        }
-        if(sendResult.getLocalTransactionState() == LocalTransactionState.ROLLBACK_MESSAGE){
-            return false;
-        }else if(sendResult.getLocalTransactionState() == LocalTransactionState.COMMIT_MESSAGE){
-            return true;
-        }else{
-            return false;
-        }
-
+        } catch (BusinessException e) {
+            LOGGER.info("Order rejected in local transaction, stockLogId={}, code={}", stockLogId, e.getErrCode());
+        } catch (RuntimeException e) {
+            LOGGER.warn("Order transaction exited with an exception, stockLogId={}", stockLogId, e);
+        }
+        if (!outcome.isRolledBack()) {
+            return transactionState(stockLogId);
+        }
+
+        LocalTransactionState state = closePendingOrder(stockLogId);
+        if (state == LocalTransactionState.ROLLBACK_MESSAGE && reservations.supports(itemId, amount)) {
+            // A timed-out Redis call may still have reserved stock. The receipt adjudicates the release.
+            try {
+                recovery.release(stockLogId, itemId, amount, promoId);
+            } catch (RuntimeException e) {
+                LOGGER.warn("Stock recovery review, step=release, stockLogId={}, itemId={}", stockLogId, itemId, e);
+            }
+        } else if (outcome.wasRedisDeducted()) {
+            // The original Redis path has no deduplication. A missing reply must never trigger a second increment.
+            try {
+                itemService.increaseStock(itemId, amount);
+            } catch (Exception e) {
+                LOGGER.warn("Redis restore result uncertain, stockLogId={}, itemId={}, amount={}",
+                        stockLogId, itemId, amount, e);
+            }
+        }
+        return state;
+    }
+
+    LocalTransactionState checkOrderMessage(MessageExt msg) {
+        try {
+            JsonNode body = JSON_READER.readTree(msg.getBody());
+            JsonNode id = body == null ? null : body.get("stockLogId");
+            if (id != null && id.isTextual() && !id.asText().trim().isEmpty() && id.asText().length() <= 64) {
+                LocalTransactionState state = transactionState(id.asText());
+                LOGGER.info("Broker transaction check, stockLogId={}, state={}", id.asText(), state);
+                return state;
+            }
+        } catch (IOException | RuntimeException e) {
+            LOGGER.warn("Invalid transaction check message, msgId={}", msg.getMsgId());
+        }
+        return LocalTransactionState.UNKNOW;
+    }
+
+    public LocalTransactionState transactionState(String stockLogId) {
+        try {
+            return stateOf(stockLogs.read(stockLogId));
+        } catch (RuntimeException e) {
+            LOGGER.warn("Cannot read local order verdict, stockLogId={}", stockLogId, e);
+            return LocalTransactionState.UNKNOW;
+        }
+    }
+
+    public LocalTransactionState closePendingOrder(String stockLogId) {
+        try {
+            return stateOf(stockLogs.closeAndRead(stockLogId));
+        } catch (RuntimeException e) {
+            LOGGER.warn("Cannot read local order verdict after close, stockLogId={}", stockLogId, e);
+            return LocalTransactionState.UNKNOW;
+        }
+    }
+
+    public static LocalTransactionState stateOf(StockLogDO log) {
+        if (log != null && Integer.valueOf(StockLogDO.COMMITTED).equals(log.getStatus())) {
+            return LocalTransactionState.COMMIT_MESSAGE;
+        }
+        if (log != null && Integer.valueOf(StockLogDO.FAILED).equals(log.getStatus())) {
+            return LocalTransactionState.ROLLBACK_MESSAGE;
+        }
+        return LocalTransactionState.UNKNOW;
+    }
+
+    public LocalTransactionState transactionAsyncReduceStock(Integer userId, Integer itemId, Integer promoId,
+                                                              Integer amount, String stockLogId) {
+        Map<String,Object> body = new HashMap<>();
+        body.put("itemId", itemId);
+        body.put("amount", amount);
+        body.put("stockLogId", stockLogId);
+        Message message = new Message(topicName, "increase", stockLogId,
+                JSON.toJSONString(body).getBytes(StandardCharsets.UTF_8));
+        OrderAttempt attempt = new OrderAttempt(userId, itemId, promoId, amount, stockLogId);
+        try {
+            TransactionSendResult result = transactionMQProducer.sendMessageInTransaction(message, attempt);
+            if (attempt.entered && result.getLocalTransactionState() != LocalTransactionState.UNKNOW
+                    && result.getLocalTransactionState() != null) {
+                // This is the local verdict. The SDK sends the end-transaction command one-way.
+                return result.getLocalTransactionState();
+            }
+        } catch (MQClientException | RuntimeException e) {
+            LOGGER.warn("Transactional send did not complete normally, stockLogId={}, callbackEntered={}",
+                    stockLogId, attempt.entered, e);
+        }
+        // RocketMQ 4.3.0 calls the local listener synchronously after SEND_OK.
+        return attempt.entered ? transactionState(stockLogId) : closePendingOrder(stockLogId);
+    }
+
+    private static final class OrderAttempt {
+        private final Integer userId;
+        private final Integer itemId;
+        private final Integer promoId;
+        private final Integer amount;
+        private final String stockLogId;
+        private boolean entered;
+
+        private OrderAttempt(Integer userId, Integer itemId, Integer promoId, Integer amount, String stockLogId) {
+            this.userId = userId;
+            this.itemId = itemId;
+            this.promoId = promoId;
+            this.amount = amount;
+            this.stockLogId = stockLogId;
+        }
     }
 
     //同步库存扣减消息
@@ -150,7 +219,7 @@
         bodyMap.put("amount",amount);
 
         Message message = new Message(topicName,"increase",
-                JSON.toJSON(bodyMap).toString().getBytes(Charset.forName("UTF-8")));
+                JSON.toJSON(bodyMap).toString().getBytes(StandardCharsets.UTF_8));
         try {
             producer.send(message);
         } catch (MQClientException e) {
````

</details>

## src/main/java/com/imooc/miaoshaproject/service/OrderService.java

[修改](../../src/main/java/com/imooc/miaoshaproject/service/OrderService.java)。在订单事务调用中传入独立的执行结果对象。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/service/OrderService.java
+++ b/src/main/java/com/imooc/miaoshaproject/service/OrderService.java
@@ -2,13 +2,12 @@
 
 import com.imooc.miaoshaproject.error.BusinessException;
 import com.imooc.miaoshaproject.service.model.OrderModel;
+import com.imooc.miaoshaproject.service.model.OrderTransactionOutcome;
 
-/**
- * Created by hzllb on 2018/11/18.
- */
+/** Defines the local MySQL order transaction invoked by the MQ producer. */
 public interface OrderService {
     //使用1,通过前端url上传过来秒杀活动id，然后下单接口内校验对应id是否属于对应商品且活动已开始
     //2.直接在下单接口内判断对应的商品是否存在秒杀活动，若存在进行中的则以秒杀价格下单
-    OrderModel createOrder(Integer userId,Integer itemId,Integer promoId,Integer amount, String stockLogId) throws BusinessException;
+    OrderModel createOrder(Integer userId,Integer itemId,Integer promoId,Integer amount, String stockLogId, OrderTransactionOutcome outcome) throws BusinessException;
 
 }
````

</details>

## src/main/java/com/imooc/miaoshaproject/service/model/OrderTransactionOutcome.java

[新增](../../src/main/java/com/imooc/miaoshaproject/service/model/OrderTransactionOutcome.java)。记录 Spring 事务结束状态和旧路径已确认的 Redis 扣减。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/src/main/java/com/imooc/miaoshaproject/service/model/OrderTransactionOutcome.java
@@ -0,0 +1,29 @@
+package com.imooc.miaoshaproject.service.model;
+
+import org.springframework.transaction.support.TransactionSynchronization;
+
+/** Carries same-thread evidence from the order transaction to its caller after JDBC cleanup. */
+public final class OrderTransactionOutcome {
+    private int completion = TransactionSynchronization.STATUS_UNKNOWN;
+    private boolean redisDeducted;
+
+    public void completed(int status) {
+        completion = status;
+    }
+
+    public void redisDeducted() {
+        redisDeducted = true;
+    }
+
+    public boolean isCommitted() {
+        return completion == TransactionSynchronization.STATUS_COMMITTED;
+    }
+
+    public boolean isRolledBack() {
+        return completion == TransactionSynchronization.STATUS_ROLLED_BACK;
+    }
+
+    public boolean wasRedisDeducted() {
+        return redisDeducted;
+    }
+}
````

</details>

## src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java

[修改](../../src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java)。校验订单和序列写入，条件提交订单流水，按资格执行 Redis 预留。事务回调只记录结果。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java
+++ b/src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java
@@ -7,7 +7,6 @@
 import com.imooc.miaoshaproject.dao.UserDOMapper;
 import com.imooc.miaoshaproject.dataobject.OrderDO;
 import com.imooc.miaoshaproject.dataobject.SequenceDO;
-import com.imooc.miaoshaproject.dataobject.StockLogDO;
 import com.imooc.miaoshaproject.error.BusinessException;
 import com.imooc.miaoshaproject.error.EmBusinessError;
 import com.imooc.miaoshaproject.service.ItemService;
@@ -15,16 +14,13 @@
 import com.imooc.miaoshaproject.service.UserService;
 import com.imooc.miaoshaproject.service.model.ItemModel;
 import com.imooc.miaoshaproject.service.model.OrderModel;
+import com.imooc.miaoshaproject.service.model.OrderTransactionOutcome;
 import com.imooc.miaoshaproject.service.model.UserModel;
-import lombok.extern.slf4j.Slf4j;
 import org.springframework.beans.BeanUtils;
 import org.springframework.beans.factory.annotation.Autowired;
 import org.springframework.beans.factory.annotation.Value;
-import org.springframework.data.redis.core.RedisTemplate;
 import org.springframework.stereotype.Service;
-import org.springframework.transaction.annotation.Propagation;
 import org.springframework.transaction.annotation.Transactional;
-import org.springframework.transaction.support.TransactionSynchronization;
 import org.springframework.transaction.support.TransactionSynchronizationAdapter;
 import org.springframework.transaction.support.TransactionSynchronizationManager;
 
@@ -32,10 +28,7 @@
 import java.time.LocalDateTime;
 import java.time.format.DateTimeFormatter;
 
-/**
- * Created by hzllb on 2018/11/18.
- */
-@Slf4j
+/** Validates purchases and atomically writes the order, sales and successful stock log in MySQL. */
 @Service
 public class OrderServiceImpl implements OrderService {
 
@@ -52,144 +45,82 @@
     private OrderDOMapper orderDOMapper;
 
     @Autowired
-    private RedisTemplate redisTemplate;
-
-    @Autowired
     private StockLogDOMapper stockLogDOMapper;
 
     @Autowired
     private ItemStockDOMapper itemStockDOMapper;
 
+    @Autowired
+    private StockReservation reservations;
+
     @Value("${miaosha.mq-async-sync:true}")
     private boolean mqAsyncSync;
 
+    @Value("${miaosha.stock-mode:lua}")
+    private String stockMode;
 
     @Override
     @Transactional(rollbackFor = Exception.class)
-    public OrderModel createOrder(Integer userId, Integer itemId, Integer promoId, Integer amount, String stockLogId) throws BusinessException {
-        //1.校验下单状态,下单的商品是否存在，用户是否合法，购买数量是否正确
-        //    ItemModel itemModel = itemService.getItemById(itemId);
-            ItemModel itemModel = itemService.getItemByIdInCache(itemId);
-            if(itemModel == null){
-                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR,"商品信息不存在");
+    public OrderModel createOrder(Integer userId, Integer itemId, Integer promoId, Integer amount,
+                                  String stockLogId, OrderTransactionOutcome outcome) throws BusinessException {
+        // The connection is still bound here. The caller writes the terminal failure after proxy cleanup.
+        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
+            @Override
+            public void afterCompletion(int status) {
+                outcome.completed(status);
             }
+        });
 
-            UserModel userModel = userService.getUserByIdInCache(userId);
-            if(userModel == null){
-                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR,"用户信息不存在");
+        ItemModel item = itemService.getItemByIdInCache(itemId);
+        if (item == null) {
+            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "商品信息不存在");
         }
-        if(amount <= 0 || amount > 99){
-            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR,"数量信息不正确");
+        UserModel user = userService.getUserByIdInCache(userId);
+        if (user == null) {
+            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "用户信息不存在");
+        }
+        if (amount <= 0 || amount > 99) {
+            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "数量信息不正确");
+        }
+        if (promoId != null && (item.getPromoModel() == null || !promoId.equals(item.getPromoModel().getId())
+                || !Integer.valueOf(2).equals(item.getPromoModel().getStatus()))) {
+            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "活动不适用于该商品或不在有效期内");
         }
 
-        //校验活动信息
-        if(promoId != null){
-            //（1）校验对应活动是否存在这个适用商品
-            if(promoId.intValue() != itemModel.getPromoModel().getId()){
-                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR,"活动信息不正确");
-                //（2）校验活动是否正在进行中
-            }else if(itemModel.getPromoModel().getStatus().intValue() != 2) {
-                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR,"活动信息还未开始");
+        if (reservations.supports(itemId, amount)) {
+            reservations.reserve(stockLogId, itemId, amount, promoId);
+        } else {
+            if (!itemService.decreaseStock(itemId, amount)) {
+                throw new BusinessException(EmBusinessError.STOCK_NOT_ENOUGH);
+            }
+            if (!"mysql".equals(stockMode)) {
+                outcome.redisDeducted();
             }
         }
 
-        //2.落单减redis库存
-        boolean result = itemService.decreaseStock(itemId,amount);
-        if(!result){
+        OrderModel order = new OrderModel();
+        order.setUserId(userId);
+        order.setItemId(itemId);
+        order.setAmount(amount);
+        order.setPromoId(promoId);
+        order.setItemPrice(promoId == null ? item.getPrice() : item.getPromoModel().getPromoItemPrice());
+        order.setOrderPrice(order.getItemPrice().multiply(BigDecimal.valueOf(amount)));
+        order.setId(generateOrderNo());
+        if (orderDOMapper.insertSelective(convertFromOrderModel(order)) != 1) {
+            throw new IllegalStateException("Order insert affected an unexpected number of rows");
+        }
+        itemService.increaseSales(itemId, amount);
+
+        // A concurrent close can win while the transaction is in flight. Then none of the order writes may commit.
+        if (stockLogDOMapper.commitPending(stockLogId, order.getId()) != 1) {
+            throw new IllegalStateException("Stock log is no longer pending");
+        }
+        if (!mqAsyncSync && itemStockDOMapper.decreaseStock(itemId, amount) != 1) {
             throw new BusinessException(EmBusinessError.STOCK_NOT_ENOUGH);
         }
-
-        // 当前 Lua 模式已预扣 Redis 库存，须在后续写库前登记回调，处理数据库回滚后的补偿。
-        // 此处只登记回调，不会立即回补；MySQL 事务不会自动撤销 Redis 的修改。
-        TransactionSynchronizationManager.registerSynchronization(
-                new TransactionSynchronizationAdapter() {
-                    @Override
-                    // Spring 在本次数据库事务提交或回滚完成后调用；本链路仍由当前下单线程执行。
-                    public void afterCompletion(int status) {
-                        // status 是 Spring 的事务完成状态，与 stock_log.status 不同；仅明确回滚时回补。
-                        if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
-                            // 最多尝试 3 次（含首次），成功后立即退出。
-                            for (int i = 0; i < 3; i++) {
-                                try {
-                                    itemService.increaseStock(itemId, amount);
-                                    return;   // 成功，退出
-                                } catch (Exception e) {
-                                    if (i < 2) {
-                                        try {
-                                            Thread.sleep(100L * (i + 1));
-                                        } catch (InterruptedException ignored) {
-                                        }
-                                    } else {
-                                        // 3 次都失败只记录日志，保留 stockLogId 供后续核查；当前没有自动对账。
-                                        log.error("Redis回补失败！itemId={}, amount={}, stockLogId={}",
-                                                itemId, amount, stockLogId, e);
-                                    }
-                                }
-                            }
-                        }
-                    }
-                });
-
-
-
-
-        //3.订单入库
-        OrderModel orderModel = new OrderModel();
-        orderModel.setUserId(userId);
-        orderModel.setItemId(itemId);
-        orderModel.setAmount(amount);
-        if(promoId != null){
-            orderModel.setItemPrice(itemModel.getPromoModel().getPromoItemPrice());
-        }else{
-            orderModel.setItemPrice(itemModel.getPrice());
-        }
-        orderModel.setPromoId(promoId);
-        orderModel.setOrderPrice(orderModel.getItemPrice().multiply(new BigDecimal(amount)));
-
-        //生成交易流水号,订单号
-        orderModel.setId(generateOrderNo());
-        OrderDO orderDO = convertFromOrderModel(orderModel);
-        // 写入订单
-        orderDOMapper.insertSelective(orderDO);
-
-        // 写入销量
-        itemService.increaseSales(itemId,amount);
-
-        // 设置库存流水状态为成功
-        StockLogDO stockLogDO = stockLogDOMapper.selectByPrimaryKey(stockLogId);
-        if (stockLogDO == null) {
-            throw new BusinessException(EmBusinessError.UNKNOWN_ERROR);
-        }
-        stockLogDO.setStatus(2);   // 2 = 成功
-        stockLogDOMapper.updateByPrimaryKeySelective(stockLogDO);
-
-        //// 临时故障注入：验证写入后发生业务异常时能否回滚，实验结束后删除
-        //if (itemId == 6 && amount == 1) {
-        //    System.out.println("STEP2_REPRO orderId=" + orderModel.getId()
-        //            + ", stockLogId=" + stockLogId);
-        //    throw new BusinessException(EmBusinessError.UNKNOWN_ERROR);
-        //}
-
-        // mq-async-sync=false 时：同步更新 MySQL 库存（不经过 MQ），方便压测对比
-        if (!mqAsyncSync) {
-            itemStockDOMapper.decreaseStock(itemId, amount);
-        }
-
-        //// 在订单入库后、返回前端前，恢复事务后异步更新库存的逻辑
-        //TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
-        //    @Override
-        //    public void afterCommit() {
-        //        // 事务提交成功后，异步更新数据库库存
-        //        boolean mqResult = itemService.asyncDecreaseStock(itemId, amount);
-        //    }
-        //});
-
-        //4.返回前端
-        return orderModel;
+        return order;
     }
 
-
-    @Transactional(propagation = Propagation.REQUIRES_NEW)
     private String generateOrderNo(){
         //订单号有16位
         StringBuilder stringBuilder = new StringBuilder();
@@ -204,7 +135,9 @@
         SequenceDO sequenceDO =  sequenceDOMapper.getSequenceByName("order_info");
         sequence = sequenceDO.getCurrentValue();
         sequenceDO.setCurrentValue(sequenceDO.getCurrentValue() + sequenceDO.getStep());
-        sequenceDOMapper.updateByPrimaryKeySelective(sequenceDO);
+        if (sequenceDOMapper.updateByPrimaryKeySelective(sequenceDO) != 1) {
+            throw new IllegalStateException("Order sequence update failed");
+        }
         String sequenceStr = String.valueOf(sequence);
         for(int i = 0; i < 6-sequenceStr.length();i++){
             stringBuilder.append(0);
````

</details>

## src/main/java/com/imooc/miaoshaproject/service/ItemService.java

[修改](../../src/main/java/com/imooc/miaoshaproject/service/ItemService.java)。迁出库存流水初始化职责。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/service/ItemService.java
+++ b/src/main/java/com/imooc/miaoshaproject/service/ItemService.java
@@ -5,14 +5,8 @@
 
 import java.util.List;
 
-/**
- * Created by hzllb on 2018/11/18.
- */
+/** Item operations and stock mutations used by local ordering and promo entry points. */
 public interface ItemService {
-    // 初始化库存流水
-    String initStockLog(Integer itemId, Integer amount);
-
-
     // 库存回补（Redis 扣减失败时，把扣掉的加回去）
     boolean increaseStock(Integer itemId, Integer amount) throws BusinessException;
 
````

</details>

## src/main/java/com/imooc/miaoshaproject/service/impl/ItemServiceImpl.java

[修改](../../src/main/java/com/imooc/miaoshaproject/service/impl/ItemServiceImpl.java)。移除旧的流水初始化，校验销量更新行数。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/service/impl/ItemServiceImpl.java
+++ b/src/main/java/com/imooc/miaoshaproject/service/impl/ItemServiceImpl.java
@@ -2,10 +2,8 @@
 
 import com.imooc.miaoshaproject.dao.ItemDOMapper;
 import com.imooc.miaoshaproject.dao.ItemStockDOMapper;
-import com.imooc.miaoshaproject.dao.StockLogDOMapper;
 import com.imooc.miaoshaproject.dataobject.ItemDO;
 import com.imooc.miaoshaproject.dataobject.ItemStockDO;
-import com.imooc.miaoshaproject.dataobject.StockLogDO;
 import com.imooc.miaoshaproject.error.BusinessException;
 import com.imooc.miaoshaproject.error.EmBusinessError;
 import com.imooc.miaoshaproject.mq.MqProducer;
@@ -27,13 +25,10 @@
 import java.math.BigDecimal;
 import java.util.Arrays;
 import java.util.List;
-import java.util.UUID;
 import java.util.concurrent.TimeUnit;
 import java.util.stream.Collectors;
 
-/**
- * Created by hzllb on 2018/11/18.
- */
+/** Loads items and applies the configured stock mutation for an order. */
 @Service
 public class ItemServiceImpl implements ItemService {
     @Autowired
@@ -53,9 +48,6 @@
 
     @Autowired
     private RedisTemplate redisTemplate;
-
-    @Autowired
-    private StockLogDOMapper stockLogDOMapper;
 
     @Value("${miaosha.stock-mode:lua}")
     private String stockMode;
@@ -169,21 +161,6 @@
             itemModel.setPromoModel(promoModel);
         }
         return itemModel;
-    }
-
-    // 初始化对应的库存流水
-    @Override
-    @Transactional
-    public String initStockLog(Integer itemId, Integer amount) {
-        StockLogDO stockLogDO = new StockLogDO();
-        stockLogDO.setItemId(itemId);
-        stockLogDO.setAmount(amount);
-        stockLogDO.setStockLogId(UUID.randomUUID().toString().replace("-", ""));
-        stockLogDO.setStatus(1);   // 1 = 初始状态
-
-        stockLogDOMapper.insertSelective(stockLogDO);
-
-        return stockLogDO.getStockLogId();
     }
 
     //Redis 回补
@@ -258,7 +235,9 @@
     @Override
     @Transactional
     public void increaseSales(Integer itemId, Integer amount) throws BusinessException {
-        itemDOMapper.increaseSales(itemId,amount);
+        if (itemDOMapper.increaseSales(itemId, amount) != 1) {
+            throw new IllegalStateException("Sales update failed");
+        }
     }
 
     private ItemModel convertModelFromDataObject(ItemDO itemDO,ItemStockDO itemStockDO){
````

</details>

## src/main/java/com/imooc/miaoshaproject/controller/OrderController.java

[修改](../../src/main/java/com/imooc/miaoshaproject/controller/OrderController.java)。按用户和请求号认领与查单。队列和直调共用结果映射，中断时保留已接纳任务。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/controller/OrderController.java
+++ b/src/main/java/com/imooc/miaoshaproject/controller/OrderController.java
@@ -1,19 +1,22 @@
 package com.imooc.miaoshaproject.controller;
 
 import com.google.common.util.concurrent.RateLimiter;
+import com.imooc.miaoshaproject.dataobject.StockLogDO;
 import com.imooc.miaoshaproject.error.BusinessException;
 import com.imooc.miaoshaproject.error.EmBusinessError;
 import com.imooc.miaoshaproject.mq.MqProducer;
 import com.imooc.miaoshaproject.response.CommonReturnType;
-import com.imooc.miaoshaproject.service.ItemService;
-import com.imooc.miaoshaproject.service.OrderService;
 import com.imooc.miaoshaproject.service.PromoService;
-import com.imooc.miaoshaproject.service.model.OrderModel;
+import com.imooc.miaoshaproject.service.impl.StockLogService;
 import com.imooc.miaoshaproject.service.model.UserModel;
 import com.imooc.miaoshaproject.util.CodeUtil;
 import org.apache.commons.lang3.StringUtils;
+import org.apache.rocketmq.client.producer.LocalTransactionState;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
 import org.springframework.beans.factory.annotation.Autowired;
 import org.springframework.beans.factory.annotation.Value;
+import org.springframework.dao.DuplicateKeyException;
 import org.springframework.data.redis.core.RedisTemplate;
 import org.springframework.stereotype.Controller;
 import org.springframework.web.bind.annotation.*;
@@ -24,18 +27,18 @@
 import javax.servlet.http.HttpServletResponse;
 import java.awt.image.RenderedImage;
 import java.io.IOException;
+import java.util.HashMap;
 import java.util.Map;
+import java.util.Objects;
+import java.util.UUID;
 import java.util.concurrent.*;
 
-/**
- * Created by hzllb on 2018/11/18.
- */
+/** Accepts authenticated order attempts and maps local transaction outcomes to HTTP responses. */
 @Controller("order")
 @RequestMapping("/order")
 @CrossOrigin(origins = {"*"},allowCredentials = "true")
 public class OrderController extends BaseController {
-    @Autowired
-    private OrderService orderService;
+    private static final Logger LOGGER = LoggerFactory.getLogger(OrderController.class);
 
     @Autowired
     private HttpServletRequest httpServletRequest;
@@ -47,7 +50,7 @@
     private MqProducer mqProducer;
 
     @Autowired
-    private ItemService itemService;
+    private StockLogService stockLogs;
 
     @Autowired
     private PromoService promoService;
@@ -70,8 +73,6 @@
 
     @PostConstruct
     public void init(){
-        executorService = Executors.newFixedThreadPool(20);
-
         // 有界队列改造，newFixedThreadPool是无界队列
         executorService = new ThreadPoolExecutor(
                 20, 20,                             // 核心线程 = 最大线程 = 20
@@ -80,9 +81,8 @@
                 new ThreadPoolExecutor.AbortPolicy() // 队列满时抛异常，不静默丢弃
         );
 
-        orderCreateRateLimiter = RateLimiter.create(5);         // 新增：每秒 300 个许可
-    }
-    // 331
+        orderCreateRateLimiter = RateLimiter.create(5);
+    }
 
     @RequestMapping(value = "/generateverifycode", method = {RequestMethod.GET, RequestMethod.POST})
     @ResponseBody
@@ -148,96 +148,180 @@
     //封装下单请求
     @RequestMapping(value = "/createorder",method = {RequestMethod.POST},consumes={CONTENT_TYPE_FORMED})
     @ResponseBody
-    public CommonReturnType createOrder(@RequestParam(name="itemId")Integer itemId,
-                                        @RequestParam(name="amount")Integer amount,
-                                        @RequestParam(name="promoId",required = false)Integer promoId,
-                                        @RequestParam(name="promoToken",required = false)String promoToken) throws BusinessException {
-
-        // 限流判断
+    public CommonReturnType createOrder(@RequestParam Integer itemId, @RequestParam Integer amount,
+                                        @RequestParam(required = false) Integer promoId,
+                                        @RequestParam(required = false) String promoToken,
+                                        @RequestParam String requestId) throws BusinessException {
+        int userId = requireUser().getId();
+        StockLogDO request = new StockLogDO();
+        request.setUserId(userId);
+        request.setRequestId(normalizeRequestId(requestId));
+        request.setItemId(itemId);
+        request.setAmount(amount);
+        request.setPromoId(Integer.valueOf(0).equals(promoId) ? null : promoId);
+
+        try {
+            StockLogDO existing = stockLogs.find(userId, request.getRequestId());
+            if (existing != null) {
+                return replayResponse(request, existing);
+            }
+        } catch (RuntimeException e) {
+            return unavailable(request, e);
+        }
         if (!orderCreateRateLimiter.tryAcquire()) {
-            throw new BusinessException(EmBusinessError.RATELIMIT);
-        }
-
-
-
-        //Boolean isLogin = (Boolean) httpServletRequest.getSession().getAttribute("IS_LOGIN");
-        String token = httpServletRequest.getParameterMap().get("token")[0];
-        if(StringUtils.isBlank(token)){
-            throw new BusinessException(EmBusinessError.USER_NOT_LOGIN,"用户还未登陆，不能下单");
-        }
-
-        //获取用户的登陆信息
-        //UserModel userModel = (UserModel)httpServletRequest.getSession().getAttribute("LOGIN_USER");
-
-        UserModel userModel = (UserModel) redisTemplate.opsForValue().get(token);
-        if(userModel==null){
-            throw new BusinessException(EmBusinessError.USER_NOT_LOGIN,"用户还未登陆，不能下单");
-        }
-
-        // 秒杀大闸：校验令牌（可通过 miaosha.second-kill-gate=false 关闭，方便压测）
+            return readResponse(request, new BusinessException(EmBusinessError.RATELIMIT));
+        }
+
+        request.setStockLogId(UUID.randomUUID().toString().replace("-", ""));
+        try {
+            stockLogs.claim(request);
+        } catch (DuplicateKeyException e) {
+            return readResponse(request, null);
+        } catch (RuntimeException e) {
+            // The database may have committed the claim even though the response was lost.
+            return unavailable(request, e);
+        }
+        try {
+            validateAdmission(userId, itemId, request.getPromoId(), promoToken);
+        } catch (BusinessException e) {
+            return rejectClaim(request, e);
+        } catch (RuntimeException e) {
+            return unavailable(request, e);
+        }
+        return runOrder(request);
+    }
+
+    @GetMapping("/result")
+    @ResponseBody
+    public CommonReturnType result(@RequestParam String requestId) throws BusinessException {
+        StockLogDO request = new StockLogDO();
+        request.setUserId(requireUser().getId());
+        request.setRequestId(normalizeRequestId(requestId));
+        return readResponse(request, null);
+    }
+
+    private String normalizeRequestId(String id) throws BusinessException {
+        try {
+            String normalized = UUID.fromString(id).toString();
+            if (normalized.equalsIgnoreCase(id)) {
+                return normalized;
+            }
+        } catch (IllegalArgumentException ignored) {
+            // UUID.fromString accepts shortened groups. Only accept the full canonical shape.
+        }
+        throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "requestId 必须是 UUID");
+    }
+
+    private UserModel requireUser() throws BusinessException {
+        String token = httpServletRequest.getParameter("token");
+        UserModel user = StringUtils.isBlank(token) ? null : (UserModel) redisTemplate.opsForValue().get(token);
+        if (user == null) {
+            throw new BusinessException(EmBusinessError.USER_NOT_LOGIN);
+        }
+        return user;
+    }
+
+    private void validateAdmission(Integer userId, Integer itemId, Integer promoId, String promoToken)
+            throws BusinessException {
         if (secondKillGate && promoId != null) {
-            String inRedisPromoToken = (String) redisTemplate.opsForValue().get(
-                    "promo_token_" + promoId + "_userid_" + userModel.getId() + "_itemid_" + itemId);
-            if (inRedisPromoToken == null) {
+            String expected = (String) redisTemplate.opsForValue().get(
+                    "promo_token_" + promoId + "_userid_" + userId + "_itemid_" + itemId);
+            if (expected == null || !StringUtils.equals(promoToken, expected)) {
                 throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "秒杀令牌校验失败");
             }
-            if (!org.apache.commons.lang3.StringUtils.equals(promoToken, inRedisPromoToken)) {
-                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "秒杀令牌校验失败");
-            }
-        }
-
-
-
-        //OrderModel orderModel = orderService.createOrder(userModel.getId(),itemId,promoId,amount);
-
-        // 售罄快速失败（可通过 miaosha.sold-out-flag=false 关闭，方便压测）
+        }
         if (soldOutFlag && redisTemplate.hasKey("promo_item_stock_invalid_" + itemId)) {
             throw new BusinessException(EmBusinessError.STOCK_NOT_ENOUGH);
         }
-
-        //// 加入库存流水 init 状态
-        //String stockLogId = itemService.initStockLog(itemId, amount);
-        //
-        //// 再去完成对应的下单事务型消息机制
-        //if (!mqProducer.transactionAsyncReduceStock(userModel.getId(), itemId, promoId, amount, stockLogId)) {
-        //    throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单失败");
-        //}
-
-
-        // 队列泄洪（可通过 miaosha.queue-discharge=false 关闭，变为同步直调，方便压测对比）
-        if (queueDischarge) {
-            // 同步调用线程池的 submit 方法
-            // 拥塞窗口为 20 的等待队列，用来队列化泄洪
+    }
+
+    private CommonReturnType runOrder(StockLogDO request) throws BusinessException {
+        Runnable task = () -> mqProducer.transactionAsyncReduceStock(request.getUserId(), request.getItemId(),
+                request.getPromoId(), request.getAmount(), request.getStockLogId());
+        try {
+            if (queueDischarge) {
+                executorService.submit(task).get();
+            } else {
+                task.run();
+            }
+        } catch (RejectedExecutionException e) {
+            if (queueDischarge) {
+                return rejectClaim(request, new BusinessException(EmBusinessError.RATELIMIT));
+            }
+            return readResponse(request, null);
+        } catch (InterruptedException e) {
+            // A submitted task can still commit. Look it up without cancelling it or dropping the interrupt.
             try {
-                Future<Object> future = executorService.submit(new Callable<Object>() {
-                    @Override
-                    public Object call() throws Exception {
-                        // 加入库存流水 init 状态
-                        String stockLogId = itemService.initStockLog(itemId, amount);
-                        // 再去完成对应的下单事务型消息机制
-                        if (!mqProducer.transactionAsyncReduceStock(userModel.getId(), itemId, promoId, amount, stockLogId)) {
-                            throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单失败");
-                        }
-                        return null;
-                    }
-                });
-                future.get();     // 同步阻塞等待结果
-            } catch (RejectedExecutionException e) {
-                // 线程池队列满了，拒绝新任务
-                throw new BusinessException(EmBusinessError.RATELIMIT);
-            } catch (InterruptedException e) {
-                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR);
-            } catch (ExecutionException e) {
-                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR);
-            }
-        } else {
-            // 同步直调模式（不经过线程池），方便压测对比延迟和吞吐
-            String stockLogId = itemService.initStockLog(itemId, amount);
-            if (!mqProducer.transactionAsyncReduceStock(userModel.getId(), itemId, promoId, amount, stockLogId)) {
-                throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单失败");
-            }
-        }
-
-        return CommonReturnType.create(null);
+                return readResponse(request, null);
+            } finally {
+                Thread.currentThread().interrupt();
+            }
+        } catch (ExecutionException | RuntimeException e) {
+            LOGGER.warn("Order task did not return normally, stockLogId={}", request.getStockLogId(), e);
+        }
+        return readResponse(request, null);
+    }
+
+    private CommonReturnType rejectClaim(StockLogDO request, BusinessException reason) throws BusinessException {
+        if (mqProducer.closePendingOrder(request.getStockLogId()) == LocalTransactionState.ROLLBACK_MESSAGE) {
+            return failed(resultData(request, request), reason.getErrCode(), reason.getErrMsg());
+        }
+        return readResponse(request, null);
+    }
+
+    private CommonReturnType readResponse(StockLogDO request, BusinessException ifNotFound) throws BusinessException {
+        StockLogDO existing;
+        try {
+            existing = stockLogs.find(request.getUserId(), request.getRequestId());
+        } catch (RuntimeException e) {
+            return unavailable(request, e);
+        }
+        if (existing == null && ifNotFound != null) {
+            throw ifNotFound;
+        }
+        return replayResponse(request, existing);
+    }
+
+    private CommonReturnType replayResponse(StockLogDO request, StockLogDO existing) throws BusinessException {
+        Map<String, Object> data = resultData(request, existing);
+        if (existing == null) {
+            data.put("found", false);
+            return CommonReturnType.create(data, "pending");
+        }
+        if (request.getItemId() != null && (!Objects.equals(request.getItemId(), existing.getItemId())
+                || !Objects.equals(request.getAmount(), existing.getAmount())
+                || !Objects.equals(request.getPromoId(), existing.getPromoId()))) {
+            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "requestId 已用于不同的购买参数");
+        }
+        LocalTransactionState state = MqProducer.stateOf(existing);
+        if (state == LocalTransactionState.COMMIT_MESSAGE && existing.getOrderId() != null) {
+            data.put("orderId", existing.getOrderId());
+            return CommonReturnType.create(data);
+        }
+        if (state == LocalTransactionState.ROLLBACK_MESSAGE) {
+            return failed(data, EmBusinessError.UNKNOWN_ERROR.getErrCode(), "下单失败");
+        }
+        return CommonReturnType.create(data, "pending");
+    }
+
+    private CommonReturnType unavailable(StockLogDO request, Exception e) {
+        LOGGER.warn("Request result uncertain, requestId={}, candidateStockLogId={}",
+                request.getRequestId(), request.getStockLogId(), e);
+        return CommonReturnType.create(resultData(request, null), "pending");
+    }
+
+    private Map<String, Object> resultData(StockLogDO request, StockLogDO existing) {
+        Map<String, Object> data = new HashMap<>();
+        data.put("requestId", request.getRequestId());
+        if (existing != null) {
+            data.put("stockLogId", existing.getStockLogId());
+        }
+        return data;
+    }
+
+    private CommonReturnType failed(Map<String, Object> data, int code, String message) {
+        data.put("errCode", code);
+        data.put("errMsg", message);
+        return CommonReturnType.create(data, "fail");
     }
 }
````

</details>

## src/main/java/com/imooc/miaoshaproject/service/impl/StockLogService.java

[新增](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockLogService.java)。通过独立事务提交认领，处理请求查询和条件关单。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/src/main/java/com/imooc/miaoshaproject/service/impl/StockLogService.java
@@ -0,0 +1,52 @@
+package com.imooc.miaoshaproject.service.impl;
+
+import com.imooc.miaoshaproject.dao.StockLogDOMapper;
+import com.imooc.miaoshaproject.dataobject.StockLogDO;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.stereotype.Service;
+import org.springframework.transaction.annotation.Transactional;
+
+/** Claims requests in the primary database and closes pending logs after the local order transaction has exited. */
+@Service
+public class StockLogService {
+    private static final Logger LOGGER = LoggerFactory.getLogger(StockLogService.class);
+    private final StockLogDOMapper mapper;
+    private final StockReservation reservations;
+
+    public StockLogService(StockLogDOMapper mapper, StockReservation reservations) {
+        this.mapper = mapper;
+        this.reservations = reservations;
+    }
+
+    // Returning through the proxy confirms the claim was committed before any half message is sent.
+    @Transactional
+    public void claim(StockLogDO log) {
+        log.setRecoveryEligible(reservations.supports(log.getItemId(), log.getAmount()));
+        if (mapper.claimRequest(log) != 1) {
+            throw new IllegalStateException("Stock log claim affected an unexpected number of rows");
+        }
+    }
+
+    public StockLogDO find(int userId, String requestId) {
+        return mapper.selectByRequest(userId, requestId);
+    }
+
+    public StockLogDO read(String stockLogId) {
+        return mapper.selectByPrimaryKey(stockLogId);
+    }
+
+    public StockLogDO closeAndRead(String stockLogId) {
+        try {
+            if (mapper.closePending(stockLogId) == 1) {
+                StockLogDO closed = new StockLogDO();
+                closed.setStockLogId(stockLogId);
+                closed.setStatus(StockLogDO.FAILED);
+                return closed;
+            }
+        } catch (RuntimeException e) {
+            LOGGER.warn("Stock log close result uncertain, stockLogId={}", stockLogId, e);
+        }
+        return read(stockLogId);
+    }
+}
````

</details>

## src/main/java/com/imooc/miaoshaproject/dataobject/StockLogDO.java

[修改](../../src/main/java/com/imooc/miaoshaproject/dataobject/StockLogDO.java)。增加请求、订单关联、时间和库存恢复资格字段。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/dataobject/StockLogDO.java
+++ b/src/main/java/com/imooc/miaoshaproject/dataobject/StockLogDO.java
@@ -1,6 +1,13 @@
 package com.imooc.miaoshaproject.dataobject;
 
+import java.sql.Timestamp;
+
+/** Persisted local-order verdict used by the producer, independent of inventory consumption. */
 public class StockLogDO {
+    public static final int PENDING = 1;
+    public static final int COMMITTED = 2;
+    public static final int FAILED = 3;
+
     /**
      *
      * This field was generated by MyBatis Generator.
@@ -9,6 +16,29 @@
      * @mbg.generated Mon Feb 25 23:42:11 CST 2019
      */
     private String stockLogId;
+    private Integer userId;
+    private String requestId;
+    private Integer promoId;
+    private String orderId;
+    private Timestamp createdAt;
+    private Timestamp committedAt;
+    private boolean recoveryEligible;
+
+    public Timestamp getCommittedAt() { return committedAt; }
+    public void setCommittedAt(Timestamp committedAt) { this.committedAt = committedAt; }
+    public boolean isRecoveryEligible() { return recoveryEligible; }
+    public void setRecoveryEligible(boolean recoveryEligible) { this.recoveryEligible = recoveryEligible; }
+
+    public Integer getUserId() { return userId; }
+    public void setUserId(Integer userId) { this.userId = userId; }
+    public String getRequestId() { return requestId; }
+    public void setRequestId(String requestId) { this.requestId = requestId; }
+    public Integer getPromoId() { return promoId; }
+    public void setPromoId(Integer promoId) { this.promoId = promoId; }
+    public String getOrderId() { return orderId; }
+    public void setOrderId(String orderId) { this.orderId = orderId; }
+    public Timestamp getCreatedAt() { return createdAt; }
+    public void setCreatedAt(Timestamp createdAt) { this.createdAt = createdAt; }
 
     /**
      *
````

</details>

## src/main/java/com/imooc/miaoshaproject/dao/StockLogDOMapper.java

[修改](../../src/main/java/com/imooc/miaoshaproject/dao/StockLogDOMapper.java)。增加请求唯一认领、两条条件状态更新和对账批次查询。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/dao/StockLogDOMapper.java
+++ b/src/main/java/com/imooc/miaoshaproject/dao/StockLogDOMapper.java
@@ -1,8 +1,38 @@
 package com.imooc.miaoshaproject.dao;
 
 import com.imooc.miaoshaproject.dataobject.StockLogDO;
+import org.apache.ibatis.annotations.Param;
 
+import java.sql.Timestamp;
+import java.util.List;
+
+/** Reads and conditionally transitions the durable stock log for each local order. */
 public interface StockLogDOMapper {
+    int claimRequest(StockLogDO request);
+
+    StockLogDO selectByRequest(@Param("userId") int userId, @Param("requestId") String requestId);
+
+    int commitPending(@Param("stockLogId") String stockLogId, @Param("orderId") String orderId);
+
+    int closePending(String stockLogId);
+
+    Timestamp databaseTime();
+
+    Timestamp cutoff(@Param("now") Timestamp now, @Param("waitSeconds") int waitSeconds);
+
+    List<StockLogDO> expiring(@Param("upper") Timestamp upper, @Param("after") Timestamp after,
+                              @Param("afterId") String afterId, @Param("batchSize") int batchSize);
+
+    int closeExpired(@Param("id") String id, @Param("cutoff") Timestamp cutoff);
+
+    List<StockLogDO> unreleased(@Param("upper") Timestamp upper, @Param("after") Timestamp after,
+                                @Param("afterId") String afterId, @Param("batchSize") int batchSize);
+
+    int markReleased(String stockLogId);
+
+    List<StockLogDO> unsynced(@Param("upper") Timestamp upper, @Param("after") Timestamp after,
+                              @Param("afterId") String afterId, @Param("batchSize") int batchSize);
+
     /**
      * This method was generated by MyBatis Generator.
      * This method corresponds to the database table stock_log
````

</details>

## src/main/resources/mapping/StockLogDOMapper.xml

[修改](../../src/main/resources/mapping/StockLogDOMapper.xml)。实现按请求查询、MySQL 时间计算、状态条件更新和按时间及 ID 翻页。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/resources/mapping/StockLogDOMapper.xml
+++ b/src/main/resources/mapping/StockLogDOMapper.xml
@@ -1,5 +1,6 @@
 <?xml version="1.0" encoding="UTF-8"?>
 <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
+<!-- The conditional transitions arbitrate the local order result. -->
 <mapper namespace="com.imooc.miaoshaproject.dao.StockLogDOMapper">
   <resultMap id="BaseResultMap" type="com.imooc.miaoshaproject.dataobject.StockLogDO">
     <!--
@@ -11,6 +12,15 @@
     <result column="item_id" jdbcType="INTEGER" property="itemId" />
     <result column="amount" jdbcType="INTEGER" property="amount" />
     <result column="status" jdbcType="INTEGER" property="status" />
+  </resultMap>
+  <resultMap id="RequestResultMap" type="com.imooc.miaoshaproject.dataobject.StockLogDO" extends="BaseResultMap">
+    <result column="user_id" property="userId" />
+    <result column="request_id" property="requestId" />
+    <result column="promo_id" property="promoId" />
+    <result column="order_id" property="orderId" />
+    <result column="created_at" property="createdAt" />
+    <result column="committed_at" property="committedAt" />
+    <result column="recovery_eligible" property="recoveryEligible" />
   </resultMap>
   <sql id="Base_Column_List">
     <!--
@@ -119,4 +129,62 @@
       status = #{status,jdbcType=INTEGER}
     where stock_log_id = #{stockLogId,jdbcType=VARCHAR}
   </update>
+  <insert id="claimRequest">
+    insert into stock_log (stock_log_id, item_id, amount, status, user_id, request_id, promo_id, created_at, recovery_eligible)
+    values (#{stockLogId}, #{itemId}, #{amount}, 1, #{userId}, #{requestId}, #{promoId,jdbcType=INTEGER}, NOW(3), #{recoveryEligible})
+  </insert>
+  <select id="selectByRequest" resultMap="RequestResultMap">
+    select <include refid="Base_Column_List" />, <include refid="Recovery_Column_List" />
+    from stock_log where user_id = #{userId} and request_id = #{requestId}
+  </select>
+  <update id="commitPending">
+    update stock_log set status = 2, order_id = #{orderId},
+      committed_at = if(recovery_eligible = 1, NOW(3), NULL)
+    where stock_log_id = #{stockLogId} and status = 1
+  </update>
+  <update id="closePending">
+    update stock_log set status = 3 where stock_log_id = #{stockLogId} and status = 1
+  </update>
+  <sql id="Recovery_Column_List">
+    user_id, request_id, promo_id, order_id, created_at, committed_at, recovery_eligible
+  </sql>
+  <select id="databaseTime" resultType="java.sql.Timestamp">select NOW(3)</select>
+  <select id="cutoff" resultType="java.sql.Timestamp">
+    select TIMESTAMPADD(SECOND, -#{waitSeconds}, #{now})
+  </select>
+  <select id="expiring" resultMap="RequestResultMap">
+    select <include refid="Base_Column_List" />, <include refid="Recovery_Column_List" />
+    from stock_log where status = 1 and created_at &lt;= #{upper}
+      and user_id is not null and request_id is not null
+    <if test="after != null">
+      and (created_at &gt; #{after} or (created_at = #{after} and stock_log_id &gt; #{afterId}))
+    </if>
+    order by created_at, stock_log_id limit #{batchSize}
+  </select>
+  <update id="closeExpired">
+    update stock_log set status = 3
+    where stock_log_id = #{id} and status = 1 and created_at &lt;= #{cutoff}
+      and user_id is not null and request_id is not null
+  </update>
+  <select id="unreleased" resultMap="RequestResultMap">
+    select <include refid="Base_Column_List" />, <include refid="Recovery_Column_List" />
+    from stock_log where status = 3 and recovery_eligible = 1 and released_at is null and created_at &lt;= #{upper}
+    <if test="after != null">
+      and (created_at &gt; #{after} or (created_at = #{after} and stock_log_id &gt; #{afterId}))
+    </if>
+    order by created_at, stock_log_id limit #{batchSize}
+  </select>
+  <update id="markReleased">
+    update stock_log set released_at = NOW(3)
+    where stock_log_id = #{stockLogId} and status = 3 and recovery_eligible = 1 and released_at is null
+  </update>
+  <select id="unsynced" resultMap="RequestResultMap">
+    select s.stock_log_id, s.item_id, s.amount, s.status, <include refid="Recovery_Column_List" />
+    from stock_log s where s.status = 2 and s.recovery_eligible = 1 and s.committed_at &lt;= #{upper}
+      and not exists (select 1 from stock_consume_log c where c.stock_log_id = s.stock_log_id)
+    <if test="after != null">
+      and (s.committed_at &gt; #{after} or (s.committed_at = #{after} and s.stock_log_id &gt; #{afterId}))
+    </if>
+    order by s.committed_at, s.stock_log_id limit #{batchSize}
+  </select>
 </mapper>
\ No newline at end of file
````

</details>

## sql/upgrade-002-order-request-id.sql

[新增](../../sql/upgrade-002-order-request-id.sql)。给旧表新增可空请求字段和 `(user_id, request_id)` 唯一键。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/sql/upgrade-002-order-request-id.sql
@@ -0,0 +1,9 @@
+-- MySQL 5.7. Apply after upgrade-001, once, before starting the request-ID version.
+-- Existing historical rows keep NULL in all five columns. The application supplies IDs at claim time.
+ALTER TABLE `stock_log`
+  ADD COLUMN `user_id` INT NULL,
+  ADD COLUMN `request_id` CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
+  ADD COLUMN `promo_id` INT NULL,
+  ADD COLUMN `order_id` VARCHAR(32) NULL,
+  ADD COLUMN `created_at` DATETIME(3) NULL,
+  ADD UNIQUE KEY `uk_stock_log_user_request` (`user_id`, `request_id`);
````

</details>

## sql/upgrade-003-stock-recovery.sql

[新增](../../sql/upgrade-003-stock-recovery.sql)。增加恢复资格、时间凭证和分批扫描索引，旧行自动库存调整保持关闭。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/sql/upgrade-003-stock-recovery.sql
@@ -0,0 +1,9 @@
+-- MySQL 5.7. Apply after upgrade-002, once, before starting the stock recovery version.
+-- Existing rows may be closed if they have a request timestamp. They are ineligible for automatic stock changes.
+ALTER TABLE `stock_log`
+  ADD COLUMN `recovery_eligible` TINYINT(1) NOT NULL DEFAULT 0,
+  ADD COLUMN `committed_at` DATETIME(3) NULL,
+  ADD COLUMN `released_at` DATETIME(3) NULL,
+  ADD KEY `idx_stock_log_close` (`status`, `created_at`, `stock_log_id`),
+  ADD KEY `idx_stock_log_release` (`status`, `recovery_eligible`, `released_at`, `created_at`, `stock_log_id`),
+  ADD KEY `idx_stock_log_consume` (`status`, `recovery_eligible`, `committed_at`, `stock_log_id`);
````

</details>

## src/main/java/com/imooc/miaoshaproject/service/impl/StockReservation.java

[新增](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockReservation.java)。用 Spring Redis 脚本调用预留、释放、预热和令牌准入。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/src/main/java/com/imooc/miaoshaproject/service/impl/StockReservation.java
@@ -0,0 +1,90 @@
+package com.imooc.miaoshaproject.service.impl;
+
+import com.imooc.miaoshaproject.error.BusinessException;
+import com.imooc.miaoshaproject.error.EmBusinessError;
+import org.springframework.beans.factory.annotation.Value;
+import org.springframework.core.io.ClassPathResource;
+import org.springframework.data.redis.core.StringRedisTemplate;
+import org.springframework.data.redis.core.script.DefaultRedisScript;
+import org.springframework.stereotype.Service;
+
+import java.util.Arrays;
+import java.util.List;
+
+/** Executes atomic preheat, admission and recoverable stock operations against the standalone Redis instance. */
+@Service
+public class StockReservation {
+    private final StringRedisTemplate redis;
+    private final boolean enabled;
+    private final DefaultRedisScript<Long> reservation = script("stock-reservation.lua");
+    private final DefaultRedisScript<Long> publish = script("stock-publish.lua");
+    private final DefaultRedisScript<Long> token = script("stock-token.lua");
+
+    public enum Warmup { INITIALIZED, EXISTING, REVIEW }
+
+    public StockReservation(StringRedisTemplate redis, @Value("${miaosha.stock-mode:lua}") String stockMode,
+                            @Value("${miaosha.mq-async-sync:true}") boolean async) {
+        this.redis = redis;
+        this.enabled = "lua".equals(stockMode) && async;
+    }
+
+    public boolean supports(int itemId, int amount) {
+        return enabled && itemId > 0 && amount >= 1 && amount <= 99;
+    }
+
+    public Warmup publish(int itemId, int promoId, int initialStock) {
+        Long result = redis.execute(publish, promoKeys(itemId, promoId), String.valueOf(promoId), String.valueOf(initialStock));
+        if (Long.valueOf(1).equals(result)) return Warmup.INITIALIZED;
+        if (Long.valueOf(0).equals(result)) return Warmup.EXISTING;
+        return Warmup.REVIEW;
+    }
+
+    public boolean takeTokenSlot(int itemId, int promoId) {
+        return Long.valueOf(1).equals(redis.execute(token, promoKeys(itemId, promoId), String.valueOf(promoId)));
+    }
+
+    public void reserve(String stockLogId, int itemId, int amount, Integer promoId) throws BusinessException {
+        Long result = apply("reserve", stockLogId, itemId, amount, promoId);
+        if (Long.valueOf(1).equals(result)) return;
+        if (Long.valueOf(0).equals(result)) throw new BusinessException(EmBusinessError.STOCK_NOT_ENOUGH);
+        if (Long.valueOf(-1).equals(result)) throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单请求已关闭");
+        throw new IllegalStateException("Stock baseline needs review, code=" + result);
+    }
+
+    public void release(String stockLogId, int itemId, int amount, Integer promoId) {
+        requireProof("release", stockLogId, itemId, amount, promoId);
+    }
+
+    public void verifyReservation(String stockLogId, int itemId, int amount, Integer promoId) {
+        requireProof("check", stockLogId, itemId, amount, promoId);
+    }
+
+    private void requireProof(String operation, String stockLogId, int itemId, int amount, Integer promoId) {
+        Long result = apply(operation, stockLogId, itemId, amount, promoId);
+        if (!Long.valueOf(1).equals(result)) {
+            throw new IllegalStateException("Stock baseline or reservation needs review, code=" + result);
+        }
+    }
+
+    private Long apply(String operation, String stockLogId, int itemId, int amount, Integer promoId) {
+        List<String> keys = stockKeys(itemId, "promo_stock_reservation_" + stockLogId);
+        return redis.execute(reservation, keys, operation, String.valueOf(itemId), String.valueOf(amount),
+                promoId == null ? "" : promoId.toString());
+    }
+
+    private List<String> promoKeys(int itemId, int promoId) {
+        return stockKeys(itemId, "promo_door_count_" + promoId);
+    }
+
+    private List<String> stockKeys(int itemId, String operationKey) {
+        return Arrays.asList("promo_item_stock_" + itemId, "promo_item_stock_invalid_" + itemId,
+                "promo_item_stock_baseline_" + itemId, operationKey, "promo_item_stock_review_" + itemId);
+    }
+
+    private static DefaultRedisScript<Long> script(String filename) {
+        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
+        script.setLocation(new ClassPathResource("redis/" + filename));
+        script.setResultType(Long.class);
+        return script;
+    }
+}
````

</details>

## src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryService.java

[新增](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryService.java)。按持久状态关闭超时请求、按 Redis 凭证释放，并复用消费事务补扣。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryService.java
@@ -0,0 +1,103 @@
+package com.imooc.miaoshaproject.service.impl;
+
+import com.imooc.miaoshaproject.dao.OrderDOMapper;
+import com.imooc.miaoshaproject.dao.StockLogDOMapper;
+import com.imooc.miaoshaproject.dataobject.OrderDO;
+import com.imooc.miaoshaproject.dataobject.StockLogDO;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.stereotype.Service;
+
+import java.sql.Timestamp;
+import java.util.List;
+import java.util.Objects;
+import java.util.function.Consumer;
+import java.util.function.Function;
+
+/** Closes stale requests and reconciles eligible logs using independent per-row database/Redis operations. */
+@Service
+public class StockRecoveryService {
+    private static final Logger LOGGER = LoggerFactory.getLogger(StockRecoveryService.class);
+    private static final int BATCH_SIZE = 100;
+    private final StockLogDOMapper logs;
+    private final OrderDOMapper orders;
+    private final StockReservation reservations;
+    private final StockConsumeService consumer;
+
+    public StockRecoveryService(StockLogDOMapper logs, OrderDOMapper orders, StockReservation reservations,
+                                StockConsumeService consumer) {
+        this.logs = logs;
+        this.orders = orders;
+        this.reservations = reservations;
+        this.consumer = consumer;
+    }
+
+    public void runOnce(int closeAfterSeconds, int syncAfterSeconds) {
+        Timestamp upper = logs.databaseTime();
+        Timestamp closeCutoff = logs.cutoff(upper, closeAfterSeconds);
+        scan("close", closeCutoff, logs::expiring, StockLogDO::getCreatedAt, row -> close(row, closeCutoff));
+        scan("release", upper, logs::unreleased, StockLogDO::getCreatedAt,
+                row -> release(row.getStockLogId(), row.getItemId(), row.getAmount(), row.getPromoId()));
+        Timestamp syncCutoff = logs.cutoff(upper, syncAfterSeconds);
+        scan("consume", syncCutoff, logs::unsynced, StockLogDO::getCommittedAt, this::reconcileConsumption);
+    }
+
+    private void close(StockLogDO row, Timestamp cutoff) {
+        String id = row.getStockLogId();
+        boolean closed;
+        try {
+            closed = logs.closeExpired(id, cutoff) == 1;
+        } catch (RuntimeException e) {
+            // A lost commit response does not authorize release without a durable terminal decision.
+            StockLogDO latest = logs.selectByPrimaryKey(id);
+            if (latest == null || !Integer.valueOf(StockLogDO.FAILED).equals(latest.getStatus())) {
+                throw e;
+            }
+            closed = true;
+        }
+        if (closed) {
+            LOGGER.info("Expired order closed, stockLogId={}, automaticStockRecovery={}", id, row.isRecoveryEligible());
+        }
+    }
+
+    public void release(String stockLogId, int itemId, int amount, Integer promoId) {
+        reservations.release(stockLogId, itemId, amount, promoId);
+        logs.markReleased(stockLogId);
+    }
+
+    private void reconcileConsumption(StockLogDO row) {
+        OrderDO order = row.getOrderId() == null ? null : orders.selectByPrimaryKey(row.getOrderId());
+        if (order == null || !Objects.equals(order.getUserId(), row.getUserId())
+                || !Objects.equals(order.getItemId(), row.getItemId())
+                || !Objects.equals(order.getAmount(), row.getAmount())
+                || !Objects.equals(order.getPromoId(), row.getPromoId() == null ? Integer.valueOf(0) : row.getPromoId())) {
+            throw new IllegalStateException("Order and stock log do not match");
+        }
+        reservations.verifyReservation(row.getStockLogId(), row.getItemId(), row.getAmount(), row.getPromoId());
+        consumer.consumeOnce(row.getStockLogId(), row.getItemId(), row.getAmount());
+        LOGGER.info("Stock consumption reconciled, stockLogId={}", row.getStockLogId());
+    }
+
+    private void scan(String step, Timestamp upper, Batch query, Function<StockLogDO, Timestamp> time,
+                      Consumer<StockLogDO> action) {
+        Timestamp after = null;
+        String afterId = null;
+        while (true) {
+            List<StockLogDO> rows = query.select(upper, after, afterId, BATCH_SIZE);
+            for (StockLogDO row : rows) {
+                after = time.apply(row);
+                afterId = row.getStockLogId();
+                try {
+                    action.accept(row);
+                } catch (RuntimeException e) {
+                    LOGGER.warn("Stock recovery review, step={}, stockLogId={}, itemId={}", step, afterId, row.getItemId(), e);
+                }
+            }
+            if (rows.size() < BATCH_SIZE) return;
+        }
+    }
+
+    private interface Batch {
+        List<StockLogDO> select(Timestamp upper, Timestamp after, String afterId, int limit);
+    }
+}
````

</details>

## src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryJob.java

[新增](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryJob.java)。按配置启用定时恢复，并验证超时参数。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryJob.java
@@ -0,0 +1,33 @@
+package com.imooc.miaoshaproject.service.impl;
+
+import org.springframework.beans.factory.annotation.Value;
+import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
+import org.springframework.scheduling.annotation.EnableScheduling;
+import org.springframework.scheduling.annotation.Scheduled;
+import org.springframework.stereotype.Component;
+
+/** Enables periodic order close and stock recovery only after the operator verifies the stock baseline. */
+@Component
+@EnableScheduling
+@ConditionalOnProperty(name = "miaosha.stock-recovery.enabled", havingValue = "true")
+public class StockRecoveryJob {
+    private final StockRecoveryService recovery;
+    private final int closeAfterSeconds;
+    private final int syncAfterSeconds;
+
+    public StockRecoveryJob(StockRecoveryService recovery,
+                            @Value("${miaosha.stock-recovery.close-after-seconds}") int closeAfterSeconds,
+                            @Value("${miaosha.stock-recovery.sync-after-seconds}") int syncAfterSeconds) {
+        if (closeAfterSeconds <= 0 || syncAfterSeconds <= 0) {
+            throw new IllegalArgumentException("Stock recovery timeouts must be positive");
+        }
+        this.recovery = recovery;
+        this.closeAfterSeconds = closeAfterSeconds;
+        this.syncAfterSeconds = syncAfterSeconds;
+    }
+
+    @Scheduled(fixedDelayString = "${miaosha.stock-recovery.interval-ms}")
+    public void recover() {
+        recovery.runOnce(closeAfterSeconds, syncAfterSeconds);
+    }
+}
````

</details>

## src/main/resources/application.yml

[修改](../../src/main/resources/application.yml)。新增默认关闭的恢复开关、关单时限、补扣等待时间和扫描间隔。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/resources/application.yml
+++ b/src/main/resources/application.yml
@@ -54,4 +54,10 @@
   mq-async-sync: true
 
   # 验证码: true | false
-  verify-code: false
\ No newline at end of file
+  verify-code: false
+  # Verify the Redis stock baseline and finish older in-flight orders before enabling periodic recovery.
+  stock-recovery:
+    enabled: false
+    close-after-seconds: 120
+    sync-after-seconds: 120
+    interval-ms: 10000
````

</details>

## src/main/resources/redis/stock-reservation.lua

[新增](../../src/main/resources/redis/stock-reservation.lua)。用库存及凭证的原子写入实现预留、释放和关闭。发现不可信数据时记录核查原因。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/src/main/resources/redis/stock-reservation.lua
@@ -0,0 +1,80 @@
+-- Standalone Redis. KEYS: stock, sold-out flag, warmup marker, reservation, review marker.
+-- ARGV: operation (reserve/release/check), item ID, amount, expected promo ID (empty for a regular order).
+local function read(key)
+    local value = redis.pcall('GET', key)
+    if type(value) == 'table' then return nil end
+    return value
+end
+
+local function review(reason)
+    redis.call('SET', KEYS[5], reason)
+    return -3
+end
+
+local function stockFlag(stock)
+    if stock == 0 then
+        redis.call('SET', KEYS[2], 'true')
+    else
+        redis.call('DEL', KEYS[2])
+    end
+end
+
+local operation = ARGV[1]
+local item = ARGV[2]
+local amount = tonumber(ARGV[3])
+if not item:match('^[1-9]%d*$') or not amount or amount < 1 or amount > 99 or amount % 1 ~= 0
+        or (operation ~= 'reserve' and operation ~= 'release' and operation ~= 'check') then
+    return -3
+end
+if redis.call('EXISTS', KEYS[5]) == 1 then return -3 end
+
+local receipt = read(KEYS[4])
+local savedStock = read(KEYS[1])
+local promo = read(KEYS[3])
+local flag = read(KEYS[2])
+if not promo or not savedStock then
+    if promo == false and savedStock == false and receipt == false and flag == false and operation ~= 'check' then
+        return -2
+    end
+    return review('incomplete stock baseline')
+end
+if not promo:match('^[1-9]%d*$') then return review('invalid warmup marker') end
+if ARGV[4] ~= '' and promo ~= ARGV[4] then return -2 end
+local door = read('promo_door_count_' .. promo)
+local stock = tonumber(savedStock)
+if flag == nil or not door or not door:match('^%d+$') or not savedStock:match('^%d+$')
+        or tonumber(door) > 10737418235 or not stock or stock > 2147483647 then
+    return review('invalid stock baseline')
+end
+
+local payload = item .. ':' .. tostring(amount)
+local reserved = 'R:' .. payload
+local closed = 'C:' .. payload
+if receipt ~= false and receipt ~= reserved and receipt ~= closed then
+    return review('invalid reservation receipt')
+end
+if operation == 'check' then
+    if receipt ~= reserved then return review('committed order has no matching reservation') end
+    return 1
+end
+if operation == 'reserve' then
+    if receipt == closed then return -1 end
+    if receipt == reserved then
+        stockFlag(stock)
+        return 1
+    end
+    if stock < amount then return 0 end
+    stock = stock - amount
+    redis.call('MSET', KEYS[1], stock, KEYS[4], reserved)
+else
+    if receipt == reserved then
+        stock = stock + amount
+        if stock > 2147483647 then return review('restored stock exceeds INT range') end
+        redis.call('MSET', KEYS[1], stock, KEYS[4], closed)
+    elseif receipt == false then
+        -- Fence a request which was closed before its Redis command could arrive.
+        redis.call('SET', KEYS[4], closed)
+    end
+end
+stockFlag(stock)
+return 1
````

</details>

## src/main/resources/redis/stock-publish.lua

[新增](../../src/main/resources/redis/stock-publish.lua)。只初始化完整缺失的基线及大闸。重复预热保持已有库存。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/src/main/resources/redis/stock-publish.lua
@@ -0,0 +1,22 @@
+-- KEYS: stock, sold-out flag, warmup marker, door, review marker. ARGV: promo ID, initial stock.
+local promo = ARGV[1]
+local initial = tonumber(ARGV[2])
+if not promo:match('^[1-9]%d*$') or not initial or initial < 0 or initial % 1 ~= 0
+        or initial > 2147483647 or redis.call('EXISTS', KEYS[5]) == 1 then
+    return -1
+end
+local stock = redis.call('TYPE', KEYS[1]).ok
+local flag = redis.call('TYPE', KEYS[2]).ok
+local marker = redis.call('TYPE', KEYS[3]).ok
+local door = redis.call('TYPE', KEYS[4]).ok
+if stock == 'string' and marker == 'string' and door == 'string' and (flag == 'none' or flag == 'string')
+        and redis.call('GET', KEYS[3]) == promo and redis.call('GET', KEYS[1]):match('^%d+$')
+        and tonumber(redis.call('GET', KEYS[1])) <= 2147483647
+        and redis.call('GET', KEYS[4]):match('^%d+$') and tonumber(redis.call('GET', KEYS[4])) <= 10737418235 then
+    return 0
+end
+if stock ~= 'none' or flag ~= 'none' or marker ~= 'none' or door ~= 'none' then return -1 end
+-- No earlier warmup. The first writer installs the baseline and door together.
+redis.call('MSET', KEYS[1], initial, KEYS[3], promo, KEYS[4], initial * 5)
+if initial == 0 then redis.call('SET', KEYS[2], 'true') end
+return 1
````

</details>

## src/main/resources/redis/stock-token.lua

[新增](../../src/main/resources/redis/stock-token.lua)。按预热凭证和正库存验证令牌准入，原子扣减大闸。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/src/main/resources/redis/stock-token.lua
@@ -0,0 +1,14 @@
+-- KEYS: stock, sold-out flag, warmup marker, door, review marker. ARGV: promo ID.
+if redis.call('EXISTS', KEYS[5]) == 1 or redis.call('EXISTS', KEYS[2]) == 1
+        or redis.call('TYPE', KEYS[1]).ok ~= 'string' or redis.call('TYPE', KEYS[3]).ok ~= 'string'
+        or redis.call('TYPE', KEYS[4]).ok ~= 'string' then
+    return 0
+end
+local stock = redis.call('GET', KEYS[1])
+local door = redis.call('GET', KEYS[4])
+if redis.call('GET', KEYS[3]) ~= ARGV[1] or not stock:match('^[1-9]%d*$')
+        or not door:match('^[1-9]%d*$') or tonumber(door) > 10737418235 then
+    return 0
+end
+redis.call('DECR', KEYS[4])
+return 1
````

</details>

## src/main/java/com/imooc/miaoshaproject/service/PromoService.java

[修改](../../src/main/java/com/imooc/miaoshaproject/service/PromoService.java)。定义活动预热结果。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/service/PromoService.java
+++ b/src/main/java/com/imooc/miaoshaproject/service/PromoService.java
@@ -1,10 +1,10 @@
 package com.imooc.miaoshaproject.service;
 
+import com.imooc.miaoshaproject.error.BusinessException;
+import com.imooc.miaoshaproject.service.impl.StockReservation.Warmup;
 import com.imooc.miaoshaproject.service.model.PromoModel;
 
-/**
- * Created by hzllb on 2018/11/18.
- */
+/** Promo lookup, admission and first-time inventory warmup entry points. */
 public interface PromoService {
     // 新增这个方法（在 interface 中添加）
     String generateSecondKillToken(Integer promoId, Integer itemId, Integer userId);
@@ -13,5 +13,5 @@
     PromoModel getPromoByItemId(Integer itemId);
 
     // 活动发布，实现活动发布后将活动库存load进redis，进行预热
-    void publishPromo(Integer promoId);
+    Warmup publishPromo(Integer promoId) throws BusinessException;
 }
````

</details>

## src/main/java/com/imooc/miaoshaproject/service/impl/PromoServiceImpl.java

[修改](../../src/main/java/com/imooc/miaoshaproject/service/impl/PromoServiceImpl.java)。首次预热直读 MySQL 库存，活动校验与大闸操作使用新脚本。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/service/impl/PromoServiceImpl.java
+++ b/src/main/java/com/imooc/miaoshaproject/service/impl/PromoServiceImpl.java
@@ -1,7 +1,12 @@
 package com.imooc.miaoshaproject.service.impl;
 
+import com.imooc.miaoshaproject.dao.ItemStockDOMapper;
 import com.imooc.miaoshaproject.dao.PromoDOMapper;
+import com.imooc.miaoshaproject.dataobject.ItemStockDO;
 import com.imooc.miaoshaproject.dataobject.PromoDO;
+import com.imooc.miaoshaproject.error.BusinessException;
+import com.imooc.miaoshaproject.error.EmBusinessError;
+import com.imooc.miaoshaproject.service.impl.StockReservation.Warmup;
 import com.imooc.miaoshaproject.service.ItemService;
 import com.imooc.miaoshaproject.service.PromoService;
 import com.imooc.miaoshaproject.service.UserService;
@@ -18,14 +23,18 @@
 import java.util.UUID;
 import java.util.concurrent.TimeUnit;
 
-/**
- * Created by hzllb on 2018/11/18.
- */
+/** Validates promo eligibility and delegates atomic warmup and admission to Redis. */
 @Service
 public class PromoServiceImpl implements PromoService {
 
     @Autowired
     private PromoDOMapper promoDOMapper;
+
+    @Autowired
+    private ItemStockDOMapper itemStockMapper;
+
+    @Autowired
+    private StockReservation reservations;
 
     @Autowired
     private ItemService itemService;
@@ -47,7 +56,7 @@
         // 第2步：校验活动是否存在
         PromoDO promoDO = promoDOMapper.selectByPrimaryKey(promoId);
         PromoModel promoModel = convertFromDataObject(promoDO);
-        if (promoModel == null) {
+        if (promoModel == null || !itemId.equals(promoModel.getItemId())) {
             return null;
         }
 
@@ -74,13 +83,11 @@
             return null;
         }
 
-        // 第5步：秒杀大闸计数 -1（详见"秒杀大闸"章节）
-        long result = redisTemplate.opsForValue().increment("promo_door_count_" + promoId, -1);
-        if (result < 0) {
+        if (!reservations.takeTokenSlot(itemId, promoId)) {
             return null;
         }
 
-        // 第6步：生成 token 并存入 Redis（5分钟有效期）
+        // 第6步：生成 token 并存入 Redis（30 分钟有效期）
         String token = UUID.randomUUID().toString().replace("-", "");
         redisTemplate.opsForValue().set(
                 "promo_token_" + promoId + "_userid_" + userId + "_itemid_" + itemId, token);
@@ -113,22 +120,16 @@
     }
 
     @Override
-    public void publishPromo(Integer promoId) {
-        PromoDO promoDO = promoDOMapper.selectByPrimaryKey(promoId);
-        if(promoDO.getItemId() == null || promoDO.getItemId().intValue() == 0){
-            return;
+    public Warmup publishPromo(Integer promoId) throws BusinessException {
+        PromoDO promo = promoDOMapper.selectByPrimaryKey(promoId);
+        if (promo == null || promo.getItemId() == null || promo.getItemId() <= 0) {
+            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "活动不存在或未绑定商品");
         }
-
-        ItemModel itemModel = itemService.getItemById(promoDO.getItemId());
-
-        // 库存预热到redis缓存
-        redisTemplate.opsForValue().set("promo_item_stock_" + itemModel.getId(), itemModel.getStock());
-
-        // 清除上一轮的售罄标记
-        redisTemplate.delete("promo_item_stock_invalid_" + itemModel.getId());
-
-        // 初始化秒杀大闸
-        redisTemplate.opsForValue().set("promo_door_count_" + promoId, itemModel.getStock().intValue() * 5);
+        ItemStockDO stock = itemStockMapper.selectByItemId(promo.getItemId());
+        if (stock == null || stock.getStock() == null) {
+            return Warmup.REVIEW;
+        }
+        return reservations.publish(promo.getItemId(), promoId, stock.getStock());
     }
 
     private PromoModel convertFromDataObject(PromoDO promoDO){
````

</details>

## src/main/java/com/imooc/miaoshaproject/controller/ItemController.java

[修改](../../src/main/java/com/imooc/miaoshaproject/controller/ItemController.java)。发布接口返回初始化、沿用原值或待核查状态。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/controller/ItemController.java
+++ b/src/main/java/com/imooc/miaoshaproject/controller/ItemController.java
@@ -6,6 +6,7 @@
 import com.imooc.miaoshaproject.service.CacheService;
 import com.imooc.miaoshaproject.service.ItemService;
 import com.imooc.miaoshaproject.service.PromoService;
+import com.imooc.miaoshaproject.service.impl.StockReservation.Warmup;
 import com.imooc.miaoshaproject.service.model.ItemModel;
 import org.joda.time.format.DateTimeFormat;
 import org.springframework.beans.BeanUtils;
@@ -16,14 +17,13 @@
 import org.springframework.web.bind.annotation.*;
 import javax.servlet.http.HttpServletRequest;
 
+import java.util.Collections;
 import java.math.BigDecimal;
 import java.util.List;
 import java.util.concurrent.TimeUnit;
 import java.util.stream.Collectors;
 
-/**
- * Created by hzllb on 2018/11/18.
- */
+/** Exposes item catalogue and the guarded promo warmup endpoint. */
 @Controller("/item")
 @RequestMapping("/item")
 @CrossOrigin(origins = {"*"},allowCredentials = "true")
@@ -48,9 +48,10 @@
 
     @RequestMapping(value = "/publishpromo", method = {RequestMethod.GET})
     @ResponseBody
-    public CommonReturnType publishpromo(@RequestParam(name = "id") Integer id) {
-        promoService.publishPromo(id);
-        return CommonReturnType.create(null);
+    public CommonReturnType publishpromo(@RequestParam(name = "id") Integer id) throws BusinessException {
+        Warmup warmup = promoService.publishPromo(id);
+        return CommonReturnType.create(Collections.singletonMap("warmup", warmup.name()),
+                warmup == Warmup.REVIEW ? "pending" : "success");
     }
 
     //创建商品的controller
````

</details>

## src/main/java/com/imooc/miaoshaproject/controller/UserController.java

[修改](../../src/main/java/com/imooc/miaoshaproject/controller/UserController.java)。登录增加可跨域读取的用户 ID 响应头，供页面持久化原请求。

<details>
<summary>查看差异</summary>

````diff
--- a/src/main/java/com/imooc/miaoshaproject/controller/UserController.java
+++ b/src/main/java/com/imooc/miaoshaproject/controller/UserController.java
@@ -15,6 +15,7 @@
 import sun.misc.BASE64Encoder;
 
 import javax.servlet.http.HttpServletRequest;
+import javax.servlet.http.HttpServletResponse;
 import java.io.UnsupportedEncodingException;
 import java.security.MessageDigest;
 import java.security.NoSuchAlgorithmException;
@@ -22,12 +23,10 @@
 import java.util.UUID;
 import java.util.concurrent.TimeUnit;
 
-/**
- * Created by hzllb on 2018/11/11.
- */
+/** Authenticates browser sessions and exposes the signed-in user ID for local order recovery. */
 @Controller("user")
 @RequestMapping("/user")
-@CrossOrigin(allowCredentials="true", allowedHeaders = "*")
+@CrossOrigin(allowCredentials="true", allowedHeaders = "*", exposedHeaders = "X-Order-User-Id")
 public class UserController  extends BaseController{
 
     @Autowired
@@ -136,7 +135,8 @@
     @RequestMapping(value = "/login",method = {RequestMethod.POST},consumes={CONTENT_TYPE_FORMED})
     @ResponseBody
     public CommonReturnType login(@RequestParam(name="telphone")String telphone,
-                                  @RequestParam(name="password")String password) throws BusinessException, UnsupportedEncodingException, NoSuchAlgorithmException {
+                                  @RequestParam(name="password")String password, HttpServletResponse response)
+            throws BusinessException, UnsupportedEncodingException, NoSuchAlgorithmException {
 
         //入参校验
         if(org.apache.commons.lang3.StringUtils.isEmpty(telphone)||
@@ -158,6 +158,7 @@
         //this.httpServletRequest.getSession().setAttribute("IS_LOGIN",true);
         //this.httpServletRequest.getSession().setAttribute("LOGIN_USER",userModel);
 
+        response.setHeader("X-Order-User-Id", userModel.getId().toString());
         return CommonReturnType.create(uuidToken);
     }
 
````

</details>

## html/login.html

[修改](../../html/login.html)。保存已认证的用户 ID，供重新登录后按原账号查单。

<details>
<summary>查看差异</summary>

````diff
--- a/html/login.html
+++ b/html/login.html
@@ -69,11 +69,12 @@
 					"password":password
 				},
 				xhrFields:{withCredentials:true},
-				success:function(data){
+				success:function(data, status, xhr){
 					if(data.status == "success"){
 						alert("登陆成功");
 						var token = data.data;
 						window.localStorage["token"] = token;
+						window.localStorage["orderUserId"] = xhr.getResponseHeader("X-Order-User-Id");
 						window.location.href="listitem.html";
 					}else{
 						alert("登陆失败，原因为"+data.data.errMsg);
````

</details>

## html/getitem.html

[修改](../../html/getitem.html)。活动和验证码入口使用共享请求处理，并显示原请求结果。

<details>
<summary>查看差异</summary>

````diff
--- a/html/getitem.html
+++ b/html/getitem.html
@@ -6,6 +6,7 @@
 <link href="static/assets/admin/pages/css/login.css" rel="stylesheet" type="text/css"/>
 <script src="static/assets/global/plugins/jquery-1.11.0.min.js" type="text/javascript"></script>
 <script src="./gethost.js" type="text/javascript"></script>
+<script src="./order-request.js" type="text/javascript"></script>
 
 </head>
 
@@ -63,6 +64,7 @@
 				下单
 			</button>	
 		</div>
+		<p id="order-result" role="status"></p>
 
 		<div id="verifyDiv" style="display:none;" class="form-actions">
 			<img src=""/>
@@ -120,6 +122,7 @@
 						reloadDom();
 						setInterval(reloadDom,1000);
 						setHasInit();
+						OrderRequest.check(g_itemVO.id);
 					}else{
 						alert("获取信息失败，原因为"+data.data.errMsg);
 					}
@@ -132,139 +135,12 @@
 
 	jQuery(document).ready(function(){
 		$("#verifyButton").on("click",function(){
-			var token = window.localStorage["token"];
-			$.ajax({
-				type:"POST",
-				contentType:"application/x-www-form-urlencoded",
-				url:"http://"+g_host+"/order/generatetoken?token="+token,
-				data:{
-					"itemId":g_itemVO.id,
-					"promoId":g_itemVO.promoId,
-					"verifyCode":$("#verifyContent").val()
-				},
-				xhrFields:{withCredentials:true},
-				success:function(data){
-					if(data.status == "success"){
-						var promoToken = data.data;
-						$.ajax({
-							type:"POST",
-							contentType:"application/x-www-form-urlencoded",
-							url:"http://"+g_host+"/order/createorder?token="+token,
-							data:{
-								"itemId":g_itemVO.id,
-								"amount":1,
-								"promoId":g_itemVO.promoId,
-								"promoToken":promoToken
-							},
-							xhrFields:{withCredentials:true},
-							success:function(data){
-								if(data.status == "success"){
-									alert("下单成功");
-									window.location.reload();
-								}else{
-									alert("下单失败，原因为"+data.data.errMsg);
-									if(data.data.errCode == 20003){
-										window.location.href="login.html";
-									}
-								}
-							},
-							error:function(data){
-								alert("下单失败，原因为"+data.responseText);
-							}
-						});
-
-
-					}else{
-						alert("获取令牌失败，原因为"+data.data.errMsg);
-								if(data.data.errCode == 20003){
-										window.location.href="login.html";
-									}
-					}
-				},
-				error:function(data){
-					alert("获取令牌失败，原因为"+data.responseText);
-				}
-			});
-
+			OrderRequest.place(g_itemVO, $("#verifyContent").val());
 		});
-		// ========== 压测模式：跳过验证码，直接拿令牌下单 ==========
 		$("#createorder").on("click",function(){
-			var token = window.localStorage["token"];
-			if(token == null){
-				alert("没有登录，不能下单");
-				window.location.href="login.html";
-				return false;
-			}
-			// 直接调 generatetoken，verifyCode 传任意值（后端 verify-code=false 会跳过校验）
-			$.ajax({
-				type:"POST",
-				contentType:"application/x-www-form-urlencoded",
-				url:"http://"+g_host+"/order/generatetoken?token="+token,
-				data:{
-					"itemId":g_itemVO.id,
-					"promoId":g_itemVO.promoId,
-					"verifyCode":"42"
-				},
-				xhrFields:{withCredentials:true},
-				success:function(data){
-					if(data.status == "success"){
-						var promoToken = data.data;
-						$.ajax({
-							type:"POST",
-							contentType:"application/x-www-form-urlencoded",
-							url:"http://"+g_host+"/order/createorder?token="+token,
-							data:{
-								"itemId":g_itemVO.id,
-								"amount":1,
-								"promoId":g_itemVO.promoId,
-								"promoToken":promoToken
-							},
-							xhrFields:{withCredentials:true},
-							success:function(data){
-								if(data.status == "success"){
-									alert("下单成功");
-									window.location.reload();
-								}else{
-									alert("下单失败，原因为"+data.data.errMsg);
-									if(data.data.errCode == 20003){
-										window.location.href="login.html";
-									}
-								}
-							},
-							error:function(data){
-								alert("下单失败，原因为"+data.responseText);
-							}
-						});
-					}else{
-						alert("获取令牌失败，原因为"+data.data.errMsg);
-						if(data.data.errCode == 20003){
-							window.location.href="login.html";
-						}
-					}
-				},
-				error:function(data){
-					alert("获取令牌失败，原因为"+data.responseText);
-				}
-			});
+			OrderRequest.place(g_itemVO, "42");
 		});
-			// ========== 压测模式结束 ==========
-// ========== 原验证码流程（已注释） ==========
-		/*
-		$("#createorder").on("click",function(){
-			var token = window.localStorage["token"];
-			if(token == null){
-				alert("没有登录，不能下单");
-				window.location.href="login.html";
-				return false;
-			}
-			$("#verifyDiv img").attr("src","http://"+g_host+"/order/generateverifycode?token="+token);
-			$("#verifyDiv").show();
-		});
-			*/
-
 		initView();
-
-
 	});
 
 	function reloadDom(){
````

</details>

## html/getitemphantom.html

[修改](../../html/getitemphantom.html)。先加载商品与活动参数，再使用共享请求处理。

<details>
<summary>查看差异</summary>

````diff
--- a/html/getitemphantom.html
+++ b/html/getitemphantom.html
@@ -5,6 +5,7 @@
 <link href="static/assets/admin/pages/css/login.css" rel="stylesheet" type="text/css">
 <script src="static/assets/global/plugins/jquery-1.11.0.min.js" type="text/javascript"></script>
 <script src="./gethost.js" type="text/javascript"></script>
+<script src="./order-request.js" type="text/javascript"></script>
 
 </head>
 
@@ -55,9 +56,10 @@
 				下单
 			</button>	
 		</div>
+		<p id="order-result" role="status"></p>
 	</div>	
 
-	<input type="hidden" id="isInit" value="1">
+	<input type="hidden" id="isInit" value="0">
 
 
 
@@ -103,6 +105,7 @@
 						reloadDom();
 						setInterval(reloadDom,1000);
 						setHasInit();
+						OrderRequest.check(g_itemVO.id);
 					}else{
 						alert("获取信息失败，原因为"+data.data.errMsg);
 					}
@@ -115,44 +118,9 @@
 
 	jQuery(document).ready(function(){
 		$("#createorder").on("click",function(){
-			var token = window.localStorage["token"];
-			if(token == null){
-				alert("没有登录，不能下单");
-				window.location.href="login.html";
-				return false;
-			}
-
-			$.ajax({
-				type:"POST",
-				contentType:"application/x-www-form-urlencoded",
-				url:"http://"+g_host+"/order/createorder?token="+token,
-				data:{
-					"itemId":g_itemVO.id,
-					"amount":1,
-					"promoId":g_itemVO.promoId
-				},
-				xhrFields:{withCredentials:true},
-				success:function(data){
-					if(data.status == "success"){
-						alert("下单成功");
-						window.location.reload();
-					}else{
-						alert("下单失败，原因为"+data.data.errMsg);
-						if(data.data.errCode == 20003){
-							window.location.href="login.html";
-						}
-					}
-				},
-				error:function(data){
-					alert("下单失败，原因为"+data.responseText);
-				}
-			});
-
+			OrderRequest.place(g_itemVO);
 		});
-
 		initView();
-
-
 	});
 
 	function reloadDom(){
````

</details>

## html/order-request.js

[新增](../../html/order-request.js)。首次提交前保存请求号，刷新和重试时先查结果，继续使用原购买参数。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/html/order-request.js
@@ -0,0 +1,102 @@
+/* Shares account-scoped request storage and order/result handling between the two item pages. */
+var OrderRequest = (function () {
+    var busy = false;
+
+    function uuid() {
+        var bytes = window.crypto.getRandomValues(new Uint8Array(16));
+        bytes[6] = (bytes[6] & 15) | 64;
+        bytes[8] = (bytes[8] & 63) | 128;
+        var hex = Array.prototype.map.call(bytes, function (value) {
+            return ("0" + value.toString(16)).slice(-2);
+        }).join("");
+        return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join("-");
+    }
+
+    function show(message) {
+        $("#order-result").text(message);
+    }
+
+    function api(method, path, values) {
+        return $.ajax({type: method, url: "http://" + g_host + "/order/" + path,
+            data: values, timeout: 10000, xhrFields: {withCredentials: true}});
+    }
+
+    function open(item, retry, verifyCode) {
+        if (busy || !item.id) return;
+        var token = localStorage.getItem("token");
+        var account = localStorage.getItem("orderUserId");
+        if (!token || !/^[1-9][0-9]*$/.test(account)) {
+            if (retry) window.location.href = "login.html";
+            return;
+        }
+        var key = "order-request:" + g_host + ":" + account + ":" + item.id;
+        var request;
+        var saved;
+        try {
+            saved = JSON.parse(localStorage.getItem(key));
+            if (!saved && !retry) return;
+            request = saved || {requestId: uuid(), itemId: item.id, amount: 1, promoId: item.promoId || null};
+            if (!saved) localStorage.setItem(key, JSON.stringify(request));
+        } catch (error) {
+            show("无法保存下单请求号，请检查浏览器存储。");
+            return;
+        }
+        busy = true;
+        function waiting() {
+            show("下单结果待确认。刷新页面可继续查询。请求号 " + request.requestId);
+            busy = false;
+        }
+        function completed(response) {
+            var data = response.data || {};
+            if (response.status === "pending") {
+                waiting();
+                return;
+            }
+            if (data.stockLogId && localStorage.getItem(key) === JSON.stringify(request)) {
+                localStorage.removeItem(key);
+            }
+            show(response.status === "success" ? "下单成功，订单号 " + data.orderId : data.errMsg || "下单失败");
+            busy = false;
+            if (data.errCode === 20003) window.location.href = "login.html";
+        }
+        function submit() {
+            var body = $.extend({token: token}, request);
+            if (!request.promoId || verifyCode === undefined) {
+                api("POST", "createorder", body).done(completed).fail(waiting);
+                return;
+            }
+            api("POST", "generatetoken", {token: token, itemId: request.itemId, promoId: request.promoId,
+                verifyCode: verifyCode}).done(function (response) {
+                if (response.status !== "success") {
+                    completed(response);
+                    return;
+                }
+                body.promoToken = response.data;
+                api("POST", "createorder", body).done(completed).fail(waiting);
+            }).fail(waiting);
+        }
+
+        if (saved) {
+            // Resolve the previous attempt before using another promo token or sending any order.
+            api("GET", "result", {token: token, requestId: request.requestId}).done(function (response) {
+                if (response.status === "pending" && response.data.found === false) {
+                    if (retry) {
+                        submit();
+                    } else {
+                        show("暂未查到下单记录。再次点击下单会用原参数重试。请求号 " + request.requestId);
+                        busy = false;
+                    }
+                } else {
+                    completed(response);
+                }
+            }).fail(waiting);
+        } else {
+            submit();
+        }
+    }
+
+    return {
+        check: function (itemId) { open({id: itemId}, false); },
+        place: function (item, verifyCode) { open(item, true, verifyCode); }
+    };
+}());
````

</details>

## scripts/smoke-order.ps1

[修改](../../scripts/smoke-order.ps1)。检查同请求重试、订单流水、消费凭证和重复预热结果。

<details>
<summary>查看差异</summary>

````diff
--- a/scripts/smoke-order.ps1
+++ b/scripts/smoke-order.ps1
@@ -35,7 +35,8 @@
     return ($result -join "`n").Trim()
 }
 
-function Invoke-TestApi([string]$Path, [hashtable]$Form) {
+function Invoke-TestApi([string]$Path, [hashtable]$Form, [switch]$OrderResponse) {
+    $route = ($Path -split "\?", 2)[0]
     $request = @{
         Uri = "$baseUrl$Path"
         WebSession = $session
@@ -51,8 +52,9 @@
     try {
         $response = Invoke-RestMethod @request
     } catch {
-        throw "请求 $Path 失败。$($_.Exception.Message)"
-    }
+        throw "请求 $route 未返回有效结果。"
+    }
+    if ($OrderResponse) { return $response }
     if ($response.status -cne 'success') {
         throw "$Path 业务失败 [$($response.data.errCode)] $($response.data.errMsg)"
     }
@@ -142,19 +144,42 @@
         token = $loginToken; itemId = 6; promoId = 1; verifyCode = ''
     })
     if (-not $promoToken) { throw '接口返回成功，但未发放秒杀令牌。' }
-    $null = Invoke-TestApi '/order/createorder' @{
-        token = $loginToken; itemId = 6; promoId = 1; promoToken = $promoToken; amount = 1
-    }
-
-    Write-Host '[5/6] 核对订单事务和库存流水，等待 RocketMQ 同步' -ForegroundColor Cyan
-    $orderLog = Wait-AppLog "Order committed, userId=$userId, orderId=([0-9]+), stockLogId=([a-f0-9]{32})" '下单接口返回成功，但未找到本轮订单和库存流水的关联日志。'
-    $orderId = $orderLog.Groups[1].Value
-    $stockLogId = $orderLog.Groups[2].Value
-    Write-Host "      orderId=$orderId  stockLogId=$stockLogId"
+    $requestId = [guid]::NewGuid().ToString()
+    $form = @{token = $loginToken; itemId = 6; promoId = 1; promoToken = $promoToken; amount = 1; requestId = $requestId}
+    $resultPath = "/order/result?requestId=$requestId&token=$loginToken"
+    try {
+        $placed = Invoke-TestApi '/order/createorder' $form -OrderResponse
+    } catch {
+        # On a lost reply, look up the original attempt. Do not place a new order.
+        $placed = @{status = 'pending'}
+    }
+    $deadline = [DateTime]::UtcNow.AddSeconds(20)
+    while ($placed.status -eq 'pending' -and [DateTime]::UtcNow -lt $deadline) {
+        Start-Sleep -Milliseconds 500
+        $placed = Invoke-TestApi $resultPath -OrderResponse
+    }
+    if ($placed.status -ne 'success') {
+        throw "下单状态 $($placed.status)，请按原请求号 $requestId 查询。$($placed.data.errMsg)"
+    }
+
+    Write-Host '[5/6] 核对原请求重试、订单和库存流水，等待 RocketMQ 同步' -ForegroundColor Cyan
+    $orderId = [string]$placed.data.orderId
+    $stockLogId = [string]$placed.data.stockLogId
+    $queried = Invoke-TestApi $resultPath
+    $repeated = Invoke-TestApi '/order/createorder' $form
+    foreach ($confirmed in @($placed.data, $queried, $repeated)) {
+        if ($confirmed.requestId -ne $requestId -or $confirmed.orderId -ne $orderId -or $confirmed.stockLogId -ne $stockLogId) {
+            throw '下单、查单和同请求重试没有返回同一笔订单。'
+        }
+    }
+    if ($orderId -notmatch '^[0-9]{16,32}$' -or $stockLogId -notmatch '^[a-f0-9]{32}$') {
+        throw '下单结果缺少有效订单号或库存流水号。'
+    }
+    Write-Host "      requestId=$requestId  orderId=$orderId  stockLogId=$stockLogId"
 
     $order = Read-TestSql "SELECT CONCAT_WS('|', id, item_id, promo_id, amount) FROM order_info WHERE user_id = $userId;"
-    $stockLog = Read-TestSql "SELECT CONCAT_WS('|', item_id, amount, status) FROM stock_log WHERE stock_log_id = '$stockLogId';"
-    if ($order -ne "$orderId|6|1|1" -or $stockLog -ne '6|1|2') {
+    $stockLog = Read-TestSql "SELECT CONCAT_WS('|', stock_log_id, item_id, amount, status, order_id) FROM stock_log WHERE user_id = $userId AND request_id = '$requestId';"
+    if ($order -ne "$orderId|6|1|1" -or $stockLog -ne "$stockLogId|6|1|2|$orderId") {
         throw '订单数量、商品、活动或库存流水状态与本轮请求不符。'
     }
 
@@ -164,7 +189,14 @@
     do {
         $dbState = Read-TestSql $stockQuery
         $redisStock = Read-TestRedis @('GET', 'promo_item_stock_6')
-        if ($dbState -eq "$expectedStock|$expectedSales" -and $redisStock -eq [string]$expectedStock) {
+        $receipt = Read-TestSql "SELECT CONCAT_WS('|', item_id, amount) FROM stock_consume_log WHERE stock_log_id = '$stockLogId';"
+        if ($dbState -eq "$expectedStock|$expectedSales" -and $redisStock -eq [string]$expectedStock -and $receipt -eq '6|1') {
+            $doorBefore = Read-TestRedis @('GET', 'promo_door_count_1')
+            $warmup = Invoke-TestApi '/item/publishpromo?id=1'
+            if ($warmup.warmup -ne 'EXISTING' -or (Read-TestRedis @('GET', 'promo_item_stock_6')) -ne $redisStock -or
+                (Read-TestRedis @('GET', 'promo_door_count_1')) -ne $doorBefore) {
+                throw '重复预热改动了库存或大闸。'
+            }
             Write-Host "[6/6] 冒烟通过。新增订单 1 笔，Redis 和 MySQL 库存 $initialStock -> $expectedStock，销量 $initialSales -> $expectedSales。" -ForegroundColor Green
             return
         }
````

</details>

## scripts/tests/verify-smoke-order.ps1

[修改](../../scripts/tests/verify-smoke-order.ps1)。用替身验证先待确认后查回原单，以及拒绝目标 Redis 不匹配。

<details>
<summary>查看差异</summary>

````diff
--- a/scripts/tests/verify-smoke-order.ps1
+++ b/scripts/tests/verify-smoke-order.ps1
@@ -1,4 +1,5 @@
 #requires -Version 5.1
+# Exercises the smoke script with staged HTTP responses and database/Redis substitutes.
 $ErrorActionPreference = 'Stop'
 $smokeScript = Join-Path (Split-Path -Parent $PSScriptRoot) 'smoke-order.ps1'
 $savedPassword = $env:REDIS_PASSWORD
@@ -24,11 +25,13 @@
             'FROM item_stock' { if ($fixture.Placed) { return '9|6' }; return '10|5' }
             'FROM user_info' { if ($fixture.Registered) { return '42' }; return }
             'FROM order_info' { return "$($fixture.OrderId)|6|1|1" }
-            'FROM stock_log' { return '6|1|2' }
+            'FROM stock_log' { return "$($fixture.StockLogId)|6|1|2|$($fixture.OrderId)" }
+            'FROM stock_consume_log' { return '6|1' }
         }
     }
     if ($args -contains 'miaosha-redis') {
         if ($args -contains 'EXISTS') { if ($fixture.Mismatch) { return '0' }; return '1' }
+        if ($args -contains 'promo_door_count_1') { return '49' }
         if ($fixture.Placed) { return '9' }
         return '10'
     }
@@ -42,7 +45,7 @@
     $fixture.Requests += $path
     $data = $null
 
-    switch ($path) {
+    switch -Regex ($path) {
         '/user/getotp' {
             $fixture.Session = $WebSession
             Add-Content -LiteralPath $fixture.Log -Value "telphone = $($Body.telphone) & otpCode = 12345"
@@ -52,15 +55,24 @@
             $fixture.Registered = $true
         }
         '/user/login' { $data = $fixture.LoginToken }
-        '/item/publishpromo?id=1' {}
+        '^/item/publishpromo\?id=1$' { $data = @{warmup = $(if ($fixture.Placed) { 'EXISTING' } else { 'INITIALIZED' })} }
         '/order/generatetoken' {
             if ($Body.token -ne $fixture.LoginToken) { throw 'Wrong login token' }
             $data = 'fixture-promo-token'
         }
         '/order/createorder' {
             if ($Body.amount -ne 1 -or $Body.promoToken -ne 'fixture-promo-token') { throw 'Wrong order' }
-            $fixture.Placed = $true
-            Add-Content -LiteralPath $fixture.Log -Value "Order committed, userId=42, orderId=$($fixture.OrderId), stockLogId=$($fixture.StockLogId)"
+            if ($fixture.Placed -and $fixture.RequestId -ne $Body.requestId) { throw 'Retry lost the original request ID' }
+            $fixture.RequestId = [guid]::Parse($Body.requestId).ToString()
+            $data = @{requestId = $fixture.RequestId; orderId = $fixture.OrderId; stockLogId = $fixture.StockLogId}
+            if (-not $fixture.Placed) {
+                $fixture.Placed = $true
+                return @{status = 'pending'; data = @{requestId = $fixture.RequestId}}
+            }
+        }
+        '^/order/result\?requestId=' {
+            if ($path -cne "/order/result?requestId=$($fixture.RequestId)&token=$($fixture.LoginToken)") { throw 'Wrong result query' }
+            $data = @{requestId = $fixture.RequestId; orderId = $fixture.OrderId; stockLogId = $fixture.StockLogId}
         }
         default { throw "Unexpected request: $path" }
     }
@@ -72,7 +84,7 @@
     $env:REDISCLI_AUTH = 'previous-auth'
     $fixture = $global:MiaoshaSmokeFixture
     & $smokeScript -TestDatabase miaosha -AppLogPath $fixture.Log
-    if (-not $fixture.Placed -or $fixture.Requests.Count -ne 6 -or $env:REDISCLI_AUTH -ne 'previous-auth') {
+    if (-not $fixture.Placed -or $fixture.Requests.Count -ne 10 -or $env:REDISCLI_AUTH -ne 'previous-auth') {
         throw 'Smoke order did not complete as expected'
     }
 
````

</details>

## package.bat

[修改](../../package.bat)。校验并打包两份新增 SQL。

<details>
<summary>查看差异</summary>

````diff
--- a/package.bat
+++ b/package.bat
@@ -40,7 +40,7 @@
     echo [FAIL] Maven build failed.
     exit /b 1
 )
-for %%F in ("%JAR%" "Dockerfile" "docker-compose.yml" ".dockerignore" ".env" "application.yml" "sql\miaosha.sql" "sql\upgrade-001-stock-consume-log.sql") do (
+for %%F in ("%JAR%" "Dockerfile" "docker-compose.yml" ".dockerignore" ".env" "application.yml" "sql\miaosha.sql" "sql\upgrade-001-stock-consume-log.sql" "sql\upgrade-002-order-request-id.sql" "sql\upgrade-003-stock-recovery.sql") do (
     if not exist "%%~F" (
         echo [FAIL] Missing deploy input: %%~F
         exit /b 1
@@ -63,7 +63,7 @@
     call :copyFile "%%~F" "%MIAOSHA_PACKAGE_DEPLOY%\%%~F"
     if errorlevel 1 exit /b 1
 )
-for %%F in ("miaosha.sql" "upgrade-001-stock-consume-log.sql") do (
+for %%F in ("miaosha.sql" "upgrade-001-stock-consume-log.sql" "upgrade-002-order-request-id.sql" "upgrade-003-stock-recovery.sql") do (
     call :copyFile "sql\%%~F" "%MIAOSHA_PACKAGE_DEPLOY%\sql\%%~F"
     if errorlevel 1 exit /b 1
 )
````

</details>

## scripts/tests/verify-deployment.py

[修改](../../scripts/tests/verify-deployment.py)。验证 SQL 包含关系及缺任一迁移时保留旧部署包。

<details>
<summary>查看差异</summary>

````diff
--- a/scripts/tests/verify-deployment.py
+++ b/scripts/tests/verify-deployment.py
@@ -68,7 +68,8 @@
 package_root=fixture/"package fixture";package_root.mkdir()
 for name in ("package.bat","Dockerfile","docker-compose.yml",".dockerignore"):shutil.copyfile(repo/name,package_root/name)
 (package_root/"sql").mkdir()
-for name in ("miaosha.sql", "upgrade-001-stock-consume-log.sql"):
+sql_files=("miaosha.sql", "upgrade-001-stock-consume-log.sql", "upgrade-002-order-request-id.sql", "upgrade-003-stock-recovery.sql")
+for name in sql_files:
     (package_root/"sql"/name).write_text("-- fixture only\n")
 (package_root/".env").write_text(env_text)
 (package_root/"application.yml").write_text("logging: {}\n")
@@ -84,15 +85,16 @@
     print(result.stderr.decode("utf-8",errors="replace"))
 check(result.returncode==0,"Batch: stub Maven succeeds")
 deploy=package_root/"target"/"deploy"
-check(all((deploy/name).is_file() for name in ("miaosha.jar","Dockerfile","docker-compose.yml",".dockerignore",".env","application.yml","sql/miaosha.sql","sql/upgrade-001-stock-consume-log.sql")),"Batch: complete deployment package")
+check(all((deploy/name).is_file() for name in ("miaosha.jar","Dockerfile","docker-compose.yml",".dockerignore",".env","application.yml",*["sql/"+name for name in sql_files])),"Batch: complete deployment package")
 (deploy/"stale-marker").write_text("fixture")
 result=run_package();check(result.returncode==0 and not (deploy/"stale-marker").exists(),"Batch: safe cleanup")
 failure_env=package_env.copy();failure_env["STUB_MAVEN_FAILURE"]="1"
 check(run_package(failure_env).returncode!=0,"Batch: build failure is nonzero")
-source=package_root/"sql"/"upgrade-001-stock-consume-log.sql";data=source.read_bytes();source.unlink()
-(deploy/"preserve-marker").write_text("fixture")
-result=run_package();check(result.returncode!=0 and (deploy/"preserve-marker").exists(),"Batch: missing input preserves previous package")
-source.write_bytes(data)
+for name in sql_files[1:]:
+    source=package_root/"sql"/name;data=source.read_bytes();source.unlink()
+    (deploy/"preserve-marker").write_text("fixture")
+    result=run_package();check(result.returncode!=0 and (deploy/"preserve-marker").exists(),"Batch: missing "+name+" preserves previous package")
+    source.write_bytes(data)
 dockerfile=package_root/"Dockerfile";data=dockerfile.read_bytes();dockerfile.unlink();dockerfile.mkdir()
 check(run_package().returncode!=0,"Batch: copy failure is nonzero")
 dockerfile.rmdir();dockerfile.write_bytes(data)
````

</details>

## scripts/tests/verify-stock-redis.py

[新增](../../scripts/tests/verify-stock-redis.py)。通过隔离 Redis 验证重复预热、售罄、迟到预扣和异常键隔离。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/scripts/tests/verify-stock-redis.py
@@ -0,0 +1,75 @@
+"""Verify warmup, reservation fencing and quarantine against the dedicated disposable Redis container."""
+import pathlib
+import subprocess
+import uuid
+
+CONTAINER = "miaosha-recovery-it-redis"
+DIR = pathlib.Path(__file__).resolve().parents[2] / "src/main/resources/redis"
+ITEM = str(100_000_000 + uuid.uuid4().int % 100_000_000)
+PROMO = ITEM
+OTHER = str(int(PROMO) + 200_000_000)
+STOCK = "promo_item_stock_" + ITEM
+FLAG = "promo_item_stock_invalid_" + ITEM
+BASELINE = "promo_item_stock_baseline_" + ITEM
+REVIEW = "promo_item_stock_review_" + ITEM
+DOOR = "promo_door_count_" + PROMO
+OTHER_DOOR = "promo_door_count_" + OTHER
+RECEIPTS = ["promo_stock_reservation_" + uuid.uuid4().hex for _ in range(4)]
+KEYS = [STOCK, FLAG, BASELINE, REVIEW, DOOR, OTHER_DOOR, *RECEIPTS]
+
+
+def redis(*args):
+    output = subprocess.check_output(["docker", "exec", CONTAINER, "redis-cli", "--raw", "-n", "10", *args], timeout=10)
+    return output.decode("utf-8").strip()
+
+
+def script(name, key, *args):
+    lua = (DIR / name).read_text(encoding="utf-8")
+    return redis("EVAL", lua, "5", STOCK, FLAG, BASELINE, key, REVIEW, *args)
+
+
+def reserve(operation, receipt, amount="1"):
+    return script("stock-reservation.lua", receipt, operation, ITEM, amount, PROMO)
+
+
+def main():
+    assert redis("EXISTS", *KEYS) == "0", "Test fixture keys must start empty"
+    try:
+        assert script("stock-token.lua", DOOR, PROMO) == "0"
+        assert redis("EXISTS", DOOR) == "0"
+        assert script("stock-publish.lua", DOOR, PROMO, "1") == "1"
+        assert script("stock-token.lua", DOOR, PROMO) == "1"
+        assert redis("GET", DOOR) == "4"
+        first, closed, bad_type, mismatch = RECEIPTS
+        assert reserve("reserve", first) == "1"
+        assert reserve("reserve", first) == "1"
+        assert reserve("check", first) == "1"
+        assert script("stock-publish.lua", DOOR, PROMO, "10") == "0"
+        assert script("stock-publish.lua", OTHER_DOOR, OTHER, "10") == "-1"
+        assert redis("MGET", STOCK, FLAG, DOOR).splitlines() == ["0", "true", "4"]
+        assert reserve("release", first) == "1"
+        assert reserve("release", first) == "1"
+        assert redis("GET", STOCK) == "1"
+        assert reserve("release", closed) == "1"
+        assert reserve("reserve", closed) == "-1"
+        redis("DEL", DOOR)
+        assert script("stock-publish.lua", DOOR, PROMO, "10") == "-1"
+        assert redis("EXISTS", DOOR) == "0"
+        redis("SET", DOOR, "4")  # Restore only this fixture for the independent key-type case.
+        redis("LPUSH", FLAG, "bad-type")
+        assert reserve("reserve", bad_type) == "-3"
+        assert redis("GET", STOCK) == "1" and redis("EXISTS", bad_type) == "0"
+        assert redis("EXISTS", REVIEW) == "1"
+        redis("DEL", REVIEW, FLAG)  # Simulate operator review on the isolated fixture.
+        redis("SET", mismatch, "R:999:1")
+        assert reserve("release", mismatch) == "-3"
+        assert redis("GET", STOCK) == "1" and redis("GET", mismatch) == "R:999:1"
+        assert reserve("release", first) == "-3"  # Quarantine blocks other automatic writes for this item.
+    finally:
+        redis("DEL", *KEYS)
+    assert redis("EXISTS", *KEYS) == "0"
+    print("Redis integration passed: guarded warmup, door, stock at zero, fencing, idempotent release and quarantine")
+
+
+if __name__ == "__main__":
+    main()
````

</details>

## src/test/java/com/imooc/miaoshaproject/controller/OrderControllerTest.java

[新增](../../src/test/java/com/imooc/miaoshaproject/controller/OrderControllerTest.java)。验证等待线程中断会返回待确认，并保留工作任务。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/src/test/java/com/imooc/miaoshaproject/controller/OrderControllerTest.java
@@ -0,0 +1,84 @@
+package com.imooc.miaoshaproject.controller;
+
+import com.imooc.miaoshaproject.dao.StockLogDOMapper;
+import com.imooc.miaoshaproject.dataobject.StockLogDO;
+import com.imooc.miaoshaproject.mq.MqProducer;
+import com.imooc.miaoshaproject.response.CommonReturnType;
+import com.imooc.miaoshaproject.service.impl.StockLogService;
+import org.apache.rocketmq.client.producer.LocalTransactionState;
+import org.junit.Test;
+
+import java.lang.reflect.Field;
+import java.lang.reflect.Method;
+import java.lang.reflect.Proxy;
+import java.util.Collections;
+import java.util.List;
+import java.util.Map;
+import java.util.concurrent.AbstractExecutorService;
+import java.util.concurrent.TimeUnit;
+import java.util.concurrent.atomic.AtomicReference;
+
+import static org.junit.Assert.assertEquals;
+import static org.junit.Assert.assertNotNull;
+import static org.junit.Assert.assertTrue;
+
+/** Exercises the waiter's interruption without cancelling the order accepted by the queue. */
+public class OrderControllerTest {
+    @Test
+    public void anInterruptedWaitReturnsPendingAndLeavesTheAcceptedOrderRunnable() throws Exception {
+        StockLogDO request = new StockLogDO();
+        request.setStockLogId("owned-stock-log");
+        request.setRequestId("f0740103-371c-49ef-8cdb-b2e03e8431ff");
+        request.setUserId(7);
+        request.setItemId(6);
+        request.setAmount(1);
+        request.setStatus(StockLogDO.PENDING);
+        OrderController controller = new OrderController();
+        StockLogDOMapper mapper = (StockLogDOMapper) Proxy.newProxyInstance(StockLogDOMapper.class.getClassLoader(),
+                new Class<?>[]{StockLogDOMapper.class}, (proxy, method, args) -> {
+                    assertEquals("selectByRequest", method.getName());
+                    return request;
+                });
+        field(controller, "stockLogs", new StockLogService(mapper, null));
+        field(controller, "mqProducer", new MqProducer() {
+            @Override
+            public LocalTransactionState transactionAsyncReduceStock(Integer userId, Integer itemId, Integer promoId,
+                                                                      Integer amount, String stockLogId) {
+                request.setStatus(StockLogDO.COMMITTED);
+                request.setOrderId("confirmed-order");
+                return LocalTransactionState.COMMIT_MESSAGE;
+            }
+        });
+        AtomicReference<Runnable> accepted = new AtomicReference<>();
+        field(controller, "queueDischarge", true);
+        field(controller, "executorService", new AbstractExecutorService() {
+            @Override public void execute(Runnable task) { accepted.set(task); }
+            @Override public void shutdown() { }
+            @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }
+            @Override public boolean isShutdown() { return false; }
+            @Override public boolean isTerminated() { return false; }
+            @Override public boolean awaitTermination(long time, TimeUnit unit) { return false; }
+        });
+        Method run = OrderController.class.getDeclaredMethod("runOrder", StockLogDO.class);
+        run.setAccessible(true);
+        try {
+            Thread.currentThread().interrupt();
+            CommonReturnType first = (CommonReturnType) run.invoke(controller, request);
+            assertTrue(Thread.currentThread().isInterrupted());
+            assertEquals("pending", first.getStatus());
+            assertEquals(request.getRequestId(), ((Map<?, ?>) first.getData()).get("requestId"));
+        } finally {
+            Thread.interrupted();
+        }
+        assertNotNull(accepted.get());
+        accepted.get().run();
+        assertEquals(Integer.valueOf(StockLogDO.COMMITTED), request.getStatus());
+        assertEquals("confirmed-order", request.getOrderId());
+    }
+
+    private void field(OrderController target, String name, Object value) throws Exception {
+        Field field = OrderController.class.getDeclaredField(name);
+        field.setAccessible(true);
+        field.set(target, value);
+    }
+}
````

</details>

## src/test/java/com/imooc/miaoshaproject/mq/MqProducerTest.java

[新增](../../src/test/java/com/imooc/miaoshaproject/mq/MqProducerTest.java)。验证发送失败、确认提交和主库不可读后的三态裁决。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/src/test/java/com/imooc/miaoshaproject/mq/MqProducerTest.java
@@ -0,0 +1,130 @@
+package com.imooc.miaoshaproject.mq;
+
+import com.imooc.miaoshaproject.dao.StockLogDOMapper;
+import com.imooc.miaoshaproject.dataobject.StockLogDO;
+import com.imooc.miaoshaproject.service.ItemService;
+import com.imooc.miaoshaproject.service.OrderService;
+import com.imooc.miaoshaproject.service.impl.StockLogService;
+import com.imooc.miaoshaproject.service.impl.StockReservation;
+import com.imooc.miaoshaproject.service.model.OrderModel;
+import org.apache.rocketmq.client.exception.MQClientException;
+import org.apache.rocketmq.client.producer.LocalTransactionState;
+import org.apache.rocketmq.client.producer.TransactionMQProducer;
+import org.apache.rocketmq.client.producer.TransactionSendResult;
+import org.apache.rocketmq.common.message.Message;
+import org.apache.rocketmq.common.message.MessageExt;
+import org.junit.Test;
+import org.springframework.transaction.support.TransactionSynchronization;
+
+import java.lang.reflect.Field;
+import java.lang.reflect.InvocationHandler;
+import java.lang.reflect.Proxy;
+import java.nio.charset.StandardCharsets;
+import java.util.concurrent.atomic.AtomicInteger;
+
+import static org.apache.rocketmq.client.producer.LocalTransactionState.COMMIT_MESSAGE;
+import static org.apache.rocketmq.client.producer.LocalTransactionState.ROLLBACK_MESSAGE;
+import static org.apache.rocketmq.client.producer.LocalTransactionState.UNKNOW;
+import static org.junit.Assert.assertEquals;
+
+/** Exercises local, send and Broker-check outcomes without depending on a RocketMQ connection. */
+public class MqProducerTest {
+    @Test
+    public void readsDurableStateAfterUncertainCommitWithoutRestoringRedis() throws Exception {
+        AtomicInteger read = new AtomicInteger();
+        MqProducer producer = producer(stub(StockLogDOMapper.class, (proxy, method, args) -> {
+            assertEquals("selectByPrimaryKey", method.getName());
+            switch (read.incrementAndGet()) {
+                case 1: throw new IllegalStateException("primary unavailable");
+                case 2: return stockLog(StockLogDO.PENDING);
+                case 3: return stockLog(StockLogDO.COMMITTED);
+                default: return stockLog(StockLogDO.FAILED);
+            }
+        }));
+        set(producer, "orderService", (OrderService) (user, item, promo, amount, id, outcome) -> {
+            outcome.redisDeducted();
+            outcome.completed(TransactionSynchronization.STATUS_UNKNOWN);
+            throw new IllegalStateException("commit reply lost");
+        });
+        set(producer, "itemService", stub(ItemService.class, (proxy, method, args) -> {
+            throw new AssertionError("Unknown commit result must preserve stock");
+        }));
+        MessageExt half = new MessageExt();
+        half.setBody("{\"stockLogId\":\"s1\"}".getBytes(StandardCharsets.UTF_8));
+        assertEquals(UNKNOW, producer.executeLocalOrder(1, 2, null, 1, "s1"));
+        assertEquals(UNKNOW, producer.orderTransactions.checkLocalTransaction(half));
+        assertEquals(COMMIT_MESSAGE, producer.orderTransactions.checkLocalTransaction(half));
+        assertEquals(ROLLBACK_MESSAGE, producer.orderTransactions.checkLocalTransaction(half));
+    }
+
+    @Test
+    public void localCommitDoesNotRequireBrokerOrConsumerAcknowledgement() throws Exception {
+        MqProducer producer = producer(stub(StockLogDOMapper.class, (proxy, method, args) -> {
+            throw new AssertionError("Commit evidence comes from the local transaction");
+        }));
+        set(producer, "orderService", (OrderService) (user, item, promo, amount, id, outcome) -> {
+            OrderModel order = new OrderModel();
+            order.setId("confirmed-order");
+            outcome.completed(TransactionSynchronization.STATUS_COMMITTED);
+            return order;
+        });
+        // RocketMQ returns the callback verdict even when the one-way COMMIT could not be sent.
+        set(producer, "transactionMQProducer", new TransactionMQProducer() {
+            @Override
+            public TransactionSendResult sendMessageInTransaction(Message message, Object arg) {
+                LocalTransactionState local = producer.orderTransactions.executeLocalTransaction(message, arg);
+                TransactionSendResult result = new TransactionSendResult();
+                result.setLocalTransactionState(local);
+                return result;
+            }
+        });
+        assertEquals(COMMIT_MESSAGE, producer.transactionAsyncReduceStock(1, 2, null, 1, "s2"));
+    }
+
+    @Test
+    public void closesUnstartedOrderEvenWhenBrokerMayHaveTheHalfMessage() throws Exception {
+        AtomicInteger status = new AtomicInteger(StockLogDO.PENDING);
+        MqProducer producer = producer(stub(StockLogDOMapper.class, (proxy, method, args) -> {
+            if (method.getName().equals("closePending")) {
+                return status.compareAndSet(StockLogDO.PENDING, StockLogDO.FAILED) ? 1 : 0;
+            }
+            return stockLog(status.get());
+        }));
+        set(producer, "orderService", (OrderService) (user, item, promo, amount, id, outcome) -> {
+            throw new AssertionError("Failed half send must not invoke the callback");
+        });
+        set(producer, "transactionMQProducer", new TransactionMQProducer() {
+            @Override
+            public TransactionSendResult sendMessageInTransaction(Message message, Object arg) throws MQClientException {
+                throw new MQClientException("half send reply lost", null);
+            }
+        });
+        assertEquals(ROLLBACK_MESSAGE, producer.transactionAsyncReduceStock(1, 2, null, 1, "s3"));
+        assertEquals(ROLLBACK_MESSAGE, producer.transactionState("s3"));
+    }
+
+    static MqProducer producer(StockLogDOMapper mapper) throws Exception {
+        MqProducer producer = new MqProducer();
+        StockReservation reservations = new StockReservation(null, "redis", true);
+        set(producer, "stockLogs", new StockLogService(mapper, reservations));
+        set(producer, "reservations", reservations);
+        set(producer, "topicName", "fixture");
+        return producer;
+    }
+
+    private static StockLogDO stockLog(int status) {
+        StockLogDO log = new StockLogDO();
+        log.setStatus(status);
+        return log;
+    }
+
+    static <T> T stub(Class<T> type, InvocationHandler handler) {
+        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
+    }
+
+    static void set(Object target, String name, Object value) throws Exception {
+        Field field = target.getClass().getDeclaredField(name);
+        field.setAccessible(true);
+        field.set(target, value);
+    }
+}
````

</details>

## src/test/java/com/imooc/miaoshaproject/mq/OrderRecoveryMySqlIT.java

[新增](../../src/test/java/com/imooc/miaoshaproject/mq/OrderRecoveryMySqlIT.java)。用真实 MySQL 验证两连接池回滚、请求唯一键、全部写入后回滚和关单竞争。

<details>
<summary>查看差异</summary>

````diff
--- /dev/null
+++ b/src/test/java/com/imooc/miaoshaproject/mq/OrderRecoveryMySqlIT.java
@@ -0,0 +1,315 @@
+package com.imooc.miaoshaproject.mq;
+
+import com.alibaba.druid.pool.DruidDataSource;
+import com.imooc.miaoshaproject.dao.ItemDOMapper;
+import com.imooc.miaoshaproject.dao.OrderDOMapper;
+import com.imooc.miaoshaproject.dao.SequenceDOMapper;
+import com.imooc.miaoshaproject.dao.StockLogDOMapper;
+import com.imooc.miaoshaproject.dataobject.StockLogDO;
+import com.imooc.miaoshaproject.error.BusinessException;
+import com.imooc.miaoshaproject.error.EmBusinessError;
+import com.imooc.miaoshaproject.service.ItemService;
+import com.imooc.miaoshaproject.service.OrderService;
+import com.imooc.miaoshaproject.service.UserService;
+import com.imooc.miaoshaproject.service.impl.OrderServiceImpl;
+import com.imooc.miaoshaproject.service.impl.StockLogService;
+import com.imooc.miaoshaproject.service.impl.StockReservation;
+import com.imooc.miaoshaproject.service.model.ItemModel;
+import com.imooc.miaoshaproject.service.model.OrderModel;
+import com.imooc.miaoshaproject.service.model.OrderTransactionOutcome;
+import com.imooc.miaoshaproject.service.model.UserModel;
+import org.apache.rocketmq.client.producer.LocalTransactionState;
+import org.junit.After;
+import org.junit.Before;
+import org.junit.Test;
+import org.mybatis.spring.SqlSessionFactoryBean;
+import org.mybatis.spring.SqlSessionTemplate;
+import org.springframework.aop.framework.ProxyFactory;
+import org.springframework.core.io.ClassPathResource;
+import org.springframework.core.io.Resource;
+import org.springframework.dao.DuplicateKeyException;
+import org.springframework.jdbc.core.JdbcTemplate;
+import org.springframework.jdbc.datasource.DataSourceTransactionManager;
+import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
+import org.springframework.transaction.annotation.Transactional;
+import org.springframework.transaction.interceptor.TransactionInterceptor;
+import org.springframework.transaction.support.TransactionSynchronizationManager;
+
+import java.lang.reflect.InvocationTargetException;
+import java.net.URI;
+import java.math.BigDecimal;
+import java.sql.Timestamp;
+import java.util.ArrayList;
+import java.util.List;
+import java.util.UUID;
+import java.util.concurrent.CountDownLatch;
+import java.util.concurrent.ExecutorService;
+import java.util.concurrent.Executors;
+import java.util.concurrent.Future;
+import java.util.concurrent.TimeUnit;
+import java.util.concurrent.atomic.AtomicInteger;
+
+import static org.junit.Assert.assertEquals;
+import static org.junit.Assert.assertFalse;
+import static org.junit.Assert.assertNotNull;
+import static org.junit.Assert.assertTrue;
+
+/** Tests claim arbitration and post-rollback JDBC cleanup on a two-connection MySQL pool. */
+public class OrderRecoveryMySqlIT {
+    private final int userId = 2147000000;
+    private final List<String> fixtures = new ArrayList<>();
+    private final ThreadLocal<Boolean> cleaned = new ThreadLocal<>();
+    private final StockReservation legacyMode = new StockReservation(null, "redis", true);
+    private DruidDataSource pool;
+    private JdbcTemplate jdbc;
+    private StockLogDOMapper logs;
+    private SqlSessionTemplate session;
+    private DataSourceTransactionManager manager;
+
+    @Before
+    public void connect() throws Exception {
+        String url = System.getenv("MIAOSHA_STOCK_IT_JDBC_URL");
+        assertNotNull("Configure the dedicated MySQL test URL", url);
+        assertTrue(url.startsWith("jdbc:mysql://"));
+        URI address = new URI(url.substring("jdbc:".length()));
+        assertTrue("Must use the dedicated local fixture", "127.0.0.1".equals(address.getHost())
+                && "/miaosha_stock_consume_it".equals(address.getPath()));
+        pool = new DruidDataSource();
+        pool.setUrl(url);
+        pool.setUsername(System.getenv("MIAOSHA_STOCK_IT_USERNAME"));
+        pool.setPassword(System.getenv("MIAOSHA_STOCK_IT_PASSWORD"));
+        pool.setDriverClassName("com.mysql.jdbc.Driver");
+        pool.setMaxActive(2);
+        pool.setMaxWait(2500);
+        jdbc = new JdbcTemplate(pool);
+        assertEquals("miaosha_stock_consume_it", jdbc.queryForObject("SELECT DATABASE()", String.class));
+        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
+        factory.setDataSource(pool);
+        factory.setMapperLocations(new Resource[]{new ClassPathResource("mapping/StockLogDOMapper.xml"),
+                new ClassPathResource("mapping/ItemDOMapper.xml"), new ClassPathResource("mapping/OrderDOMapper.xml"),
+                new ClassPathResource("mapping/SequenceDOMapper.xml")});
+        session = new SqlSessionTemplate(factory.getObject());
+        logs = session.getMapper(StockLogDOMapper.class);
+        manager = new DataSourceTransactionManager(pool) {
+            @Override
+            protected void doCleanupAfterCompletion(Object transaction) {
+                super.doCleanupAfterCompletion(transaction);
+                cleaned.set(true);
+            }
+        };
+    }
+
+    @After
+    public void removeFixtures() {
+        try {
+            for (String stockLogId : fixtures) {
+                jdbc.update("DELETE FROM stock_log WHERE stock_log_id = ?", stockLogId);
+            }
+        } finally {
+            if (pool != null) pool.close();
+        }
+    }
+
+    @Test
+    public void bothFullPoolTransactionsReturnTheirConnectionBeforeWritingFailure() throws Exception {
+        StockLogService claims = transactional(new StockLogService(logs, legacyMode), StockLogService.class);
+        StockLogDO first = request(UUID.randomUUID().toString());
+        StockLogDO second = request(UUID.randomUUID().toString());
+        claims.claim(first);
+        claims.claim(second);
+        CountDownLatch occupied = new CountDownLatch(2);
+        AtomicInteger failuresWritten = new AtomicInteger();
+        AtomicInteger entered = new AtomicInteger();
+        OrderServiceImpl order = new OrderServiceImpl();
+        MqProducerTest.set(order, "itemService", MqProducerTest.stub(ItemService.class, (proxy, method, args) -> {
+            assertEquals("getItemByIdInCache", method.getName());
+            assertTrue(TransactionSynchronizationManager.hasResource(pool));
+            assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT 1", Integer.class));
+            int call = entered.incrementAndGet();
+            if (call == 2) assertEquals(2, pool.getActiveCount());
+            occupied.countDown();
+            assertTrue("Both transactions must reach the fault before either leaves", occupied.await(4, TimeUnit.SECONDS));
+            if (call == 1) throw new BusinessException(EmBusinessError.USER_NOT_EXIST);
+            throw new IllegalStateException("injected early runtime failure");
+        }));
+        StockLogDOMapper observingMapper = MqProducerTest.stub(StockLogDOMapper.class, (proxy, method, args) -> {
+            if (method.getName().equals("closePending")) {
+                assertTrue(Boolean.TRUE.equals(cleaned.get()));
+                assertFalse(TransactionSynchronizationManager.hasResource(pool));
+                failuresWritten.incrementAndGet();
+            }
+            try {
+                return method.invoke(logs, args);
+            } catch (InvocationTargetException e) {
+                throw e.getCause();
+            }
+        });
+        MqProducer producer = MqProducerTest.producer(observingMapper);
+        MqProducerTest.set(producer, "orderService", transactional(order, OrderService.class));
+        ExecutorService workers = Executors.newFixedThreadPool(2);
+        try {
+            Future<LocalTransactionState> a = workers.submit(() -> producer.executeLocalOrder(userId, 6, null, 1, first.getStockLogId()));
+            Future<LocalTransactionState> b = workers.submit(() -> producer.executeLocalOrder(userId, 6, null, 1, second.getStockLogId()));
+            assertEquals(LocalTransactionState.ROLLBACK_MESSAGE, a.get(8, TimeUnit.SECONDS));
+            assertEquals(LocalTransactionState.ROLLBACK_MESSAGE, b.get(8, TimeUnit.SECONDS));
+            assertEquals(2, failuresWritten.get());
+            assertEquals(Integer.valueOf(3), logs.selectByPrimaryKey(first.getStockLogId()).getStatus());
+            assertEquals(Integer.valueOf(3), logs.selectByPrimaryKey(second.getStockLogId()).getStatus());
+        } finally {
+            workers.shutdownNow();
+            assertTrue(workers.awaitTermination(8, TimeUnit.SECONDS));
+        }
+    }
+
+    @Test
+    public void concurrentClaimsCommitOnlyOneRequestRow() throws Exception {
+        StockLogService service = transactional(new StockLogService(logs, legacyMode), StockLogService.class);
+        String id = UUID.randomUUID().toString();
+        StockLogDO first = request(id);
+        StockLogDO second = request(id);
+        CountDownLatch ready = new CountDownLatch(2);
+        ExecutorService workers = Executors.newFixedThreadPool(2);
+        try {
+            Future<Boolean> a = workers.submit(() -> tryClaim(service, first, ready));
+            Future<Boolean> b = workers.submit(() -> tryClaim(service, second, ready));
+            boolean wonA = a.get(8, TimeUnit.SECONDS);
+            assertTrue(wonA != b.get(8, TimeUnit.SECONDS));
+            StockLogDO winner = logs.selectByRequest(userId, id);
+            assertEquals(wonA ? first.getStockLogId() : second.getStockLogId(), winner.getStockLogId());
+            assertNotNull(winner.getCreatedAt());
+        } finally {
+            workers.shutdownNow();
+            assertTrue(workers.awaitTermination(8, TimeUnit.SECONDS));
+        }
+    }
+
+    @Test
+    public void bothFaultTypesRollBackOrderSalesAndSuccessfulStockLogTogether() throws Exception {
+        StockLogService claims = transactional(new StockLogService(logs, legacyMode), StockLogService.class);
+        ItemModel item = new ItemModel();
+        item.setId(6);
+        item.setPrice(BigDecimal.TEN);
+        UserModel user = new UserModel();
+        user.setId(userId);
+        AtomicInteger available = new AtomicInteger(10);
+        ItemDOMapper itemMapper = session.getMapper(ItemDOMapper.class);
+        ItemService stock = MqProducerTest.stub(ItemService.class, (proxy, method, args) -> {
+            switch (method.getName()) {
+                case "getItemByIdInCache": return item;
+                case "decreaseStock": return available.decrementAndGet() >= 0;
+                case "increaseSales": assertEquals(1, itemMapper.increaseSales(6, 1)); return null;
+                case "increaseStock": available.incrementAndGet(); return true;
+                default: throw new AssertionError(method.getName());
+            }
+        });
+        int sales = jdbc.queryForObject("SELECT sales FROM item WHERE id=6", Integer.class);
+        int previousOrders = jdbc.queryForObject("SELECT COUNT(*) FROM order_info WHERE user_id=?", Integer.class, userId);
+        for (boolean checked : new boolean[]{true, false}) {
+            StockLogDO request = request(UUID.randomUUID().toString());
+            claims.claim(request);
+            class FailingOrder extends OrderServiceImpl {
+                @Override
+                @Transactional(rollbackFor = Exception.class)
+                public OrderModel createOrder(Integer uid, Integer iid, Integer promo, Integer amount,
+                                              String id, OrderTransactionOutcome outcome) throws BusinessException {
+                    OrderModel order = super.createOrder(uid, iid, promo, amount, id, outcome);
+                    assertNotNull(session.getMapper(OrderDOMapper.class).selectByPrimaryKey(order.getId()));
+                    assertEquals(Integer.valueOf(2), logs.selectByPrimaryKey(id).getStatus());
+                    assertEquals(Integer.valueOf(sales + 1), jdbc.queryForObject("SELECT sales FROM item WHERE id=6", Integer.class));
+                    if (checked) throw new BusinessException(EmBusinessError.UNKNOWN_ERROR);
+                    throw new IllegalStateException("injected fault after all writes");
+                }
+            }
+            FailingOrder order = new FailingOrder();
+            setOrder(order, "userService", MqProducerTest.stub(UserService.class, (proxy, method, args) -> user));
+            setOrder(order, "itemService", stock);
+            setOrder(order, "orderDOMapper", session.getMapper(OrderDOMapper.class));
+            setOrder(order, "stockLogDOMapper", logs);
+            setOrder(order, "sequenceDOMapper", session.getMapper(SequenceDOMapper.class));
+            setOrder(order, "reservations", legacyMode);
+            setOrder(order, "mqAsyncSync", true);
+            MqProducer producer = MqProducerTest.producer(logs);
+            MqProducerTest.set(producer, "orderService", transactional(order, OrderService.class));
+            MqProducerTest.set(producer, "itemService", stock);
+            assertEquals(LocalTransactionState.ROLLBACK_MESSAGE, producer.executeLocalOrder(userId, 6, null, 1, request.getStockLogId()));
+            assertEquals(Integer.valueOf(3), logs.selectByPrimaryKey(request.getStockLogId()).getStatus());
+            assertEquals(Integer.valueOf(sales), jdbc.queryForObject("SELECT sales FROM item WHERE id=6", Integer.class));
+            assertEquals(Integer.valueOf(previousOrders), jdbc.queryForObject("SELECT COUNT(*) FROM order_info WHERE user_id=?", Integer.class, userId));
+            assertEquals(10, available.get());
+        }
+    }
+
+    @Test
+    public void closeCannotOverwriteWinningCommit() throws Exception {
+        StockLogService claims = transactional(new StockLogService(logs, legacyMode), StockLogService.class);
+        StockLogDO log = request(UUID.randomUUID().toString());
+        claims.claim(log);
+        Timestamp afterClaim = logs.databaseTime();
+        CountDownLatch decisionWritten = new CountDownLatch(1);
+        CountDownLatch closeStarted = new CountDownLatch(1);
+        ExecutorService workers = Executors.newFixedThreadPool(2);
+        try {
+            Future<?> write = workers.submit(() -> new org.springframework.transaction.support.TransactionTemplate(manager)
+                    .execute(status -> {
+                        assertEquals(1, logs.commitPending(log.getStockLogId(), "fixture-order"));
+                        decisionWritten.countDown();
+                        await(closeStarted);
+                        return null;
+                    }));
+            Future<Integer> close = workers.submit(() -> {
+                await(decisionWritten);
+                closeStarted.countDown();
+                return logs.closeExpired(log.getStockLogId(), afterClaim);
+            });
+            write.get(8, TimeUnit.SECONDS);
+            assertEquals(Integer.valueOf(0), close.get(8, TimeUnit.SECONDS));
+            assertEquals(Integer.valueOf(2), logs.selectByPrimaryKey(log.getStockLogId()).getStatus());
+        } finally {
+            workers.shutdownNow();
+            assertTrue(workers.awaitTermination(8, TimeUnit.SECONDS));
+        }
+    }
+
+    private void setOrder(OrderServiceImpl target, String name, Object value) throws Exception {
+        java.lang.reflect.Field field = OrderServiceImpl.class.getDeclaredField(name);
+        field.setAccessible(true);
+        field.set(target, value);
+    }
+
+    private void await(CountDownLatch point) {
+        try {
+            assertTrue(point.await(4, TimeUnit.SECONDS));
+        } catch (InterruptedException e) {
+            Thread.currentThread().interrupt();
+            throw new AssertionError(e);
+        }
+    }
+
+    private boolean tryClaim(StockLogService service, StockLogDO request, CountDownLatch ready) throws Exception {
+        ready.countDown();
+        assertTrue(ready.await(4, TimeUnit.SECONDS));
+        try {
+            service.claim(request);
+            return true;
+        } catch (DuplicateKeyException e) {
+            return false;
+        }
+    }
+
+    private StockLogDO request(String requestId) {
+        StockLogDO log = new StockLogDO();
+        log.setStockLogId(UUID.randomUUID().toString());
+        log.setUserId(userId);
+        log.setRequestId(requestId);
+        log.setItemId(6);
+        log.setAmount(1);
+        fixtures.add(log.getStockLogId());
+        return log;
+    }
+
+    private <T> T transactional(T target, Class<T> type) {
+        ProxyFactory factory = new ProxyFactory(target);
+        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
+        return type.cast(factory.getProxy());
+    }
+}
````

</details>

## src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java

[修改](../../src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java)。验证事务代理回滚报告、清理顺序和 Redis 扣减证据。

<details>
<summary>查看差异</summary>

````diff
--- a/src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java
+++ b/src/test/java/com/imooc/miaoshaproject/service/impl/OrderTransactionTest.java
@@ -9,6 +9,7 @@
 import com.imooc.miaoshaproject.service.OrderService;
 import com.imooc.miaoshaproject.service.UserService;
 import com.imooc.miaoshaproject.service.model.ItemModel;
+import com.imooc.miaoshaproject.service.model.OrderTransactionOutcome;
 import com.imooc.miaoshaproject.service.model.UserModel;
 import org.junit.Test;
 import org.springframework.aop.framework.ProxyFactory;
@@ -28,17 +29,19 @@
 
 import static org.junit.Assert.assertEquals;
 import static org.junit.Assert.assertSame;
+import static org.junit.Assert.assertTrue;
 import static org.junit.Assert.fail;
 
+/** Exercises real Spring transaction advice and order outcome capture with in-memory collaborators. */
 public class OrderTransactionTest {
 
     @Test
-    public void checkedFailureAfterOrderWriteRollsBackAndCompensates() throws Exception {
+    public void checkedFailureAfterOrderWriteRecordsRollback() throws Exception {
         assertFailureRollsBack(new BusinessException(EmBusinessError.UNKNOWN_ERROR));
     }
 
     @Test
-    public void runtimeFailureAfterOrderWriteRollsBackAndCompensates() throws Exception {
+    public void runtimeFailureAfterOrderWriteRecordsRollback() throws Exception {
         assertFailureRollsBack(new IllegalStateException("injected sales failure"));
     }
 
@@ -55,6 +58,7 @@
         sequence.setStep(1);
 
         OrderServiceImpl target = new OrderServiceImpl();
+        setField(target, "reservations", new StockReservation(null, "redis", true));
         setField(target, "itemService", stub(ItemService.class, (proxy, method, args) -> {
             switch (method.getName()) {
                 case "getItemByIdInCache":
@@ -63,9 +67,6 @@
                     return true;
                 case "increaseSales":
                     throw failure;
-                case "increaseStock":
-                    events.add("restore");
-                    return true;
                 default:
                     throw new AssertionError("Unexpected item call: " + method.getName());
             }
@@ -114,18 +115,26 @@
             protected void doRollback(DefaultTransactionStatus status) {
                 events.add("rollback");
             }
+
+            @Override
+            protected void doCleanupAfterCompletion(Object transaction) {
+                events.add("cleanup");
+            }
         };
         ProxyFactory factory = new ProxyFactory(target);
         factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
         OrderService service = (OrderService) factory.getProxy();
 
+        OrderTransactionOutcome outcome = new OrderTransactionOutcome();
         try {
-            service.createOrder(23, 7, null, 1, "test-stock-log");
+            service.createOrder(23, 7, null, 1, "test-stock-log", outcome);
             fail("Expected the injected failure");
         } catch (Exception actual) {
             assertSame(failure, actual);
         }
-        assertEquals(Arrays.asList("begin", "insert", "rollback", "restore"), events);
+        assertEquals(Arrays.asList("begin", "insert", "rollback", "cleanup"), events);
+        assertTrue(outcome.isRolledBack());
+        assertTrue(outcome.wasRedisDeducted());
     }
 
     private static <T> T stub(Class<T> type, InvocationHandler handler) {
````

</details>
