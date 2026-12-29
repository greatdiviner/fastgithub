#!/usr/bin/env bash
# 交叉编译 Linux 静态二进制（无 cgo、无依赖）
set -euo pipefail
cd "$(dirname "$0")"
export CGO_ENABLED=0
mkdir -p dist
for arch in amd64 arm64; do
  echo "==> linux/$arch"
  GOOS=linux GOARCH=$arch go build -trimpath -ldflags "-s -w" \
    -o dist/fastgithub-linux-$arch ./cmd/fastgithub
done
ls -lh dist
