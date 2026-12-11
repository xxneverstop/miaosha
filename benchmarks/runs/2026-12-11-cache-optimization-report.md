# 商品详情缓存三项优化：前后实测

## 测试口径

使用 `scripts/cache_read_benchmark.py` 建立一次性 MySQL、Redis 和独立 MQ Topic。原业务库只读表结构；订单、库存、销量均写入一次性库。每轮清空相关缓存并统计临时 MySQL 的业务商品 SELECT。商品 ID 为 420001，初始库存 80。原始 SQL 日志未归档；每个结果目录保存 `summary.json`、`requests.csv`、JAR SHA256 和参数。

热点与查无场景各重复 3 轮。表内 `20→1` 表示每轮请求数相同，MySQL 商品查询由 20 次变为 1 次。成功与错误响应均按预期校验。

## 1. 热点商品冷读

| 场景 | 改前 SQL/轮 | 改后 SQL/轮 | 结论 |
| --- | ---: | ---: | --- |
| 单实例，20 并发 | 20、20、20 | 1、1、1 | 同实例同 Key 合并加载 |
| 双实例，各 20 并发 | 40、40、40 | 2、2、2 | 每实例各加载一次 |

[单实例改前](cache-before-hot-single-20261211-153044-d219/summary.json) · [单实例改后](cache-after-hot-single-20261211-153613-3e1e/summary.json) · [双实例改前](cache-before-hot-dual-20261211-153227-19a3/summary.json) · [双实例改后](cache-after-hot-dual-20261211-153755-e963/summary.json)

单实例 P95 三轮分别为改前 299/835/892 ms、改后 187/944/971 ms。延迟波动较大，不能据此声称稳定提速。可确认的收益是减少重复 MySQL 查询。

## 2. 不存在商品的重复读取

每轮先连续请求 50 次，再清除标记并并发请求 20 次。表内数据是三轮各自的 MySQL 商品查询次数。

| 模式 | 连续 50 次：改前→改后 | 并发 20 次：改前→改后 |
| --- | --- | --- |
| `multi-level` | 50/50/50 → 1/1/1 | 20/20/20 → 1/1/1 |
| `redis-only` | 50/50/50 → 1/1/1 | 20/20/20 → 12/17/19 |
| `none` | 50/50/50 → 50/50/50 | 20/20/20 → 20/20/20 |

[多级改前](cache-before-missing-multi-20261211-153948-1c75/summary.json) · [多级改后](cache-after-missing-multi-20261211-154924-1a7c/summary.json) · [仅 Redis 改前](cache-before-missing-redis-20261211-154142-4779/summary.json) · [仅 Redis 改后](cache-after-missing-redis-20261211-155153-4697/summary.json) · [无缓存改前](cache-before-missing-none-20261211-154320-2c58/summary.json) · [无缓存改后](cache-after-missing-none-20261211-155410-b6a6/summary.json)

`redis-only` 没有本地原子加载，首次并发仍可能重复查库。真实创建商品后，提交回调清除查无标记，新商品可见。人为缩短标记 TTL 后，再次请求会重新查库。[创建与过期记录](cache-after-missing-expiry-20261211-161751-bf2e/summary.json)

## 3. 真实下单后的销量

改前和改后各创建 3 笔真实订单。每笔都经 Redis 扣库存、订单事务更新 MySQL 销量，再由 MQ 消费者同步 MySQL 库存。改前使用执行前提交代码构建的 JAR；两边的 `summary.json` 均记录了实际 JAR SHA256。

| 指标 | 改前 | 改后 |
| --- | --- | --- |
| 提交后的详情销量 | 观察 10 秒仍为 0 | 0.639/0.639/0.633 秒显示 1/2/3 |
| 每轮详情额外商品 SELECT | 0 | 1 |
| 第 3 笔后 Redis/MySQL 库存 | 77/77 | 77/77 |
| 第 3 笔后 MQ 消费记录 | 3 | 3 |

[改前订单记录](cache-before-sales-fair-20261211-161032-b5d7/summary.json) · [改后订单记录](cache-after-sales-fair-20261211-161404-3ca2/summary.json) · [最终销量断言](cache-final-sales-assert-20261211-162212-faf3/summary.json)

销量缓存的 TTL 是 2 秒，不保证每单即时可见。最终代码的 20 并发冷读每轮有 2 次商品 SELECT：一次加载商品资料，一次加载销量。[最终冷读记录](cache-final-hot-with-sales-20261211-161906-cf54/summary.json)

## 结果范围

这些是本机隔离环境的结果，不是生产吞吐承诺。结果目录中另有查询日志计数校准、数据库连接失败后的重试和销量脚本校准记录；它们不计入以上前后对照。基线和最终 JAR 的哈希保存在对应 `summary.json` 中。
