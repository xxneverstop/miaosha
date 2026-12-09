"""压测工具关键路径的离线回归测试。"""
import asyncio
import argparse
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, MagicMock, Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))

from config import BenchmarkConfig, load_config
from main import apply_overrides
from preflight import check_environment
from reporters.json_report import JsonReporter
from runner import RequestResult, Runner
from setup import TestDataSetup
from verifier import ConsistencyReport, ConsistencySnapshot, Verifier


class BenchmarkTests(unittest.TestCase):
    def test_local_config_matches_backend_ports_and_redis_db(self):
        """默认压测配置必须连接 Windows 宿主机映射端口及后端使用的 Redis DB。"""
        with patch.dict(os.environ, {}, clear=True):
            config = load_config(str(Path(__file__).resolve().parents[1] / "config.yaml"))
        self.assertEqual((config.mysql.port, config.redis.port, config.redis.db), (13306, 16379, 10))

    def test_single_target_override_clears_multi_target_list(self):
        original = BenchmarkConfig(targets=["http://localhost:18091", "http://localhost:18092"])
        args = argparse.Namespace(**{key: None for key in (
            "scenario", "target", "targets", "requests", "concurrency", "users",
            "item_id", "promo_id", "amount", "stock", "target_rps",
            "settle_timeout", "pre_fetch_token"
        )})
        args.target = "http://localhost:19000"
        self.assertEqual(apply_overrides(original, args).target_urls(), ["http://localhost:19000"])

    def test_preflight_checks_each_target_before_writing(self):
        """多实例目标都要通过后端探测，再检查共享数据库和 Redis。"""
        config = BenchmarkConfig(targets=["http://localhost:18091", "http://localhost:18092"])
        setup = Mock()
        cursor = Mock()
        cursor.fetchall.return_value = [(name,) for name in ("user_id", "request_id", "promo_id", "order_id")]
        cursor.fetchone.side_effect = [("uk_user_request",), ("stock_consume_log",), (6, 1, 1)]
        setup.mysql_conn.cursor.return_value.__enter__ = Mock(return_value=cursor)
        setup.mysql_conn.cursor.return_value.__exit__ = Mock(return_value=None)
        setup.redis_client.ping.return_value = True
        setup.redis_client.get.return_value = "500"
        setup.get_mysql_stock.return_value = 100
        setup.get_redis_stock.return_value = 100
        response = Mock()
        response.json.return_value = {"status": "success"}
        http_client = AsyncMock()
        http_client.get.return_value = response
        http_client.__aenter__.return_value = http_client
        with patch("preflight.httpx.AsyncClient", return_value=http_client):
            stock = asyncio.run(check_environment(config, setup))
        self.assertEqual(stock, 100)
        self.assertEqual([call.args[0] for call in http_client.get.call_args_list], [
            "http://localhost:18091/item/list", "http://localhost:18092/item/list"
        ])

    def test_runner_sends_exact_requested_count(self):
        """非并发数整数倍的请求也必须全部执行。"""
        calls = []

        async def task():
            calls.append(1)
            return RequestResult(True, 200, 1.0, business_status="success")

        metrics = asyncio.run(Runner(concurrency=3).run([task] * 7))
        self.assertEqual((len(calls), metrics.total_requests, metrics.success_count), (7, 7, 7))

    def test_oversell_requires_one_user_per_request(self):
        with self.assertRaisesRegex(ValueError, "users 不少于 requests"):
            BenchmarkConfig(scenario="oversell", users=2, requests=3)

    def test_settle_waits_for_mysql_stock(self):
        """订单已出现但 MQ 尚未扣减 MySQL 时，不应因两次快照相同提前结束。"""
        baseline = ConsistencySnapshot(0, 0, 0, 0, 0, 0)
        current = ConsistencySnapshot(1, 2, 2, 1, 1, 0)
        verifier = Verifier.__new__(Verifier)
        verifier.snapshot = Mock(return_value=current)
        verifier.get_mysql_stock = Mock(side_effect=[10, 10, 8, 8])
        verifier.get_redis_stock = Mock(return_value=8)
        verifier.wait_for_settle(6, baseline, 10, timeout_seconds=1, poll_interval=0)
        self.assertEqual(verifier.get_mysql_stock.call_count, 4)

    def test_json_report_keeps_quantity_and_idempotency(self):
        consistency = ConsistencyReport(10, 6, 6, 6, 2, 4, 4, 2, 2, 0)
        with tempfile.TemporaryDirectory() as output_dir:
            path = JsonReporter(output_dir).generate(
                asyncio.run(Runner().run([])), consistency, {}, "repeat_request"
            )
            report = json.loads(Path(path).read_text(encoding="utf-8"))
        self.assertEqual(report["consistency"]["ordered_quantity"], 4)
        self.assertEqual(report["consistency"]["pending_stock_log_count"], 0)
        self.assertFalse(report["consistency"]["idempotent"])

    def test_reset_keeps_historical_sales_and_accepts_unchanged_stock(self):
        """库存值未变化时仍允许重置，历史销量不得被清零。"""
        cursor = Mock()
        cursor.rowcount = 0
        cursor.fetchone.return_value = (1,)
        connection = MagicMock()
        connection.cursor.return_value.__enter__.return_value = cursor
        setup = TestDataSetup.__new__(TestDataSetup)
        setup.mysql_conn = connection
        setup.ensure_redis_stock = Mock()
        asyncio.run(setup.reset_test_data(6, 10, 1))
        self.assertEqual([call.args[0] for call in cursor.execute.call_args_list], [
            "UPDATE item_stock SET stock = %s WHERE item_id = %s",
            "SELECT 1 FROM item_stock WHERE item_id = %s",
        ])
        connection.commit.assert_called_once()


if __name__ == "__main__":
    unittest.main()
