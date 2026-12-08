# Miaosha 与 hmdp-plus 秒杀方案对比

2026-12-05 核对 hmdp-plus 的 `master` 提交 `d147899` 和 Miaosha 提交 `5c80f76`。前者以 `/voucher-order/seckill/{id}` 实际调用的 V2 为准，后者以默认的 `lua + mq-async-sync=true` 为准。 [hmdp-plus 源码快照][upstream] · [Miaosha 配置][miaosha-config]

## 面试如何回答「为什么用你这套方案」

> hmdp-plus 在 Redis 预扣后异步发 Kafka，接口返回预生成的订单号，消费者随后成单并扣 MySQL 库存。我把订单事务留在请求链路，让下单成功对应已经提交的订单。我们已有的 RocketMQ 事务消息继续负责事务回查和异步库存同步。这样请求需要等半消息和订单事务，但遇到超时可以用原请求号查订单，Broker 也能按同一笔库存流水回查事务。我们在本地真实依赖上验证了首次 COMMIT 通知丢失后的回查、重复投递的去重和扣库补偿。对 hmdp-plus，我会优先参考它的一次性资格令牌和 Redis 共享限流。

## 两条下单链路

| 维度 | hmdp-plus | Miaosha |
| --- | --- | --- |
| 准入 | 按券区分 Redis 限流配额，在券下限制 IP 和用户，签发和下单入口可配置各自阈值。启用资格令牌时，用 Lua 校验并消费令牌。 [下单入口][hmdp-controller] · [限流处理][hmdp-limit] · [令牌脚本][hmdp-token] | 活动令牌和大闸控制资格，Guava 为每个实例的新下单请求每秒发放 5 个许可。活动令牌在有效期内可以复用。 [下单入口][miaosha-controller] |
| 请求返回时点 | Lua 将预扣、用户标记和追踪记录放在同一次执行中，随后发起 Kafka 异步发送并返回预生成的 `orderId`。客户端可用订单号查询结果。 [预扣脚本][hmdp-reservation] · [V2 下单][hmdp-v2] · [异步发送][hmdp-send] | 新请求先提交 `stock_log` 认领，再发 RocketMQ 半消息。收到半消息发送成功结果后，回调执行 Lua 预留及订单事务。业务状态 `success` 表示订单已提交，待确认时可用原 `requestId` 调 `/order/result` 查询。 [下单与查单][miaosha-controller] · [事务消息][miaosha-producer] |
| MySQL 事务边界 | 消费者调用 `createVoucherOrderV2`，在其数据库事务中条件扣库存、写订单和对账日志。 [消费者][hmdp-consumer] · [成单事务][hmdp-order] | 订单、销量和成功流水一起提交。MySQL 库存随后由消费者同步，条件扣库和 `stock_consume_log` 消费凭证一起提交。 [成单事务][miaosha-order] · [扣库事务][miaosha-consume] |
| 幂等与一人一单 | Lua 按券检查用户购买集合。成单方法对消息 UUID 使用去重注解，并查询该用户在同一券下的有效订单。 [预扣脚本][hmdp-reservation] · [成单事务][hmdp-order] | `(user_id, request_id)` 唯一键识别同一次下单。库存消费以 `stock_log_id` 唯一键判重。换一个请求号仍可下新单，活动一人一单是 S2 的待办规则。 [请求唯一键][miaosha-claim] · [扣库事务][miaosha-consume] |
| 失败恢复 | 发送失败、消费异常或消息超时会触发 Redis 回滚流程。脚本删除库存缓存、按场景撤销购买标记并记追踪日志，后续可从 MySQL 装载库存。对账会核对 Redis 追踪记录和数据库对账日志。 [发送失败处理][hmdp-producer] · [消费者][hmdp-consumer] · [回滚脚本][hmdp-rollback] · [库存装载][hmdp-reload] · [对账][hmdp-reconcile] | Broker 按 `stock_log` 回查本地事务。确认失败后按预留凭证释放。启用恢复任务后，符合条件的已成单未同步流水可复用扣库事务补扣。旧预扣或凭证缺失的差额需人工核查。 [库存恢复][miaosha-recovery] · [恢复边界][miaosha-boundary] |

## 面试追问

**为什么把 Redis 预留放在半消息之后？** hmdp-plus 在发消息前就能拦住库存不足和重复抢券，代价是 Redis 预扣与 Kafka 发送之间有故障窗口。进程在这个窗口退出时，发送回调没有机会收尾，需由 Redis 追踪记录和数据库日志对账。Miaosha 执行预留时已有请求流水和半消息，代价是通过入口但最终库存不足的请求也可能占用一次半消息往返。Redis 预留与 MySQL 提交仍各自独立，恢复时按订单终态和预留凭证裁决。 [hmdp-plus V2 下单][hmdp-v2] · [Miaosha 事务消息][miaosha-producer] · [恢复边界][miaosha-boundary]

**为什么按流水释放库存？** hmdp-plus 删除库存键后可从 MySQL 重载，验证这条路径时需要核对重载过程中尚未落库的预扣。Miaosha 成单提交后，MySQL 库存仍可能尚未扣减。重载 Redis 库存前需要先核对这些在途流水。逐笔释放根据 `stockLogId` 核对预留，并写入关闭标记，重复释放和晚到预扣都能读到该标记。Redis 释放成功但响应丢失的实验中，重试只补记 `released_at`，库存只恢复一次。 [hmdp-plus 库存装载][hmdp-reload] · [Miaosha Lua 预留与释放][miaosha-reservation] · [故障验收][miaosha-evidence]

## 对应的 Roadmap 阶段

- **S2 请求幂等与一人一单。** 参考 hmdp-plus 的一次性令牌和活动维度用户去重。沿用本项目的原请求号查询，把同号重试、令牌消费和换号重复购买分别验收。 [hmdp-plus 令牌脚本][hmdp-token] · [Roadmap S2][s2]
- **S5 分布式限流与多级缓存。** 参考 hmdp-plus 的 Redis 限流维度及券详情空值缓存和回源保护。保留 Guava 作为单实例实验基线，在双实例上核对共享配额。缓存改动以热点回源与跨实例失效实验为依据。 [hmdp-plus 限流处理][hmdp-limit] · [券详情查询][hmdp-cache] · [Roadmap S5][s5]
- **S6 性能对照。** 若比较同步确认与异步成单，固定负载、库存和限流规则，分别记录 HTTP 响应 P99、从请求到订单确认的 P99、成功成单 TPS、拒绝率与积压收敛时间。本文的 hmdp-plus 结论来自源码核对，Miaosha 的故障结果来自已记录的隔离实验。两种方案的吞吐和尾延迟待同口径实测。 [隔离实验][miaosha-evidence] · [Roadmap S6][s6]

[upstream]: https://github.com/java-up-up/hmdp-plus/tree/d1478997c22e23fa2feadeacdf9467c2547d6966
[hmdp-controller]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-core-service/src/main/java/org/javaup/controller/VoucherOrderController.java#L46-L74
[hmdp-limit]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-redis-tool-framework/hmdp-redis-rate-limit-framework/src/main/java/org/javaup/execute/RedisRateLimitHandler.java
[hmdp-token]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-redis-tool-framework/hmdp-redis-rate-limit-framework/src/main/resources/lua/seckill_access_token.lua
[hmdp-reservation]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-core-service/src/main/resources/lua/seckillVoucher.lua
[hmdp-v2]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-core-service/src/main/java/org/javaup/service/impl/VoucherOrderServiceImpl.java#L313-L386
[hmdp-send]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-mq-framework/hmdp-mq-producer-framework/src/main/java/org/javaup/AbstractProducerHandler.java#L53-L94
[hmdp-consumer]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-core-service/src/main/java/org/javaup/kafka/consumer/SeckillVoucherConsumer.java
[hmdp-order]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-core-service/src/main/java/org/javaup/service/impl/VoucherOrderServiceImpl.java#L470-L520
[hmdp-producer]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-core-service/src/main/java/org/javaup/kafka/producer/SeckillVoucherProducer.java#L34-L47
[hmdp-rollback]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-core-service/src/main/resources/lua/seckillVoucherRollBack.lua
[hmdp-cache]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-core-service/src/main/java/org/javaup/service/impl/SeckillVoucherServiceImpl.java#L63-L130
[hmdp-reload]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-core-service/src/main/java/org/javaup/service/impl/SeckillVoucherServiceImpl.java#L132-L164
[hmdp-reconcile]: https://github.com/java-up-up/hmdp-plus/blob/d1478997c22e23fa2feadeacdf9467c2547d6966/hmdp-core-service/src/main/java/org/javaup/service/impl/ReconciliationTaskServiceImpl.java
[miaosha-config]: ../../src/main/resources/application.yml
[miaosha-controller]: ../../src/main/java/com/imooc/miaoshaproject/controller/OrderController.java
[miaosha-producer]: ../../src/main/java/com/imooc/miaoshaproject/mq/MqProducer.java
[miaosha-order]: ../../src/main/java/com/imooc/miaoshaproject/service/impl/OrderServiceImpl.java
[miaosha-consume]: ../../src/main/java/com/imooc/miaoshaproject/service/impl/StockConsumeService.java
[miaosha-claim]: ../../sql/upgrade-002-order-request-id.sql
[miaosha-reservation]: ../../src/main/resources/redis/stock-reservation.lua
[miaosha-recovery]: ../../src/main/java/com/imooc/miaoshaproject/service/impl/StockRecoveryService.java
[miaosha-boundary]: ../narrative/order-mq-recovery.md
[miaosha-evidence]: ../build-logs/2026-12-05-01-order-mq-recovery.md#4-各阶段验收
[s2]: ../roadmap/roadmap-v2.md#s2--请求幂等和购买业务规则p0
[s5]: ../roadmap/roadmap-v2.md#s5--可观测性限流与性能工程p1但对最终项目必做
[s6]: ../roadmap/roadmap-v2.md#s6--可靠性实验压测与交付验收p0
