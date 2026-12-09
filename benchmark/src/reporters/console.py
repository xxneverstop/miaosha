"""
控制台实时输出报告。
"""
import sys
from typing import Optional
from runner import RunnerMetrics


class ConsoleReporter:
    """控制台报告器。"""

    def __init__(self, total_requests: int):
        self.total_requests = total_requests
        self._last_reported = 0

    def report_progress(self, completed: int, total: int):
        """报告进度。"""
        percent = completed * 100 / total
        bar_length = 40
        filled = int(bar_length * completed / total)
        bar = "=" * filled + "-" * (bar_length - filled)
        sys.stdout.write(f"\r进度: [{bar}] {percent:.1f}% ({completed}/{total})")
        sys.stdout.flush()

    def report_metrics(self, metrics: RunnerMetrics):
        """报告最终指标。"""
        print("\n")
        print("=" * 60)
        print("压测结果汇总")
        print("=" * 60)
        print(f"总请求数:     {metrics.total_requests}")
        print(f"成功:         {metrics.success_count}")
        print(f"失败:         {metrics.fail_count}")
        print(f"限流拒绝:     {metrics.rate_limited_count}")
        print(f"售罄拒绝:     {metrics.sold_out_count}")
        print(f"待确认:       {metrics.pending_count}")
        print("-" * 60)
        print(f"总耗时:       {metrics.elapsed_seconds:.2f} 秒")
        print(f"QPS:          {metrics.qps:.2f}")
        print(f"平均响应时间: {metrics.avg_response_time_ms:.2f} ms")
        print(f"P95:          {metrics.p95_ms:.2f} ms")
        print(f"P99:          {metrics.p99_ms:.2f} ms")
        print("=" * 60)

        if metrics.errors:
            print("\n错误统计:")
            for error, count in sorted(metrics.errors.items(), key=lambda x: -x[1]):
                print(f"  {error}: {count} 次")
