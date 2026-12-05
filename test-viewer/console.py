"""Miaosha 业务测试操作盘：本机控制台进程。

职责：提供操作盘页面、已有用户和活动列表，并按页面选定的活动返回库存、基线与进程状态。
只监听 127.0.0.1。MySQL / Redis 密码保留在本进程内存，不经过浏览器。
预热经过控制台，以便对账基线与预热串行处理。其他业务请求由浏览器直连 Spring 后端。

用法：
    python console.py                 启动并打开浏览器
    python console.py --self-check    只运行自检，不连接任何服务
"""
import argparse
import errno
import getpass
import http.client
import json
import os
import sys
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest.mock import patch
from urllib.parse import parse_qs, urlsplit

import backend
import datasource
import reconcile
import viewer_lifecycle

ROOT = os.path.dirname(os.path.abspath(__file__))
PAGE = os.path.join(ROOT, 'console.html')
LISTEN_HOST = '127.0.0.1'
LISTEN_PORT = 8090

SECRETS = {}
BACKEND = backend.Backend()
BASELINES = {}
LOCK = threading.Lock()


def read_secrets():
    """读取 MySQL 与 Redis 密码：优先用当前终端已有的环境变量，否则交互输入。"""
    mysql = os.environ.get('MYSQL_PASSWORD') or getpass.getpass('请输入本机 MySQL 现用密码：')
    redis = os.environ.get('REDIS_PASSWORD') or getpass.getpass('请输入本机 Redis 现用密码：')
    if not mysql or not redis:
        raise SystemExit('MySQL 和 Redis 密码不能为空。')
    return {'mysql': mysql, 'redis': redis}


def backend_status():
    """返回不依赖 MySQL、Redis 和 Docker 查询的后端状态，供日志面板快速轮询。"""
    return {'backend': BACKEND.status()}


def id_param(params, name):
    """解析可选的 Java 正整数 ID，避免把请求原文拼进库存 SQL。"""
    value = params.get(name, [None])[0]
    if value is None:
        return None
    if not value.isascii() or not value.isdecimal() or len(value) > 10 or not 0 < int(value) <= 2147483647:
        raise ValueError(f'{name} 必须是 1 到 2147483647 的整数')
    return int(value)


def selected_target(params):
    """从观察或基线请求中读取 (商品 ID, 活动 ID)，两项必须同时提供。"""
    item_id, promo_id = id_param(params, 'itemId'), id_param(params, 'promoId')
    if item_id is None and promo_id is None:
        return None
    if item_id is None or promo_id is None:
        raise ValueError('请同时指定商品 ID 和活动 ID')
    return item_id, promo_id


def overview(target, user_id):
    """返回本次请求指定的活动与用户观测数据，单个数据源故障时保留已有状态。"""
    with LOCK:
        baseline_entry = BASELINES.get(target)
    baseline, baseline_at = baseline_entry or (None, None)
    result = {
        'backend': BACKEND.status(), 'containers': datasource.containers(),
        'baselineAt': baseline_at, 'baseline': baseline,
        'keys': None, 'snapshot': None, 'verdict': 'no-target', 'detail': None,
        'logs': None, 'counts': None, 'error': None,
    }
    if target is None:
        return result
    try:
        result['snapshot'] = reconcile.snapshot(SECRETS, target)
        result['keys'] = reconcile.redis_keys(user_id, SECRETS, target)
        result['logs'] = reconcile.stock_logs(SECRETS, target[0])
        result['counts'] = reconcile.status_counts(SECRETS, target[0])
    except datasource.SourceError as exc:
        result['verdict'], result['detail'] = 'error', None
        result['error'] = str(exc)
    with LOCK:
        if BASELINES.get(target) is not baseline_entry:
            # 读取期间发生了预热或重新记录，不能用变更前的基线比较。
            baseline = result['baseline'] = result['baselineAt'] = None
    if not result['error']:
        result['verdict'], result['detail'] = reconcile.verdict(baseline, result['snapshot'])
    return result


def list_promos():
    """列出活动、绑定商品和有效期，供目标选择及预热前的校验使用。"""
    promos = datasource.mysql("""
SELECT p.id, p.item_id, p.promo_name, p.start_date, p.end_date,
       CASE WHEN NOW() < p.start_date THEN 'upcoming' WHEN NOW() > p.end_date THEN 'ended' ELSE 'active' END
FROM promo p JOIN item i ON i.id = p.item_id JOIN item_stock s ON s.item_id = p.item_id
ORDER BY p.id;
""", SECRETS)
    return [{'id': int(pid), 'itemId': int(item), 'name': name, 'startsAt': start, 'endsAt': end, 'status': status}
            for pid, item, name, start, end, status in (row.split('\t') for row in promos)]


def catalog():
    """从 MySQL 读取可登录账号和活动列表，不受 Redis 读取错误影响。"""
    users = datasource.mysql("""
SELECT u.id, u.name, u.telphone FROM user_info u
WHERE u.telphone <> '' AND EXISTS (SELECT 1 FROM user_password p WHERE p.user_id = u.id)
ORDER BY u.id DESC;
""", SECRETS)
    return {
        'users': [{'id': int(uid), 'name': name, 'telphone': phone} for uid, name, phone in (row.split('\t') for row in users)],
        'promos': list_promos(),
        'defaultPromoId': datasource.PROMO_ID,
    }


def set_baseline(target):
    """记录所选活动的库存基线；Redis 库存还未预热时拒绝记录。"""
    snapshot = reconcile.snapshot(SECRETS, target)
    if snapshot['redisStock'] is None:
        raise ValueError('Redis 库存还未预热，请先发布并预热，再记录基线。')
    at = time.strftime('%H:%M:%S')
    with LOCK:
        BASELINES[target] = (snapshot, at)
    return at


def publish(target):
    """校验活动归属，调用 Spring 发布并作废受影响的基线，返回请求记录。"""
    item_id, promo_id = target
    if not any((promo['itemId'], promo['id']) == target for promo in list_promos()):
        raise ValueError('活动已变更，请刷新并重新选择。')
    connection = http.client.HTTPConnection('localhost', backend.BACKEND_PORT, timeout=20)
    request = {'method': 'GET', 'path': '/item/publishpromo', 'params': {'id': promo_id}}
    connected = False
    try:
        connection.connect()
        connected = True
        with LOCK:
            # Redis 库存按商品共用。请求发出后可能已生效，即使没收到响应也不能使用旧基线。
            for old_target in list(BASELINES):
                if old_target[0] == item_id:
                    del BASELINES[old_target]
        connection.request('GET', f'/item/publishpromo?id={promo_id}', headers={'Cache-Control': 'no-store'})
        response = connection.getresponse()
        result = json.loads(response.read(65536))
        if not isinstance(result, dict) or result.get('status') not in ('success', 'fail'):
            raise ValueError(f'后端返回 HTTP {response.status}，未提供业务结果')
        if response.status != 200 and result['status'] == 'success':
            raise ValueError(f'后端返回 HTTP {response.status}')
    except (OSError, http.client.HTTPException, ValueError) as exc:
        reason = '无法确认预热结果，请查看库存及后端日志' if connected else '无法连接后端，请确认后端已启动'
        result = {'status': 'fail', 'data': {'errCode': 'PUBLISH', 'errMsg': f'{reason}（{exc}）。'}}
    finally:
        connection.close()
    return {'request': request, 'result': result}


def action(name, params):
    """执行页面控制动作；发布和基线动作统一用活动绑定的商品范围。"""
    if name in ('baseline', 'reset-baseline', 'publish'):
        target = selected_target(params)
        if target is None:
            raise ValueError('请先选择测试活动')
        if name == 'publish':
            return publish(target)
        if name == 'baseline':
            return '已记录基线（%s）' % set_baseline(target)
        with LOCK:
            BASELINES.pop(target, None)
        return '已清除基线'
    if name == 'start':
        BACKEND.start(SECRETS)
        return '已发出启动请求，后端就绪需要约一分钟'
    if name == 'stop':
        return BACKEND.stop()
    if name == 'stop-dependencies':
        if BACKEND.managed() or BACKEND.listening():
            raise ValueError('请先停止后端，再停止依赖容器。')
        return backend.stop_dependencies()
    raise KeyError(name)


class ViewerServer(ThreadingHTTPServer):
    """让 Windows 上同一个控制台地址只能由一个实例监听。"""

    # Windows 的 SO_REUSEADDR 会让重复启动的 HTTP 服务共用同一端口。
    allow_reuse_address = os.name != 'nt'

    def __init__(self, address, handler):
        """串行执行控制动作，保证退出开始后不会再接受后端启动。"""
        self.action_lock = threading.Lock()
        self.closing = False
        super().__init__(address, handler)


class Handler(BaseHTTPRequestHandler):
    """只响应本机回环地址上的 GET 与 POST；业务写操作不在这里，页面直接调用后端。"""

    def do_GET(self):
        """提供页面、选项和按请求范围读取的观测 JSON。"""
        parts = urlsplit(self.path)
        if parts.path in ('/', '/console.html'):
            return self._file(PAGE)
        if parts.path == '/api/overview':
            params = parse_qs(parts.query, keep_blank_values=True)
            try:
                target, user_id = selected_target(params), id_param(params, 'userId')
            except ValueError as exc:
                return self._json({'error': str(exc)}, 400)
            return self._json(overview(target, user_id))
        if parts.path == '/api/backend':
            return self._json(backend_status())
        if parts.path == '/api/catalog':
            try:
                return self._json(catalog())
            except datasource.SourceError as exc:
                return self._json({'error': str(exc)}, 503)
        return self._json({'error': 'not found'}, 404)

    def do_POST(self):
        """执行页面按钮动作，或接收本机启动器发来的退出请求。"""
        parts = urlsplit(self.path)
        if parts.path == viewer_lifecycle.LAUNCHER_SHUTDOWN:
            return self._shutdown_from_launcher()
        length = int(self.headers.get('Content-Length') or 0)
        if length > 4096:
            return self._json({'error': '请求体过大'}, 413)
        params = parse_qs(self.rfile.read(length).decode('utf-8'), keep_blank_values=True)
        if parts.path != '/api/action':
            return self._json({'error': 'not found'}, 404)
        # 只接受本页面发出的请求，避免其他网页向本机控制台下发启停指令。
        origin = self.headers.get('Origin')
        if origin and origin != 'http://%s:%d' % (LISTEN_HOST, LISTEN_PORT):
            return self._json({'error': 'forbidden'}, 403)
        try:
            with self.server.action_lock:
                if self.server.closing:
                    return self._json({'error': '测试台正在退出'}, 409)
                result = action(params.get('name', [''])[0], params)
            self._json(result if isinstance(result, dict) else {'message': result})
        except ValueError as exc:
            self._json({'error': str(exc)}, 400)
        except Exception as exc:
            self._json({'error': str(exc)}, 500)

    def _shutdown_from_launcher(self):
        """核对启动器指定的实例，清理自管后端成功后再关闭监听。"""
        # 网页跨站请求无法带上自定义头；只接受回环 Host 且没有浏览器 Origin 的请求。
        if (self.headers.get('Origin') is not None
                or self.headers.get('Host') != f'{LISTEN_HOST}:{self.server.server_port}'
                or self.headers.get(viewer_lifecycle.LAUNCHER_PID_HEADER) != str(os.getpid())):
            return self._json({'error': 'forbidden'}, 403)
        with self.server.action_lock:
            if self.server.closing:
                return self._json({'error': '测试台正在退出'}, 409)
            try:
                if BACKEND.managed():
                    BACKEND.stop(force_after=10)
            except Exception as exc:
                # 停止失败时保持旧实例可用，让用户查看状态或重试。
                return self._json({'error': str(exc)}, 500)
            self.server.closing = True
        try:
            self._json({'message': '测试台正在退出'})
        finally:
            # 处理器在独立线程上，shutdown 可以等待 serve_forever 正常退出。
            self.server.shutdown()

    def _file(self, path):
        """返回页面文件；页面缺失时给出明确提示。"""
        if not os.path.isfile(path):
            return self._json({'error': '找不到 console.html'}, 404)
        with open(path, 'rb') as handle:
            body = handle.read()
        self._send(200, body, 'text/html; charset=utf-8')

    def _json(self, payload, status=200):
        """以 UTF-8 输出 JSON。"""
        self._send(status, json.dumps(payload, ensure_ascii=False).encode('utf-8'),
                   'application/json; charset=utf-8')

    def _send(self, status, body, content_type):
        """写出响应，禁止浏览器缓存接口结果。"""
        self.send_response(status)
        self.send_header('Content-Type', content_type)
        self.send_header('Content-Length', str(len(body)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):
        """访问日志只输出到控制台终端，默认格式即可。"""
        sys.stderr.write('%s - %s\n' % (self.address_string(), fmt % args))


def self_check():
    """验证不变式判定、结果解析和 Docker 查询命令，不连接实际服务。"""
    base = {'dbStock': 100, 'sales': 10, 'ordered': 40, 'committed': 40, 'consumed': 40, 'redisStock': 99}

    def changed(**fields):
        """在基线基础上改动若干字段，生成一个当前快照。"""
        current = dict(base)
        current.update(fields)
        return current

    sold = dict(dbStock=99, ordered=41, sales=11, committed=41)
    cases = [
        ('未记录基线', None, 'missing-baseline'),
        ('Redis 未预热', dict(base, redisStock=None), 'unprepared'),
        ('卖出一件且已收敛', changed(consumed=41, redisStock=98, **sold), 'consistent'),
        ('卖出一件，MQ 尚未消费', changed(consumed=40, redisStock=98, **dict(sold, dbStock=100)), 'in-flight'),
        ('Redis 扣了但 MySQL 订单没增加', changed(consumed=41, redisStock=98, ordered=40, dbStock=99,
                                                   sales=11, committed=41), 'inconsistent'),
        ('在途差额无法解释销量异常', changed(consumed=40, redisStock=98, sales=10, dbStock=100,
                                           ordered=41, committed=41), 'inconsistent'),
        ('订单增加但销量没变', changed(consumed=41, redisStock=98, sales=10, dbStock=99,
                                     ordered=41, committed=41), 'inconsistent'),
        ('Redis 库存未变化而 MySQL 扣减', changed(consumed=41, redisStock=99, **sold), 'inconsistent'),
    ]
    for name, current, expected in cases:
        actual, _ = reconcile.verdict(base, current)
        assert actual == expected, '%s：期望 %s，实际 %s' % (name, expected, actual)
    assert reconcile.verdict(base, base)[0] == 'consistent', '没有任何变化时应判为一致'
    assert [datasource.int_or_none(text) for text in ('', '71', '-2')] == [None, 71, -2]
    assert datasource.int_values(['3', '1', '10']) == [3, 1, 10]
    snapshot_cases()
    target_cases()
    # 模拟已经运行的 MySQL 容器，检查 SQL 确实通过 stdin 传入且中文结果可读。
    sql = "SELECT '可读';"
    password = 'mock-password'
    with patch('datasource.subprocess.run') as docker_run:
        docker_run.return_value.returncode = 0
        docker_run.return_value.stdout = '可读\n'.encode('utf-8')
        docker_run.return_value.stderr = b''
        assert datasource.mysql(sql, {'mysql': password}) == ['可读']
        args, options = docker_run.call_args
        argv = args[0]
        assert '-i' in argv and argv.count('-e') == 1
        assert argv[argv.index('-e') + 1] == 'MYSQL_PWD' and password not in argv
        assert options['input'] == sql.encode('utf-8')
        assert options['env']['MYSQL_PWD'] == password
    lifecycle_cases()
    print('self-check ok: stock facts, activity baselines, Docker queries, and viewer lifecycle')
    return 0


def lifecycle_cases():
    """验证外部 Python 不可接管，旧版只能在后端停下且身份匹配后被替换。"""
    entry = os.path.join(ROOT, 'console.py')
    owner = {'pid': 123, 'process': 'python.exe', 'started': 'fixture', 'owned': True}
    with (patch.object(viewer_lifecycle, 'listener') as inspect_listener,
          patch.object(viewer_lifecycle, 'post_to_viewer') as post,
          patch('builtins.input', return_value='r') as prompt, patch('builtins.print')):
        inspect_listener.return_value = dict(owner, owned=False)
        try:
            viewer_lifecycle.resolve_collision(LISTEN_HOST, LISTEN_PORT, entry, False)
        except RuntimeError as exc:
            assert 'PID 123' in str(exc)
        else:
            raise AssertionError('其他 Python 进程占用端口时必须拒绝接管')
        prompt.assert_not_called()
        post.assert_not_called()

        # 老版本对退出接口回 404。后端停止请求确认成功后才授权按身份终止旧进程。
        inspect_listener.return_value = owner
        post.side_effect = [404, 200]
        assert viewer_lifecycle.resolve_collision(LISTEN_HOST, LISTEN_PORT, entry, False)
        assert [call.args[2] for call in post.call_args_list] == [viewer_lifecycle.LAUNCHER_SHUTDOWN, '/api/action']
        inspect_listener.assert_called_with(LISTEN_PORT, entry, replace=owner)


def snapshot_cases():
    """使用不同于默认值的活动，验证快照按正确范围查询且拒绝错配或缺数。"""
    target = (9, 3)
    full = ['promo\t9', 'stock\t71', 'sales\t141', 'ordered\t2', 'committed\t10', 'consumed\t8']
    with (patch.object(datasource, 'mysql', return_value=full) as mysql,
          patch.object(datasource, 'redis', return_value='70') as redis):
        assert reconcile.snapshot({}, target) == {
            'dbStock': 71, 'sales': 141, 'ordered': 2, 'committed': 10, 'consumed': 8, 'redisStock': 70,
        }
        sql = mysql.call_args.args[0]
        assert 'FROM promo WHERE id = 3 AND item_id = 9' in sql
        assert 'FROM order_info WHERE item_id = 9 AND promo_id = 3' in sql
        redis.assert_called_once_with('GET', 'promo_item_stock_9', secrets={})
        keys = reconcile.redis_keys(31, {}, target)
        assert 'promo_door_count_3' in {entry['key'] for entry in keys}
        assert keys[5]['key'] == 'promo_token_3_userid_31_itemid_9'
        assert len(reconcile.redis_keys(None, {}, target)) == 5
        for incomplete, message in [(full[1:], '未绑定'), (full[:-1], '缺少数据项')]:
            mysql.return_value = incomplete
            try:
                reconcile.snapshot({}, target)
            except datasource.SourceError as exc:
                assert message in str(exc)
            else:
                raise AssertionError('活动关联或库存事实缺失时必须报错')


def target_cases():
    """验证非法 ID、未预热记录与同一商品的基线在预热后失效。"""
    first = {'itemId': ['9'], 'promoId': ['3']}
    second = {'itemId': ['12'], 'promoId': ['4']}
    same_item = {'itemId': ['9'], 'promoId': ['5']}
    assert selected_target(first) == (9, 3) and selected_target({}) is None
    for invalid in ({'itemId': ['9']}, dict(first, promoId=['3 OR 1=1']), dict(first, promoId=[''])):
        try:
            selected_target(invalid)
        except ValueError:
            pass
        else:
            raise AssertionError('参数不合法时不得查询库存')
    with (patch.dict(BASELINES, clear=True),
          patch.object(reconcile, 'snapshot', side_effect=[{'redisStock': 8}, {'redisStock': 19}, {'redisStock': 8}, {'redisStock': None}])):
        action('baseline', first)
        action('baseline', second)
        action('baseline', same_item)
        try:
            action('baseline', second)
        except ValueError as exc:
            assert '未预热' in str(exc)
        else:
            raise AssertionError('缺少 Redis 库存时不能记录基线')
        # 模拟连接建立后发送，请求超时也可能已写 Redis，须丢弃共享该库存的基线。
        with (patch.object(sys.modules[__name__], 'list_promos', return_value=[{'id': 3, 'itemId': 9}]),
              patch.object(http.client, 'HTTPConnection') as connection):
            backend_request = connection.return_value
            backend_request.getresponse.side_effect = TimeoutError('mock timeout')
            reply = action('publish', first)
            backend_request.request.assert_called_once_with('GET', '/item/publishpromo?id=3', headers={'Cache-Control': 'no-store'})
            assert reply['result']['status'] == 'fail' and '无法确认预热结果' in reply['result']['data']['errMsg']
        assert (9, 3) not in BASELINES and (9, 5) not in BASELINES
        assert BASELINES[(12, 4)][0]['redisStock'] == 19


def bind_viewer(port, open_browser):
    """在读密码前实际绑定端口。用户选择重启时，等旧实例结束后再绑定。"""
    try:
        return ViewerServer((LISTEN_HOST, port), Handler)
    except OSError as exc:
        # Windows 上已有监听或排他绑定可能分别报地址占用和拒绝访问。
        if os.name != 'nt' or exc.errno not in (errno.EADDRINUSE, errno.EACCES, 10048, 10013):
            raise RuntimeError(f'无法监听 {LISTEN_HOST}:{port}（{exc.strerror}）。') from exc
    if not viewer_lifecycle.resolve_collision(LISTEN_HOST, port, os.path.join(ROOT, 'console.py'), open_browser):
        return None
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        try:
            return ViewerServer((LISTEN_HOST, port), Handler)
        except OSError as exc:
            if exc.errno not in (errno.EADDRINUSE, errno.EACCES, 10048, 10013):
                raise RuntimeError(f'无法监听 {LISTEN_HOST}:{port}（{exc.strerror}）。') from exc
            time.sleep(0.25)
    raise RuntimeError(f'端口 {port} 仍在使用。请重新运行 start.bat 核对占用者。')


def main():
    """解析参数，绑定控制台端口后读取密码，并在退出时清理自管后端。"""
    global LISTEN_PORT
    parser = argparse.ArgumentParser(description='Miaosha 业务测试操作盘')
    parser.add_argument('--self-check', action='store_true', help='只运行自检')
    parser.add_argument('--port', type=int, default=LISTEN_PORT, help='监听端口，默认 8090')
    parser.add_argument('--no-browser', action='store_true', help='不自动打开浏览器')
    args = parser.parse_args()
    if args.self_check:
        return self_check()
    try:
        server = bind_viewer(args.port, not args.no_browser)
    except RuntimeError as exc:
        raise SystemExit(str(exc)) from exc
    if server is None:
        return 0
    LISTEN_PORT = server.server_port
    try:
        SECRETS.update(read_secrets())
        url = f'http://{LISTEN_HOST}:{LISTEN_PORT}/'
        print(f'测试台已启动 {url}   按 Ctrl+C 退出', flush=True)
        if not args.no_browser:
            threading.Timer(0.5, webbrowser.open, [url]).start()
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        try:
            with server.action_lock:
                server.closing = True
                if BACKEND.managed():
                    BACKEND.stop(force_after=10)
        finally:
            server.server_close()
    return 0


if __name__ == '__main__':
    sys.exit(main())
