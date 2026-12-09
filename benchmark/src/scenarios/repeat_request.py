"""
同一购买请求重复提交场景：验证 requestId 幂等性。
"""
import time
import uuid
from typing import Any, Dict, List

from client import UserSession
from config import BenchmarkConfig
from runner import RequestResult, Runner, parse_business_status
from scenarios.common import prepared_sessions


async def repeat_order_task(
    session: UserSession,
    item_id: int,
    amount: int,
    promo_id: int,
    request_id: str,
) -> RequestResult:
    """使用同一个 requestId 重复提交下单请求。"""
    start = time.perf_counter()
    try:
        response = await session.create_order(item_id, amount, promo_id, request_id)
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
    """执行固定 requestId 的重复提交场景。"""
    async with prepared_sessions(config, users) as sessions:
        session = sessions[0]
        fixed_request_id = str(uuid.uuid4())
        tasks = [
            lambda: repeat_order_task(
                session,
                config.item_id,
                config.amount,
                config.promo_id,
                fixed_request_id,
            )
            for _ in range(config.requests)
        ]
        metrics = await Runner(
            concurrency=config.concurrency,
            target_rps=config.target_rps,
        ).run(tasks)
        return {
            "metrics": metrics,
            "session": session,
            "request_id": fixed_request_id,
        }
