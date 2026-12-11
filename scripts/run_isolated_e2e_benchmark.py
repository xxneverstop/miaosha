"""在一次性 MySQL/Redis 与独立 MQ Topic 上执行真实下单冒烟和压测。"""

import csv
import hashlib
import http.cookiejar
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
DOCKER = ["docker", "--context", "desktop-linux"]
MYSQL_IMAGE = "mysql:5.7"
REDIS_IMAGE = "redis:5.0-alpine"
ITEM_ID = 420001
PROMO_ID = 700001
INITIAL_STOCK = 80
CHINA_TIME = timezone(timedelta(hours=8))


def run(args, *, input_bytes=None, env=None, check=True):
    result = subprocess.run(args, cwd=str(ROOT), input=input_bytes, stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE, env=env)
    if check and result.returncode:
        raise RuntimeError("命令失败：{}；{}".format(args[0], result.stderr.decode("utf-8", "replace")[-1000:]))
    return result


def docker(*args, **kwargs):
    return run(DOCKER + list(args), **kwargs)


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def wait_until(label, predicate, timeout=60):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        try:
            value = predicate()
            if value:
                return value
        except (OSError, ValueError, RuntimeError, urllib.error.URLError) as error:
            last = error
        time.sleep(0.5)
    raise RuntimeError("等待{}超时：{}".format(label, last))


def mapped_port(container, internal):
    output = docker("port", container, internal).stdout.decode().strip()
    return int(output.rsplit(":", 1)[1])


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def mysql_query(container, password, sql, database="miaosha_bench"):
    result = docker("exec", "-e", "MYSQL_PWD=" + password, container,
                    "mysql", "-uroot", "-NB", "--raw", "-D", database, "-e", sql)
    return result.stdout.decode("utf-8").strip()


def redis_get(container, password, key):
    result = docker("exec", "-e", "REDISCLI_AUTH=" + password, container,
                    "redis-cli", "--raw", "-n", "10", "GET", key)
    return result.stdout.decode().strip()


def snapshot(mysql_name, mysql_password, redis_name, redis_password):
    query = ("SELECT s.stock,i.sales,COUNT(o.id),COALESCE(SUM(o.amount),0),"
             "(SELECT COUNT(*) FROM stock_log l WHERE l.item_id=420001 AND l.status=2),"
             "(SELECT COUNT(*) FROM stock_consume_log c WHERE c.item_id=420001) "
             "FROM item_stock s JOIN item i ON i.id=s.item_id "
             "LEFT JOIN order_info o ON o.item_id=i.id AND o.promo_id=700001 "
             "WHERE i.id=420001 GROUP BY s.stock,i.sales")
    fields = mysql_query(mysql_name, mysql_password, query).split("\t")
    if len(fields) != 6:
        raise RuntimeError("业务快照格式异常")
    stock = redis_get(redis_name, redis_password, "promo_item_stock_" + str(ITEM_ID))
    door = redis_get(redis_name, redis_password, "promo_door_count_" + str(PROMO_ID))
    return {
        "captured_at": datetime.now(CHINA_TIME).isoformat(),
        "mysql": dict(zip(("stock", "sales", "order_count", "ordered_amount",
                           "successful_stock_logs", "consume_logs"), map(int, fields))),
        "redis": {"stock": int(stock) if stock else None,
                  "door_count": int(door) if door else None},
    }


def http_json(base, method, path, form=None, headers=None, opener=None):
    data = urllib.parse.urlencode(form).encode() if form is not None else None
    request = urllib.request.Request(base + path, data=data, method=method, headers=headers or {})
    with (opener.open if opener else urllib.request.urlopen)(request, timeout=8) as response:
        return json.load(response)


def require_success(payload, action):
    if payload.get("status") != "success":
        raise RuntimeError("{}失败：{}".format(action, payload))
    return payload.get("data")


def stop_container(name):
    docker("stop", "--time", "5", name, check=False)


def main():
    run_id = datetime.now(CHINA_TIME).strftime("%Y%m%d-%H%M%S") + "-" + secrets.token_hex(2)
    results = ROOT / "benchmarks" / "runs" / ("isolated-e2e-" + run_id)
    results.mkdir(parents=True, exist_ok=False)
    mysql_name, redis_name = "codex-bench-mysql-" + run_id, "codex-bench-redis-" + run_id
    topic = "codex_bench_stock_" + run_id.replace("-", "_")
    mysql_password, redis_password, publish_token = (secrets.token_urlsafe(24) for _ in range(3))
    app = None
    temp_dir = None
    log_path = None
    created_topic = False
    started_containers = []
    outcome = {"status": "incomplete", "result_dir": str(results)}
    print("[e2e] results=" + str(results), flush=True)
    try:
        # 历史业务库只用于复制无数据表结构；所有写入都落在一次性容器。
        source_password = os.environ.get("MYSQL_PASSWORD")
        if not source_password:
            raise RuntimeError("缺少 MYSQL_PASSWORD 环境变量")
        schema = docker("exec", "-e", "MYSQL_PWD=" + source_password,
                        "miaosha-mysql", "mysqldump", "-uroot", "--no-data",
                        "--skip-comments", "miaosha").stdout
        docker("run", "-d", "--rm", "--name", mysql_name, "-p", "127.0.0.1::3306",
               "-e", "MYSQL_ROOT_PASSWORD=" + mysql_password,
               "-e", "MYSQL_DATABASE=miaosha_bench", "-e", "TZ=Asia/Shanghai",
               MYSQL_IMAGE, "--default-time-zone=+08:00")
        started_containers.append(mysql_name)
        docker("run", "-d", "--rm", "--name", redis_name, "-p", "127.0.0.1::6379",
               "-e", "BENCH_REDIS_PASSWORD=" + redis_password,
               REDIS_IMAGE, "sh", "-c", 'exec redis-server --requirepass "$BENCH_REDIS_PASSWORD" --appendonly no')
        started_containers.append(redis_name)
        wait_until("测试 MySQL", lambda: mysql_query(mysql_name, mysql_password, "SELECT 1") == "1", 90)
        wait_until("测试 Redis", lambda: redis_get(redis_name, redis_password, "ready") == "", 30)
        docker("exec", "-i", "-e", "MYSQL_PWD=" + mysql_password, mysql_name,
               "mysql", "-uroot", "miaosha_bench", input_bytes=schema)
        start = datetime.now(CHINA_TIME) + timedelta(seconds=55)
        end = start + timedelta(minutes=15)
        stamp = lambda value: value.strftime("%Y-%m-%d %H:%M:%S")
        seed = (
            "INSERT INTO item(id,title,price,description,sales,img_url) "
            "VALUES(420001,'E2E benchmark item',100,'isolated fixture',0,'');"
            "INSERT INTO item_stock(id,stock,item_id) VALUES(420001,80,420001);"
            "INSERT INTO promo(id,promo_name,start_date,item_id,promo_item_price,end_date) "
            "VALUES(700001,'isolated benchmark','{}',420001,10,'{}');"
            "INSERT INTO sequence_info(name,current_value,step) VALUES('order_info',1,1);"
        ).format(stamp(start), stamp(end))
        mysql_query(mysql_name, mysql_password, seed)
        docker("exec", "miaosha-rocketmq-broker", "sh", "mqadmin", "updateTopic",
               "-b", "127.0.0.1:10911", "-t", topic, "-r", "4", "-w", "4")
        created_topic = True
        mysql_port, redis_port, app_port = mapped_port(mysql_name, "3306/tcp"), mapped_port(redis_name, "6379/tcp"), free_port()
        base = "http://127.0.0.1:" + str(app_port)
        env = os.environ.copy()
        env.update({
            "SPRING_DATASOURCE_URL": "jdbc:mysql://127.0.0.1:{}/miaosha_bench?useUnicode=true&characterEncoding=UTF-8&useSSL=false".format(mysql_port),
            "SPRING_DATASOURCE_USERNAME": "root", "SPRING_DATASOURCE_PASSWORD": mysql_password,
            "SPRING_REDIS_HOST": "127.0.0.1", "SPRING_REDIS_PORT": str(redis_port),
            "SPRING_REDIS_PASSWORD": redis_password,
            "MQ_NAMESERVER_ADDR": "127.0.0.1:19876", "MQ_TOPICNAME": topic,
            "MIAOSHA_PROMO_PUBLISH_TOKEN": publish_token,
        })
        # 应用日志含演示用 OTP，只放在受控临时目录，不进入结果归档。
        temp_dir = tempfile.mkdtemp(prefix="e2e-bench-")
        if temp_dir:
            log_path = Path(temp_dir) / "app.log"
            with log_path.open("wb") as log:
                app = subprocess.Popen([str(Path("D:/software/jdk-8/bin/java.exe")),
                                        "-Duser.timezone=Asia/Shanghai", "-jar",
                                        str(ROOT / "target/miaosha-1.0-SNAPSHOT.jar"),
                                        "--server.port=" + str(app_port)], cwd=str(ROOT),
                                       env=env, stdout=log, stderr=subprocess.STDOUT)
                def app_ready():
                    if app.poll() is not None:
                        raise RuntimeError("应用提前退出，exit={}".format(app.returncode))
                    return http_json(base, "GET", "/item/get?id=" + str(ITEM_ID)).get("status") == "success"
                wait_until("应用启动", app_ready, 90)
                print("[e2e] app ready; isolated MySQL/Redis/MQ active", flush=True)
                path = "/item/publishpromo?id=" + str(PROMO_ID)
                wrong = http_json(base, "POST", path, headers={"X-Promo-Publish-Token": "wrong"})
                if wrong.get("status") != "fail":
                    raise RuntimeError("错误口令未被拒绝")
                published = require_success(http_json(base, "POST", path,
                                           headers={"X-Promo-Publish-Token": publish_token}), "活动预热")
                again = require_success(http_json(base, "POST", path,
                                       headers={"X-Promo-Publish-Token": publish_token}), "重复预热")
                if (published, again) != ("published", "already-published"):
                    raise RuntimeError("活动预热幂等检查失败")
                write_json(results / "before.json", snapshot(mysql_name, mysql_password, redis_name, redis_password))
                credentials = []
                password = "BenchDemo123!"
                for index in range(16):
                    phone = "199{:08d}".format(10000000 + index)
                    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
                    require_success(http_json(base, "POST", "/user/getotp", {"telphone": phone}, opener=opener), "获取 OTP")
                    log.flush()
                    match = re.search(r"telphone = {} & otpCode = (\d+)".format(phone),
                                      log_path.read_text(encoding="utf-8", errors="replace"))
                    if not match:
                        raise RuntimeError("未找到测试用户的 OTP")
                    require_success(http_json(base, "POST", "/user/register",
                                  {"telphone": phone, "otpCode": match.group(1), "name": "bench{}".format(index),
                                   "gender": 1, "age": 22, "password": password}, opener=opener), "注册")
                    login = require_success(http_json(base, "POST", "/user/login",
                                            {"telphone": phone, "password": password}), "登录")
                    credentials.append({"login_token": login, "phone": phone})
                print("[e2e] 16 synthetic users registered", flush=True)
                remaining = (start - datetime.now(CHINA_TIME)).total_seconds()
                if remaining > 0:
                    time.sleep(remaining + 1)
                for credential in credentials:
                    token = require_success(http_json(base, "POST", "/order/generatetoken?" +
                                            urllib.parse.urlencode({"token": credential["login_token"]}),
                                            {"itemId": ITEM_ID, "promoId": PROMO_ID, "verifyCode": ""}), "发秒杀令牌")
                    credential["promo_token"] = token
                smoke_user = credentials.pop(0)
                request_id = "smoke-" + run_id
                smoke = http_json(base, "POST", "/order/createorder?" +
                                  urllib.parse.urlencode({"token": smoke_user["login_token"]}),
                                  {"itemId": ITEM_ID, "promoId": PROMO_ID, "amount": 1,
                                   "promoToken": smoke_user["promo_token"], "requestId": request_id})
                if smoke.get("status") == "pending":
                    smoke = wait_until("冒烟订单", lambda: (lambda p: p if p.get("status") != "pending" else None)(
                        http_json(base, "GET", "/order/result?" + urllib.parse.urlencode(
                            {"token": smoke_user["login_token"], "requestId": request_id}))), 30)
                order = require_success(smoke, "冒烟下单")
                smoke_final = wait_until("冒烟库存收敛", lambda: (lambda s: s if
                    s["mysql"]["stock"] == INITIAL_STOCK - 1 and s["redis"]["stock"] == INITIAL_STOCK - 1
                    and s["mysql"]["consume_logs"] == 1 else None)(
                    snapshot(mysql_name, mysql_password, redis_name, redis_password)), 30)
                write_json(results / "smoke.json", {"request_id": request_id, "response": order,
                                                  "snapshot": smoke_final})
                print("[e2e] smoke order and MQ stock convergence passed", flush=True)
                # 凭证文件仅供本轮子进程使用；结果目录只保存脱敏逐请求记录。
                credential_path = Path(temp_dir) / "credentials.csv"
                with credential_path.open("w", newline="", encoding="utf-8") as handle:
                    writer = csv.DictWriter(handle, fieldnames=["login_token", "promo_token"])
                    writer.writeheader()
                    writer.writerows({"login_token": c["login_token"], "promo_token": c["promo_token"]}
                                     for c in credentials)
                benchmark = run([sys.executable, str(ROOT / "scripts/traffic_governance_benchmark.py"),
                                 "--scenario", "order", "--base-url", base, "--item-id", str(ITEM_ID),
                                 "--promo-id", str(PROMO_ID), "--amount", "1", "--credential-file", str(credential_path),
                                 "--requests", "200", "--concurrency", "20", "--ramp-up", "3",
                                 "--request-id-mode", "unique", "--label", "isolated-order",
                                 "--output", str(results / "order.csv")])
                print(benchmark.stdout.decode("utf-8", "replace"), flush=True)
                after = wait_until("压测库存收敛", lambda: (lambda s: s if
                    s["mysql"]["stock"] == s["redis"]["stock"]
                    and s["mysql"]["ordered_amount"] == s["mysql"]["consume_logs"]
                    and s["mysql"]["successful_stock_logs"] == s["mysql"]["order_count"] else None)(
                    snapshot(mysql_name, mysql_password, redis_name, redis_password)), 45)
                write_json(results / "after.json", after)
                before = json.loads((results / "before.json").read_text(encoding="utf-8"))
                amount = after["mysql"]["ordered_amount"] - before["mysql"]["ordered_amount"]
                checks = {
                    "smoke_completed": True,
                    "redis_stock_delta_matches_orders": before["redis"]["stock"] - after["redis"]["stock"] == amount,
                    "mysql_stock_delta_matches_orders": before["mysql"]["stock"] - after["mysql"]["stock"] == amount,
                    "sales_delta_matches_orders": after["mysql"]["sales"] - before["mysql"]["sales"] == amount,
                    "consume_logs_match_orders": after["mysql"]["consume_logs"] == after["mysql"]["order_count"],
                }
                if not all(checks.values()):
                    raise RuntimeError("库存和订单验收不一致：{}".format(checks))
                summary = json.loads((results / "order.summary.json").read_text(encoding="utf-8"))
                outcome = {"status": "passed", "checks": checks, "orders": amount,
                           "benchmark": summary, "result_dir": str(results)}
                write_json(results / "verification.json", outcome)
                print("[e2e] verification passed; orders={}".format(amount), flush=True)
    except Exception as error:
        outcome = {"status": "failed", "error": str(error), "result_dir": str(results)}
        write_json(results / "verification.json", outcome)
        print("[e2e] failed: {}".format(error), file=sys.stderr, flush=True)
    finally:
        if app is not None and app.poll() is None:
            app.terminate()
            try:
                app.wait(timeout=10)
            except subprocess.TimeoutExpired:
                app.kill()
                app.wait(timeout=10)
        if outcome["status"] != "passed" and log_path is not None and log_path.exists():
            lines = log_path.read_text(encoding="utf-8", errors="replace").splitlines()
            diagnostics = [line for line in lines if "Exception" in line or "ERROR" in line]
            print("[e2e] app diagnostics: " + " | ".join(diagnostics[-5:])[:1500], file=sys.stderr)
        if created_topic:
            docker("exec", "miaosha-rocketmq-broker", "sh", "mqadmin", "deleteTopic",
                   "-c", "DefaultCluster", "-n", "miaosha-rocketmq-namesrv:9876", "-t", topic, check=False)
        for name in reversed(started_containers):
            stop_container(name)
        if temp_dir:
            resolved = Path(temp_dir).resolve()
            if resolved.parent == Path(tempfile.gettempdir()).resolve() and resolved.name.startswith("e2e-bench-"):
                shutil.rmtree(resolved)
        write_json(results / "environment.json", {
            "captured_at": datetime.now(CHINA_TIME).isoformat(), "git_head": run(["git", "rev-parse", "HEAD"]).stdout.decode().strip(),
            "working_tree_dirty": bool(run(["git", "status", "--porcelain"]).stdout.strip()),
            "app_jar_sha256": hashlib.sha256((ROOT / "target/miaosha-1.0-SNAPSHOT.jar").read_bytes()).hexdigest(),
            "java": "D:/software/jdk-8", "mysql_image": MYSQL_IMAGE, "redis_image": REDIS_IMAGE,
            "mq": "existing local RocketMQ, unique temporary Topic", "app_instances": 1,
            "local_rate_limit_qps": 5, "benchmark_requests": 200, "benchmark_concurrency": 20,
            "benchmark_ramp_up_seconds": 3, "test_database": "disposable schema-only clone",
            "shared_business_database_modified": False, "result": outcome["status"],
        })
    return 0 if outcome["status"] == "passed" else 1


if __name__ == "__main__":
    sys.exit(main())
