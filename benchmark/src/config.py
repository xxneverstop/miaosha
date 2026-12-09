"""
压测配置模块：从 YAML 配置文件加载，并按环境变量、命令行覆盖。
"""
import os
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional

import yaml


def _as_bool(value: Any, name: str) -> bool:
    """将 YAML 或环境变量中的布尔值统一转换为 bool。"""
    if isinstance(value, bool):
        return value
    if isinstance(value, str):
        normalized = value.strip().lower()
        if normalized in {"true", "1", "yes", "y", "on"}:
            return True
        if normalized in {"false", "0", "no", "n", "off"}:
            return False
    raise ValueError(f"配置项 {name} 必须是布尔值")


def _env_int(name: str) -> Optional[int]:
    """读取可选整数环境变量，错误值直接给出明确提示。"""
    value = os.getenv(name)
    if value is None or not value.strip():
        return None
    try:
        return int(value)
    except ValueError as exc:
        raise ValueError(f"环境变量 {name} 必须是整数") from exc


def _env_float(name: str) -> Optional[float]:
    """读取可选浮点数环境变量。"""
    value = os.getenv(name)
    if value is None or not value.strip():
        return None
    try:
        return float(value)
    except ValueError as exc:
        raise ValueError(f"环境变量 {name} 必须是数字") from exc


def _env_bool(name: str) -> Optional[bool]:
    """读取可选布尔环境变量。"""
    value = os.getenv(name)
    if value is None or not value.strip():
        return None
    return _as_bool(value, name)


def _normalize_url(value: str) -> str:
    """清理目标地址，避免拼接接口路径时出现双斜杠。"""
    normalized = str(value).strip().rstrip("/")
    if not normalized:
        raise ValueError("目标地址不能为空")
    return normalized


@dataclass
class RedisConfig:
    """Redis 配置。"""

    host: str = "127.0.0.1"
    port: int = 16379
    password: Optional[str] = None
    db: int = 10


@dataclass
class MySQLConfig:
    """MySQL 配置。"""

    host: str = "127.0.0.1"
    port: int = 13306
    user: str = "root"
    password: str = ""
    db: str = "miaosha"


@dataclass
class BenchmarkConfig:
    """压测运行配置。"""

    target: str = "http://localhost:18091"
    # 多实例地址会按用户下标轮询分配，首个地址同时用于数据准备和报告标识。
    targets: Optional[List[str]] = None
    scenario: str = "multi_user"
    requests: int = 1000
    concurrency: int = 100
    users: int = 100
    item_id: int = 6
    promo_id: Optional[int] = 1
    amount: int = 1
    # true 在压测开始前获取秒杀令牌，false 在第一次下单请求中按需获取。
    pre_fetch_token: bool = True
    target_rps: float = 0
    stock: int = 100
    settle_timeout: float = 10.0
    output_dir: str = "results"
    console_output: bool = True
    json_report: bool = True
    redis: RedisConfig = field(default_factory=RedisConfig)
    mysql: MySQLConfig = field(default_factory=MySQLConfig)

    def __post_init__(self):
        """规范化地址并在启动前拒绝会产生错误压测结论的参数。"""
        self.target = _normalize_url(self.target)
        if self.targets:
            self.targets = [_normalize_url(target) for target in self.targets if str(target).strip()]
            if not self.targets:
                raise ValueError("targets 不能为空")
            self.target = self.targets[0]
        else:
            self.targets = None

        if self.scenario not in {"multi_user", "single_user", "repeat_request", "rate_limit", "oversell"}:
            raise ValueError(f"不支持的场景: {self.scenario}")
        if self.requests < 1:
            raise ValueError("requests 必须大于 0")
        if self.concurrency < 1:
            raise ValueError("concurrency 必须大于 0")
        if self.users < 1:
            raise ValueError("users 必须大于 0")
        if self.scenario == "oversell" and self.users < self.requests:
            raise ValueError("oversell 场景要求 users 不少于 requests，每人只下单一次")
        if self.item_id < 1:
            raise ValueError("item_id 必须大于 0")
        if self.promo_id is not None and self.promo_id < 1:
            self.promo_id = None
        if self.amount < 1:
            raise ValueError("amount 必须大于 0")
        if self.target_rps < 0:
            raise ValueError("target_rps 不能小于 0")
        if self.stock < 0:
            raise ValueError("stock 不能小于 0")
        if self.settle_timeout < 0:
            raise ValueError("settle_timeout 不能小于 0")
        if self.redis.db < 0:
            raise ValueError("redis.db 不能小于 0")

    def target_urls(self) -> List[str]:
        """返回实际使用的目标地址列表。"""
        return list(self.targets) if self.targets else [self.target]


def _merge_dict(base: Dict[str, Any], override: Dict[str, Any]) -> Dict[str, Any]:
    """递归合并字典，保留未覆盖的嵌套配置。"""
    result = base.copy()
    for key, value in override.items():
        if key in result and isinstance(result[key], dict) and isinstance(value, dict):
            result[key] = _merge_dict(result[key], value)
        else:
            result[key] = value
    return result


def load_config(config_path: str = "config.yaml") -> BenchmarkConfig:
    """
    从 YAML 文件加载配置。

    环境变量优先级高于 YAML，YAML 优先级高于代码默认值。
    """
    default_config: Dict[str, Any] = {
        "target": "http://localhost:18091",
        "targets": None,
        "scenario": "multi_user",
        "requests": 1000,
        "concurrency": 100,
        "users": 100,
        "item_id": 6,
        "promo_id": 1,
        "amount": 1,
        "pre_fetch_token": True,
        "target_rps": 0,
        "stock": 100,
        "settle_timeout": 10.0,
        "output_dir": "results",
        "console_output": True,
        "json_report": True,
        "redis": {"host": "127.0.0.1", "port": 16379, "password": None, "db": 10},
        "mysql": {
            "host": "127.0.0.1",
            "port": 13306,
            "user": "root",
            "password": "",
            "db": "miaosha",
        },
    }

    yaml_config: Dict[str, Any] = {}
    if os.path.exists(config_path):
        with open(config_path, "r", encoding="utf-8") as config_file:
            loaded = yaml.safe_load(config_file) or {}
        if not isinstance(loaded, dict):
            raise ValueError("YAML 配置根节点必须是对象")
        yaml_config = loaded

    merged = _merge_dict(default_config, yaml_config)

    env_overrides: Dict[str, Any] = {
        "target": os.getenv("BENCH_TARGET"),
        "targets": [item for item in os.getenv("BENCH_TARGETS", "").split(",") if item.strip()]
        or None,
        "scenario": os.getenv("BENCH_SCENARIO"),
        "requests": _env_int("BENCH_REQUESTS"),
        "concurrency": _env_int("BENCH_CONCURRENCY"),
        "users": _env_int("BENCH_USERS"),
        "item_id": _env_int("BENCH_ITEM_ID"),
        "promo_id": _env_int("BENCH_PROMO_ID"),
        "amount": _env_int("BENCH_AMOUNT"),
        "pre_fetch_token": _env_bool("BENCH_PRE_FETCH_TOKEN"),
        "target_rps": _env_float("BENCH_TARGET_RPS"),
        "stock": _env_int("BENCH_STOCK"),
        "settle_timeout": _env_float("BENCH_SETTLE_TIMEOUT"),
        "output_dir": os.getenv("BENCH_OUTPUT_DIR"),
        "console_output": _env_bool("BENCH_CONSOLE_OUTPUT"),
        "json_report": _env_bool("BENCH_JSON_REPORT"),
        "redis": {
            "host": os.getenv("REDIS_HOST"),
            "port": _env_int("REDIS_PORT"),
            "password": os.getenv("REDIS_PASSWORD"),
            "db": _env_int("REDIS_DB"),
        },
        "mysql": {
            "host": os.getenv("MYSQL_HOST"),
            "port": _env_int("MYSQL_PORT"),
            "user": os.getenv("MYSQL_USER"),
            "password": os.getenv("MYSQL_PASSWORD"),
            "db": os.getenv("MYSQL_DB"),
        },
    }

    env_overrides = {key: value for key, value in env_overrides.items() if value is not None}
    if env_overrides.get("target") and "targets" not in env_overrides:
        env_overrides["targets"] = None
    for section in ("redis", "mysql"):
        if section in env_overrides:
            values = {key: value for key, value in env_overrides[section].items() if value is not None}
            if values:
                env_overrides[section] = values
            else:
                del env_overrides[section]

    final = _merge_dict(merged, env_overrides)
    for key in ("pre_fetch_token", "console_output", "json_report"):
        if key in final:
            final[key] = _as_bool(final[key], key)

    redis_config = RedisConfig(**final.get("redis", {}))
    mysql_config = MySQLConfig(**final.get("mysql", {}))

    return BenchmarkConfig(
        target=final.get("target", "http://localhost:18091"),
        targets=final.get("targets"),
        scenario=final.get("scenario", "multi_user"),
        requests=final.get("requests", 1000),
        concurrency=final.get("concurrency", 100),
        users=final.get("users", 100),
        item_id=final.get("item_id", 6),
        promo_id=final.get("promo_id"),
        amount=final.get("amount", 1),
        pre_fetch_token=final.get("pre_fetch_token", True),
        target_rps=final.get("target_rps", 0),
        stock=final.get("stock", 100),
        settle_timeout=final.get("settle_timeout", 10.0),
        output_dir=final.get("output_dir", "results"),
        console_output=final.get("console_output", True),
        json_report=final.get("json_report", True),
        redis=redis_config,
        mysql=mysql_config,
    )
