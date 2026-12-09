"""
压测工具 CLI 入口：从 YAML、环境变量和命令行读取参数。
"""
import argparse
import asyncio
import sys
from dataclasses import replace
from pathlib import Path
from typing import Optional

PROJECT_ROOT = Path(__file__).resolve().parents[1]
SRC_ROOT = Path(__file__).resolve().parent
if str(SRC_ROOT) not in sys.path:
    sys.path.insert(0, str(SRC_ROOT))

from config import BenchmarkConfig, load_config
from setup import TestDataSetup
from verifier import Verifier
from preflight import check_environment
from reporters.console import ConsoleReporter
from reporters.json_report import JsonReporter


SCENARIOS = {
    "multi_user": "scenarios.multi_user",
    "single_user": "scenarios.single_user",
    "repeat_request": "scenarios.repeat_request",
    "rate_limit": "scenarios.rate_limit",
    "oversell": "scenarios.oversell",
}


def parse_args() -> argparse.Namespace:
    """解析配置文件、数据准备和常用压测覆盖项。"""
    parser = argparse.ArgumentParser(description="Miaosha 压测工具")
    parser.add_argument(
        "--config",
        "-c",
        default=str(PROJECT_ROOT / "config.yaml"),
        help="YAML 配置文件路径",
    )
    parser.add_argument("--setup", action="store_true", help="创建测试用户并重置商品库存")
    parser.add_argument("--reset", action="store_true", help="仅重置商品库存和 Redis 压测缓存")
    parser.add_argument("--check", action="store_true", help="只读检查后端、数据库、活动及 Redis")

    parser.add_argument("--scenario", choices=SCENARIOS.keys(), default=None, help="覆盖场景")
    parser.add_argument("--target", default=None, help="覆盖单实例目标地址")
    parser.add_argument("--targets", nargs="+", default=None, help="覆盖多实例目标地址列表")
    parser.add_argument("--requests", type=int, default=None, help="覆盖请求数")
    parser.add_argument("--concurrency", type=int, default=None, help="覆盖并发数")
    parser.add_argument("--users", type=int, default=None, help="覆盖用户数")
    parser.add_argument("--item-id", type=int, default=None, help="覆盖商品 ID")
    parser.add_argument("--promo-id", type=int, default=None, help="覆盖活动 ID，0 表示普通下单")
    parser.add_argument("--amount", type=int, default=None, help="覆盖购买数量")
    parser.add_argument("--stock", type=int, default=None, help="覆盖重置库存")
    parser.add_argument("--target-rps", type=float, default=None, help="覆盖客户端目标 RPS")
    parser.add_argument("--settle-timeout", type=float, default=None, help="覆盖消息收敛等待秒数")

    token_group = parser.add_mutually_exclusive_group()
    token_group.add_argument(
        "--pre-fetch-token",
        dest="pre_fetch_token",
        action="store_true",
        default=None,
        help="压测前预取秒杀令牌",
    )
    token_group.add_argument(
        "--full-chain",
        dest="pre_fetch_token",
        action="store_false",
        help="首次下单时按需获取秒杀令牌",
    )
    return parser.parse_args()


def apply_overrides(config: BenchmarkConfig, args: argparse.Namespace) -> BenchmarkConfig:
    """应用命令行覆盖项并重新执行配置校验。"""
    values = {
        key: getattr(args, key)
        for key in (
            "scenario",
            "target",
            "requests",
            "concurrency",
            "users",
            "item_id",
            "promo_id",
            "amount",
            "stock",
            "target_rps",
            "settle_timeout",
            "pre_fetch_token",
        )
        if getattr(args, key) is not None
    }
    if args.targets is not None:
        values["targets"] = args.targets
    elif args.target is not None:
        # 单实例覆盖必须清除 YAML 中的多实例列表，否则 target 会被列表首项覆盖。
        values["targets"] = None
    return replace(config, **values)


def create_setup(config: BenchmarkConfig) -> TestDataSetup:
    """按配置创建数据准备器。"""
    return TestDataSetup(
        base_url=config.target,
        redis_host=config.redis.host,
        redis_port=config.redis.port,
        redis_password=config.redis.password,
        redis_db=config.redis.db,
        mysql_host=config.mysql.host,
        mysql_port=config.mysql.port,
        mysql_user=config.mysql.user,
        mysql_password=config.mysql.password,
        mysql_db=config.mysql.db,
    )


def create_verifier(config: BenchmarkConfig) -> Verifier:
    """按配置创建一致性校验器。"""
    return Verifier(
        redis_host=config.redis.host,
        redis_port=config.redis.port,
        redis_password=config.redis.password,
        redis_db=config.redis.db,
        mysql_host=config.mysql.host,
        mysql_port=config.mysql.port,
        mysql_user=config.mysql.user,
        mysql_password=config.mysql.password,
        mysql_db=config.mysql.db,
    )


async def run_scenario(config: BenchmarkConfig) -> bool:
    """执行指定场景并返回一致性校验是否通过。"""
    module = __import__(SCENARIOS[config.scenario], fromlist=["run"])
    scenario_run = module.run
    setup = create_setup(config)
    verifier: Optional[Verifier] = None

    try:
        initial_stock = await check_environment(config, setup)

        user_count = 1 if config.scenario in {"single_user", "repeat_request"} else config.users
        print(f"正在创建 {user_count} 个测试用户...")
        users = await setup.create_test_users(user_count)
        print(f"成功创建 {len(users)} 个用户")

        verifier = create_verifier(config)
        baseline = verifier.snapshot(config.item_id)
        print(f"初始化库存: {initial_stock}")
        print(f"开始执行场景: {config.scenario}")
        print(f"目标: {', '.join(config.target_urls())}")
        print(
            f"请求数: {config.requests}, 并发数: {config.concurrency}, "
            f"用户数: {len(users)}"
        )

        result = await scenario_run(config, users)
        metrics = result["metrics"]

        if config.console_output:
            ConsoleReporter(metrics.total_requests).report_metrics(metrics)

        print("\n等待订单和库存消息收敛...")
        verifier.wait_for_settle(
            config.item_id,
            baseline,
            initial_stock,
            timeout_seconds=config.settle_timeout,
        )
        consistency = verifier.verify(
            config.item_id,
            initial_stock,
            baseline=baseline,
        )

        print(f"Redis 库存: {consistency.actual_redis_stock} (预期: {consistency.expected_final_stock})")
        print(f"MySQL 库存: {consistency.actual_mysql_stock} (预期: {consistency.expected_final_stock})")
        print(f"订单行数: {consistency.order_count}")
        print(f"购买件数: {consistency.ordered_quantity}")
        print(f"销量增量: {consistency.sales_count}")
        print(f"库存流水: {consistency.stock_log_count}")
        print(f"消费记录: {consistency.stock_consume_log_count}")
        print(f"待确认流水: {consistency.pending_stock_log_count}")
        print(f"超卖数量: {consistency.oversell_count}")
        print(f"一致性: {'通过' if consistency.all_consistent else '失败'}")
        idempotent = config.scenario != "repeat_request" or consistency.order_count == 1
        if config.scenario == "repeat_request":
            print(f"重复请求幂等: {'通过' if idempotent else '失败'}")

        if config.json_report:
            config_dict = {
                "target": config.target,
                "targets": config.target_urls(),
                "scenario": config.scenario,
                "requests": config.requests,
                "concurrency": config.concurrency,
                "users": len(users),
                "item_id": config.item_id,
                "promo_id": config.promo_id,
                "amount": config.amount,
                "pre_fetch_token": config.pre_fetch_token,
                "target_rps": config.target_rps,
                "settle_timeout": config.settle_timeout,
                "initial_stock": initial_stock,
            }
            report_path = JsonReporter(config.output_dir).generate(
                metrics,
                consistency,
                config_dict,
                config.scenario,
            )
            print(f"\nJSON 报告: {report_path}")
        return consistency.all_consistent and idempotent
    finally:
        if verifier is not None:
            verifier.close()
        setup.close()


async def run_setup(config: BenchmarkConfig, create_users: bool):
    """执行数据准备命令。"""
    setup = create_setup(config)
    try:
        if create_users:
            print(f"正在创建 {config.users} 个测试用户...")
            users = await setup.create_test_users(config.users)
            print(f"创建 {len(users)} 个用户")
        await setup.reset_test_data(config.item_id, config.stock, config.promo_id)
        print(f"重置商品 {config.item_id} 库存为 {config.stock}")
    finally:
        setup.close()


async def run_check(config: BenchmarkConfig):
    """只读检查运行环境，供正式压测前单独调用。"""
    setup = create_setup(config)
    try:
        stock = await check_environment(config, setup)
        print(f"检查通过：{len(config.target_urls())} 个后端目标，商品 {config.item_id} 库存 {stock}，Redis DB {config.redis.db}")
    finally:
        setup.close()


def main():
    """主入口。"""
    args = parse_args()
    config_path = Path(args.config)
    if not config_path.is_absolute() and not config_path.exists():
        config_path = PROJECT_ROOT / config_path
    config = apply_overrides(load_config(str(config_path)), args)

    if args.check:
        asyncio.run(run_check(config))
        return

    if args.setup or args.reset:
        asyncio.run(run_setup(config, create_users=args.setup))
        return

    if not asyncio.run(run_scenario(config)):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
