"""
多用户并发抢购场景：多个用户同时竞争有限库存。
"""
import time
from typing import Any, Dict, List

from client import UserSession
from config import BenchmarkConfig
from runner import RequestResult, Runner, parse_business_status
from scenarios.common import prepared_sessions


async def order_task(
    session: UserSession,
    item_id: int,
    amount: int,
    promo_id: int,
) -> RequestResult:
    """执行一次下单请求并转换为统一结果。"""
    start = time.perf_counter()
    try:
        response = await session.create_order(item_id, amount, promo_id)
        business_status = parse_business_status(response)
        return RequestResult(
            success=business_status == "success",
            status_code=int(response.get("_http_status", 200)),
            response_time_ms=(time.perf_counter() - start) * 1000,
            business_status=business_status,
        )
    except Exception as exc:
        return RequestResult(
            success=False,
            status_code=0,
            response_time_ms=(time.perf_counter() - start) * 1000,
            error=str(exc),
        )


async def run(config: BenchmarkConfig, users: List[tuple]) -> Dict[str, Any]:
    """执行多用户并发抢购场景，任务总数严格等于 config.requests。"""
    async with prepared_sessions(config, users) as sessions:
        tasks = [
            lambda session=sessions[index % len(sessions)]: order_task(
                session, config.item_id, config.amount, config.promo_id
            )
            for index in range(config.requests)
        ]
        metrics = await Runner(
            concurrency=config.concurrency,
            target_rps=config.target_rps,
        ).run(tasks)
        return {"metrics": metrics, "sessions": sessions}
