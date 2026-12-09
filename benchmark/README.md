# Miaosha Benchmark 压测工具

对当前秒杀接口发送并发请求，并按压测前后的数据增量核对 Redis、MySQL 库存、订单和销量。仅在隔离测试环境使用，先确认应用、MySQL、Redis 和 RocketMQ 正常运行，且已应用 `stock_consume_log` 与 `requestId` 所需数据库迁移。

## 运行

```bash
cd benchmark
pip install -r requirements.txt
python src/main.py --help
```

先编辑 `config.yaml` 中的商品、活动、数据库和 Redis 参数。`item_id` 必须是测试库中已存在的商品，活动下单还要求活动正在进行。Spring Boot 不会自动加载仓库根目录的 `.env`。可用 `REDIS_PASSWORD`、`MYSQL_PASSWORD` 等环境变量覆盖本地配置。

本机默认配置已按 [Windows 后端与 Docker 依赖指南](../docs/develop/本机开发运行指南-Windows后端与Docker依赖.md) 对齐：后端 `localhost:18091`，MySQL `127.0.0.1:13306`，Redis `127.0.0.1:16379` 且使用 **DB 10**。RocketMQ 由后端连接 NameServer `127.0.0.1:19876` 和 Broker 的 `10911`、`10909`，benchmark 不直接连接 MQ。已有测试库还需要应用 `sql/upgrade-001-stock-consume-log.sql` 和 `sql/upgrade-002-stock-log-request-id.sql`；压测工具只检查表结构，不自动执行迁移。本机当前已存在消费记录表，但 `stock_log` 仍缺少 upgrade-002 的字段和唯一索引；请先在数据库客户端对本地 `miaosha` 库手动执行该现成迁移文件。

在指南所述 Docker 容器和 Windows 后端启动后，另开 PowerShell，在该窗口设置**已有容器的现用密码**并执行：

```powershell
Set-Location D:\workspace\dianshangmiaosha\benchmark
$env:MYSQL_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host 'MySQL 现用密码' -AsSecureString)).Password
$env:REDIS_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host 'Redis 现用密码' -AsSecureString)).Password
python src/main.py --check
python src/main.py --scenario repeat_request --requests 2 --concurrency 1
```

`--check` 是只读预检：逐个访问后端目标，检查数据库迁移、活动是否匹配且进行中、Redis DB 10 的库存和活动大闸，并确认 Redis 与 MySQL 库存一致。它不能替代指南第 4.8 节的 RocketMQ Topic 路由检查。检查失败时不会创建用户或订单。活动尚未预热时，在没有在途订单的测试环境按指南发布活动；需要重新设置测试库存时才显式执行下方 `--reset`。第一次联调用两次重复请求核对本轮只产生一笔订单，再增加请求数。默认后端限流为每实例 5 QPS，HTTP QPS 不等于业务成功 QPS。

```bash
# 显式重置测试商品的 MySQL/Redis 库存和活动大闸，不删除历史订单或清零累计销量
python src/main.py --reset --item-id 6 --stock 100 --promo-id 1

# 只发送下单请求；初始化用户登录和令牌获取不计入 QPS
python src/main.py --scenario multi_user --requests 1000 --concurrency 100 --users 100

# 同一用户多次下单，每次使用新的 requestId
python src/main.py --scenario single_user --requests 100

# 同一用户以相同 requestId 重复提交
python src/main.py --scenario repeat_request --requests 50

# 少量库存竞争；请先显式 --reset 设置库存
python src/main.py --scenario oversell --requests 200 --users 200

# 多实例直连，用户按实例轮询分配；当前服务端限流为每实例本地限流
python src/main.py --scenario rate_limit --targets http://localhost:18091 http://localhost:18092 --requests 500
```

以后启动第二个后端实例时，让它与第一个实例共享同一 MySQL、Redis DB 10、RocketMQ，并监听另一个 HTTP 端口，然后用 `--targets` 列出所有实例。预检会逐个探测，用户会固定分配给一个实例，避免测试期间的目标切换。配置文件也支持 `targets` 列表或逗号分隔的 `BENCH_TARGETS`；显式 `--target` 可切回单实例。若需测试真正的全局限流，必须在后端启用并配置 `miaosha.global-rate-limit-enabled`；默认是每实例本地限流。

每次场景运行会在 MySQL 新建测试用户，登录后开始计时。`--setup` 会创建指定数量用户并重置库存，`--reset` 只重置库存；二者均不会紧接着运行场景。普通场景不会自动重置库存。若 Redis 和 MySQL 库存不同，工具会报错；先确认旧消息已收敛，再决定是否重置。重置前必须停止其他写入，避免与真实订单或仍在消费的消息竞争。

`--pre-fetch-token`（默认）在计时前获取秒杀令牌；`--full-chain` 在第一次下单任务内按需获取令牌，但登录仍在计时前完成，且同一用户的并发请求只获取一次令牌。启用验证码时工具无法自动识别图片验证码，应在测试环境关闭 `miaosha.verify-code`。默认配置见 `config.yaml`，可用 `BENCH_*`、`REDIS_*`、`MYSQL_*` 环境变量或 CLI 参数覆盖；CLI 优先级最高。

控制台汇总请求、限流、售罄、pending、QPS 和延迟。JSON 报告默认写入 `results/`，同时记录本轮购买件数、库存流水和待确认流水。HTTP `success` 是接口响应成功次数；业务一致性按数据库本轮订单增量计算，二者可能因重复 `requestId`、超时或 pending 不同。工具等待异步库存消息收敛后核对库存，但同一商品有其他流量、前一轮消息仍在处理，或服务端未启用异步 MQ 同步时，报告不能单独证明本轮消息均已消费。`repeat_request` 的关键断言是本轮只产生一笔订单；检查报告中的 `order_count`，不能把多次成功响应当成多笔订单。
