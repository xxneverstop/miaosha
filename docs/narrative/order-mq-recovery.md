# 下单结果丢失后怎样找回订单和库存

订单在 MySQL 提交后，客户端可能收不到 HTTP 响应，Broker 也可能收不到 Producer 的单向 `COMMIT`。前者用原 `requestId` 找回结果，后者用 `stockLogId` 回查订单。两处都读取 MySQL 的订单流水。异步扣库完成后会留下自己的消费凭证。

## 订单结果从哪里来

| 能查到的证据 | 下单接口 | Broker 回查 |
| --- | --- | --- |
| `stock_log.status=2`，请求已关联订单号 | `success` 与原 `orderId` | `COMMIT_MESSAGE` |
| `stock_log.status=3` | `fail` | `ROLLBACK_MESSAGE` |
| 流水缺失、仍待处理或主库暂时不可读 | `pending` | `UNKNOW` |

RocketMQ 客户端在半消息返回 `SEND_OK` 之后同步调用本地事务。`endTransactionOneway` 没有 Broker 应答。Producer 根据 Spring 的事务结束状态和主库记录裁决。确认回滚时，先从订单事务退出并归还连接，再以 `status=1` 为条件落失败状态。在两连接池测试中，两笔订单同时进入事务并触发回滚，两条流水随后都变为 `3`。 [Producer](../../src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java) · [连接池用例](../../src/test/java/com/imooc/miaoshaproject/mq/OrderRecoveryMySqlIT.java)

成熟支付 API 使用幂等键识别网络错误后的同一次购买。这里沿用客户端生成并保留请求号的做法，用现有 MySQL 流水持久化用户、购买参数和订单号。唯一键裁决谁执行，同号重试读当前的订单结果。原请求没查到时保留原 ID 重试。页面按账号与商品保存这笔请求，新登录凭证仍能读取同一账号的记录。 [请求认领迁移](../../sql/upgrade-002-order-request-id.sql) · [页面请求处理](../../html/order-request.js)

## 库存从哪些状态恢复

- `1 → 2` 由订单事务写入，`1 → 3` 可由超时关单写入。两条更新竞争同一行。关单先提交时，迟到订单的 MySQL 写入会一起回滚。
- 新异步 Lua 请求把库存和预留凭证一起写入 Redis。关单后先读到 `3`，释放脚本才可对这笔预留加回一次并写入关闭标记。还没有预留时也可写关闭标记，阻止迟到的扣减。
- 已成单并且超过正常消息同步窗口的流水要核对订单和 Redis 凭证。缺少 MySQL 消费凭证时调用已有的 `consumeOnce()`。补扣与迟到 MQ 共享唯一消费凭证。 [恢复任务](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryService.java) · [消费事务](../../src/main/java/com/imooc/miaoshaproject/service/impl/StockConsumeService.java)

S2 已记录认领时间，升级后能关闭这批超时请求。S2 的 Redis 扣减没有逐流水预留凭证，库存差额须人工核对。更早的流水可从 `created_at IS NULL` 识别。应用关闭调度时仍会在确认回滚后尝试立即释放新预留。

## 升级和重新预热的顺序

1. 暂停受影响商品的下单、预热和恢复任务，核对并结束在途操作。在目标库按版本应用缺少的迁移，所有下单实例切换到支持条件提交的版本。页面、脚本和调用方同时带上 `requestId`。 [数据库迁移](../../sql/upgrade-002-order-request-id.sql) · [恢复迁移](../../sql/upgrade-003-stock-recovery.sql)
2. 核对已成单流水与消费凭证，逐笔处理旧预扣差额。按可信库存重建基线后调用发布接口。完整的重复预热返回 `EXISTING`，库存为零也算已预热。旧缓存缺少凭证或存在不同活动时，返回 `pending/REVIEW` 并保留现有库存。
3. 核对 Redis 持久化、`noeviction` 和当前活动的库存基线。启用 `miaosha.stock-recovery.enabled` 前分别确认关单时限与补扣等待时间。保留可能仍有迟到操作或库存恢复的流水凭证。Redis 数据丢失时暂停恢复，核对旧流水后再重建基线。

MySQL 关单不依赖 Redis。Redis 状态不完整时，自动释放和补扣会留下待核查日志。若收到 `Stock recovery review`，按其中的 `stockLogId` 查看订单状态、预留凭证、关闭标记与 `stock_consume_log`。`promo_item_stock_review_{itemId}` 记录该商品的异常原因。查清异常及相关流水后，在隔离维护窗口恢复库存。定时任务的验证范围是单机 Redis 和 `lua + mq-async-sync=true`。

## 本地故障验收

真实 Broker 在断开首次 `COMMIT` 后回查已提交订单。Broker 回查耗尽和消费者进入死信队列各跑了一轮，对账补扣后重投同一流水都只保留一条消费凭证。另在 Redis 执行释放后截断真实网络响应，库存从 `9` 恢复到 `10`，重试只补写 `released_at`。 [构建与故障记录](../build-logs/2026-12-05-01-order-mq-recovery.md)
