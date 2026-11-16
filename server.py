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


def _detect_cfst_dir():
    """选择与当前平台匹配的 cfst 目录（如 cfst_darwin_arm64 / cfst_linux_amd64）；
    无完全匹配时取任意含 cfst 可执行文件的目录。"""
    arch = platform.machine().lower()
    arch = {"x86_64": "amd64", "amd64": "amd64", "aarch64": "arm64"}.get(arch, arch)
    preferred = os.path.join(BASE_DIR, "cfst", "cfst_%s_%s" % (sys.platform, arch))
    candidates = [preferred]
    cfst_root = os.path.join(BASE_DIR, "cfst")
    if os.path.isdir(cfst_root):
        candidates += [os.path.join(cfst_root, n) for n in sorted(os.listdir(cfst_root))]
    for candidate in candidates:
        if os.path.isfile(os.path.join(candidate, "cfst")):
            return candidate
    return preferred


CFST_DIR = _detect_cfst_dir()
CFST_BIN = os.path.join(CFST_DIR, "cfst")
STATE_DIR = os.path.join(BASE_DIR, "optimal_ip")
ENV_PATH = os.path.join(BASE_DIR, ".env")

STATE_FILE = os.path.join(STATE_DIR, "state.json")
BEST_IP_FILE = os.path.join(STATE_DIR, "best_ip.txt")
RESULT_FILE = os.path.join(STATE_DIR, "result.csv")
RESULT_TMP = RESULT_FILE + ".tmp"   # 测速中先写临时文件，成功后原子替换
IP_LIST_FILE = os.path.join(STATE_DIR, "ip.txt")
CFST_LOG_FILE = os.path.join(STATE_DIR, "cfst.log")

CF_IPV4_URL = "https://www.cloudflare.com/ips-v4"
RUN_TIMEOUT = 20 * 60                 # 单次 cfst 运行超时（秒）
IP_LIST_REFRESH_INTERVAL = 24 * 3600  # IP 段列表刷新间隔（秒）


def log(message):
    print("[%s] %s" % (datetime.now().strftime("%Y-%m-%d %H:%M:%S"), message), flush=True)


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


_AUTO_IP, _AUTO_PORT = _extract_origin(SUB_URL)
ORIG_IP = env_str("original_ip") or _AUTO_IP   # 要被替换的原始 IP
PROXY_PORT = _AUTO_PORT                        # 节点端口

HOST = env_str("host", "127.0.0.1") or "127.0.0.1"
PORT = env_int("port", 9986)
INTERVAL = max(60, env_int("interval_minutes", 30) * 60)
COOLDOWN = max(0, env_int("trigger_cooldown_seconds", 300))
TEST_PORT = env_int("test_port", PROXY_PORT or 443)
EXTRA_ARGS = shlex.split(env_str("cfst_extra_args"))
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
        self.proc = None           # 正在运行的 cfst 子进程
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


def save_state():
    with STATE.lock:
        data = {
            "best_ip": STATE.best_ip,
            "updated_at": STATE.updated_at,
            "last_started_at": STATE.last_started_at,
            "last_finished_at": STATE.last_finished_at,
            "last_error": STATE.last_error,
            "fetch_method": STATE.fetch_method,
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


def _cfst_command():
    cmd = [
        CFST_BIN,
        "-t", "4",       # 延迟测速次数
        "-dn", "10",     # 下载测速数量
        "-dt", "10",     # 单个 IP 下载测速时长（秒）
        "-tp", str(TEST_PORT),  # 测速端口（与节点实际端口一致）
        "-p", "10",
        "-o", RESULT_TMP,
    ]
    if os.path.exists(IP_LIST_FILE):
        cmd += ["-f", IP_LIST_FILE]
    return cmd + EXTRA_ARGS


def _read_result_rows():
    """解析最近一个完整轮次的 result.csv（cfst 已按下载速度降序排列）。"""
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
    return rows


def _format_result_row(item):
    return "%s  延迟 %s ms  速度 %s MB/s  丢包 %s  %s" % (
        item.get("ip", "?"), item.get("latency", "-"), item.get("speed", "-"),
        item.get("loss", "-"), item.get("region", ""))


def _speed_value(item):
    try:
        return float(item.get("speed") or 0)
    except ValueError:
        return 0.0


def _parse_best_ip():
    """result.csv 已按下载速度降序排列，取第一行数据。"""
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


def _cfst_worker(reason):
    cmd = _cfst_command()
    log("cfst 测速开始（触发: %s，测速端口 %s）" % (reason, TEST_PORT))
    detail = ["触发原因: %s" % reason, "命令: %s" % " ".join(cmd)]
    try:
        proc = subprocess.Popen(cmd, cwd=CFST_DIR, stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, text=True)
        with STATE.lock:
            STATE.proc = proc
        try:
            _out, err = proc.communicate(timeout=RUN_TIMEOUT)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.communicate()
            raise RuntimeError("cfst 运行超时（>%d 分钟）" % (RUN_TIMEOUT // 60))
        if proc.returncode != 0:
            tail = (err or "").strip()[-500:]
            raise RuntimeError("cfst 退出码 %s: %s" % (proc.returncode, tail or "无错误输出"))
        # 测速成功：原子替换结果文件，保证 /ip、/result.csv 任何时刻
        # 都能读到最近一个完整轮次的数据
        if not os.path.exists(RESULT_TMP):
            raise RuntimeError("cfst 未生成结果文件")
        os.replace(RESULT_TMP, RESULT_FILE)
        best, top = _parse_best_ip()
        if not best:
            raise RuntimeError("未能从 result.csv 解析出可用 IP")
        now = time.time()
        with STATE.lock:
            STATE.best_ip = best
            STATE.updated_at = now
            STATE.last_finished_at = now
            STATE.last_error = ""
        save_state()
        detail.append("结果(前3):")
        detail.extend("  " + _format_result_row(row) for row in top)
        detail.append("优选 IP: %s" % best)
        log("cfst 测速完成: 优选 IP -> %s（原 IP: %s）" % (best, ORIG_IP))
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
            STATE.proc = None
            STATE.running = False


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
    sock = socket.create_connection((ip, SUB_PORT), timeout=FETCH_TIMEOUT)
    sock.settimeout(FETCH_TIMEOUT)
    tls = ctx.wrap_socket(sock, server_hostname=SUB_HOST)
    try:
        conn = http.client.HTTPSConnection(SUB_HOST, SUB_PORT, timeout=FETCH_TIMEOUT)
        conn.sock = tls
        conn.request("GET", SUB_PATH,
                     headers={"User-Agent": user_agent or "clash-verge/1.0"})
        resp = conn.getresponse()
        body = resp.read()
        headers = {k.lower(): v for k, v in resp.getheaders()}
        status = resp.status
    finally:
        try:
            tls.close()
        except Exception:
            pass
    if status != 200:
        raise RuntimeError("HTTP %s" % status)
    if not body:
        raise RuntimeError("响应为空")
    return body, headers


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
        for name in ("cf_ip", "direct"):
            if name not in order:
                order.append(name)
        if UPSTREAM_PROXY and "proxy" not in order:
            order.append("proxy")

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
        rows = _read_result_rows()
        finished_str = (datetime.fromtimestamp(finished_at).strftime("%Y-%m-%d %H:%M:%S")
                        if finished_at else "")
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
        parts.append('<div class="meta">本轮完成：%s · 触发：%s · 测速端口：%s · '
                     '当前优选：<b>%s</b></div>'
                     % (escape(finished_str or "无"), escape(reason or "无"),
                        TEST_PORT, escape(best or "无")))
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
        parts.append('<p class="meta">数据来自 optimal_ip/result.csv（按下载速度降序）· '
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
                "last_reason": STATE.last_reason,
                "updated_at": STATE.updated_at,
                "last_started_at": STATE.last_started_at,
                "last_finished_at": STATE.last_finished_at,
                "last_error": STATE.last_error,
            }
        now = time.time()
        data["best_ip_age_seconds"] = round(now - data["updated_at"]) if data["updated_at"] else None
        data["next_scheduled_in_seconds"] = (
            round(data["last_started_at"] + INTERVAL - now) if data["last_started_at"] else 0)
        data["interval_seconds"] = INTERVAL
        data["cooldown_seconds"] = COOLDOWN
        data["sub_url_for_clash"] = "http://%s:%s/sub" % (HOST, PORT)
        data["endpoints"] = ENDPOINTS
        self._json(data)

    def _serve_file(self, path, ctype):
        try:
            with open(path, "rb") as f:
                self._send(200, f.read(), ctype)
        except FileNotFoundError:
            self._send(404, "尚未生成")


# --------------------------------------------------------------------------
# 入口
# --------------------------------------------------------------------------

def main():
    os.makedirs(STATE_DIR, exist_ok=True)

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
