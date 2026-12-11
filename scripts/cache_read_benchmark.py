"""用一次性依赖运行商品详情的冷热读、查无与真实成单对照。"""

import argparse
import csv
import hashlib
import http.cookiejar
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta
from pathlib import Path
from statistics import median
from threading import Barrier

import run_isolated_e2e_benchmark as shared
from traffic_governance_benchmark import percentile


ROOT = shared.ROOT
ITEM_ID = shared.ITEM_ID
PROMO_ID = shared.PROMO_ID
DOCKER = shared.DOCKER


class Fixture:
    """只读原库表结构，测试数据始终写入带本轮 ID 的一次性容器。"""

    def __init__(self, run_id, result_dir, mode, jar_path):
        self.run_id = run_id
        self.result_dir = result_dir
        self.mode = mode
        self.jar_path = jar_path
        self.mysql_name = "cache-bench-mysql-" + run_id
        self.redis_name = "cache-bench-redis-" + run_id
        self.topic = "cache_bench_stock_" + run_id.replace("-", "_")
        self.mysql_password = secrets.token_urlsafe(24)
        self.redis_password = secrets.token_urlsafe(24)
        self.publish_token = secrets.token_urlsafe(24)
        self.containers = []
        self.topic_created = False
        self.apps = []
        self.temp_dir = None
        self.start_time = None

    def mysql(self, sql):
        return shared.mysql_query(self.mysql_name, self.mysql_password, sql)

    def redis(self, *command):
        return shared.docker("exec", "-e", "REDISCLI_AUTH=" + self.redis_password,
                             self.redis_name, "redis-cli", "--raw", "-n", "10",
                             *command).stdout.decode().strip()

    def __enter__(self):
        source_password = os.environ.get("MYSQL_PASSWORD")
        if not source_password:
            raise RuntimeError("缺少 MYSQL_PASSWORD")
        schema = shared.docker("exec", "-e", "MYSQL_PWD=" + source_password,
                               "miaosha-mysql", "mysqldump", "-uroot", "--no-data",
                               "--skip-comments", "miaosha").stdout
        try:
            shared.docker("run", "-d", "--rm", "--name", self.mysql_name,
                          "-p", "127.0.0.1::3306", "-e", "MYSQL_ROOT_PASSWORD=" + self.mysql_password,
                          "-e", "MYSQL_DATABASE=miaosha_bench", "-e", "TZ=Asia/Shanghai",
                          shared.MYSQL_IMAGE, "--default-time-zone=+08:00")
            self.containers.append(self.mysql_name)
            shared.docker("run", "-d", "--rm", "--name", self.redis_name,
                          "-p", "127.0.0.1::6379", "-e", "BENCH_REDIS_PASSWORD=" + self.redis_password,
                          shared.REDIS_IMAGE, "sh", "-c",
                          'exec redis-server --requirepass "$BENCH_REDIS_PASSWORD" --appendonly no')
            self.containers.append(self.redis_name)
            shared.wait_until("测试 MySQL", lambda: self.mysql("SELECT 1") == "1", 90)
            shared.wait_until("测试 Redis", lambda: self.redis("PING") == "PONG", 30)
            shared.docker("exec", "-i", "-e", "MYSQL_PWD=" + self.mysql_password,
                          self.mysql_name, "mysql", "-uroot", "miaosha_bench",
                          input_bytes=schema)
            self.start_time = datetime.now(shared.CHINA_TIME) + timedelta(seconds=55)
            end_time = self.start_time + timedelta(minutes=15)
            stamp = lambda dt: dt.strftime("%Y-%m-%d %H:%M:%S")
            self.mysql(
                "INSERT INTO item(id,title,price,description,sales,img_url) VALUES"
                "(420001,'cache test item',100,'isolated cache fixture',0,'img'),"
                "(420002,'other item',50,'independent key',0,'img');"
                "INSERT INTO item_stock(id,stock,item_id) VALUES(420001,80,420001),(420002,80,420002);"
                "INSERT INTO promo(id,promo_name,start_date,item_id,promo_item_price,end_date)"
                "VALUES(700001,'cache test promo','{}',420001,10,'{}');"
                "INSERT INTO sequence_info(name,current_value,step) VALUES('order_info',1,1);"
                .format(stamp(self.start_time), stamp(end_time))
            )
            shared.docker("exec", "miaosha-rocketmq-broker", "sh", "mqadmin",
                          "updateTopic", "-b", "127.0.0.1:10911", "-t", self.topic,
                          "-r", "4", "-w", "4")
            self.topic_created = True
            self.mysql_port = shared.mapped_port(self.mysql_name, "3306/tcp")
            self.redis_port = shared.mapped_port(self.redis_name, "6379/tcp")
            self.temp_dir = tempfile.mkdtemp(prefix="cache-bench-")
            return self
        except BaseException:
            self.__exit__(None, None, None)
            raise

    def __exit__(self, *_):
        self.stop_apps()
        if self.topic_created:
            shared.docker("exec", "miaosha-rocketmq-broker", "sh", "mqadmin",
                          "deleteTopic", "-c", "DefaultCluster",
                          "-n", "miaosha-rocketmq-namesrv:9876", "-t", self.topic, check=False)
        for name in reversed(self.containers):
            shared.stop_container(name)
        if self.temp_dir:
            path = Path(self.temp_dir).resolve()
            if path.parent == Path(tempfile.gettempdir()).resolve() and path.name.startswith("cache-bench-"):
                shutil.rmtree(path)

    def stop_apps(self):
        for app in self.apps:
            if app["process"].poll() is None:
                app["process"].terminate()
                try:
                    app["process"].wait(timeout=10)
                except subprocess.TimeoutExpired:
                    app["process"].kill()
                    app["process"].wait(timeout=10)
            app["log"].close()
        self.apps.clear()

    def start_apps(self, count):
        self.stop_apps()
        environment = os.environ.copy()
        environment.update({
            "SPRING_DATASOURCE_URL": "jdbc:mysql://127.0.0.1:{}/miaosha_bench?useUnicode=true&characterEncoding=UTF-8&useSSL=false".format(self.mysql_port),
            "SPRING_DATASOURCE_USERNAME": "root",
            "SPRING_DATASOURCE_PASSWORD": self.mysql_password,
            "SPRING_REDIS_HOST": "127.0.0.1",
            "SPRING_REDIS_PORT": str(self.redis_port),
            "SPRING_REDIS_PASSWORD": self.redis_password,
            "MQ_NAMESERVER_ADDR": "127.0.0.1:19876",
            "MQ_TOPICNAME": self.topic,
            "MIAOSHA_PROMO_PUBLISH_TOKEN": self.publish_token,
        })
        for index in range(count):
            port = shared.free_port()
            log_path = Path(self.temp_dir) / "app-{}-{}.log".format(index, time.time_ns())
            log = log_path.open("wb")
            process = subprocess.Popen([
                "D:/software/jdk-8/bin/java.exe", "-Duser.timezone=Asia/Shanghai",
                "-jar", str(self.jar_path),
                "--server.port=" + str(port), "--miaosha.cache-mode=" + self.mode,
            ], cwd=str(ROOT), env=environment, stdout=log, stderr=subprocess.STDOUT)
            self.apps.append({"process": process, "log": log, "log_path": log_path,
                              "base": "http://127.0.0.1:" + str(port)})
        for app in self.apps:
            def ready():
                if app["process"].poll() is not None:
                    raise RuntimeError("应用启动失败，exit={}".format(app["process"].returncode))
                return shared.http_json(app["base"], "GET", "/item/get?id=420002").get("status") == "success"
            shared.wait_until("应用启动", ready, 90)
        return [app["base"] for app in self.apps]

    def reset_sql_log(self):
        # 只在一次性 MySQL 中启用日志；原始 SQL 可能含敏感值，不归档。
        self.mysql("SET GLOBAL general_log='OFF'; SET GLOBAL log_output='TABLE';"
                   "TRUNCATE TABLE mysql.general_log; SET GLOBAL general_log='ON';")
        if self.mysql("SHOW GLOBAL VARIABLES LIKE 'general_log'").split("\t")[-1] != "ON":
            raise RuntimeError("隔离 MySQL 查询日志未启用")

    def sql_count(self, item_id):
        query = (
            "SELECT COUNT(*) FROM mysql.general_log "
            "WHERE command_type IN ('Execute','Query') "
            "AND LOWER(argument) REGEXP 'from[[:space:]]+item[[:space:]]+where' "
            "AND argument LIKE '%{}%' AND argument NOT LIKE '%mysql.general_log%'".format(item_id)
        )
        return int(self.mysql(query))


def read_one(base, item_id, barrier=None):
    if barrier:
        barrier.wait(timeout=10)
    started = time.perf_counter()
    try:
        payload = shared.http_json(base, "GET", "/item/get?id=" + str(item_id))
        data = payload.get("data")
        return {"status": payload.get("status"), "err_code": data.get("errCode") if isinstance(data, dict) else None,
                "sales": data.get("sales") if isinstance(data, dict) else None,
                "stock": data.get("stock") if isinstance(data, dict) else None,
                "promo_status": data.get("promoStatus") if isinstance(data, dict) else None,
                "latency_ms": round((time.perf_counter() - started) * 1000, 3)}
    except Exception as error:
        return {"status": "network_error", "error": type(error).__name__,
                "latency_ms": round((time.perf_counter() - started) * 1000, 3)}


def parallel_reads(bases, item_id, per_instance=20):
    count = per_instance * len(bases)
    gate = Barrier(count)
    with ThreadPoolExecutor(max_workers=count) as pool:
        futures = [pool.submit(read_one, base, item_id, gate)
                   for base in bases for _ in range(per_instance)]
        return [future.result() for future in futures]


def summarize(rows, sql_count):
    latencies = [row["latency_ms"] for row in rows]
    statuses = {}
    for row in rows:
        status = row["status"]
        statuses[status] = statuses.get(status, 0) + 1
    return {"requests": len(rows), "statuses": statuses, "mysql_item_selects": sql_count,
            "latency_ms": {key: round(percentile(latencies, value) or 0, 3)
                           for key, value in (("p50", 50), ("p95", 95), ("p99", 99))}}


def hot_round(fixture, instances, round_id):
    bases = fixture.start_apps(instances)
    fixture.redis("DEL", "item_420001")
    fixture.reset_sql_log()
    rows = parallel_reads(bases, ITEM_ID)
    summary = summarize(rows, fixture.sql_count(ITEM_ID))
    if summary["statuses"] != {"success": len(rows)}:
        raise RuntimeError("热点读响应异常：{}".format(summary["statuses"]))
    return rows, {"round": round_id, "scenario": "hot", "instances": instances, **summary}


def missing_round(fixture, round_id):
    base = fixture.start_apps(1)[0]
    sequential_id = 499000 + round_id * 2
    parallel_id = sequential_id + 1
    fixture.reset_sql_log()
    rows = [read_one(base, sequential_id) for _ in range(50)]
    sequential = summarize(rows, fixture.sql_count(sequential_id))
    fixture.reset_sql_log()
    parallel = parallel_reads([base], parallel_id)
    concurrent = summarize(parallel, fixture.sql_count(parallel_id))
    if sequential["statuses"] != {"fail": 50} or concurrent["statuses"] != {"fail": 20}:
        raise RuntimeError("查无响应异常")
    return rows + parallel, {"round": round_id, "scenario": "missing", "mode": fixture.mode,
                              "sequential": sequential, "parallel": concurrent,
                              "marker_ttl_seconds": int(fixture.redis("TTL", "item_missing_" + str(sequential_id)))}


def create_after_missing(fixture):
    """先触发查无，再经真实创建接口检查提交后的标记清理。"""
    base = fixture.apps[0]["base"]
    next_id = int(fixture.mysql(
        "SELECT AUTO_INCREMENT FROM information_schema.TABLES "
        "WHERE TABLE_SCHEMA='miaosha_bench' AND TABLE_NAME='item'"))
    first = read_one(base, next_id)
    if first["status"] != "fail":
        raise RuntimeError("新商品 ID 在创建前应不存在")
    marker_before = fixture.redis("EXISTS", "item_missing_" + str(next_id))
    created = shared.require_success(shared.http_json(base, "POST", "/item/create", {
        "title": "created-after-miss", "description": "isolated created item",
        "price": 20, "stock": 5, "imgUrl": "img",
    }), "创建商品")
    marker_after = fixture.redis("EXISTS", "item_missing_" + str(next_id))
    observed = read_one(base, next_id)
    if created.get("id") != next_id or observed["status"] != "success" or marker_after != "0":
        raise RuntimeError("创建后仍被查无标记挡住")
    return {"scenario": "create_after_missing", "item_id": next_id,
            "marker_before": marker_before, "marker_after": marker_after,
            "created_id": created.get("id"), "result_status": observed["status"]}


def expiry_after_missing(fixture):
    """把隔离标记的剩余时间缩到一秒，验证过期后会重新查 MySQL。"""
    item_id = 499999
    base = fixture.apps[0]["base"]
    fixture.reset_sql_log()
    first = read_one(base, item_id)
    if first["status"] != "fail" or fixture.redis("EXISTS", "item_missing_" + str(item_id)) != "1":
        raise RuntimeError("首次查无未留下标记")
    fixture.redis("EXPIRE", "item_missing_" + str(item_id), "1")
    time.sleep(1.2)
    second = read_one(base, item_id)
    selects = fixture.sql_count(item_id)
    if second["status"] != "fail" or selects != 2:
        raise RuntimeError("标记过期后未重新查询数据库")
    return {"scenario": "marker_expiry", "item_id": item_id,
            "responses": [first["status"], second["status"]], "mysql_item_selects": selects}


def create_user(fixture, app, round_id):
    phone = "199{:08d}".format(20000000 + round_id)
    password = "CacheBench123!"
    base = app["base"]
    opener = urllib.request.build_opener(
        urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    shared.require_success(shared.http_json(base, "POST", "/user/getotp",
                                           {"telphone": phone}, opener=opener), "获取 OTP")
    app["log"].flush()
    contents = app["log_path"].read_text(encoding="utf-8", errors="replace")
    match = re.search(r"telphone = {} & otpCode = (\d+)".format(phone), contents)
    if not match:
        raise RuntimeError("未找到测试用户 OTP")
    shared.require_success(shared.http_json(base, "POST", "/user/register",
                                           {"telphone": phone, "otpCode": match.group(1),
                                            "name": "cachebench", "gender": 1, "age": 22,
                                            "password": password}, opener=opener), "注册")
    return shared.require_success(shared.http_json(base, "POST", "/user/login",
                                                  {"telphone": phone, "password": password}), "登录")


def sales_round(fixture, round_id):
    base = fixture.start_apps(1)[0]
    app = fixture.apps[0]
    if round_id == 1:
        shared.require_success(shared.http_json(
            base, "POST", "/item/publishpromo?id=" + str(PROMO_ID),
            headers={"X-Promo-Publish-Token": fixture.publish_token}), "活动发布")
    token = create_user(fixture, app, round_id)
    wait = (fixture.start_time - datetime.now(shared.CHINA_TIME)).total_seconds()
    if wait > 0:
        time.sleep(wait + 1)
    promo_token = shared.require_success(shared.http_json(
        base, "POST", "/order/generatetoken?" + urllib.parse.urlencode({"token": token}),
        {"itemId": ITEM_ID, "promoId": PROMO_ID, "verifyCode": ""}), "发秒杀令牌")
    # 下单前最后一步预热详情，使销量短缓存确实在有效期内遇到订单提交。
    before = read_one(base, ITEM_ID)
    if before["status"] != "success":
        raise RuntimeError("预热详情失败")
    mysql_sales_before = int(fixture.mysql("SELECT sales FROM item WHERE id=420001"))
    request_id = "cache-sales-{}-{}".format(fixture.run_id, round_id)
    order_response = shared.http_json(
        base, "POST", "/order/createorder?" + urllib.parse.urlencode({"token": token}),
        {"itemId": ITEM_ID, "promoId": PROMO_ID, "amount": 1,
         "promoToken": promo_token, "requestId": request_id})
    if order_response.get("status") == "pending":
        order_response = shared.wait_until("订单结果", lambda: (lambda p: p if p.get("status") != "pending" else None)(
            shared.http_json(base, "GET", "/order/result?" + urllib.parse.urlencode(
                {"token": token, "requestId": request_id}))), 30)
    order = shared.require_success(order_response, "真实下单")
    ordered_at = time.monotonic()
    expected_sales = mysql_sales_before + 1
    fixture.reset_sql_log()
    observations = []
    while time.monotonic() - ordered_at < 10:
        row = read_one(base, ITEM_ID)
        row["elapsed_seconds"] = round(time.monotonic() - ordered_at, 3)
        observations.append(row)
        if row["sales"] == expected_sales:
            break
        time.sleep(0.2)
    after = shared.wait_until("MQ 库存同步", lambda: (lambda s: s if
        s["mysql"]["stock"] == shared.INITIAL_STOCK - round_id and
        s["redis"]["stock"] == shared.INITIAL_STOCK - round_id and
        s["mysql"]["sales"] == round_id and s["mysql"]["order_count"] == round_id and
        s["mysql"]["successful_stock_logs"] == round_id and
        s["mysql"]["consume_logs"] == round_id else None)(
        shared.snapshot(fixture.mysql_name, fixture.mysql_password,
                        fixture.redis_name, fixture.redis_password)), 45)
    read_sql_count = fixture.sql_count(ITEM_ID)
    return observations, {
        "round": round_id, "scenario": "sales", "request_id": request_id,
        "order_id": order.get("orderId"), "before": before,
        "mysql_sales_before": mysql_sales_before,
        "observed_sales_after_seconds": next(
            (row["elapsed_seconds"] for row in observations if row["sales"] == expected_sales), None),
        "last_observed_sales": observations[-1]["sales"], "expected_sales": expected_sales,
        "mysql_sales": after["mysql"]["sales"], "redis_stock": after["redis"]["stock"],
        "mysql_stock": after["mysql"]["stock"], "consume_logs": after["mysql"]["consume_logs"],
        "read_requests": len(observations),
        "mysql_item_selects_during_reads": read_sql_count,
    }


def write_rows(path, rows):
    fields = ["round", "status", "err_code", "sales", "stock", "promo_status",
              "latency_ms", "elapsed_seconds", "error"]
    with path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(handle, fieldnames=fields, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)


def main():
    parser = argparse.ArgumentParser(description="隔离商品详情缓存前后对照压测")
    parser.add_argument("--scenario", choices=("hot", "missing", "sales"), required=True)
    parser.add_argument("--label", required=True)
    parser.add_argument("--instances", type=int, choices=(1, 2), default=1)
    parser.add_argument("--cache-mode", choices=("multi-level", "redis-only", "none"),
                        default="multi-level")
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--jar", type=Path, default=ROOT / "target/miaosha-1.0-SNAPSHOT.jar")
    parser.add_argument("--expect-sales-fresh", action="store_true",
                        help="要求真实订单提交后 3 秒内读到 MySQL 新销量")
    args = parser.parse_args()
    args.jar = args.jar.resolve()
    if not args.jar.is_file():
        parser.error("JAR 不存在：{}".format(args.jar))
    if args.repeats < 1 or args.scenario != "hot" and args.instances != 1:
        parser.error("repeats 必须大于零；双实例只用于 hot 场景")
    run_id = datetime.now(shared.CHINA_TIME).strftime("%Y%m%d-%H%M%S") + "-" + secrets.token_hex(2)
    result_dir = ROOT / "benchmarks" / "runs" / ("cache-" + args.label + "-" + run_id)
    result_dir.mkdir(parents=True, exist_ok=False)
    records = []
    rows = []
    status = "failed"
    try:
        with Fixture(run_id, result_dir, args.cache_mode, args.jar) as fixture:
            for round_id in range(1, args.repeats + 1):
                if args.scenario == "hot":
                    round_rows, record = hot_round(fixture, args.instances, round_id)
                elif args.scenario == "missing":
                    round_rows, record = missing_round(fixture, round_id)
                else:
                    round_rows, record = sales_round(fixture, round_id)
                records.append(record)
                rows.extend({"round": round_id, **row} for row in round_rows)
                print("[cache] {} round={} {}".format(args.scenario, round_id,
                                                       json.dumps(record, ensure_ascii=False)), flush=True)
                if args.scenario == "sales" and args.expect_sales_fresh:
                    seen = record["observed_sales_after_seconds"]
                    if seen is None or seen > 3:
                        raise RuntimeError("已提交订单的销量未在 3 秒内可见")
            if args.scenario == "missing":
                created = create_after_missing(fixture)
                records.append(created)
                print("[cache] create-after-missing " + json.dumps(created, ensure_ascii=False), flush=True)
                if args.cache_mode != "none":
                    expiry = expiry_after_missing(fixture)
                    records.append(expiry)
                    print("[cache] marker-expiry " + json.dumps(expiry, ensure_ascii=False), flush=True)
            status = "passed"
    except Exception as error:
        records.append({"error": str(error)})
        print("[cache] failed: {}".format(error), file=sys.stderr, flush=True)
    finally:
        write_rows(result_dir / "requests.csv", rows)
        output = {
            "status": status, "scenario": args.scenario, "label": args.label,
            "instances": args.instances, "mode": args.cache_mode, "repeats": args.repeats,
            "item_id": ITEM_ID, "promo_id": PROMO_ID,
            "git_head": shared.run(["git", "rev-parse", "HEAD"]).stdout.decode().strip(),
            "jar_sha256": hashlib.sha256(args.jar.read_bytes()).hexdigest(),
            "records": records,
        }
        if args.scenario == "hot" and status == "passed":
            output["median_mysql_item_selects"] = median(
                record["mysql_item_selects"] for record in records)
        if args.scenario == "missing" and status == "passed":
            output["median_sequential_mysql_selects"] = median(
                record["sequential"]["mysql_item_selects"] for record in records
                if record["scenario"] == "missing")
        shared.write_json(result_dir / "summary.json", output)
        print("[cache] results=" + str(result_dir), flush=True)
    return 0 if status == "passed" else 1


if __name__ == "__main__":
    sys.exit(main())
