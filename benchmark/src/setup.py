"""
测试数据准备与环境初始化。
仅在测试环境使用，包含测试用户创建、库存重置和 Redis 预热。
"""
import base64
import hashlib
import secrets
import string
from typing import List, Optional, Tuple

import httpx
import pymysql
import redis


def random_string(length: int = 8) -> str:
    """生成随机字符串。"""
    return "".join(secrets.choice(string.ascii_lowercase + string.digits) for _ in range(length))


class TestDataSetup:
    """测试数据初始化器。"""

    def __init__(
        self,
        base_url: str,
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
        self.base_url = base_url.rstrip("/")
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
        )

    def close(self):
        """关闭 Redis 和 MySQL 连接。"""
        self.redis_client.close()
        self.mysql_conn.close()

    async def reset_test_data(
        self,
        item_id: int,
        stock: int,
        promo_id: Optional[int] = None,
    ):
        """
        重置商品库存并预热 Redis。

        压测链路的 Lua 扣减依赖 promo_item_stock_{item_id}，只清理缓存会让首个请求
        以“库存未初始化”失败，因此数据库提交后必须同步写入库存和大闸计数。
        """
        if stock < 0:
            raise ValueError("库存不能小于 0")

        try:
            with self.mysql_conn.cursor() as cursor:
                cursor.execute(
                    "UPDATE item_stock SET stock = %s WHERE item_id = %s",
                    (stock, item_id),
                )
                if cursor.rowcount == 0:
                    # MySQL 默认把“值未变化”的 UPDATE 记为 0 行，不能误判为商品缺失。
                    cursor.execute("SELECT 1 FROM item_stock WHERE item_id = %s", (item_id,))
                    if cursor.fetchone() is None:
                        raise ValueError(f"商品 {item_id} 不存在库存记录")
                # 历史订单仍在库中，不能把累计销量清零；校验器按本轮增量核对。
            self.mysql_conn.commit()
        except Exception:
            self.mysql_conn.rollback()
            raise

        self.ensure_redis_stock(item_id, stock, promo_id)

    def ensure_redis_stock(self, item_id: int, stock: int, promo_id: Optional[int] = None):
        """将当前数据库库存同步到压测所需的 Redis key。"""
        self.redis_client.set(f"promo_item_stock_{item_id}", stock)
        self.redis_client.delete(f"promo_item_stock_invalid_{item_id}")
        if promo_id is not None:
            self.redis_client.set(f"promo_door_count_{promo_id}", stock * 5)

        # 删除旧的商品令牌，避免重用前一轮测试的资格令牌。
        token_keys = list(
            self.redis_client.scan_iter(match=f"promo_token_*_itemid_{item_id}")
        )
        if token_keys:
            self.redis_client.delete(*token_keys)

    async def create_test_users(self, count: int) -> List[Tuple[str, str]]:
        """
        创建测试用户，返回 (手机号, 密码) 列表。

        注册接口需要短信验证码，压测工具无法从接口响应中获得该验证码，因此直接按
        业务表结构写入 user_info 和 user_password，使用与 UserController 相同的密码编码。
        """
        if count < 1:
            raise ValueError("测试用户数必须大于 0")

        password = "123456"
        users: List[Tuple[str, str]] = []
        try:
            for index in range(count):
                for _ in range(20):
                    telphone = f"138{secrets.randbelow(90_000_000) + 10_000_000:08d}"
                    if self._insert_user_direct(
                        telphone,
                        f"bench_{index}_{random_string(6)}",
                        password,
                    ):
                        users.append((telphone, password))
                        break
                else:
                    raise RuntimeError("连续生成重复手机号，无法创建测试用户")
            self.mysql_conn.commit()
        except Exception:
            self.mysql_conn.rollback()
            raise
        return users

    def _insert_user_direct(self, telphone: str, name: str, password: str) -> bool:
        """按项目真实表结构插入用户和密码，返回是否新建成功。"""
        encoded_password = base64.b64encode(
            hashlib.md5(password.encode("utf-8")).digest()
        ).decode("ascii")

        with self.mysql_conn.cursor() as cursor:
            cursor.execute(
                "SELECT id FROM user_info WHERE telphone = %s",
                (telphone,),
            )
            if cursor.fetchone():
                return False

            cursor.execute(
                """
                INSERT INTO user_info
                    (name, gender, age, telphone, register_mode, third_party_id)
                VALUES (%s, %s, %s, %s, %s, %s)
                """,
                (name, 1, 25, telphone, "byphone", ""),
            )
            user_id = cursor.lastrowid
            cursor.execute(
                """
                INSERT INTO user_password (encrpt_password, user_id)
                VALUES (%s, %s)
                """,
                (encoded_password, user_id),
            )
        return True

    async def create_test_item(self, title: str, price: float, stock: int) -> int:
        """创建测试商品，接口不可用时按当前数据库结构直接插入。"""
        async with httpx.AsyncClient(timeout=10.0) as client:
            try:
                resp = await client.post(
                    f"{self.base_url}/item/create",
                    data={
                        "title": title,
                        "price": price,
                        "stock": stock,
                        "description": "压测专用商品",
                        "imgUrl": "http://example.com/test.jpg",
                    },
                )
                resp.raise_for_status()
                data = resp.json()
                if data.get("status") == "success":
                    return data["data"]["id"]
            except (httpx.HTTPError, ValueError, KeyError):
                pass

        return self._insert_item_direct(title, price, stock)

    def _insert_item_direct(self, title: str, price: float, stock: int) -> int:
        """直接插入商品和库存记录。"""
        with self.mysql_conn.cursor() as cursor:
            cursor.execute(
                """
                INSERT INTO item (title, price, description, sales, img_url)
                VALUES (%s, %s, %s, %s, %s)
                """,
                (title, price, "压测专用商品", 0, "http://example.com/test.jpg"),
            )
            item_id = cursor.lastrowid
            cursor.execute(
                "INSERT INTO item_stock (item_id, stock) VALUES (%s, %s)",
                (item_id, stock),
            )
        self.mysql_conn.commit()
        return item_id

    def get_redis_stock(self, item_id: int) -> int:
        """读取 Redis 中的商品库存。"""
        value = self.redis_client.get(f"promo_item_stock_{item_id}")
        return int(value) if value is not None else -1

    def get_mysql_stock(self, item_id: int) -> int:
        """读取 MySQL 中的商品库存。"""
        with self.mysql_conn.cursor() as cursor:
            cursor.execute(
                "SELECT stock FROM item_stock WHERE item_id = %s",
                (item_id,),
            )
            result = cursor.fetchone()
            return result[0] if result else -1
