"""
秒杀业务客户端：封装登录、令牌获取、下单和结果查询。
"""
import asyncio
import uuid
from typing import Any, Dict, List, Optional, Sequence, Tuple

import httpx


class MiaoshaClient:
    """单个目标地址的异步 HTTP 客户端。"""

    def __init__(self, base_url: str, timeout: float = 30.0):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self._client: Optional[httpx.AsyncClient] = None

    async def __aenter__(self):
        self._client = httpx.AsyncClient(timeout=self.timeout)
        return self

    async def __aexit__(self, exc_type, exc_val, exc_tb):
        if self._client is not None:
            await self._client.aclose()
            self._client = None

    def _http_client(self) -> httpx.AsyncClient:
        """确保请求只在客户端上下文存活期间执行。"""
        if self._client is None:
            raise RuntimeError("MiaoshaClient 未在异步上下文中打开")
        return self._client

    @staticmethod
    def _with_status(data: Any, status_code: int) -> Dict[str, Any]:
        """给业务响应附加 HTTP 状态，避免报告把所有请求都记成 200。"""
        if isinstance(data, dict):
            result = dict(data)
            result["_http_status"] = status_code
            return result
        return {"status": "fail", "data": data, "_http_status": status_code}

    async def login(self, telphone: str, password: str) -> str:
        """
        用户登录，返回登录 token。

        项目接口为 POST /user/login，参数为 telphone、password。
        """
        resp = await self._http_client().post(
            f"{self.base_url}/user/login",
            data={"telphone": telphone, "password": password},
        )
        resp.raise_for_status()
        data = resp.json()
        if data.get("status") != "success" or not data.get("data"):
            raise RuntimeError(f"登录失败: {data}")
        return data["data"]

    async def get_verify_code(self, token: str) -> bytes:
        """获取图形验证码图片字节。"""
        resp = await self._http_client().get(
            f"{self.base_url}/order/generateverifycode",
            params={"token": token},
        )
        resp.raise_for_status()
        return resp.content

    async def get_token(
        self,
        token: str,
        item_id: int,
        promo_id: int,
        verify_code: str = "",
    ) -> str:
        """调用 /order/generatetoken 获取秒杀令牌。"""
        resp = await self._http_client().post(
            f"{self.base_url}/order/generatetoken",
            data={
                "itemId": item_id,
                "promoId": promo_id,
                "verifyCode": verify_code,
            },
            params={"token": token},
        )
        resp.raise_for_status()
        data = resp.json()
        if data.get("status") != "success" or not data.get("data"):
            raise RuntimeError(f"获取令牌失败: {data}")
        return data["data"]

    async def create_order(
        self,
        token: str,
        item_id: int,
        amount: int,
        promo_id: Optional[int] = None,
        promo_token: Optional[str] = None,
        request_id: Optional[str] = None,
    ) -> Dict[str, Any]:
        """
        创建订单并保留服务端业务失败响应。

        项目接口为 POST /order/createorder，requestId 必须在每次购买意图内稳定。
        """
        request_id = request_id or str(uuid.uuid4())
        payload: Dict[str, Any] = {
            "itemId": item_id,
            "amount": amount,
            "requestId": request_id,
        }
        if promo_id is not None:
            payload["promoId"] = promo_id
        if promo_token is not None:
            payload["promoToken"] = promo_token

        resp = await self._http_client().post(
            f"{self.base_url}/order/createorder",
            data=payload,
            params={"token": token},
        )
        try:
            data = resp.json()
        except ValueError:
            resp.raise_for_status()
            raise RuntimeError(f"下单响应不是 JSON: {resp.text[:200]}")
        return self._with_status(data, resp.status_code)

    async def get_order_result(self, token: str, request_id: str) -> Dict[str, Any]:
        """查询当前用户指定 requestId 的下单结果。"""
        resp = await self._http_client().get(
            f"{self.base_url}/order/result",
            params={"token": token, "requestId": request_id},
        )
        try:
            data = resp.json()
        except ValueError:
            resp.raise_for_status()
            raise RuntimeError(f"查单响应不是 JSON: {resp.text[:200]}")
        return self._with_status(data, resp.status_code)


class MiaoshaClientPool:
    """管理单实例或多实例压测所需的 HTTP 客户端。"""

    def __init__(self, targets: Sequence[str], timeout: float = 30.0):
        normalized_targets = [target.rstrip("/") for target in targets if target.strip()]
        if not normalized_targets:
            raise ValueError("至少需要一个目标地址")
        self._targets = list(dict.fromkeys(normalized_targets))
        self._timeout = timeout
        self._clients: List[MiaoshaClient] = []

    async def __aenter__(self):
        try:
            for target in self._targets:
                client = MiaoshaClient(target, self._timeout)
                await client.__aenter__()
                self._clients.append(client)
        except Exception:
            await self.__aexit__(None, None, None)
            raise
        return self

    async def __aexit__(self, exc_type, exc_val, exc_tb):
        for client in reversed(self._clients):
            await client.__aexit__(exc_type, exc_val, exc_tb)
        self._clients.clear()

    def client_for(self, index: int) -> MiaoshaClient:
        """按下标轮询目标实例，保证多实例场景实际分发请求。"""
        if not self._clients:
            raise RuntimeError("MiaoshaClientPool 未在异步上下文中打开")
        return self._clients[index % len(self._clients)]


class UserSession:
    """单个用户的会话状态，包含登录 token 和秒杀令牌。"""

    def __init__(self, client: MiaoshaClient, telphone: str, password: str):
        self.client = client
        self.telphone = telphone
        self.password = password
        self.token: Optional[str] = None
        self.promo_token: Optional[str] = None
        self._promo_token_lock = asyncio.Lock()

    async def login(self) -> str:
        self.token = await self.client.login(self.telphone, self.password)
        return self.token

    async def fetch_promo_token(
        self,
        item_id: int,
        promo_id: int,
        verify_code: str = "",
    ) -> str:
        if not self.token:
            raise RuntimeError("用户未登录")
        self.promo_token = await self.client.get_token(
            self.token, item_id, promo_id, verify_code
        )
        return self.promo_token

    async def _ensure_promo_token(
        self,
        item_id: int,
        promo_id: int,
        verify_code: str = "",
    ) -> str:
        """按需获取令牌，并避免同一用户的并发首请求重复消耗大闸。"""
        if self.promo_token:
            return self.promo_token
        async with self._promo_token_lock:
            if not self.promo_token:
                await self.fetch_promo_token(item_id, promo_id, verify_code)
        return self.promo_token

    async def create_order(
        self,
        item_id: int,
        amount: int,
        promo_id: Optional[int] = None,
        request_id: Optional[str] = None,
    ) -> Dict[str, Any]:
        if not self.token:
            raise RuntimeError("用户未登录")
        promo_token = None
        if promo_id is not None:
            promo_token = await self._ensure_promo_token(item_id, promo_id)
        return await self.client.create_order(
            self.token,
            item_id,
            amount,
            promo_id,
            promo_token,
            request_id,
        )


async def create_sessions(
    pool: MiaoshaClientPool,
    users: Sequence[Tuple[str, str]],
    item_id: int,
    promo_id: Optional[int],
    pre_fetch_token: bool,
) -> List[UserSession]:
    """登录测试用户，并按配置决定是否在压测前预取秒杀令牌。"""
    if not users:
        raise ValueError("需要至少一个用户")

    async def initialize(index: int, credentials: Tuple[str, str]) -> UserSession:
        telphone, password = credentials
        session = UserSession(pool.client_for(index), telphone, password)
        await session.login()
        if pre_fetch_token and promo_id is not None:
            await session.fetch_promo_token(item_id, promo_id)
        return session

    return await asyncio.gather(
        *(initialize(index, credentials) for index, credentials in enumerate(users))
    )
