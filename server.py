#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Cloudflare 优选 IP 订阅代理服务
================================

工作流程：
  1. 每隔 interval_minutes（默认 30 分钟）自动运行一次 cfst（CloudflareSpeedTest），
     按下载速度选出最快的 Cloudflare 优选 IP；
  2. 本地订阅地址 http://127.0.0.1:9986/sub 拉取 .env 中 sub_url 的上游订阅，
     把其中的节点 IP 替换为当前优选 IP 后返回给 Clash Verge；
  3. Clash Verge 每次刷新该订阅时，后台自动触发下一轮测速（默认 5 分钟冷却），
     本次刷新拿到的仍是上一轮的优选结果；
  4. 服务只监听 127.0.0.1，真实订阅地址只保存在 .env 中，不对外暴露。

依赖：仅 Python 3 标准库。
启动：./start.sh    停止：./stop.sh    状态：http://127.0.0.1:9986/status
"""

import csv
import http.client
import json
import os
import platform
import re
import shlex
import signal
import socket
import ssl
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime
from html import escape
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE_DIR = os.path.dirname(os.path.abspath(__file__))

IS_WINDOWS = os.name == "nt"
CFST_NAME = "cfst.exe" if IS_WINDOWS else "cfst"

if IS_WINDOWS:
    # 日志被重定向到文件时 Windows 默认用 GBK 编码，而现代编辑器多为 UTF-8；
    # 统一改成 UTF-8 输出，避免日志出现乱码
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace", line_buffering=True)
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass


def _detect_cfst_dir():
    """选择与当前平台匹配的 cfst 目录（如 cfst_windows_amd64 / cfst_darwin_arm64 /
    cfst_linux_amd64）；无完全匹配时取任意含 cfst 可执行文件的目录。"""
    arch = platform.machine().lower()
    arch = {"x86_64": "amd64", "amd64": "amd64", "aarch64": "arm64"}.get(arch, arch)
    preferred = os.path.join(BASE_DIR, "cfst", "cfst_%s_%s" % (sys.platform, arch))
    candidates = [preferred]
    cfst_root = os.path.join(BASE_DIR, "cfst")
    if os.path.isdir(cfst_root):
        candidates += [os.path.join(cfst_root, n) for n in sorted(os.listdir(cfst_root))]
    for candidate in candidates:
        if os.path.isfile(os.path.join(candidate, CFST_NAME)):
            return candidate
    return preferred


CFST_DIR = _detect_cfst_dir()
CFST_BIN = os.path.join(CFST_DIR, CFST_NAME)
STATE_DIR = os.path.join(BASE_DIR, "optimal_ip")
ENV_PATH = os.path.join(BASE_DIR, ".env")

STATE_FILE = os.path.join(STATE_DIR, "state.json")
BEST_IP_FILE = os.path.join(STATE_DIR, "best_ip.txt")
RESULT_FILE = os.path.join(STATE_DIR, "result.csv")
RESULT_TMP = RESULT_FILE + ".tmp"   # 测速中先写临时文件，成功后原子替换
IP_LIST_FILE = os.path.join(STATE_DIR, "ip.txt")
SEED_FILE = os.path.join(STATE_DIR, "seed_ips.txt")  # 种子池（一行一个 IP）
CFST_LOG_FILE = os.path.join(STATE_DIR, "cfst.log")
CFST_CONSOLE_LOG = os.path.join(STATE_DIR, "cfst_console.log")   # cfst 原始输出

CF_IPV4_URL = "https://www.cloudflare.com/ips-v4"
RUN_TIMEOUT = 20 * 60                 # 单次 cfst 运行超时（秒）
IP_LIST_REFRESH_INTERVAL = 24 * 3600  # IP 段列表刷新间隔（秒）


def log(message):
    print("[%s] %s" % (datetime.now().strftime("%Y-%m-%d %H:%M:%S"), message), flush=True)


# --------------------------------------------------------------------------
# Windows：用作业对象（Job Object）托管 cfst 子进程
#
# Windows 没有 SIGTERM/进程组信号，服务被强杀（如计划任务、任务管理器结束任务）时
# cfst 会变成孤儿进程继续跑。把 cfst 放进一个「句柄关闭即全部终止」的作业对象里，
# 服务进程一旦退出（无论何种方式），系统会连带结束作业内的所有子进程。
# --------------------------------------------------------------------------

def _win_job_assign(proc):
    if not IS_WINDOWS:
        return
    try:
        import ctypes
        from ctypes import wintypes

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

        class IO_COUNTERS(ctypes.Structure):
            _fields_ = [(name, ctypes.c_ulonglong) for name in (
                "ReadOperationCount", "WriteOperationCount", "OtherOperationCount",
                "ReadTransferCount", "WriteTransferCount", "OtherTransferCount")]

        class JOBOBJECT_BASIC_LIMIT_INFORMATION(ctypes.Structure):
            _fields_ = [
                ("PerProcessUserTimeLimit", wintypes.LARGE_INTEGER),
                ("PerJobUserTimeLimit", wintypes.LARGE_INTEGER),
                ("LimitFlags", wintypes.DWORD),
                ("MinimumWorkingSetSize", ctypes.c_size_t),
                ("MaximumWorkingSetSize", ctypes.c_size_t),
                ("ActiveProcessLimit", wintypes.DWORD),
                ("Affinity", ctypes.c_size_t),
                ("PriorityClass", wintypes.DWORD),
                ("SchedulingClass", wintypes.DWORD),
            ]

        class JOBOBJECT_EXTENDED_LIMIT_INFORMATION(ctypes.Structure):
            _fields_ = [
                ("BasicLimitInformation", JOBOBJECT_BASIC_LIMIT_INFORMATION),
                ("IoInfo", IO_COUNTERS),
                ("ProcessMemoryLimit", ctypes.c_size_t),
                ("JobMemoryLimit", ctypes.c_size_t),
                ("PeakProcessMemoryUsed", ctypes.c_size_t),
                ("PeakJobMemoryUsed", ctypes.c_size_t),
            ]

        job = kernel32.CreateJobObjectW(None, None)
        if not job:
            raise OSError("CreateJobObjectW 失败")
        info = JOBOBJECT_EXTENDED_LIMIT_INFORMATION()
        info.BasicLimitInformation.LimitFlags = 0x2000   # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        ok = kernel32.SetInformationJobObject(
            job, 9, ctypes.byref(info), ctypes.sizeof(info))  # 9 = ExtendedLimitInformation
        if not ok:
            raise OSError("SetInformationJobObject 失败")
        if not kernel32.AssignProcessToJobObject(job, int(proc._handle)):
            raise OSError("AssignProcessToJobObject 失败")
        global _CFST_JOB   # 持有句柄直到进程退出，句柄关闭时作业内进程被系统结束
        _CFST_JOB = job
    except Exception as e:
        log("警告: cfst 进程托管（Job Object）设置失败: %s" % e)


_CFST_JOB = None


# --------------------------------------------------------------------------
# 配置（从 .env 读取）
# --------------------------------------------------------------------------

def load_env(path):
    env = {}
    try:
        with open(path, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                key, _, value = line.partition("=")
                env[key.strip().lower()] = value.strip()
    except FileNotFoundError:
        pass
    return env


ENV = load_env(ENV_PATH)


def env_str(key, default=""):
    value = ENV.get(key.lower(), default)
    return value.strip() if isinstance(value, str) else default


def env_int(key, default):
    raw = ENV.get(key.lower(), "")
    if not raw:
        return default
    try:
        return int(raw.strip())
    except ValueError:
        return default


def env_float(key, default):
    raw = ENV.get(key.lower(), "")
    if not raw:
        return default
    try:
        return float(raw.strip())
    except ValueError:
        return default


SUB_URL = env_str("sub_url")


def _extract_origin(sub_url):
    """从订阅地址中的 vless://uuid@IP:PORT 解析原始节点 IP 和端口。"""
    if sub_url:
        try:
            query = urllib.parse.urlparse(sub_url).query
            for value in urllib.parse.parse_qs(query).get("url", []):
                inner = urllib.parse.unquote(value)
                m = re.search(r"@(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})", inner)
                if m:
                    return m.group(1), int(m.group(2))
        except Exception:
            pass
        m = re.search(r"(\d{1,3}(?:\.\d{1,3}){3})%3A(\d{1,5})", sub_url)
        if m:
            return m.group(1), int(m.group(2))
    return None, None


def _extract_ws_host(sub_url):
    """从订阅地址中的 vless://... 解析节点的 ws Host（再退化为 sni），
    作为「优选 IP + SNI 直连」的备选 SNI：订阅域名与节点 SNI 可能不同。"""
    if not sub_url:
        return None
    candidates = []
    try:
        query = urllib.parse.urlparse(sub_url).query
        for value in urllib.parse.parse_qs(query).get("url", []):
            candidates.append(urllib.parse.unquote(value))
    except Exception:
        pass
    candidates.append(urllib.parse.unquote(sub_url))
    for inner in candidates:
        params = {}
        for part in inner.split("?", 1)[-1].split("&"):
            key, _, value = part.partition("=")
            if key and value:
                params[key.lower()] = urllib.parse.unquote(value)
        for key in ("host", "sni"):
            value = (params.get(key) or "").strip()
            # 只接受合法域名；ws Host 带端口时去掉端口
            value = value.rsplit(":", 1)[0] if value.count(":") == 1 else value
            if re.fullmatch(r"[A-Za-z0-9.-]+\.[A-Za-z]{2,}", value):
                return value
    return None


_AUTO_IP, _AUTO_PORT = _extract_origin(SUB_URL)
ORIG_IP = env_str("original_ip") or _AUTO_IP   # 要被替换的原始 IP
PROXY_PORT = _AUTO_PORT                        # 节点端口
SUB_ORIG_SNI = _extract_ws_host(SUB_URL)       # 节点 ws Host / SNI（备用）

HOST = env_str("host", "127.0.0.1") or "127.0.0.1"
PORT = env_int("port", 9986)
INTERVAL = max(60, env_int("interval_minutes", 30) * 60)
COOLDOWN = max(0, env_int("trigger_cooldown_seconds", 300))
TEST_PORT = env_int("test_port", PROXY_PORT or 443)
EXTRA_ARGS = shlex.split(env_str("cfst_extra_args"))
# 种子池：先只测历史表现好的种子 IP，达标即采用；否则回退全量测速
SEED_COUNT = max(0, env_int("seed_count", 10))          # 容量，0 = 禁用（总是全量）
SEED_MAX_LATENCY = env_int("seed_max_latency_ms", 400)  # 种子轮达标：平均延迟上限 ms
SEED_MIN_SPEED = env_float("seed_min_speed_mb", 2.0)    # 种子轮达标：下载速度下限 MB/s
SEED_MAX_LOSS = max(0.0, min(1.0, env_float("seed_max_loss_rate", 0.0)))   # 种子轮/入池丢包率上限（0.0 = 零丢包）
MAX_LOSS = max(0.0, min(1.0, env_float("max_loss_rate", 0.25)))            # 全量轮丢包率上限（0.25 = 4 包最多丢 1 包）
PYTHON_EXE = env_str("python_exe")           # 可选，仅 Windows：指定虚拟环境 python（不设则用当前解释器）
UPSTREAM_CACHE = max(0, env_int("upstream_cache_seconds", 60))
PROFILE_UPDATE_HOURS = env_int("profile_update_hours", 1)
UPSTREAM_PROXY = env_str("upstream_proxy")   # 可选，例如 http://127.0.0.1:7897
FETCH_TIMEOUT = 20                           # 上游拉取超时（秒）

# 上游订阅 URL 解析结果
try:
    _sub = urllib.parse.urlparse(SUB_URL) if SUB_URL else None
    SUB_HOST = _sub.hostname if _sub else None
    SUB_PORT = (_sub.port or 443) if _sub else 443
    SUB_PATH = ((_sub.path or "/") + (("?" + _sub.query) if _sub.query else "")) if _sub else "/"
except ValueError:
    SUB_HOST, SUB_PORT, SUB_PATH = None, 443, "/"


# --------------------------------------------------------------------------
# 运行状态
# --------------------------------------------------------------------------

class State(object):
    def __init__(self):
        self.lock = threading.Lock()
        self.best_ip = ""          # 当前优选 IP
        self.updated_at = 0.0      # 优选 IP 产生时间
        self.last_started_at = 0.0  # 上一轮测速开始时间
        self.last_finished_at = 0.0
        self.last_error = ""
        self.running = False
        self.last_reason = ""
        self.last_round = ""      # 最近一轮类型：seed（种子轮命中）/ full（全量轮）
        self.started_round = ""   # 正在进行的这一轮类型（/testing 用）
        self.proc = None           # 正在运行的 cfst 子进程
        self.stopping = False      # 服务正在停机（此时终止 cfst 属正常行为）
        self.fetch_method = ""     # 上次成功的上游拉取方式


STATE = State()
SHUTDOWN = threading.Event()


def load_state():
    data = {}
    try:
        with open(STATE_FILE, encoding="utf-8") as f:
            data = json.load(f)
    except Exception:
        pass
    if not data.get("best_ip") and os.path.exists(BEST_IP_FILE):
        try:
            with open(BEST_IP_FILE, encoding="utf-8") as f:
                data["best_ip"] = f.read().strip()
        except Exception:
            pass
    STATE.best_ip = (data.get("best_ip") or "").strip()
    STATE.updated_at = float(data.get("updated_at") or 0)
    STATE.last_started_at = float(data.get("last_started_at") or 0)
    STATE.last_finished_at = float(data.get("last_finished_at") or 0)
    STATE.last_error = data.get("last_error") or ""
    STATE.fetch_method = data.get("fetch_method") or ""
    STATE.last_round = data.get("last_round") or ""


def save_state():
    with STATE.lock:
        data = {
            "best_ip": STATE.best_ip,
            "updated_at": STATE.updated_at,
            "last_started_at": STATE.last_started_at,
            "last_finished_at": STATE.last_finished_at,
            "last_error": STATE.last_error,
            "fetch_method": STATE.fetch_method,
            "last_round": STATE.last_round,
        }
    tmp = STATE_FILE + ".tmp"
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
        os.replace(tmp, STATE_FILE)
        with open(BEST_IP_FILE, "w", encoding="utf-8") as f:
            f.write((data["best_ip"] or "") + "\n")
    except Exception as e:
        log("保存状态失败: %s" % e)


# --------------------------------------------------------------------------
# cfst 测速
# --------------------------------------------------------------------------

def refresh_ip_list():
    """从 Cloudflare 官方更新 IPv4 段列表；失败则回退用 cfst 自带的 ip.txt。"""
    try:
        req = urllib.request.Request(CF_IPV4_URL, headers={"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(req, timeout=15) as resp:
            text = resp.read().decode("utf-8", "replace")
        lines = [l.strip() for l in text.splitlines()]
        lines = [l for l in lines if re.fullmatch(r"\d{1,3}(?:\.\d{1,3}){3}/\d{1,2}", l)]
        if len(lines) < 5:
            raise ValueError("返回内容异常（%d 段）" % len(lines))
        with open(IP_LIST_FILE, "w", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")
        log("Cloudflare IPv4 段列表已更新（%d 段）" % len(lines))
        return True
    except Exception as e:
        log("更新 IPv4 段列表失败，改用 cfst 自带 ip.txt: %s" % e)
        return False


def _cfst_command(seed_ips=None):
    """构造 cfst 命令。传入 seed_ips 时为种子轮：只测种子池，
    并以延迟/速度/丢包门槛过滤（-tl/-sl/-tlr），输出即达标 IP；
    全量轮同样施加 -tlr 丢包上限，避免高丢包 IP 占用下载测速名额。"""
    cmd = [
        CFST_BIN,
        "-t", "4",       # 延迟测速次数
        "-dn", "10",     # 下载测速数量
        "-dt", "10",     # 单个 IP 下载测速时长（秒）
        "-tp", str(TEST_PORT),  # 测速端口（与节点实际端口一致）
        "-p", "10",
        "-o", RESULT_TMP,
    ]
    if seed_ips:
        cmd += ["-ip", ",".join(seed_ips),
                "-tl", str(SEED_MAX_LATENCY), "-sl", str(SEED_MIN_SPEED),
                "-tlr", str(SEED_MAX_LOSS)]
    else:
        if os.path.exists(IP_LIST_FILE):
            cmd += ["-f", IP_LIST_FILE]
        cmd += ["-tlr", str(MAX_LOSS)]
    return cmd + EXTRA_ARGS


def _speed_value(item):
    try:
        return float(item.get("speed") or 0)
    except ValueError:
        return 0.0


def _loss_value(item):
    try:
        return max(0.0, min(1.0, float(item.get("loss") or 0)))
    except ValueError:
        return 1.0


def _latency_value(item):
    try:
        return float(item.get("latency") or 99999)
    except ValueError:
        return 99999.0


def _effective_speed(item):
    """综合有效速度 = 下载速度 * (1 - 丢包率)^2，对丢包施加平方级惩罚。"""
    loss = _loss_value(item)
    return _speed_value(item) * ((1.0 - loss) ** 2)


def _read_result_rows():
    """解析最近一个完整轮次的 result.csv，按综合有效速度（含丢包惩罚）重排。"""
    try:
        with open(RESULT_FILE, encoding="utf-8-sig") as f:
            raw = [r for r in csv.reader(f)
                   if r and re.fullmatch(r"\d{1,3}(?:\.\d{1,3}){3}", r[0].strip())]
    except Exception:
        return []
    # 列：IP 地址, 已发送, 已接收, 丢包率, 平均延迟, 下载速度(MB/s), 地区码
    keys = ("ip", "sent", "received", "loss", "latency", "speed", "region")
    rows = []
    for row in raw:
        cells = [c.strip() for c in row] + [""] * len(keys)
        rows.append(dict(zip(keys, cells[:len(keys)])))
    # 有下载速度的按有效速度降序（同分比丢包、再比延迟）；未测下载的排在后面按丢包/延迟升序
    rows.sort(key=lambda r: (
        0 if _speed_value(r) > 0 else 1,
        -_effective_speed(r),
        _loss_value(r),
        _latency_value(r),
    ))
    return rows


def _format_result_row(item):
    loss = _loss_value(item)
    eff = "  有效 %.2f" % _effective_speed(item) if (loss > 0 and _speed_value(item) > 0) else ""
    return "%s  延迟 %s ms  速度 %s MB/s  丢包 %s%s  %s" % (
        item.get("ip", "?"), item.get("latency", "-"), item.get("speed", "-"),
        item.get("loss", "-"), eff, item.get("region", ""))


def _parse_best_ip():
    """从综合重排后的 result.csv 取第一行作为优选 IP。"""
    rows = _read_result_rows()
    if rows:
        return rows[0]["ip"], rows[:3]
    return "", []


def _append_cfst_log(text):
    try:
        with open(CFST_LOG_FILE, "a", encoding="utf-8") as f:
            f.write("\n===== %s =====\n%s\n" % (datetime.now().strftime("%Y-%m-%d %H:%M:%S"), text))
    except Exception:
        pass


# --------------------------------------------------------------------------
# 种子池：历史表现好的 IP 集合，先测它们，达标即采用
# --------------------------------------------------------------------------

def _load_seeds():
    """读取种子池（一行一个 IP，顺序即新旧：头部最老、尾部最新）。"""
    try:
        with open(SEED_FILE, encoding="utf-8") as f:
            return [line.strip() for line in f
                    if re.fullmatch(r"\d{1,3}(?:\.\d{1,3}){3}", line.strip())]
    except Exception:
        return []


def _save_seeds(seeds):
    tmp = SEED_FILE + ".tmp"
    try:
        with open(tmp, "w", encoding="utf-8") as f:
            f.write("\n".join(seeds) + ("\n" if seeds else ""))
        os.replace(tmp, SEED_FILE)
    except Exception as e:
        log("保存种子池失败: %s" % e)


def _refresh_seeds(performers, replace=False):
    """维护种子池。

    performers 为本轮表现达标的 IP 列表（顺序即优劣，越靠前越优）：
    - replace=False（常规 FIFO）：已在池中的刷新为最新（移到尾部），新 IP 追加为最新，超出容量从头部淘汰
    - replace=True（种子轮全军覆没后的换血）：直接用本轮达标的新种子重建池子，淘汰已劣化的旧种子
    返回更新后的种子池。
    """
    seeds = _load_seeds()
    if SEED_COUNT <= 0:
        merged = []
    elif replace:
        merged = list(dict.fromkeys(performers))[:SEED_COUNT]
    else:
        rest = [ip for ip in seeds if ip not in performers]
        merged = (rest + list(performers))[-SEED_COUNT:]
    if merged != seeds:
        _save_seeds(merged)
    return merged


class _Interrupted(Exception):
    """服务停机导致的正常中断，不算故障。"""


class _NoResult(Exception):
    """cfst 正常结束但没有生成结果文件（种子轮/过滤后无合格 IP），可安全回退。"""


def _run_cfst_process(cmd, detail):
    """运行一次 cfst，成功后原子替换 result.csv 并返回 (best, top)。

    无产物/超时/异常时抛 RuntimeError；服务停机中断抛 _Interrupted。
    """
    # 输出不能丢弃也不能接管道：cfst 在无控制台窗口（CREATE_NO_WINDOW）运行时，
    # 标准句柄无效会让它写完进度条就直接退出（实测退出码 0xFFFFFFFF、无结果文件）；
    # 接 PIPE 又会在缓冲区满时阻塞。这里统一接到覆盖写入的日志文件，
    # 既保证测速正常，也留存最近一轮的原始输出用于排查。
    popen_kwargs = dict(cwd=CFST_DIR, stdin=subprocess.DEVNULL)
    if IS_WINDOWS:
        popen_kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    # 测速必须直连：cfst 子进程环境一律剥离代理变量（HTTP(S)_PROXY/ALL_PROXY/NO_PROXY），
    # 防止系统代理污染测速数据。cfst 本身是 Go 程序、用自定义 TCP 拨号测速，既不读
    # Windows 系统代理也不读环境代理（已实证：配置死代理地址时测速照常完成），
    # 剥离环境变量是纵深防御；网络层的 TUN 模式由启动时的 _tun_adapters_present() 检测。
    popen_kwargs["env"] = {k: v for k, v in os.environ.items()
                           if k.lower() not in
                           ("http_proxy", "https_proxy", "all_proxy", "no_proxy")}
    console = open(CFST_CONSOLE_LOG, "wb", buffering=0)
    popen_kwargs["stdout"] = console
    popen_kwargs["stderr"] = console
    try:
        proc = subprocess.Popen(cmd, **popen_kwargs)
        _win_job_assign(proc)
        with STATE.lock:
            STATE.proc = proc
        try:
            proc.wait(timeout=RUN_TIMEOUT)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
            raise RuntimeError("cfst 运行超时（>%d 分钟）" % (RUN_TIMEOUT // 60))
        # 用结果文件判断成功：cfst 结束时会等待回车（非交互模式下可能返回异常退出码），
        # 但结果文件已完整写出。原子替换保证 /ip、/result.csv 任何时刻
        # 都能读到最近一个完整轮次的数据。
        if not os.path.exists(RESULT_TMP):
            with STATE.lock:
                interrupted = STATE.stopping
            if interrupted:
                raise _Interrupted("cfst 因服务停机被中断（退出码 %s）" % proc.returncode)
            # cfst 正常结束（退出码 0）却没写结果文件：属于「无达标/无可用 IP」，
            # 不是运行故障。Windows 上 cfst 结束时会等待回车（stdin 已关闭），
            # 据此区分「运行失败」与「没有合格结果」，调用方分别按回退/失败处理。
            if proc.returncode == 0:
                raise _NoResult("cfst 正常结束但无合格结果")
            reason_txt = "被终止" if proc.returncode < 0 else str(proc.returncode)
            raise RuntimeError("cfst 未生成结果文件（退出码 %s）" % reason_txt)
        os.replace(RESULT_TMP, RESULT_FILE)
        detail.append("cfst 退出码: %s（产物: %s）" % (proc.returncode, RESULT_FILE))
        best, top = _parse_best_ip()
        if not best:
            raise RuntimeError("未能从 result.csv 解析出可用 IP")
        return best, top
    finally:
        try:
            console.close()
        except Exception:
            pass
        with STATE.lock:
            STATE.proc = None


def _commit_round(best, top, detail, round_type):
    """提交一轮测速结果：更新优选 IP 与状态。"""
    now = time.time()
    with STATE.lock:
        STATE.best_ip = best
        STATE.updated_at = now
        STATE.last_finished_at = now
        STATE.last_error = ""
        STATE.last_round = round_type
    save_state()
    detail.append("结果(前3):")
    detail.extend("  " + _format_result_row(row) for row in top)
    detail.append("优选 IP: %s（%s）" % (best, "种子轮" if round_type == "seed" else "全量轮"))


def _cfst_worker(reason):
    log("cfst 测速开始（触发: %s，测速端口 %s）" % (reason, TEST_PORT))
    detail = ["触发原因: %s" % reason,
              "环境: 已剥离 HTTP(S)_PROXY/ALL_PROXY/NO_PROXY（cfst 测速直连，不受系统代理影响）"]
    try:
        # ---- 第一步：种子轮（有种子时）----
        # 只测种子池里的 IP（带 -tl/-sl/-tlr 达标门槛），比全量快得多；
        # 有达标者就直接采用，本轮到此为止
        seeds = _load_seeds()
        seed_round_failed = False
        if SEED_COUNT > 0 and seeds:
            with STATE.lock:
                STATE.started_round = "seed"
            cmd = _cfst_command(seed_ips=seeds)
            detail.append("种子轮命令: %s" % " ".join(cmd))
            try:
                best, top = _run_cfst_process(cmd, detail)
            except _Interrupted:
                raise
            except _NoResult:
                # 种子全部不达标时 cfst -tl/-sl/-tlr 会过滤掉全部结果，属于正常回退信号
                seed_round_failed = True
                detail.append("种子轮: %d 个种子无一达标（延迟>%dms / 速度<%sMB/s / 丢包>%s），转入全量"
                              % (len(seeds), SEED_MAX_LATENCY, SEED_MIN_SPEED, SEED_MAX_LOSS))
                log("种子轮未达标（%d 个种子），转入全量测速" % len(seeds))
            except Exception as e:
                seed_round_failed = True
                detail.append("种子轮失败（转入全量）: %s" % e)
                log("种子轮异常（转入全量测速）: %s" % e)
            else:
                performers = [row["ip"] for row in _read_result_rows()
                              if _loss_value(row) <= SEED_MAX_LOSS]
                if performers:
                    _commit_round(best, top, detail, "seed")
                    pool = _refresh_seeds(performers)
                    detail.append("种子池: 达标 %d 个已刷新为最新，当前 %d 个"
                                  % (len(performers), len(pool)))
                    log("cfst 种子轮命中: 优选 IP -> %s（种子 %d 个，达标 %d 个）"
                        % (best, len(seeds), len(performers)))
                    _append_cfst_log("\n".join(detail))
                    return
                seed_round_failed = True
                detail.append("种子轮: %d 个种子无一达标（延迟>%dms / 速度<%sMB/s / 丢包>%s），转入全量"
                              % (len(seeds), SEED_MAX_LATENCY, SEED_MIN_SPEED, SEED_MAX_LOSS))
                log("种子轮未达标（%d 个种子），转入全量测速" % len(seeds))

        # ---- 第二步：全量轮（原流程） ----
        with STATE.lock:
            STATE.started_round = "full"
        cmd = _cfst_command()
        detail.append("全量轮命令: %s" % " ".join(cmd))
        best, top = _run_cfst_process(cmd, detail)
        _commit_round(best, top, detail, "full")
        ranked = [row["ip"] for row in _read_result_rows()
                  if _speed_value(row) > 0 and _loss_value(row) <= SEED_MAX_LOSS]
        pool = _refresh_seeds(ranked, replace=seed_round_failed)
        if seed_round_failed:
            detail.append("种子池换血: 淘汰旧失效种子，新入选 %d（丢包<=%s），当前 %d 个"
                          % (len(ranked), SEED_MAX_LOSS, len(pool)))
        else:
            detail.append("种子池: 入选 %d（丢包<=%s），当前 %d 个"
                          % (len(ranked), SEED_MAX_LOSS, len(pool)))
        log("cfst 测速完成: 优选 IP -> %s（原 IP: %s，有效速度排序，种子池 %d 个）"
            % (best, ORIG_IP, len(pool)))
        _append_cfst_log("\n".join(detail))
    except _Interrupted as e:
        # 服务停机时主动终止 cfst：不算故障，沿用上一轮优选结果
        log("cfst 本轮测速因服务停机被中断，沿用上一轮优选 IP")
        detail.append("中断: %s" % e)
        _append_cfst_log("\n".join(detail))
    except Exception as e:
        try:
            os.remove(RESULT_TMP)
        except OSError:
            pass
        now = time.time()
        with STATE.lock:
            STATE.last_finished_at = now
            STATE.last_error = str(e)
        save_state()
        detail.append("失败: %s" % e)
        log("cfst 测速失败（保留旧优选 IP）: %s" % e)
        _append_cfst_log("\n".join(detail))
    finally:
        with STATE.lock:
            STATE.running = False
            STATE.started_round = ""


def trigger_cfst(reason):
    """启动一轮测速（若已在运行则跳过）。返回是否真正启动。"""
    with STATE.lock:
        if STATE.running:
            return False
        STATE.running = True
        STATE.last_started_at = time.time()
        STATE.last_reason = reason
    threading.Thread(target=_cfst_worker, args=(reason,), daemon=True).start()
    return True


def maybe_trigger(reason, min_gap):
    """距上一轮开始不足 min_gap 秒或正在运行时不触发。"""
    with STATE.lock:
        if STATE.running or time.time() - STATE.last_started_at < min_gap:
            return False
    return trigger_cfst(reason)


def scheduler():
    """定时任务：每 INTERVAL 秒测速一次；每天刷新一次 IP 段列表。"""
    last_ip_refresh = 0.0
    while not SHUTDOWN.is_set():
        try:
            if time.time() - STATE.last_started_at >= INTERVAL:
                trigger_cfst("定时任务")
            if time.time() - last_ip_refresh >= IP_LIST_REFRESH_INTERVAL:
                if refresh_ip_list():
                    last_ip_refresh = time.time()
                else:
                    last_ip_refresh = time.time() - IP_LIST_REFRESH_INTERVAL + 3600  # 1 小时后重试
        except Exception as e:
            log("调度器异常: %s" % e)
        SHUTDOWN.wait(5)


# --------------------------------------------------------------------------
# 上游订阅拉取（带缓存）
#
# 上游域名托管在 Cloudflare 上，直连其 8443 端口可能被阻断，因此提供三种方式：
#   cf_ip  : 通过当前优选 IP（或原节点 IP）+ 正确 SNI 直连 Cloudflare 边缘（首选）
#   direct : 普通 DNS 解析直连（适用于不在 Cloudflare 上的订阅）
#   proxy  : 通过本地代理（.env 配置 upstream_proxy 后启用）
# 优先尝试上次成功的方式，成功后记住，下次直接用它。
# --------------------------------------------------------------------------

UPSTREAM_LOCK = threading.Lock()
UPSTREAM = {"body": b"", "headers": {}, "ts": 0.0}

FORWARD_HEADERS = (
    "subscription-userinfo",
    "content-disposition",
    "profile-web-page-url",
    "profile-update-interval",
)


def _fetch_via_cf_ip(user_agent, ip):
    """通过 CF 边缘 IP + SNI 访问上游订阅。

    域名在 Cloudflare 上时，任意 CF 边缘 IP 都能配合正确 SNI 服务该域名，
    与 vless 节点的优选原理一致，且不依赖 DNS 解析和本地代理。
    """
    ctx = ssl.create_default_context()
    errors = []
    tried = []
    for sni in (SUB_HOST, SUB_ORIG_SNI):
        # 订阅域名与原节点 SNI 不一致时（如多入口订阅），两者都尝试
        if not sni or sni in tried:
            continue
        tried.append(sni)
        tls = None
        try:
            sock = socket.create_connection((ip, SUB_PORT), timeout=FETCH_TIMEOUT)
            sock.settimeout(FETCH_TIMEOUT)
            tls = ctx.wrap_socket(sock, server_hostname=sni)
            conn = http.client.HTTPSConnection(sni, SUB_PORT, timeout=FETCH_TIMEOUT)
            conn.sock = tls
            conn.request("GET", SUB_PATH,
                         headers={"User-Agent": user_agent or "clash-verge/1.0"})
            resp = conn.getresponse()
            body = resp.read()
            headers = {k.lower(): v for k, v in resp.getheaders()}
            status = resp.status
        except Exception as e:
            errors.append("%s@%s: %s" % (sni, ip, e))
            continue
        finally:
            if tls is not None:
                try:
                    tls.close()
                except Exception:
                    pass
        if status != 200:
            errors.append("%s@%s: HTTP %s" % (sni, ip, status))
        elif not body:
            errors.append("%s@%s: 响应为空" % (sni, ip))
        else:
            return body, headers
    raise RuntimeError("; ".join(errors) or "无可用边缘 IP/SNI")


def _fetch_direct(user_agent):
    req = urllib.request.Request(
        SUB_URL, headers={"User-Agent": user_agent or "clash-verge/1.0"})
    try:
        with urllib.request.urlopen(req, timeout=FETCH_TIMEOUT) as resp:
            body = resp.read()
            headers = {k.lower(): v for k, v in resp.headers.items()}
    except urllib.error.HTTPError as e:
        raise RuntimeError("HTTP %s" % e.code)
    if not body:
        raise RuntimeError("响应为空")
    return body, headers


def _fetch_via_proxy(user_agent, proxy):
    opener = urllib.request.build_opener(
        urllib.request.ProxyHandler({"http": proxy, "https": proxy}))
    req = urllib.request.Request(
        SUB_URL, headers={"User-Agent": user_agent or "clash-verge/1.0"})
    with opener.open(req, timeout=FETCH_TIMEOUT) as resp:
        body = resp.read()
        headers = {k.lower(): v for k, v in resp.headers.items()}
    if not body:
        raise RuntimeError("响应为空")
    return body, headers


def fetch_upstream(user_agent):
    with UPSTREAM_LOCK:
        if UPSTREAM["body"] and time.time() - UPSTREAM["ts"] < UPSTREAM_CACHE:
            return UPSTREAM["body"], UPSTREAM["headers"]

        preferred = STATE.fetch_method if STATE.fetch_method in ("cf_ip", "direct", "proxy") else ""
        if preferred == "proxy" and not UPSTREAM_PROXY:
            preferred = ""   # 代理配置已被移除
        order = [preferred] if preferred else []
        if UPSTREAM_PROXY and "proxy" not in order:
            # 显式配置的代理优先尝试：直连链路质量差时，先走优选 IP/直连会
            # 各浪费一个 10~20 秒的读超时才轮到代理；而代理不可用（Clash 未运行）
            # 是连接拒绝、瞬时失败，立即回退无超时代价
            order.insert(0, "proxy")
        for name in ("cf_ip", "direct"):
            if name not in order:
                order.append(name)

        last_error = ""
        for method in order:
            try:
                if method == "cf_ip":
                    body, headers = _fetch_via_cf_ip(user_agent, STATE.best_ip or ORIG_IP)
                elif method == "proxy":
                    body, headers = _fetch_via_proxy(user_agent, UPSTREAM_PROXY)
                else:
                    body, headers = _fetch_direct(user_agent)
            except Exception as e:
                last_error = "%s: %s" % (method, e)
                log("上游拉取（%s 方式）失败: %s" % (method, e))
                continue
            UPSTREAM["body"] = body
            UPSTREAM["headers"] = headers
            UPSTREAM["ts"] = time.time()
            if STATE.fetch_method != method:
                with STATE.lock:
                    STATE.fetch_method = method
                save_state()
            return body, headers
        raise RuntimeError("所有拉取方式均失败（%s）" % last_error)


def _round_cn(round_type):
    """轮次类型的中文名。"""
    return {"seed": "种子", "full": "全量"}.get(round_type or "", "")


def _ts(epoch):
    """时间戳 -> 本地时间字符串；无时间戳（0/None）返回空串。"""
    if not epoch:
        return ""
    try:
        return datetime.fromtimestamp(epoch).strftime("%Y-%m-%d %H:%M:%S")
    except (TypeError, ValueError, OSError):
        return ""


# --------------------------------------------------------------------------
# HTTP 服务
# --------------------------------------------------------------------------

ENDPOINTS = {
    "/sub": "订阅地址（给 Clash Verge 用）",
    "/ip": "当前轮次 IP 排序（?format=json 取 JSON）",
    "/best": "纯文本当前优选 IP",
    "/result.csv": "最近一轮完整测速结果",
    "/refresh": "手动强制触发一轮测速",
    "/status": "服务状态 JSON",
    "/testing": "当前是否正在测速（含已运行时长）",
}


class Handler(BaseHTTPRequestHandler):
    server_version = "OptimalSub/1.0"
    protocol_version = "HTTP/1.1"
    timeout = 120

    def log_message(self, fmt, *args):
        log("%s %s" % (self.client_address[0], fmt % args))

    def _send(self, code, body, ctype="text/plain; charset=utf-8", extra=None):
        if isinstance(body, str):
            body = body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for key, value in (extra or {}).items():
            self.send_header(key, value)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _json(self, obj, code=200):
        self._send(code, json.dumps(obj, ensure_ascii=False, indent=2),
                   "application/json; charset=utf-8")

    def do_GET(self):
        self._route()

    def do_HEAD(self):
        self._route()

    def do_POST(self):
        self._route()

    def _route(self):
        path = urllib.parse.urlparse(self.path).path.rstrip("/") or "/"
        try:
            if path == "/sub":
                self._handle_sub()
            elif path in ("/", "/status"):
                self._handle_status()
            elif path == "/best":
                with STATE.lock:
                    best = STATE.best_ip
                self._send(200 if best else 503, best or "尚无优选结果")
            elif path == "/ip":
                self._handle_ip()
            elif path == "/result.csv":
                self._serve_file(RESULT_FILE, "text/csv; charset=utf-8")
            elif path == "/refresh":
                started = trigger_cfst("手动刷新")
                self._json({"triggered": started,
                            "message": "已在后台启动新一轮测速" if started
                            else "测速正在进行或刚刚启动过，已跳过"},
                           202 if started else 200)
            elif path == "/testing":
                self._handle_testing()
            else:
                self._json({"error": "not found", "endpoints": list(ENDPOINTS)}, 404)
        except BrokenPipeError:
            pass
        except Exception as e:
            log("处理 %s 出错: %s" % (path, e))
            try:
                self._send(500, "服务器内部错误: %s" % e)
            except Exception:
                pass

    def _handle_sub(self):
        # Clash Verge 刷新订阅 -> 同时触发下一轮测速（带冷却时间）
        maybe_trigger("Clash Verge 刷新订阅", COOLDOWN)
        try:
            body, headers = fetch_upstream(self.headers.get("User-Agent", ""))
        except Exception as e:
            log("/sub 上游拉取失败: %s" % e)
            self._send(502, "上游订阅获取失败: %s" % e)
            return
        with STATE.lock:
            best = STATE.best_ip
        replaced = False
        if best and ORIG_IP:
            if ORIG_IP.encode() in body:
                body = body.replace(ORIG_IP.encode(), best.encode())
                replaced = True
            else:
                log("警告: 上游内容中未找到原始 IP %s（上游格式可能有变）" % ORIG_IP)
        extra = {}
        for key in FORWARD_HEADERS:
            if key in headers:
                extra[key] = headers[key]
        if PROFILE_UPDATE_HOURS > 0:
            # 显式配置优先于上游返回值（上游是 24 小时，太不频繁）
            extra["profile-update-interval"] = str(PROFILE_UPDATE_HOURS)
        elif "profile-update-interval" in extra:
            del extra["profile-update-interval"]
        ctype = headers.get("content-type", "text/yaml; charset=utf-8")
        self._send(200, body, ctype, extra)
        log("/sub 已响应: 优选 %s（替换=%s，上游 %d 字节）"
            % (best or "无，透传原 IP", replaced, len(body)))

    def _handle_ip(self):
        """当前轮次的 IP 排序结果（浏览器直接查看；?format=json 返回 JSON）。"""
        query = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
        as_json = (query.get("format", [""])[0] or "").strip().lower() == "json"
        with STATE.lock:
            best = STATE.best_ip
            running = STATE.running
            finished_at = STATE.last_finished_at
            reason = STATE.last_reason
            last_error = STATE.last_error
            round_type = STATE.last_round
        rows = _read_result_rows()
        finished_str = _ts(finished_at)
        # 有下载速度的才是真正参与排序的 IP；其余只是通过了延迟测试
        ranked = [r for r in rows if _speed_value(r) > 0]
        if ranked:
            display = ranked
            note = ("另有 %d 个仅通过延迟测试的 IP 未显示（完整数据见 /result.csv）"
                    % (len(rows) - len(ranked))) if len(rows) > len(ranked) else ""
        elif rows:
            display = rows[:50]
            note = "未做下载测速，按延迟排序；共 %d 个，仅显示前 50" % len(rows)
        else:
            display, note = [], ""
        if as_json:
            self._json({
                "best_ip": best,
                "running": running,
                "round_finished_at": finished_at,
                "round_finished_at_str": finished_str,
                "round_reason": reason,
                "round_type": round_type,
                "test_port": TEST_PORT,
                "count": len(rows),
                "ranked_count": len(ranked),
                "last_error": last_error,
                "rows": [dict(row, rank=i + 1) for i, row in enumerate(rows)],
            })
            return

        parts = []
        parts.append('<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8">')
        parts.append('<meta name="viewport" content="width=device-width, initial-scale=1">')
        parts.append('<meta http-equiv="refresh" content="30">')
        parts.append('<title>Cloudflare 优选 IP 排序</title><style>')
        parts.append("body{font-family:-apple-system,'PingFang SC','Microsoft YaHei',sans-serif;"
                     "max-width:820px;margin:24px auto;padding:0 12px;color:#222}"
                     "h1{font-size:20px}"
                     "table{border-collapse:collapse;width:100%;font-size:14px}"
                     "th,td{padding:6px 10px;border-bottom:1px solid #e5e5e5;text-align:right}"
                     "th:first-child,td:first-child{text-align:left}"
                     "th{background:#f7f7f7;font-weight:600}"
                     ".best{background:#e8f5e9;font-weight:700}"
                     ".meta{color:#666;font-size:13px;margin:6px 0 14px}"
                     ".banner{padding:8px 12px;border-radius:6px;background:#fff8e1;"
                     "margin-bottom:12px;font-size:14px}"
                     ".err{color:#c62828;font-size:13px;margin-bottom:10px}"
                     "code{background:#f4f4f4;padding:1px 5px;border-radius:3px}")
        parts.append('</style></head><body>')
        parts.append('<h1>Cloudflare 优选 IP 排序</h1>')
        if running:
            parts.append('<div class="banner">⏳ 新一轮测速正在进行，下方为上一轮结果，'
                         '页面每 30 秒自动刷新</div>')
        if last_error:
            parts.append('<div class="err">上轮测速失败：%s（已保留旧优选 IP）</div>'
                         % escape(last_error))
        parts.append('<div class="meta">本轮完成：%s · 方式：%s · 触发：%s · 测速端口：%s · '
                     '当前优选：<b>%s</b></div>'
                     % (escape(finished_str or "无"),
                        (_round_cn(round_type) + "轮") if _round_cn(round_type) else "—",
                        escape(reason or "无"), TEST_PORT, escape(best or "无")))
        if note:
            parts.append('<div class="meta">%s</div>' % escape(note))
        if not display:
            parts.append('<p>尚无测速结果（首轮测速完成后即可查看）。</p>')
        else:
            parts.append('<table><tr><th>排名</th><th>IP 地址</th><th>平均延迟 (ms)</th>'
                         '<th>丢包率</th><th>下载速度 (MB/s)</th><th>地区</th></tr>')
            for i, row in enumerate(display):
                cls = ' class="best"' if row["ip"] == best else ""
                parts.append('<tr%s><td>%d</td><td>%s</td><td>%s</td><td>%s</td>'
                             '<td>%s</td><td>%s</td></tr>'
                             % (cls, i + 1, escape(row["ip"]),
                                escape(row.get("latency") or "-"),
                                escape(row.get("loss") or "-"),
                                escape(row.get("speed") or "-"),
                                escape(row.get("region") or "-")))
            parts.append('</table>')
        parts.append('<p class="meta">数据来自 optimal_ip/result.csv（按综合有效速度 = 速度×(1-丢包率)² 降序）· '
                     'JSON：<code>/ip?format=json</code> · 完整 CSV：<code>/result.csv</code> · '
                     '状态：<code>/status</code></p>')
        parts.append('</body></html>')
        self._send(200, "".join(parts), "text/html; charset=utf-8")

    def _handle_status(self):
        with STATE.lock:
            data = {
                "best_ip": STATE.best_ip,
                "orig_ip": ORIG_IP,
                "proxy_port": PROXY_PORT,
                "test_port": TEST_PORT,
                "running": STATE.running,
                "current_round": STATE.started_round,
                "last_reason": STATE.last_reason,
                "last_round": STATE.last_round,
                "updated_at": STATE.updated_at,
                "updated_at_str": _ts(STATE.updated_at),
                "last_started_at": STATE.last_started_at,
                "last_started_at_str": _ts(STATE.last_started_at),
                "last_finished_at": STATE.last_finished_at,
                "last_finished_at_str": _ts(STATE.last_finished_at),
                "last_error": STATE.last_error,
            }
        now = time.time()
        data["best_ip_age_seconds"] = max(0, round(now - data["updated_at"])) if data["updated_at"] else None
        data["next_scheduled_in_seconds"] = (
            round(data["last_started_at"] + INTERVAL - now) if data["last_started_at"] else 0)
        data["interval_seconds"] = INTERVAL
        data["cooldown_seconds"] = COOLDOWN
        data["sub_url_for_clash"] = "http://%s:%s/sub" % (HOST, PORT)
        data["endpoints"] = ENDPOINTS
        data["seeds"] = _load_seeds()
        data["seed_count"] = SEED_COUNT
        data["seed_max_loss_rate"] = SEED_MAX_LOSS
        data["max_loss_rate"] = MAX_LOSS
        self._json(data)

    def _handle_testing(self):
        """当前是否正在测速：?format=text 返回一句话，便于终端/脚本快速查看。"""
        with STATE.lock:
            running = STATE.running
            started = STATE.last_started_at
            reason = STATE.last_reason
            finished = STATE.last_finished_at
            err = STATE.last_error
            best = STATE.best_ip
            round_name = STATE.started_round if running else STATE.last_round
        elapsed = max(0, round(time.time() - started)) if (running and started) else None
        started_str = _ts(started)
        finished_str = _ts(finished)
        round_cn = _round_cn(round_name)
        fmt = (urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query).get(
            "format", [""])[0] or "").strip().lower()
        if fmt == "text":
            if running:
                stage = (round_cn + "轮") if round_cn else "准备中"
                self._send(200, "测速进行中（%s，触发: %s，已运行 %d 秒）\n"
                           % (stage, reason or "未知", elapsed or 0))
            elif not finished:
                self._send(200, "当前没有测速（尚未运行过）\n")
            elif err:
                self._send(200, "当前没有测速（上一轮于 %s 失败: %s）\n" % (finished_str, err))
            else:
                stage = (round_cn + "轮") if round_cn else "未知轮"
                self._send(200, "当前没有测速（上一轮: %s，%s 结束）\n" % (stage, finished_str))
            return
        self._json({
            "running": running,
            "round": round_name,
            "round_cn": round_cn,
            "reason": reason,
            "elapsed_seconds": elapsed,
            "last_started_at": started,
            "last_started_at_str": started_str,
            "last_finished_at": finished,
            "last_finished_at_str": finished_str,
            "best_ip": best,
            "last_error": err,
        })

    def _serve_file(self, path, ctype):
        try:
            with open(path, "rb") as f:
                self._send(200, f.read(), ctype)
        except FileNotFoundError:
            self._send(404, "尚未生成")


# --------------------------------------------------------------------------
# 入口
# --------------------------------------------------------------------------

def _tun_adapters_present():
    """Windows：检测 TUN/TAP 虚拟网卡（如 Clash TUN 模式）。

    TUN 模式在网络层接管所有流量，cfst 测速会被迫经过代理——测得的是代理链路
    而非本机到 CF 边缘的直连质量。应用层无法绕过，只能在启动时检测并警告。
    """
    if not IS_WINDOWS:
        return False
    try:
        out = subprocess.run(
            ["powershell", "-NoProfile", "-Command",
             "@(Get-NetAdapter -ErrorAction SilentlyContinue | Where-Object "
             "$_.Status -eq 'Up' -and $_.InterfaceDescription -match "
             "'TAP|TUN|WireGuard|Meta|Mihomo|sing-box|tun2socks').Count"],
            capture_output=True, timeout=20,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        return int(out.stdout.decode("ascii", "replace").strip() or 0) > 0
    except Exception:
        return False


def main():
    os.makedirs(STATE_DIR, exist_ok=True)

    # 虚拟环境启动器的坑：pyenv-win-venv 等虚拟环境里的 python.exe 本身是启动器，
    # 它会再用「基础解释器」把 server.py 启动一遍（此时 PYTHONPATH 已含依赖）。
    # 那样会形成 launcher + 真正服务两个进程，占端口的却是子进程。
    # 这里在启动器进程里直接改为用基础解释器重写命令行，保持单一进程。
    if os.environ.get("OPTSUB_REEXEC") != "1":
        vexec = (sys._base_executable or "")
        if vexec and os.path.realpath(vexec) != os.path.realpath(sys.executable):
            os.environ["OPTSUB_REEXEC"] = "1"
            log("检测到虚拟环境启动器，改用基础解释器直接运行: %s" % vexec)
            os.execv(vexec, [vexec, os.path.abspath(__file__)] + sys.argv[1:])

    if not SUB_URL:
        log("错误: .env 中缺少 sub_url")
        sys.exit(1)
    if not SUB_HOST:
        log("错误: sub_url 无法解析出主机名")
        sys.exit(1)
    if not ORIG_IP:
        log("错误: 无法从 sub_url 解析出节点 IP，请在 .env 中用 original_ip=... 手动指定")
        sys.exit(1)
    if not os.path.exists(CFST_BIN):
        log("错误: 未找到 cfst 可执行文件: %s（可运行 install-cfst.sh 下载）" % CFST_BIN)
        sys.exit(1)

    load_state()
    if IS_WINDOWS and _tun_adapters_present():
        log("警告: 检测到 TUN/TAP 虚拟网卡（可能是 Clash TUN 模式）——测速流量会在网络层"
            "被截走，测得的是代理链路而非直连质量。如需真实直连测速，请关闭 TUN 后重启本服务。")
    if STATE.best_ip:
        age = ""
        if STATE.updated_at:
            age = "（%d 分钟前测得）" % int((time.time() - STATE.updated_at) / 60)
        log("当前优选 IP: %s%s" % (STATE.best_ip, age))
    else:
        log("尚无优选 IP，首轮测速完成后生效；此前 /sub 将透传原始订阅")

    threading.Thread(target=scheduler, daemon=True).start()

    try:
        server = ThreadingHTTPServer((HOST, PORT), Handler)
    except OSError as e:
        log("错误: 无法监听 %s:%s: %s" % (HOST, PORT, e))
        sys.exit(1)

    def _shutdown(signum, _frame):
        log("收到信号 %s，正在退出..." % signum)
        SHUTDOWN.set()
        with STATE.lock:
            STATE.stopping = True
            if STATE.proc:
                try:
                    STATE.proc.terminate()
                except Exception:
                    pass
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _shutdown)
    signal.signal(signal.SIGINT, _shutdown)

    log("订阅优选服务已启动: http://%s:%s/sub （每 %d 分钟测速一次，测速端口 %s，替换 %s）"
        % (HOST, PORT, INTERVAL // 60, TEST_PORT, ORIG_IP))
    try:
        server.serve_forever()
    finally:
        server.server_close()
        log("已退出")


if __name__ == "__main__":
    main()
