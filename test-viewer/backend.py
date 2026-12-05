"""秒杀项目后端进程管理与启动诊断。

文件职责：通过本目录的 start-backend.ps1 启动应用，调用仓库的 scripts/stop-dev.ps1 停止依赖，持续收集
启动脚本输出，并判断 18091 的监听进程。控制台只结束自己启动的进程树，外部启动
的后端会显示为外部占用，避免误杀用户在 IDEA 或其他终端启动的服务。
"""
import json
import os
import re
import socket
import subprocess
import threading
import time

VIEWER_ROOT = os.path.dirname(os.path.abspath(__file__))
PROJECT_ROOT = os.path.dirname(VIEWER_ROOT)
START_SCRIPT = os.path.join(VIEWER_ROOT, 'start-backend.ps1')
STOP_SCRIPT = os.path.join(PROJECT_ROOT, 'scripts', 'stop-dev.ps1')
BACKEND_PORT = 18091
POWERSHELL = ['powershell.exe', '-NoProfile', '-ExecutionPolicy', 'Bypass']
OUTPUT_ENCODINGS = ('utf-8', 'gbk')
ORDER_PATTERN = re.compile(r'Order committed, userId=(\d+), orderId=(\d+), stockLogId=([a-f0-9]{32})')
LOG_LIMIT = 200000
LOG_TAIL = 180


def decode_output(raw):
    """按常见 Windows 输出编码解码一行，保留中文启动日志。"""
    for encoding in OUTPUT_ENCODINGS:
        try:
            return raw.decode(encoding)
        except UnicodeDecodeError:
            continue
    return raw.decode('utf-8', 'replace')


def port_owner_text(info):
    """把端口信息压成页面上的简短占用者说明。"""
    if not info or not info.get('listening'):
        return None
    process = info.get('process') or '未知进程'
    pid = info.get('pid')
    return '%s%s' % (process, ' (PID %s)' % pid if pid else '')


class Backend:
    """记录本控制台启动的后端进程、执行日志和启动失败原因。"""

    def __init__(self):
        """初始化后端进程、日志和本轮测试的观测数据。"""
        self.process = None
        self.lines = []
        self.size = 0
        self.lock = threading.Lock()
        self.orders = []
        self.started_at = None
        self.exit_code = None
        self.last_error = None

    def starting(self):
        """返回启动脚本对应的 PowerShell 进程是否仍在运行。"""
        process = self.process
        return process is not None and process.poll() is None

    def listening(self):
        """返回 18091 是否能建立本机 TCP 连接。"""
        return bool(self.port_info().get('listening'))

    def port_info(self):
        """读取 18091 的监听地址、PID 和进程名，失败时回退到 TCP 探测。"""
        if os.name == 'nt':
            command = (
                "$ErrorActionPreference='SilentlyContinue';"
                "$connection=Get-NetTCPConnection -LocalPort %s -State Listen | Select-Object -First 1;"
                "if ($null -ne $connection) {"
                "$process=Get-Process -Id $connection.OwningProcess -ErrorAction SilentlyContinue;"
                "$name=$null; if ($null -ne $process) {$name=$process.ProcessName};"
                "[PSCustomObject]@{listening=$true; localAddress=$connection.LocalAddress; "
                "port=[int]$connection.LocalPort; pid=[int]$connection.OwningProcess; process=$name} "
                "| ConvertTo-Json -Compress"
                "}" % BACKEND_PORT
            )
            try:
                done = subprocess.run(
                    POWERSHELL + ['-Command', command],
                    capture_output=True, timeout=4, encoding='utf-8', errors='replace')
                text = done.stdout.strip()
                if text:
                    value = json.loads(text)
                    value['listening'] = bool(value.get('listening'))
                    value['owner'] = port_owner_text(value)
                    return value
            except (OSError, subprocess.TimeoutExpired, ValueError, TypeError):
                pass
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.settimeout(0.5)
        try:
            listening = sock.connect_ex(('127.0.0.1', BACKEND_PORT)) == 0
        finally:
            sock.close()
        return {
            'listening': listening,
            'localAddress': '127.0.0.1',
            'port': BACKEND_PORT,
            'pid': None,
            'process': None,
            'owner': '监听进程不可识别' if listening else None,
        }

    def state(self):
        """返回 running、starting、failed、external 或 stopped 状态。"""
        return self.status()['state']

    def status(self):
        """汇总后端状态、端口占用者、启动日志和最近一次失败信息。"""
        port = self.port_info()
        process = self.process
        alive = process is not None and process.poll() is None
        if alive:
            state = 'running' if port['listening'] else 'starting'
        elif port['listening']:
            state = 'external'
        elif process is not None:
            state = 'failed'
        else:
            state = 'stopped'
        return {
            'state': state,
            'managed': alive,
            'seconds': self.seconds(),
            'log': self.tail(),
            'port': port,
            'lastError': self.last_error,
            'exitCode': self.exit_code,
        }

    def managed(self):
        """返回后端是否由当前控制台启动且仍在运行。"""
        process = self.process
        return process is not None and process.poll() is None

    def seconds(self):
        """返回本次启动至今的秒数，未运行时返回 None。"""
        if self.started_at is None or not self.managed():
            return None
        return int(time.time() - self.started_at)

    def start(self, secrets):
        """检查端口后启动开发脚本，并把子进程输出交给后台读取线程。"""
        if self.starting():
            raise ValueError('后端正在启动或已经运行')
        port = self.port_info()
        if port.get('listening'):
            message = '18091 端口已被占用：%s。请先停止原后端，再从这里启动。' % (port.get('owner') or '监听进程不可识别')
            self.last_error = message
            self._append_log('[控制台] ' + message)
            raise ValueError(message)
        environment = dict(os.environ, MYSQL_PASSWORD=secrets['mysql'], REDIS_PASSWORD=secrets['redis'])
        with self.lock:
            self.lines, self.size, self.orders = [], 0, []
            self.exit_code = None
            self.last_error = None
            self.started_at = time.time()
        try:
            process = subprocess.Popen(
                POWERSHELL + ['-File', START_SCRIPT], cwd=PROJECT_ROOT, env=environment,
                stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        except OSError as exc:
            self.last_error = '无法启动 PowerShell：%s' % exc
            self._append_log('[控制台] ' + self.last_error)
            raise ValueError(self.last_error)
        with self.lock:
            self.process = process
        self._append_log('[控制台] 已启动 test-viewer/start-backend.ps1，正在收集启动日志…')
        threading.Thread(target=self._pump, args=(process,), daemon=True).start()

    def _append_log(self, line):
        """追加一条控制台诊断日志，并限制内存中的日志总量。"""
        with self.lock:
            self.lines.append(line)
            self.size += len(line) + 1
            while self.size > LOG_LIMIT and len(self.lines) > 1:
                self.size -= len(self.lines.pop(0)) + 1

    def _pump(self, process):
        """读取指定进程的完整输出，避免停止后新一轮启动复用错误的进程引用。"""
        for raw in process.stdout:
            line = decode_output(raw).rstrip()
            self._append_log(line)
            self._collect(line)
        code = process.wait()
        with self.lock:
            self.exit_code = code
            if code != 0:
                recent = next((line for line in reversed(self.lines) if line.strip()), '无输出')
                self.last_error = '启动脚本退出码 %s：%s' % (code, recent)
                self.lines.append('[控制台] ' + self.last_error)

    def _collect(self, line):
        """从后端输出提取成功订单与库存流水的对应关系。"""
        order = ORDER_PATTERN.search(line)
        if order:
            with self.lock:
                self.orders.insert(0, {
                    'userId': int(order.group(1)),
                    'orderId': order.group(2),
                    'stockLogId': order.group(3),
                })
                del self.orders[20:]

    def stop(self, force_after=20):
        """停止当前控制台启动的进程树，超时后强制结束并返回结果说明。"""
        process = self.process
        if process is None or process.poll() is not None:
            self.process = None
            return '后端未在运行'
        self.exit_code = None
        self._signal(process.pid)
        try:
            process.wait(timeout=force_after)
            return '后端已停止'
        except subprocess.TimeoutExpired:
            self._kill(process.pid)
            process.wait(timeout=10)
            return '后端未在 %s 秒内退出，已强制结束进程树' % force_after
        finally:
            self.process = None
            deadline = time.time() + 5
            while self.exit_code is None and time.time() < deadline:
                time.sleep(0.1)

    @staticmethod
    def _signal(pid):
        """先请求结束给定 PID 及其子进程。"""
        subprocess.run(['taskkill', '/PID', str(pid), '/T'], capture_output=True)

    @staticmethod
    def _kill(pid):
        """强制结束给定 PID 及其子进程。"""
        subprocess.run(['taskkill', '/PID', str(pid), '/T', '/F'], capture_output=True)

    def tail(self, count=LOG_TAIL):
        """返回后端输出尾部，供日志面板实时展示。"""
        with self.lock:
            return self.lines[-count:]


def stop_dependencies():
    """调用仓库脚本停止依赖容器，并保留容器和数据卷。"""
    try:
        done = subprocess.run(
            POWERSHELL + ['-File', STOP_SCRIPT], stdin=subprocess.DEVNULL,
            capture_output=True, timeout=120)
    except (subprocess.TimeoutExpired, OSError) as exc:
        return '停止依赖失败：%s' % exc
    text = decode_output(done.stdout) + decode_output(done.stderr)
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    return '停止成功' if done.returncode == 0 else (lines[-1] if lines else '停止失败')
