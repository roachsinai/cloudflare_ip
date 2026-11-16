#!/usr/bin/env bash
# 下载当前平台对应的 cfst（XIU2/CloudflareSpeedTest）二进制到 cfst/ 目录
# 用法：./install-cfst.sh [版本号]（默认 v2.3.5）
set -euo pipefail
cd "$(dirname "$0")"

VERSION="${1:-v2.3.5}"

OS="$(uname -s | tr '[:upper:]' '[:lower:]')"   # darwin / linux
ARCH="$(uname -m)"
case "$ARCH" in
    x86_64|amd64) ARCH="amd64" ;;
    arm64|aarch64) ARCH="arm64" ;;
    *) echo "错误: 不支持的架构 $ARCH"; exit 1 ;;
esac

NAME="cfst_${OS}_${ARCH}"
BASE="https://github.com/XIU2/CloudflareSpeedTest/releases/download/${VERSION}"

mkdir -p cfst
echo "下载 ${NAME} (${VERSION}) ..."

if [ "$OS" = "darwin" ]; then
    curl -fsSL --retry 3 -o "cfst/${NAME}.zip" "${BASE}/${NAME}.zip"
    mkdir -p "cfst/${NAME}"
    # 只解压需要的成员：zip 内含非 UTF-8 文件名的中文说明文件，全量解压可能失败
    unzip -oq "cfst/${NAME}.zip" -d "cfst/${NAME}/" cfst ip.txt
    rm -f "cfst/${NAME}.zip"
else
    curl -fsSL --retry 3 -o "cfst/${NAME}.tar.gz" "${BASE}/${NAME}.tar.gz"
    tar -xzf "cfst/${NAME}.tar.gz" -C cfst/
    rm -f "cfst/${NAME}.tar.gz"
fi

# 归一化目录结构：确保二进制位于 cfst/<name>/cfst
#（darwin 的 zip 内是散文件，linux 的 tar.gz 自带顶层目录）
if [ -d "cfst/${NAME}/${NAME}" ]; then
    mv "cfst/${NAME}" "cfst/.normalize_tmp"
    mv "cfst/.normalize_tmp/${NAME}" "cfst/${NAME}"
    rm -rf "cfst/.normalize_tmp"
fi

chmod +x "cfst/${NAME}/cfst"
echo "完成: cfst/${NAME}/cfst"
"cfst/${NAME}/cfst" -h 2>&1 | head -2
