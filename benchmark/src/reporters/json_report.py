"""
JSON 结构化报告输出。
"""
import json
import subprocess
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional
from runner import RunnerMetrics
from verifier import ConsistencyReport


class JsonReporter:
    """JSON 报告生成器。"""

    def __init__(self, output_dir: str = "results"):
        self.output_dir = Path(output_dir)
        self.output_dir.mkdir(parents=True, exist_ok=True)

    def _get_git_commit(self) -> str:
        """获取当前 git commit hash。"""
        try:
            result = subprocess.run(
                ["git", "rev-parse", "--short", "HEAD"],
                capture_output=True, text=True, cwd=Path(__file__).resolve().parents[3]
            )
            return result.stdout.strip() if result.returncode == 0 else "unknown"
        except Exception:
            return "unknown"

    def generate(
        self,
        metrics: RunnerMetrics,
        consistency: Optional[ConsistencyReport],
        config: dict,
        scenario: str
    ) -> str:
        """
        生成 JSON 报告，返回文件路径。
        """
        now = datetime.now(timezone.utc).astimezone()
        timestamp = now.strftime("%Y%m%d_%H%M%S_%f")
        filename = f"benchmark_{scenario}_{timestamp}.json"
        filepath = self.output_dir / filename

        report = {
            "meta": {
                "timestamp": now.isoformat(),
                "git_commit": self._get_git_commit(),
                "scenario": scenario,
                "config": config
            },
            "performance": {
                "total_requests": metrics.total_requests,
                "success_count": metrics.success_count,
                "fail_count": metrics.fail_count,
                "rate_limited_count": metrics.rate_limited_count,
                "sold_out_count": metrics.sold_out_count,
                "pending_count": metrics.pending_count,
                "elapsed_seconds": round(metrics.elapsed_seconds, 2),
                "qps": round(metrics.qps, 2),
                "avg_response_time_ms": round(metrics.avg_response_time_ms, 2),
                "p95_ms": round(metrics.p95_ms, 2),
                "p99_ms": round(metrics.p99_ms, 2)
            },
            "errors": dict(metrics.errors)
        }

        if consistency:
            report["consistency"] = {
                "initial_stock": consistency.initial_stock,
                "expected_final_stock": consistency.expected_final_stock,
                "actual_redis_stock": consistency.actual_redis_stock,
                "actual_mysql_stock": consistency.actual_mysql_stock,
                "order_count": consistency.order_count,
                "ordered_quantity": consistency.ordered_quantity,
                "sales_count": consistency.sales_count,
                "stock_log_count": consistency.stock_log_count,
                "stock_consume_log_count": consistency.stock_consume_log_count,
                "pending_stock_log_count": consistency.pending_stock_log_count,
                "oversell_count": consistency.oversell_count,
                "redis_stock_consistent": consistency.redis_stock_consistent,
                "mysql_stock_consistent": consistency.mysql_stock_consistent,
                "sales_consistent": consistency.sales_consistent,
                "all_consistent": consistency.all_consistent
            }
            if scenario == "repeat_request":
                report["consistency"]["idempotent"] = consistency.order_count == 1

        with open(filepath, "x", encoding="utf-8") as f:
            json.dump(report, f, ensure_ascii=False, indent=2)

        return str(filepath)
