"""压测前只读检查后端、测试库、活动及 Redis 库存。"""
from typing import TYPE_CHECKING

import httpx

from config import BenchmarkConfig

if TYPE_CHECKING:
    from setup import TestDataSetup


async def check_environment(config: BenchmarkConfig, setup: "TestDataSetup") -> int:
    """检查每个目标实例和共享依赖，返回本轮初始库存；失败时不写入测试数据。"""
    async with httpx.AsyncClient(timeout=5.0) as client:
        for target in config.target_urls():
            try:
                response = await client.get(f"{target}/item/list")
                response.raise_for_status()
                if response.json().get("status") != "success":
                    raise ValueError("商品接口未返回业务成功")
            except (httpx.HTTPError, ValueError) as exc:
                raise RuntimeError(f"后端 {target} 未就绪：{exc}") from exc

    with setup.mysql_conn.cursor() as cursor:
        cursor.execute("SHOW COLUMNS FROM stock_log")
        columns = {row[0] for row in cursor.fetchall()}
        if not {"user_id", "request_id", "promo_id", "order_id"}.issubset(columns):
            raise RuntimeError("测试库缺少 stock_log 请求幂等字段，请核对 upgrade-002")
        cursor.execute("SHOW INDEX FROM stock_log WHERE Key_name = 'uk_user_request'")
        if cursor.fetchone() is None:
            raise RuntimeError("测试库缺少 uk_user_request 唯一索引，请核对 upgrade-002")
        cursor.execute("SHOW TABLES LIKE 'stock_consume_log'")
        if cursor.fetchone() is None:
            raise RuntimeError("测试库缺少 stock_consume_log，请核对 upgrade-001")
        if config.promo_id is not None:
            cursor.execute(
                "SELECT item_id, start_date <= NOW(), end_date > NOW() FROM promo WHERE id = %s",
                (config.promo_id,),
            )
            promo = cursor.fetchone()
            if promo is None or promo[0] != config.item_id or not promo[1] or not promo[2]:
                raise RuntimeError("活动不存在、商品不匹配或不在活动时间内")

    if not setup.redis_client.ping():
        raise RuntimeError("Redis 未就绪")
    stock = setup.get_mysql_stock(config.item_id)
    if stock < 0:
        raise RuntimeError(f"商品 {config.item_id} 不存在库存记录")
    if setup.get_redis_stock(config.item_id) != stock:
        raise RuntimeError("Redis DB 与 MySQL 库存不一致；确认消息收敛后再显式 --reset 或发布活动")
    if config.promo_id is not None and setup.redis_client.get(
        f"promo_door_count_{config.promo_id}"
    ) is None:
        raise RuntimeError("活动大闸未预热；在空闲测试环境发布活动或执行 --reset")
    return stock
