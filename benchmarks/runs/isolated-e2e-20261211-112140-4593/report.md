# 2026-12-11 隔离端到端冒烟与下单 benchmark

## 结论

**通过。** 真实接口完成活动发布、16 个测试用户注册登录、秒杀令牌发放、冒烟下单及 200 次并发下单请求；订单、Redis/MySQL 库存、销量、MQ 消费记录最终一致。

## 环境与隔离

- 应用：本机 JDK 8、单实例、`mvn clean package -DskipTests` 构建的 JAR；代码有未提交修改，JAR SHA-256 见 [environment.json](environment.json)。
- MySQL：一次性 `mysql:5.7` 容器；只从原 `miaosha` 库读取**空表结构**，测试数据仅写入 `miaosha_bench`。Redis：一次性 `redis:5.0-alpine` 容器。测试后均已停止并删除。
- RocketMQ：复用本机 NameServer/Broker，创建独立临时 Topic；结束后已删除，未消费原 `stock_topic` 的历史消息。
- 测试商品 `420001`，活动 `700001`，初始库存 80；应用单实例下单限流 5 QPS，秒杀大闸和队列均开启。
- 运行入口：[run_isolated_e2e_benchmark.py](../../../scripts/run_isolated_e2e_benchmark.py)。运行需已有本机 Docker、RocketMQ、JDK 8、构建后的 JAR，并通过 `MYSQL_PASSWORD` 提供原库只读表结构导出所需凭证。

## 冒烟结果

- 无效发布口令被拒绝；首次发布返回 `published`，重复发布返回 `already-published`。
- 注册、登录和令牌发放完成；冒烟下单最终 `SUCCESS`，订单与库存流水见 [smoke.json](smoke.json)。
- MQ 消费后，MySQL 与 Redis 库存均从 80 变为 79；订单量、销量、成功流水和消费凭证均增加 1。

## Benchmark 结果

| 项目 | 实测值 |
| --- | ---: |
| 场景 | 单实例下单 |
| 逻辑请求 / 并发 / Ramp-Up | 200 / 20 / 3 秒 |
| 耗时 / 实际 HTTP 请求速率 | 3.201 秒 / 62.471 次每秒 |
| 业务成功 / 限流拒绝 | 7 / 193 |
| 响应 P50 / P95 / P99 | 1.420 / 2.524 / 41.939 毫秒 |
| 最终订单总数（含冒烟单） | 8 |

压测的 [逐请求 CSV](order.csv) 与 [汇总 JSON](order.summary.json) 已保存。CSV 共 200 行，无网络异常，`token_value` 全为空；登录令牌和秒杀令牌凭证文件只在运行时临时目录使用，未归档。

## 一致性验收

| 指标 | 测前 | 测后 | 增量 |
| --- | ---: | ---: | ---: |
| Redis 库存 | 80 | 72 | −8 |
| MySQL 库存 | 80 | 72 | −8 |
| MySQL 销量 | 0 | 8 | +8 |
| 订单件数 | 0 | 8 | +8 |
| 成功库存流水 | 0 | 8 | +8 |
| MQ 消费凭证 | 0 | 8 | +8 |

原始 [测前快照](before.json)、[测后快照](after.json) 和 [验收断言](verification.json) 可复核上述等式。

## 解释与边界

- 62.471 次每秒是**包含 193 次限流拒绝的 HTTP 请求速率**；它不是订单吞吐上限。当前单实例 5 QPS 限流决定业务成功量，本轮 7 个压测成功请求发生在约 3.2 秒窗口内。
- 本轮验证的是本机单实例、一次 200 请求的正确性与流量分类；未测多实例、长期稳定吞吐或独立压测机到服务器的网络性能。
- 实跑中发现旧构建产物导致注册时运行期编译错误；完整 `clean package` 后又发现 `LocalTransactionListener → OrderService → ItemService → MqProducer → LocalTransactionListener` 的启动循环依赖。已将 Listener 对订单服务的注入改为延迟解析，重建并通过本轮真实冒烟。先前失败试跑各自保留 `verification.json`，**不计入**上表。
- `LocalTransactionListenerTest` 使用 `mvn -q -Dtest=LocalTransactionListenerTest -DforkCount=0 test` 执行：5 个测试、0 失败。默认 fork 模式下旧版 Surefire 在本机 Windows 提前退出，故改用进程内模式；这不影响上述真实服务冒烟结果。
