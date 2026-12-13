#!/usr/bin/env bash
# 日志截断：超过上限时只保留最近部分。
# 原地重写同一 inode，追加写入进程的 fd 依然有效（copytruncate 语义，
# 截断瞬间至多丢 1~2 行正在写的日志）。
# 用法: log-rotate.sh [文件]  （默认处理 optimal_ip/server.log 与 cfst.log）
set -euo pipefail
cd "$(dirname "$0")"
CAP=10485760    # 超过 10MB 触发
KEEP=2097152    # 保留最近 2MB

# wc -c 兼容 GNU/macOS（stat -c%s 仅 GNU 可用）
_size() { wc -c < "$1" | tr -d ' '; }

rotate() {
    local f="$1" size
    [ -f "$f" ] || return 0
    size=$(_size "$f")
    [ "$size" -gt "$CAP" ] || return 0
    tail -c "$KEEP" "$f" > "$f.part" && cat "$f.part" > "$f" && rm -f "$f.part"
    echo "rotated $f: $size -> $(_size "$f") bytes"
}

if [ "${1:-}" ]; then
    rotate "$1"
else
    rotate optimal_ip/server.log
    rotate optimal_ip/cfst.log
fi
