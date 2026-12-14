#!/usr/bin/env bash
# 下载 cfst_linux_arm64 并打包为 Android jniLibs/arm64-v8a/libcfst.so，
# 同时准备默认 ip.txt 与 CA 根证书 cacert.pem（供 Go 二进制在 Android 上校验 HTTPS）。
# 用法：./download-cfst.sh [版本号]（默认 v2.3.5）
set -euo pipefail
cd "$(dirname "$0")"

VERSION="${1:-v2.3.5}"
NAME="cfst_linux_arm64"
URL="https://github.com/XIU2/CloudflareSpeedTest/releases/download/${VERSION}/${NAME}.tar.gz"

JNI_DIR="app/src/main/jniLibs/arm64-v8a"
ASSETS_DIR="app/src/main/assets"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

mkdir -p "$JNI_DIR" "$ASSETS_DIR"

echo "下载 ${NAME} (${VERSION}) ..."
curl -fsSL --retry 3 -o "${TMP_DIR}/${NAME}.tar.gz" "$URL"
tar -xzf "${TMP_DIR}/${NAME}.tar.gz" -C "$TMP_DIR"

CFST_BIN="$(find "$TMP_DIR" -maxdepth 2 -type f -name cfst | head -n 1)"
IP_TXT="$(find "$TMP_DIR" -maxdepth 2 -type f -name ip.txt | head -n 1)"

if [ -z "$CFST_BIN" ]; then
    echo "错误: 压缩包中未找到 cfst 二进制" >&2
    exit 1
fi

cp "$CFST_BIN" "${JNI_DIR}/libcfst.so"
chmod 755 "${JNI_DIR}/libcfst.so"
echo "已生成: ${JNI_DIR}/libcfst.so ($(du -h "${JNI_DIR}/libcfst.so" | cut -f1))"

if [ -n "$IP_TXT" ]; then
    cp "$IP_TXT" "${ASSETS_DIR}/ip.txt"
    echo "已更新: ${ASSETS_DIR}/ip.txt"
fi

# 准备 CA 证书包（Go linux/arm64 二进制需要通过 SSL_CERT_FILE 读取）
if [ -f "/etc/ssl/cert.pem" ]; then
    cp "/etc/ssl/cert.pem" "${ASSETS_DIR}/cacert.pem"
    echo "已复制系统 CA 证书: ${ASSETS_DIR}/cacert.pem"
elif [ -f "/etc/ssl/certs/ca-certificates.crt" ]; then
    cp "/etc/ssl/certs/ca-certificates.crt" "${ASSETS_DIR}/cacert.pem"
    echo "已复制系统 CA 证书: ${ASSETS_DIR}/cacert.pem"
else
    echo "从 curl.se 下载 Mozilla CA 证书包 ..."
    curl -fsSL --retry 3 -o "${ASSETS_DIR}/cacert.pem" "https://curl.se/ca/cacert.pem"
    echo "已下载 CA 证书: ${ASSETS_DIR}/cacert.pem"
fi

file "${JNI_DIR}/libcfst.so" || true
