#!/usr/bin/env python3
"""秒杀流量治理对照压测驱动。

脚本只使用 Python 标准库，支持令牌发放和下单两个场景。
它记录 HTTP 延迟、业务状态、重试次数和令牌去重结果，适合在本机或服务器运行。
数据库、Redis 和 RocketMQ 的最终状态由配套的 traffic-snapshot.ps1 另行核对。
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import http.client
import json
import os
import socket
import sys
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass
from datetime import datetime, timezone
from statistics import mean
from typing import Dict, Iterable, List, Optional, Sequence, Tuple
from urllib.parse import urlencode, urlsplit


@dataclass(frozen=True)
class Credential:
    """保存压测用户的登录凭证和可选秒杀令牌。"""

    login_token: str
    promo_token: str = ""


@dataclass
class RequestResult:
    """保存一次实际 HTTP 请求的可审计结果。"""

    logical_id: int
    worker_id: int
    attempt: int
    request_id: str
    token_fingerprint: str
    category: str
    app_status: str
    http_status: int
    err_code: str
    latency_ms: float
    response_bytes: int
    token_value: str = ""
    stock_log_id: str = ""
    exception: str = ""


class HttpClient:
    """为每个压测线程复用一个 HTTP 连接，减少客户端连接建立噪声。"""

    def __init__(self, base_url: str, timeout_seconds: float) -> None:
        parsed = urlsplit(base_url)
        if parsed.scheme not in ("http", "https") or not parsed.hostname:
            raise ValueError("base-url 必须是 http://host[:port] 格式")
        self.scheme = parsed.scheme
        self.host = parsed.hostname
        self.port = parsed.port or (443 if parsed.scheme == "https" else 80)
        self.base_path = parsed.path.rstrip("/")
        self.timeout_seconds = timeout_seconds
        self.local = threading.local()

    def _connection(self) -> http.client.HTTPConnection:
        """返回当前线程的长连接。连接失效时由 request 负责重建。"""
        connection = getattr(self.local, "connection", None)
        if connection is None:
            if self.scheme == "https":
                connection = http.client.HTTPSConnection(
                    self.host, self.port, timeout=self.timeout_seconds
                )
            else:
                connection = http.client.HTTPConnection(
                    self.host, self.port, timeout=self.timeout_seconds
                )
            self.local.connection = connection
        return connection

    def close(self) -> None:
        """关闭当前线程的连接，避免把坏连接用于后续请求。"""
        connection = getattr(self.local, "connection", None)
        if connection is not None:
            try:
                connection.close()
            finally:
                self.local.connection = None

    def post(self, path: str, query: Dict[str, str], form: Dict[str, str]) -> Tuple[int, bytes]:
        """发送表单 POST 并返回 HTTP 状态码和响应体。"""
        target = f"{self.base_path}{path}"
        encoded_query = urlencode({key: value for key, value in query.items() if value != ""})
        if encoded_query:
            target = f"{target}?{encoded_query}"
        body = urlencode(form)
        headers = {
            "Content-Type": "application/x-www-form-urlencoded",
            "Connection": "keep-alive",
            "Accept": "application/json",
        }
        connection = self._connection()
        try:
            connection.request("POST", target, body=body, headers=headers)
            response = connection.getresponse()
            payload = response.read()
            return response.status, payload
        except (http.client.HTTPException, OSError, socket.timeout, TimeoutError):
            self.close()
            raise


def token_fingerprint(token: str) -> str:
    """用短哈希标识用户，避免把登录凭证写入结果文件。"""
    return hashlib.sha256(token.encode("utf-8")).hexdigest()[:12]


def percentile(values: Sequence[float], percent: float) -> Optional[float]:
    """使用线性插值计算延迟分位数。"""
    if not values:
        return None
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    position = (len(ordered) - 1) * percent / 100.0
    lower = int(position)
    upper = min(lower + 1, len(ordered) - 1)
    fraction = position - lower
    return ordered[lower] + (ordered[upper] - ordered[lower]) * fraction


def parse_json(payload: bytes) -> Dict[str, object]:
    """解析项目统一响应，非 JSON 响应转换为空对象。"""
    try:
        value = json.loads(payload.decode("utf-8", errors="replace"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return {}
    return value if isinstance(value, dict) else {}


def classify_response(http_status: int, payload: bytes) -> Tuple[str, str, str, str, str]:
    """把 HTTP 和项目业务响应归类成可比较的状态。"""
    response = parse_json(payload)
    app_status = str(response.get("status", ""))
    data = response.get("data")
    if http_status < 200 or http_status >= 300:
        return "http_error", app_status, "", "", ""
    if app_status == "success":
        token_value = data if isinstance(data, str) else ""
        stock_log_id = ""
        if isinstance(data, dict):
            stock_log_id = str(data.get("stockLogId", ""))
        return "success", app_status, "", token_value, stock_log_id
    if app_status == "pending":
        stock_log_id = str(data.get("stockLogId", "")) if isinstance(data, dict) else ""
        return "pending", app_status, "", "", stock_log_id
    if app_status == "fail":
        err_code = ""
        if isinstance(data, dict) and data.get("errCode") is not None:
            err_code = str(data["errCode"])
        category = {
            "30001": "stock",
            "30003": "ratelimit",
            "20003": "auth",
            "10001": "validation",
        }.get(err_code, "business_fail")
        return category, app_status, err_code, "", ""
    return "malformed", app_status, "", "", ""


def classify_exception(error: BaseException) -> str:
    """把客户端异常归类，便于区分服务拒绝和压测端超时。"""
    if isinstance(error, (socket.timeout, TimeoutError)):
        return "timeout"
    return "transport_error"


def load_credentials(args: argparse.Namespace) -> List[Credential]:
    """从命令行、纯 token 文件或 CSV 文件加载压测凭证。"""
    credentials: List[Credential] = []
    for token in args.login_token:
        if token.strip():
            credentials.append(Credential(token.strip(), args.promo_token.strip()))

    if args.token_file:
        with open(args.token_file, "r", encoding="utf-8-sig") as handle:
            for line in handle:
                token = line.strip()
                if token and not token.startswith("#"):
                    credentials.append(Credential(token, args.promo_token.strip()))

    if args.credential_file:
        with open(args.credential_file, "r", encoding="utf-8-sig", newline="") as handle:
            reader = csv.DictReader(handle)
            if not reader.fieldnames or not ({"login_token", "token"} & set(reader.fieldnames)):
                raise ValueError("credential-file 必须包含 login_token 或 token 列")
            for row in reader:
                login_token = (row.get("login_token") or row.get("token") or "").strip()
                promo_token = (args.promo_token or row.get("promo_token") or "").strip()
                if login_token:
                    credentials.append(Credential(login_token, promo_token))

    if not credentials:
        raise ValueError("至少提供 --login-token、--token-file 或 --credential-file")
    if args.scenario == "order" and any(not item.promo_token for item in credentials):
        raise ValueError("order 场景需要 --promo-token，或 credential-file 中的 promo_token 列")
    return credentials


def build_request_id(args: argparse.Namespace, credential: Credential, logical_id: int) -> str:
    """按测试模式生成稳定或唯一的请求号。"""
    if args.request_id_mode == "same":
        return args.request_id_prefix
    if args.request_id_mode == "per-user":
        return f"{args.request_id_prefix}-{token_fingerprint(credential.login_token)}"
    return f"{args.request_id_prefix}-{logical_id}-{uuid.uuid4().hex[:12]}"


def make_result(
    logical_id: int,
    worker_id: int,
    attempt: int,
    request_id: str,
    credential: Credential,
    category: str,
    app_status: str = "",
    http_status: int = 0,
    err_code: str = "",
    latency_ms: float = 0.0,
    response_bytes: int = 0,
    token_value: str = "",
    stock_log_id: str = "",
    exception: str = "",
) -> RequestResult:
    """构造一条不包含明文凭证的压测结果。"""
    return RequestResult(
        logical_id=logical_id,
        worker_id=worker_id,
        attempt=attempt,
        request_id=request_id,
        token_fingerprint=token_fingerprint(credential.login_token),
        category=category,
        app_status=app_status,
        http_status=http_status,
        err_code=err_code,
        latency_ms=latency_ms,
        response_bytes=response_bytes,
        token_value=token_value,
        stock_log_id=stock_log_id,
        exception=exception,
    )


def run_logical_request(
    args: argparse.Namespace,
    client: HttpClient,
    credential: Credential,
    logical_id: int,
    worker_id: int,
) -> Tuple[List[RequestResult], RequestResult]:
    """执行一次逻辑请求，并在客户端超时时按原请求号重试。"""
    request_id = build_request_id(args, credential, logical_id)
    rows: List[RequestResult] = []
    max_attempts = 1 + (args.retries if args.retry_on_timeout else 0)
    for attempt in range(1, max_attempts + 1):
        if args.scenario == "token":
            path = "/order/generatetoken"
            form = {
                "itemId": str(args.item_id),
                "promoId": str(args.promo_id),
                "verifyCode": args.verify_code,
            }
        else:
            path = "/order/createorder"
            form = {
                "itemId": str(args.item_id),
                "amount": str(args.amount),
                "promoId": str(args.promo_id),
                "promoToken": credential.promo_token,
            }
            # 当前基线接口会忽略未知字段，优化版可用它实现请求幂等。
            form["requestId"] = request_id

        started = time.perf_counter()
        try:
            http_status, payload = client.post(
                path,
                {"token": credential.login_token},
                form,
            )
            latency_ms = (time.perf_counter() - started) * 1000
            category, app_status, err_code, token_value, stock_log_id = classify_response(
                http_status, payload
            )
            result = make_result(
                logical_id,
                worker_id,
                attempt,
                request_id,
                credential,
                category,
                app_status,
                http_status,
                err_code,
                latency_ms,
                len(payload),
                token_value,
                stock_log_id,
            )
        except Exception as error:  # 网络错误需要记录后继续压测
            latency_ms = (time.perf_counter() - started) * 1000
            result = make_result(
                logical_id,
                worker_id,
                attempt,
                request_id,
                credential,
                classify_exception(error),
                latency_ms=latency_ms,
                exception=f"{type(error).__name__}: {error}",
            )

        rows.append(result)
        if result.category != "timeout" or attempt >= max_attempts:
            return rows, result
        time.sleep(max(args.retry_delay_ms, 0) / 1000.0)

    raise RuntimeError("逻辑请求执行异常结束")


def run_workers(args: argparse.Namespace, credentials: Sequence[Credential]) -> Tuple[List[RequestResult], List[RequestResult], float]:
    """按并发数、请求总量或持续时间执行压测。"""
    if args.requests <= 0 and args.duration <= 0:
        args.requests = args.concurrency

    next_id = 0
    next_id_lock = threading.Lock()
    start_time = time.perf_counter()
    start_at = start_time + 0.2
    deadline = start_at + args.duration if args.duration > 0 else None

    def take_id() -> Optional[int]:
        nonlocal next_id
        with next_id_lock:
            if args.requests > 0 and next_id >= args.requests:
                return None
            if deadline is not None and time.monotonic() >= deadline:
                return None
            value = next_id
            next_id += 1
            return value

    def worker(worker_id: int) -> Tuple[List[RequestResult], List[RequestResult]]:
        """执行一个并发工作线程。"""
        if args.ramp_up > 0 and args.concurrency > 1:
            offset = args.ramp_up * worker_id / (args.concurrency - 1)
        else:
            offset = 0.0
        wait_seconds = start_at + offset - time.monotonic()
        if wait_seconds > 0:
            time.sleep(wait_seconds)

        client = HttpClient(args.base_url, args.timeout)
        rows: List[RequestResult] = []
        finals: List[RequestResult] = []
        try:
            while True:
                logical_id = take_id()
                if logical_id is None:
                    return rows, finals
                credential = credentials[logical_id % len(credentials)]
                request_rows, final = run_logical_request(
                    args, client, credential, logical_id, worker_id
                )
                rows.extend(request_rows)
                finals.append(final)
        finally:
            client.close()

    with ThreadPoolExecutor(max_workers=args.concurrency) as executor:
        futures = [executor.submit(worker, worker_id) for worker_id in range(args.concurrency)]
        all_rows: List[RequestResult] = []
        all_finals: List[RequestResult] = []
        for future in as_completed(futures):
            rows, finals = future.result()
            all_rows.extend(rows)
            all_finals.extend(finals)

    elapsed = max(time.perf_counter() - start_time, 0.001)
    return all_rows, all_finals, elapsed


def write_csv(path: str, rows: Iterable[RequestResult]) -> None:
    """写出逐请求结果，供后续筛选和绘图。"""
    parent = os.path.dirname(os.path.abspath(path))
    os.makedirs(parent, exist_ok=True)
    fields = [
        "logical_id",
        "worker_id",
        "attempt",
        "request_id",
        "token_fingerprint",
        "category",
        "app_status",
        "http_status",
        "err_code",
        "latency_ms",
        "response_bytes",
        "token_value",
        "stock_log_id",
        "exception",
    ]
    with open(path, "w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fields)
        writer.writeheader()
        for row in rows:
            writer.writerow({field: getattr(row, field) for field in fields})


def build_summary(
    args: argparse.Namespace,
    rows: Sequence[RequestResult],
    finals: Sequence[RequestResult],
    elapsed_seconds: float,
) -> Dict[str, object]:
    """生成可直接用于前后版本对比的汇总 JSON。"""
    actual_categories: Dict[str, int] = {}
    logical_categories: Dict[str, int] = {}
    for row in rows:
        actual_categories[row.category] = actual_categories.get(row.category, 0) + 1
    for row in finals:
        logical_categories[row.category] = logical_categories.get(row.category, 0) + 1

    latencies = [row.latency_ms for row in rows]
    tokens = {row.token_value for row in rows if row.token_value}
    retry_count = sum(max(row.attempt - 1, 0) for row in rows)
    return {
        "captured_at": datetime.now(timezone.utc).astimezone().isoformat(),
        "label": args.label,
        "scenario": args.scenario,
        "base_url": args.base_url,
        "concurrency": args.concurrency,
        "requests_configured": args.requests,
        "duration_configured_seconds": args.duration,
        "ramp_up_seconds": args.ramp_up,
        "elapsed_seconds": round(elapsed_seconds, 3),
        "actual_http_requests": len(rows),
        "logical_requests": len(finals),
        "actual_request_rate": round(len(rows) / elapsed_seconds, 3),
        "logical_request_rate": round(len(finals) / elapsed_seconds, 3),
        "retry_count": retry_count,
        "attempt_categories": actual_categories,
        "logical_final_categories": logical_categories,
        "latency_ms": {
            "mean": round(mean(latencies), 3) if latencies else None,
            "p50": round(percentile(latencies, 50) or 0, 3) if latencies else None,
            "p95": round(percentile(latencies, 95) or 0, 3) if latencies else None,
            "p99": round(percentile(latencies, 99) or 0, 3) if latencies else None,
            "max": round(max(latencies), 3) if latencies else None,
        },
        "unique_success_tokens": len(tokens),
    }


def print_summary(summary: Dict[str, object], csv_path: str, json_path: str) -> None:
    """在终端输出短汇总，并指出结果文件位置。"""
    latency = summary["latency_ms"]
    print(
        "[traffic] label={label} scenario={scenario} logical={logical} actual={actual} "
        "logical_rps={rps}".format(
            label=summary["label"],
            scenario=summary["scenario"],
            logical=summary["logical_requests"],
            actual=summary["actual_http_requests"],
            rps=summary["logical_request_rate"],
        )
    )
    print(f"[traffic] logical_categories={summary['logical_final_categories']}")
    print(
        "[traffic] latency_ms="
        f"p50={latency['p50']} p95={latency['p95']} p99={latency['p99']} max={latency['max']}"
    )
    if summary["scenario"] == "token":
        print(f"[traffic] unique_success_tokens={summary['unique_success_tokens']}")
    print(f"[traffic] csv={csv_path}")
    print(f"[traffic] summary={json_path}")


def run_self_test() -> None:
    """执行不依赖服务的最小自检，防止修改分类逻辑时悄悄回归。"""
    assert round(percentile([10, 20, 30, 40], 50) or 0, 3) == 25
    assert classify_response(200, b'{"status":"success","data":"T1"}')[0] == "success"
    assert classify_response(200, b'{"status":"fail","data":{"errCode":30003}}')[0] == "ratelimit"
    assert classify_response(200, b'{"status":"pending","data":{"stockLogId":"S1"}}')[0] == "pending"
    print("self-test passed")


def build_parser() -> argparse.ArgumentParser:
    """创建命令行参数解析器。"""
    parser = argparse.ArgumentParser(description="秒杀流量治理对照压测驱动")
    parser.add_argument("--self-test", action="store_true", help="只执行本地自检，不访问服务")
    parser.add_argument("--scenario", choices=("token", "order"), help="压测令牌发放或下单")
    parser.add_argument("--base-url", default="http://127.0.0.1:18091")
    parser.add_argument("--item-id", type=int, default=6)
    parser.add_argument("--promo-id", type=int, default=1)
    parser.add_argument("--amount", type=int, default=1)
    parser.add_argument("--verify-code", default="")
    parser.add_argument("--login-token", action="append", default=[])
    parser.add_argument("--token-file", help="每行一个登录 token")
    parser.add_argument("--credential-file", help="CSV，列名 login_token,promo_token")
    parser.add_argument("--promo-token", default="", help="所有用户共用的秒杀令牌")
    parser.add_argument("--concurrency", type=int, default=50)
    parser.add_argument("--requests", type=int, default=0, help="逻辑请求数，和 duration 二选一")
    parser.add_argument("--duration", type=float, default=0, help="持续压测秒数，和 requests 二选一")
    parser.add_argument("--ramp-up", type=float, default=0, help="并发线程逐步启动的秒数")
    parser.add_argument("--timeout", type=float, default=5, help="单次 HTTP 超时秒数")
    parser.add_argument(
        "--request-id-mode",
        choices=("unique", "per-user", "same"),
        default="unique",
        help="下单请求号模式，优化版幂等压测使用 same 或 per-user",
    )
    parser.add_argument("--request-id-prefix", default="bench")
    parser.add_argument("--retry-on-timeout", action="store_true")
    parser.add_argument("--retry-delay-ms", type=int, default=100)
    parser.add_argument("--retries", type=int, default=1)
    parser.add_argument("--label", default="run")
    parser.add_argument("--output", help="逐请求 CSV 路径，默认写入 logs")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    """解析参数、执行压测并保存结果。"""
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.self_test:
        run_self_test()
        return 0
    if not args.scenario:
        parser.error("必须提供 --scenario token 或 --scenario order")
    if args.concurrency < 1:
        parser.error("concurrency 必须大于 0")
    if args.requests < 0 or args.duration < 0:
        parser.error("requests 和 duration 不能为负数")
    if args.requests > 0 and args.duration > 0:
        parser.error("requests 和 duration 只能指定一个")
    if args.timeout <= 0:
        parser.error("timeout 必须大于 0")
    if args.retries < 0:
        parser.error("retries 不能为负数")

    try:
        credentials = load_credentials(args)
        rows, finals, elapsed = run_workers(args, credentials)
    except (OSError, ValueError, RuntimeError) as error:
        print(f"压测未执行：{error}", file=sys.stderr)
        return 2

    timestamp = datetime.now().strftime("%Y%m%d-%H%M%S")
    csv_path = args.output or os.path.join("logs", f"traffic-{args.label}-{timestamp}.csv")
    json_path = f"{os.path.splitext(csv_path)[0]}.summary.json"
    summary = build_summary(args, rows, finals, elapsed)
    write_csv(csv_path, rows)
    with open(json_path, "w", encoding="utf-8") as handle:
        json.dump(summary, handle, ensure_ascii=False, indent=2)
    print_summary(summary, csv_path, json_path)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())