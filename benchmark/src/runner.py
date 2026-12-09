"""
并发调度与执行引擎：统一控制并发数、速率和指标采集。
"""
import asyncio
import time
from collections import defaultdict
from dataclasses import dataclass, field
from typing import Awaitable, Callable, DefaultDict, List, Optional


@dataclass
class RequestResult:
    """单个请求的结果。"""

    success: bool
    status_code: int
    response_time_ms: float
    error: Optional[str] = None
    business_status: Optional[str] = None  # success / fail / pending / rate_limited / sold_out


@dataclass
class RunnerMetrics:
    """运行指标汇总。"""

    total_requests: int = 0
    success_count: int = 0
    fail_count: int = 0
    rate_limited_count: int = 0
    sold_out_count: int = 0
    pending_count: int = 0
    response_times_ms: List[float] = field(default_factory=list)
    errors: DefaultDict[str, int] = field(default_factory=lambda: defaultdict(int))
    start_time: float = 0
    end_time: float = 0

    @property
    def elapsed_seconds(self) -> float:
        return max(0.0, self.end_time - self.start_time)

    @property
    def qps(self) -> float:
        if self.elapsed_seconds <= 0:
            return 0
        return self.total_requests / self.elapsed_seconds

    @property
    def avg_response_time_ms(self) -> float:
        if not self.response_times_ms:
            return 0
        return sum(self.response_times_ms) / len(self.response_times_ms)

    def percentile(self, p: float) -> float:
        """计算响应时间百分位数，p 为 0-100。"""
        if not self.response_times_ms:
            return 0
        if not 0 <= p <= 100:
            raise ValueError("百分位数必须在 0 到 100 之间")
        sorted_times = sorted(self.response_times_ms)
        k = (len(sorted_times) - 1) * p / 100
        floor_index = int(k)
        ceil_index = min(floor_index + 1, len(sorted_times) - 1)
        return sorted_times[floor_index] + (k - floor_index) * (
            sorted_times[ceil_index] - sorted_times[floor_index]
        )

    @property
    def p95_ms(self) -> float:
        return self.percentile(95)

    @property
    def p99_ms(self) -> float:
        return self.percentile(99)


class Runner:
    """并发执行器。"""

    def __init__(self, concurrency: int = 100, target_rps: float = 0):
        if concurrency < 1:
            raise ValueError("concurrency 必须大于 0")
        if target_rps < 0:
            raise ValueError("target_rps 不能小于 0")
        self.concurrency = concurrency
        self.target_rps = target_rps
        self._semaphore = asyncio.Semaphore(concurrency)
        self._metrics = RunnerMetrics()
        self._rate_lock: Optional[asyncio.Lock] = None
        self._next_rate_slot = 0.0

    async def _wait_for_rate_slot(self):
        """按固定间隔安排请求开始时间，不创建跨运行泄漏的后台任务。"""
        if self.target_rps <= 0:
            return
        if self._rate_lock is None:
            raise RuntimeError("Runner 尚未开始运行")

        async with self._rate_lock:
            now = asyncio.get_running_loop().time()
            slot = max(now, self._next_rate_slot)
            self._next_rate_slot = slot + 1.0 / self.target_rps
        if slot > now:
            await asyncio.sleep(slot - now)

    async def _execute_one(
        self,
        task: Callable[[], Awaitable[RequestResult]],
    ) -> RequestResult:
        """执行单个任务，带并发和速率控制。"""
        async with self._semaphore:
            await self._wait_for_rate_slot()
            start = time.perf_counter()
            try:
                result = await task()
                if not isinstance(result, RequestResult):
                    raise TypeError("压测任务必须返回 RequestResult")
                return result
            except Exception as exc:
                return RequestResult(
                    success=False,
                    status_code=0,
                    response_time_ms=(time.perf_counter() - start) * 1000,
                    error=str(exc),
                )

    def _record_result(self, result: RequestResult):
        """记录单个请求结果。"""
        self._metrics.total_requests += 1
        self._metrics.response_times_ms.append(result.response_time_ms)

        if result.error:
            self._metrics.errors[result.error] += 1

        if result.business_status == "rate_limited":
            self._metrics.rate_limited_count += 1
        elif result.business_status == "sold_out":
            self._metrics.sold_out_count += 1
        elif result.business_status == "pending":
            self._metrics.pending_count += 1
        elif result.success:
            self._metrics.success_count += 1
        else:
            self._metrics.fail_count += 1

    async def run(
        self,
        tasks: List[Callable[[], Awaitable[RequestResult]]],
        on_progress: Optional[Callable[[int, int], None]] = None,
    ) -> RunnerMetrics:
        """
        并发执行所有任务，返回汇总指标。

        Args:
            tasks: 任务列表，每个任务返回 RequestResult。
            on_progress: 进度回调，参数为 completed、total。
        """
        self._metrics = RunnerMetrics(start_time=time.perf_counter())
        self._rate_lock = asyncio.Lock() if self.target_rps > 0 else None
        self._next_rate_slot = 0.0
        total = len(tasks)
        completed = 0

        if total == 0:
            self._metrics.end_time = time.perf_counter()
            if on_progress:
                on_progress(0, 0)
            return self._metrics

        async def wrapped_task(task: Callable[[], Awaitable[RequestResult]]):
            nonlocal completed
            result = await self._execute_one(task)
            self._record_result(result)
            completed += 1
            if on_progress:
                on_progress(completed, total)
            return result

        await asyncio.gather(*(wrapped_task(task) for task in tasks))
        self._metrics.end_time = time.perf_counter()
        return self._metrics


def parse_business_status(response: dict) -> str:
    """
    从下单响应解析业务状态。

    当前后端使用 status=success、status=pending 或 status=fail，失败码为
    30001（库存不足）、30003（限流）和 30004（队列繁忙）。
    """
    if not isinstance(response, dict):
        return "fail"

    status = str(response.get("status", "")).lower()
    if status == "success":
        return "success"
    if status == "pending":
        return "pending"

    data = response.get("data")
    if not isinstance(data, dict):
        return "fail"

    state = str(data.get("state", "")).lower()
    if state == "success":
        return "success"
    if state == "pending":
        return "pending"

    err_code = data.get("errCode")
    try:
        err_code = int(err_code)
    except (TypeError, ValueError):
        return "fail"

    if err_code == 30003:
        return "rate_limited"
    if err_code == 30004:
        return "rate_limited"
    if err_code == 30001:
        return "sold_out"
    return "fail"
