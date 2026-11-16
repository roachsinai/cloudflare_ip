#!/usr/bin/env bash
# 停止本地订阅优选服务
set -euo pipefail
cd "$(dirname "$0")"
PID_FILE="optimal_ip/server.pid"

if [ ! -f "$PID_FILE" ]; then
    echo "未找到 PID 文件（服务可能没有在运行）"
    exit 0
fi

PID="$(cat "$PID_FILE")"
if kill -0 "$PID" 2>/dev/null; then
    pkill -TERM -P "$PID" 2>/dev/null || true   # 结束可能还在跑的 cfst 子进程
    kill "$PID" 2>/dev/null || true
    for _ in $(seq 1 25); do                    # 最多等 5 秒优雅退出
        kill -0 "$PID" 2>/dev/null || break
        sleep 0.2
    done
    if kill -0 "$PID" 2>/dev/null; then
        echo "优雅退出超时，强制结束"
        pkill -KILL -P "$PID" 2>/dev/null || true
        kill -9 "$PID" 2>/dev/null || true
        sleep 0.5
    fi
    echo "已停止服务 (PID $PID)"
else
    echo "服务并未在运行 (PID $PID)"
fi
rm -f "$PID_FILE"
