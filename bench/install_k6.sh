#!/usr/bin/env bash
set -euo pipefail

# 无 sudo 的 WSL/CI 环境：把 Grafana 官方 k6 独立二进制安装到项目内。
K6_VERSION="${K6_VERSION:-v2.2.0}"
INSTALL_DIR="${INSTALL_DIR:-tools/k6}"
ARCH="${ARCH:-amd64}"
ARCHIVE="k6-${K6_VERSION}-linux-${ARCH}.tar.gz"
CHECKSUMS="k6-${K6_VERSION}-checksums.txt"
RELEASE_URL="https://github.com/grafana/k6/releases/download/${K6_VERSION}"
TEMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TEMP_DIR"' EXIT

curl -fL --retry 3 --retry-delay 2 -o "$TEMP_DIR/$ARCHIVE" "$RELEASE_URL/$ARCHIVE"
curl -fL --retry 3 --retry-delay 2 -o "$TEMP_DIR/$CHECKSUMS" "$RELEASE_URL/$CHECKSUMS"

expected="$(awk -v archive="$ARCHIVE" '$2 == archive { print $1 }' "$TEMP_DIR/$CHECKSUMS")"
actual="$(sha256sum "$TEMP_DIR/$ARCHIVE" | awk '{ print $1 }')"
if [[ -z "$expected" || "$actual" != "$expected" ]]; then
  echo "k6 SHA-256 校验失败" >&2
  exit 1
fi

tar -xzf "$TEMP_DIR/$ARCHIVE" -C "$TEMP_DIR"
mkdir -p "$INSTALL_DIR"
install -m 0755 "$TEMP_DIR/k6-${K6_VERSION}-linux-${ARCH}/k6" "$INSTALL_DIR/k6"
"$INSTALL_DIR/k6" version
