"""各压测场景共用的会话初始化逻辑。"""
from contextlib import asynccontextmanager
from typing import AsyncIterator, List, Sequence, Tuple

from client import MiaoshaClientPool, UserSession, create_sessions
from config import BenchmarkConfig


@asynccontextmanager
async def prepared_sessions(
    config: BenchmarkConfig,
    users: Sequence[Tuple[str, str]],
) -> AsyncIterator[List[UserSession]]:
    """打开目标客户端、完成登录和可选令牌预取，并在场景结束后统一关闭。"""
    async with MiaoshaClientPool(config.target_urls()) as pool:
        sessions = await create_sessions(
            pool,
            users,
            config.item_id,
            config.promo_id,
            config.pre_fetch_token,
        )
        yield sessions
