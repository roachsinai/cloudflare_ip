#!/usr/bin/env bash
# 启动本地订阅优选服务（后台常驻）
set -euo pipefail
cd "$(dirname "$0")"

if [ ! -f .env ]; then
    echo "错误: 缺少 .env 配置文件"
    echo "请先执行: cp .env.example .env 并填入 sub_url"
    exit 1
fi

PID_FILE="optimal_ip/server.pid"
mkdir -p optimal_ip

PORT=$(grep -E '^port=' .env 2>/dev/null | tail -1 | cut -d= -f2 | tr -d ' ')
PORT=${PORT:-9986}

if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
    echo "服务已在运行 (PID $(cat "$PID_FILE"))"
    echo "Clash Verge 订阅地址: http://127.0.0.1:${PORT}/sub"
    exit 0
fi

# 等待端口释放（刚执行过 stop.sh 时旧进程优雅退出需要 1~2 秒）
for _ in $(seq 1 20); do
    if ! (echo -n > "/dev/tcp/127.0.0.1/${PORT}") 2>/dev/null; then
        break
    fi
    sleep 0.5
done
if (echo -n > "/dev/tcp/127.0.0.1/${PORT}") 2>/dev/null; then
    echo "错误: 端口 ${PORT} 仍被占用（可能服务已在运行或被其他程序占用）"
    echo "可用 lsof -ti :${PORT} 查看占用进程"
    exit 1
fi

PY="$(command -v python3 || true)"
[ -n "$PY" ] || { echo "错误: 未找到 python3"; exit 1; }

nohup "$PY" server.py >> optimal_ip/server.log 2>&1 &
echo $! > "$PID_FILE"

# 等待服务真正就绪（最多 10 秒）
for _ in $(seq 1 50); do
    if ! kill -0 "$(cat "$PID_FILE")" 2>/dev/null; then
        echo "启动失败，最近日志:"
        tail -5 optimal_ip/server.log || true
        rm -f "$PID_FILE"
        exit 1
    fi
    if curl -s -o /dev/null --max-time 2 "http://127.0.0.1:${PORT}/status" 2>/dev/null; then
        echo "服务已启动 (PID $(cat "$PID_FILE"))"
        echo "在 Clash Verge 中使用订阅地址: http://127.0.0.1:${PORT}/sub"
        echo "查看状态: http://127.0.0.1:${PORT}/status    日志: optimal_ip/server.log"
        exit 0
    fi
    sleep 0.2
done

echo "服务进程已运行但尚未就绪，最近日志:"
tail -5 optimal_ip/server.log || true
