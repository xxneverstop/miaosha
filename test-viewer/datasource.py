"""操作盘的数据来源：通过 docker exec 直读本机 MySQL 与 Redis 容器。

只执行固定的只读查询；密码经进程环境变量传给容器，不出现在命令行参数里。
依赖的容器名与端口沿用 scripts/start-dev.ps1 与 smoke-order.ps1 的约定。
"""
import os
import re
import subprocess

DOCKER_CONTEXT = 'desktop-linux'
MYSQL_CONTAINER = 'miaosha-mysql'
REDIS_CONTAINER = 'miaosha-redis'
# 用容器内数据库客户端的 UTF-8 约定编码 SQL 和解码结果。
OUTPUT_ENCODING = 'utf-8'
ITEM_ID = 6
PROMO_ID = 1


class SourceError(Exception):
    """数据源读取失败，信息会原样显示在页面上。"""


def _docker(container, args, password_var, password, stdin_text=None):
    """执行容器内命令，返回退出码、标准输出以及输出与错误的合并文本。"""
    argv = ['docker', '--context', DOCKER_CONTEXT, 'exec']
    if stdin_text is not None:
        # SQL 走管道，需要 -i 保持容器内客户端的 stdin 打开。
        argv.append('-i')
    argv += ['-e', password_var, container, *args]
    # Docker CLI 保留宿主环境，但只向容器转发该客户端需要的密码。
    environment = dict(os.environ)
    environment[password_var] = password
    payload = stdin_text.encode(OUTPUT_ENCODING) if stdin_text is not None else None
    try:
        done = subprocess.run(argv, input=payload, capture_output=True, timeout=20, env=environment)
    except subprocess.TimeoutExpired:
        return 124, '', '查询超时（20 秒）'
    except OSError as exc:
        return 127, '', '无法运行 docker：%s' % exc.strerror
    out = done.stdout.decode(OUTPUT_ENCODING, 'replace')
    err = done.stderr.decode(OUTPUT_ENCODING, 'replace')
    return done.returncode, out, out + err


def mysql(sql, secrets):
    """执行只读 SQL，返回去掉空行的输出行列表。"""
    code, out, text = _docker(
        MYSQL_CONTAINER,
        ['mysql', '-uroot', '-NB', '--connect-timeout=5', '--default-character-set=utf8mb4', 'miaosha'],
        'MYSQL_PWD', secrets['mysql'], sql)
    if code != 0 or re.search(r'^(ERROR|mysql:)', text, re.M):
        raise SourceError(_reason('MySQL', code, text))
    return [line for line in out.splitlines() if line.strip()]


def redis(*args, secrets):
    """在 DB 10 内执行只读命令，返回去掉结尾换行的输出。"""
    code, out, text = _docker(
        REDIS_CONTAINER, ['redis-cli', '--raw', '-n', '10'] + list(args),
        'REDISCLI_AUTH', secrets['redis'])
    if code != 0 or re.search(r'^(ERR|NOAUTH|WRONGPASS|AUTH failed|Could not connect)', text, re.M):
        raise SourceError(_reason('Redis', code, text))
    return out.rstrip('\r\n')


def _reason(name, code, text):
    """把容器命令的失败输出压成一行，避免页面显示整段堆栈。"""
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    return '%s 查询失败（退出码 %s）：%s' % (name, code, lines[-1] if lines else '无输出')


def int_values(lines):
    """把 mysql -NB 的单列整数输出解析为整数列表。"""
    return [int(line) for line in lines]


def int_or_none(text):
    """把 redis-cli 的输出解析为整数，Key 不存在时返回 None。"""
    return None if text == '' else int(text)


def containers():
    """列出本项目依赖容器的运行状态，Docker 未就绪时返回 None。"""
    try:
        done = subprocess.run(
            ['docker', '--context', DOCKER_CONTEXT, 'ps', '-a', '--filter', 'network=miaosha-net',
             '--format', '{{.Names}}\t{{.Status}}'],
            capture_output=True, timeout=15)
    except (subprocess.TimeoutExpired, OSError):
        return None
    if done.returncode != 0:
        return None
    text = done.stdout.decode(OUTPUT_ENCODING, 'replace')
    return [{'name': cells[0], 'status': cells[1]}
            for cells in (line.split('\t') for line in text.splitlines()) if len(cells) == 2]
