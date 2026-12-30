#!/usr/bin/env bash
# 交叉编译 macOS 二进制。
#
# 注意：在 macOS 之外交叉编译出来的产物**无法在本机验证**（本脚本可在
# Linux 上跑，用于产出 arm64/amd64 两个可执行文件）。发布前建议在真机
# 上跑一次 `sudo ./fastgithub-macos-arm64 selftest`。
#
# CGO 关闭：本程序不需要 cgo（纯 Go 的 syscall + exec），关闭后产物无外部依赖，
# 也不会因为用户的 Xcode CLT 版本不同而出现链接差异。
set -euo pipefail
cd "$(dirname "$0")"

# core / server / webui / selftest 不单独入库（避免与 linux/ 的同一份代码漂移），
# 构建前从 ../linux 同步过来。仓库里只保留 macOS 特有的 system / cmd / 自检。
if [ ! -d internal/core ]; then
  ./sync-core.sh
fi

export CGO_ENABLED=0
mkdir -p dist

for arch in arm64 amd64; do
  echo "==> darwin/$arch"
  GOOS=darwin GOARCH=$arch go build -trimpath -ldflags "-s -w" \
    -o dist/fastgithub-macos-$arch ./cmd/fastgithub
done

# 在 macOS 本机上可以把两个架构合成一个通用二进制（可选，需要 lipo）。
if command -v lipo >/dev/null 2>&1 && [ -f dist/fastgithub-macos-arm64 ] && [ -f dist/fastgithub-macos-amd64 ]; then
  echo "==> universal（lipo）"
  lipo -create -output dist/fastgithub-macos-universal \
    dist/fastgithub-macos-arm64 dist/fastgithub-macos-amd64
fi

ls -lh dist
