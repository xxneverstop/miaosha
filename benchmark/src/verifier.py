"""
业务一致性校验：直接读取 Redis 和 MySQL，验证库存、订单和销量的一致性。
"""
import time
from dataclasses import dataclass
from typing import Optional

import pymysql
import redis


@dataclass(frozen=True)
class ConsistencySnapshot:
    """某个商品在单轮压测前后的数据库快照。"""

    order_count: int
    ordered_quantity: int
    sales_count: int
    stock_log_count: int
    stock_consume_log_count: int
    pending_stock_log_count: int


@dataclass
class ConsistencyReport:
    """单轮压测的一致性报告，数量字段均为相对基线的增量。"""

    initial_stock: int
    expected_final_stock: int
    actual_redis_stock: int
    actual_mysql_stock: int
    order_count: int
    ordered_quantity: int
    sales_count: int
    stock_log_count: int
    stock_consume_log_count: int
    pending_stock_log_count: int

    @property
    def oversell_count(self) -> int:
        """超卖数量，按实际购买件数计算。"""
        return max(0, self.ordered_quantity - self.initial_stock)

    @property
    def redis_stock_consistent(self) -> bool:
        """Redis 库存是否与成功订单扣减后的预期值一致。"""
        return self.actual_redis_stock == self.expected_final_stock

    @property
    def mysql_stock_consistent(self) -> bool:
        """MySQL 库存是否与成功订单扣减后的预期值一致。"""
        return self.actual_mysql_stock == self.expected_final_stock

    @property
    def sales_consistent(self) -> bool:
        """本轮销量增量是否等于本轮订单购买件数。"""
        return self.sales_count == self.ordered_quantity

    @property
    def all_consistent(self) -> bool:
        """所有关键一致性指标是否通过。"""
        return (
            self.oversell_count == 0
            and self.pending_stock_log_count == 0
            and self.redis_stock_consistent
            and self.mysql_stock_consistent
            and self.sales_consistent
        )


class Verifier:
    """业务一致性校验器。"""

    def __init__(
        self,
        redis_host: str = "localhost",
        redis_port: int = 6379,
        redis_password: Optional[str] = None,
        redis_db: int = 10,
        mysql_host: str = "localhost",
        mysql_port: int = 3306,
        mysql_user: str = "root",
        mysql_password: str = "",
        mysql_db: str = "miaosha",
    ):
        self.redis_client = redis.Redis(
            host=redis_host,
            port=redis_port,
            password=redis_password,
            db=redis_db,
            decode_responses=True,
        )
        self.mysql_conn = pymysql.connect(
            host=mysql_host,
            port=mysql_port,
            user=mysql_user,
            password=mysql_password,
            database=mysql_db,
            charset="utf8mb4",
            autocommit=True,
        )

    def close(self):
        """关闭 Redis 和 MySQL 连接。"""
        self.redis_client.close()
        self.mysql_conn.close()

    def get_redis_stock(self, item_id: int) -> int:
        """读取 Redis 库存。"""
        value = self.redis_client.get(f"promo_item_stock_{item_id}")
        return int(value) if value is not None else -1

    def get_mysql_stock(self, item_id: int) -> int:
        """读取 MySQL 库存。"""
        with self.mysql_conn.cursor() as cursor:
            cursor.execute(
                "SELECT stock FROM item_stock WHERE item_id = %s",
                (item_id,),
            )
            result = cursor.fetchone()
            return int(result[0]) if result else -1

    def get_order_count(self, item_id: int) -> int:
        """读取订单行数。"""
        with self.mysql_conn.cursor() as cursor:
            cursor.execute(
                "SELECT COUNT(*) FROM order_info WHERE item_id = %s",
                (item_id,),
            )
            result = cursor.fetchone()
            return int(result[0]) if result else 0

    def get_order_quantity(self, item_id: int) -> int:
        """读取订单购买件数，避免 amount 大于 1 时误判库存。"""
        with self.mysql_conn.cursor() as cursor:
            cursor.execute(
                "SELECT COALESCE(SUM(amount), 0) FROM order_info WHERE item_id = %s",
                (item_id,),
            )
            result = cursor.fetchone()
            return int(result[0]) if result else 0

    def get_sales(self, item_id: int) -> int:
        """读取商品累计销量。"""
        with self.mysql_conn.cursor() as cursor:
            cursor.execute(
                "SELECT sales FROM item WHERE id = %s",
                (item_id,),
            )
            result = cursor.fetchone()
            return int(result[0]) if result else 0

    def get_stock_log_count(self, item_id: int) -> int:
        """读取库存流水行数。"""
        with self.mysql_conn.cursor() as cursor:
            cursor.execute(
                "SELECT COUNT(*) FROM stock_log WHERE item_id = %s",
                (item_id,),
            )
            result = cursor.fetchone()
            return int(result[0]) if result else 0

    def get_stock_consume_log_count(self, item_id: int) -> int:
        """读取异步库存消费记录行数。"""
        with self.mysql_conn.cursor() as cursor:
            cursor.execute(
                """
                SELECT COUNT(*)
                FROM stock_consume_log scl
                JOIN stock_log sl ON scl.stock_log_id = sl.stock_log_id
                WHERE sl.item_id = %s
                """,
                (item_id,),
            )
            result = cursor.fetchone()
            return int(result[0]) if result else 0

    def get_pending_stock_log_count(self, item_id: int) -> int:
        """读取仍处于事务待确认状态的库存流水数。"""
        with self.mysql_conn.cursor() as cursor:
            cursor.execute(
                "SELECT COUNT(*) FROM stock_log WHERE item_id = %s AND status = 1",
                (item_id,),
            )
            result = cursor.fetchone()
            return int(result[0]) if result else 0

    def snapshot(self, item_id: int) -> ConsistencySnapshot:
        """读取一次完整数据库基线。"""
        return ConsistencySnapshot(
            order_count=self.get_order_count(item_id),
            ordered_quantity=self.get_order_quantity(item_id),
            sales_count=self.get_sales(item_id),
            stock_log_count=self.get_stock_log_count(item_id),
            stock_consume_log_count=self.get_stock_consume_log_count(item_id),
            pending_stock_log_count=self.get_pending_stock_log_count(item_id),
        )

    def wait_for_settle(
        self,
        item_id: int,
        baseline: ConsistencySnapshot,
        initial_stock: int,
        timeout_seconds: float = 10.0,
        poll_interval: float = 0.5,
    ) -> None:
        """
        等待新增流水完成状态收敛。

        订单本地事务提交和 MQ Consumer 扣减数据库库存存在异步间隔，立即读取会把
        正常的短暂中间态报告成不一致，因此要求 MySQL 库存追上本轮订单，
        且连续两次观察到相同状态、无新增 pending。
        """
        deadline = time.monotonic() + max(0.0, timeout_seconds)
        previous = None
        stable_samples = 0
        while True:
            current = self.snapshot(item_id)
            pending_delta = current.pending_stock_log_count - baseline.pending_stock_log_count
            signature = (
                current.order_count,
                current.ordered_quantity,
                current.sales_count,
                current.stock_log_count,
                current.stock_consume_log_count,
                self.get_mysql_stock(item_id),
                self.get_redis_stock(item_id),
            )
            expected_stock = initial_stock - (current.ordered_quantity - baseline.ordered_quantity)
            if pending_delta <= 0 and signature[5] == expected_stock and signature == previous:
                stable_samples += 1
            else:
                stable_samples = 0
            if stable_samples >= 1 or time.monotonic() >= deadline:
                return
            previous = signature
            time.sleep(min(poll_interval, max(0.0, deadline - time.monotonic())))

    def verify(
        self,
        item_id: int,
        initial_stock: int,
        expected_final_stock: Optional[int] = None,
        baseline: Optional[ConsistencySnapshot] = None,
    ) -> ConsistencyReport:
        """执行一致性校验，默认以当前压测前快照为零基线。"""
        baseline = baseline or ConsistencySnapshot(0, 0, 0, 0, 0, 0)
        current = self.snapshot(item_id)
        order_count = current.order_count - baseline.order_count
        ordered_quantity = current.ordered_quantity - baseline.ordered_quantity
        sales_count = current.sales_count - baseline.sales_count
        stock_log_count = current.stock_log_count - baseline.stock_log_count
        stock_consume_log_count = (
            current.stock_consume_log_count - baseline.stock_consume_log_count
        )
        pending_stock_log_count = max(
            0, current.pending_stock_log_count - baseline.pending_stock_log_count
        )
        if expected_final_stock is None:
            expected_final_stock = initial_stock - ordered_quantity

        return ConsistencyReport(
            initial_stock=initial_stock,
            expected_final_stock=expected_final_stock,
            actual_redis_stock=self.get_redis_stock(item_id),
            actual_mysql_stock=self.get_mysql_stock(item_id),
            order_count=order_count,
            ordered_quantity=ordered_quantity,
            sales_count=sales_count,
            stock_log_count=stock_log_count,
            stock_consume_log_count=stock_consume_log_count,
            pending_stock_log_count=pending_stock_log_count,
        )
