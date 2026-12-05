"""测试台启动时的端口接管流程，使用 Windows 监听进程信息和测试台的本机 HTTP 接口。"""
import http.client
import json
import os
import subprocess
import webbrowser

from backend import POWERSHELL, decode_output

LAUNCHER_SHUTDOWN = '/api/launcher/shutdown'
LAUNCHER_PID_HEADER = 'X-Miaosha-Viewer-Pid'

# PowerShell 只返回进程身份，不输出可能含敏感信息的完整命令行。
INSPECT_LISTENER = r"""
$ErrorActionPreference = 'Stop'
$bindings = @(Get-NetTCPConnection -LocalPort ([int]$env:MIAOSHA_VIEWER_PORT) -State Listen -ErrorAction SilentlyContinue)
$loopback = @($bindings | Where-Object LocalAddress -eq '127.0.0.1')
$binding = if ($loopback) { $loopback[0] } else {
    $bindings | Where-Object { $_.LocalAddress -in @('0.0.0.0', '::') } | Select-Object -First 1
}
if (-not $binding) { return }
$ownerId = [int]$binding.OwningProcess
$owner = Get-CimInstance -ClassName Win32_Process -Filter "ProcessId = $ownerId"
$entry = [regex]::Escape($env:MIAOSHA_VIEWER_SCRIPT.Replace('/', '\'))
# 校验解释器后的入口参数必须是本工作区的绝对路径，不能只凭进程名结束 Python。
$entryPattern = '^\s*(?:"[^"]+"|\S+)(?:\s+-[Bu]+)*\s+(?:"{0}"|{0})(?:\s|$)' -f $entry
$started = if ($owner.CreationDate) { $owner.CreationDate.ToUniversalTime().ToString('yyyyMMddHHmmss.ffffff') }
$owned = $loopback.Count -eq 1 -and $started -and $owner.Name -match '^python(?:w|[0-9.]*)\.exe$' -and
    ([string]$owner.CommandLine).Replace('/', '\') -match $entryPattern

if ($env:MIAOSHA_VIEWER_REPLACE_PID) {
    if (-not $owned -or $ownerId -ne [int]$env:MIAOSHA_VIEWER_REPLACE_PID -or $started -ne $env:MIAOSHA_VIEWER_REPLACE_STARTED) {
        throw 'Listener changed before legacy replacement.'
    }
    $process = Get-Process -Id $ownerId
    # 持有已核对的 Windows 进程句柄，避免 PID 在检查与终止之间被复用。
    $null = $process.Handle
    if ($process.StartTime.ToUniversalTime().ToString('yyyyMMddHHmmss.ffffff') -ne $started) {
        throw 'Listener process was replaced.'
    }
    $process.Kill()
}
[pscustomobject]@{pid=$ownerId; process=$owner.Name; started=$started; owned=$owned} | ConvertTo-Json -Compress
"""


def listener(port, entry, replace=None):
    """读取监听者身份，或仅在 PID、启动时间和入口都匹配时结束旧版测试台。"""
    if os.name != 'nt':
        return None
    environment = dict(os.environ, MIAOSHA_VIEWER_PORT=str(port), MIAOSHA_VIEWER_SCRIPT=entry,
                       MIAOSHA_VIEWER_REPLACE_PID='', MIAOSHA_VIEWER_REPLACE_STARTED='')
    if replace:
        environment.update(MIAOSHA_VIEWER_REPLACE_PID=str(replace['pid']),
                           MIAOSHA_VIEWER_REPLACE_STARTED=replace['started'])
    try:
        done = subprocess.run(POWERSHELL + ['-NonInteractive', '-Command', INSPECT_LISTENER],
                              env=environment, capture_output=True, timeout=8, check=True)
        result = decode_output(done.stdout).strip()
        return json.loads(result) if result else None
    except (OSError, subprocess.SubprocessError, ValueError) as exc:
        raise RuntimeError('无法核对端口监听进程，请在任务管理器中确认占用者。') from exc


def post_to_viewer(host, port, path, body=b'', headers=None):
    """直接请求指定回环端口，不经代理或重定向，返回旧实例的 HTTP 状态。"""
    connection = http.client.HTTPConnection(host, port, timeout=35)
    try:
        connection.request('POST', path, body, {'Host': f'{host}:{port}', **(headers or {})})
        with connection.getresponse() as response:
            response.read(4096)
            return response.status
    finally:
        connection.close()


def resolve_collision(host, port, entry, open_browser):
    """在终端提供打开、重启或退出，返回是否应尝试接管端口。"""
    owner = listener(port, entry)
    if not owner:
        raise RuntimeError(f'无法绑定 {host}:{port}，Windows 未返回可核对的监听进程。')
    pid = owner['pid']
    if not owner['owned']:
        raise RuntimeError(f"端口 {port} 由 {owner['process'] or '未知进程'} 占用（PID {pid}）。请先处理该进程。")

    url = f'http://{host}:{port}/'
    print(f'本项目的测试台已在 {url} 运行（PID {pid}）。')
    print('回车  打开现有测试台并保留测试基线')
    print('R     结束旧实例并重启，会停止它启动的后端并清空当前测试基线')
    print('Q     退出')
    try:
        while (choice := input('请选择 [回车/R/Q] ＞ ').strip().lower()) not in ('', 'r', 'q'):
            print('请输入 R、Q 或直接按回车。')
    except (EOFError, KeyboardInterrupt):
        return False
    if choice == 'q':
        return False
    current = listener(port, entry)
    if current is None:
        return True  # 旧窗口可能在选择期间自行退出，仍要由实际 bind 确认。
    if current != owner:
        raise RuntimeError('监听进程已变更，请重新运行 start.bat 核对。')
    if not choice:
        if open_browser:
            webbrowser.open(url)
        return False

    print('正在结束旧实例并等待端口释放…', flush=True)
    try:
        status = post_to_viewer(host, port, LAUNCHER_SHUTDOWN, headers={LAUNCHER_PID_HEADER: str(pid)})
        if status == 404:
            # 旧版本只有后端停止接口，等它清理后再结束通过 Windows 核对的 Python 进程。
            current = listener(port, entry)
            if current is None:
                return True
            if current != owner:
                raise RuntimeError('监听进程已变更，请重新运行 start.bat 核对。')
            if post_to_viewer(host, port, '/api/action', b'name=stop',
                              {'Content-Type': 'application/x-www-form-urlencoded'}) != 200:
                raise RuntimeError('旧实例未能停止它启动的后端。请回到旧窗口按 Ctrl+C。')
            listener(port, entry, replace=owner)
        elif status != 200:
            raise RuntimeError(f'旧实例返回 HTTP {status}，请回到旧窗口按 Ctrl+C。')
    except (OSError, http.client.HTTPException) as exc:
        raise RuntimeError('旧实例没有完成退出。请回到旧窗口按 Ctrl+C，再运行 start.bat。') from exc
    return True
