#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

# 本地开发目录叫 FastGithubLinux，仓库里叫 linux，两种都认
SRC=""
for cand in ../linux ../FastGithubLinux; do
  if [ -d "$cand/internal/core" ]; then SRC="$cand"; break; fi
done
if [ -z "$SRC" ]; then
  echo "找不到 ../linux/internal/core（或 ../FastGithubLinux/internal/core）；macos/ 必须与 linux/ 同级" >&2
  exit 1
fi

for pkg in core server webui selftest; do
  # macOS 专有的自检文件（resolver_platform.go，/etc/resolver 那几条）不属于同步范围。
  keep=$(mktemp -d)
  if [ -d "internal/$pkg" ]; then
    find "internal/$pkg" -name 'resolver_platform.go' -exec cp {} "$keep/" \; 2>/dev/null || true
  fi
  rm -rf "internal/$pkg"
  cp -r "$SRC/internal/$pkg" "internal/$pkg"
  cp "$keep"/*.go "internal/$pkg"/ 2>/dev/null || true
  rm -rf "$keep"
  find "internal/$pkg" -name '*_linux.go' -delete
done

# 1) module 路径
find internal -name '*.go' -print0 | xargs -0 sed -i.bak \
  's#github.com/greatdiviner/fastgithub/linux/#github.com/greatdiviner/fastgithub/macos/#g'
find internal -name '*.go.bak' -delete

# 2) 品牌文案
sed -i.bak 's#"FastGithub-Linux/1.0#"FastGithub-Mac/1.0#' internal/core/http.go
sed -i.bak 's#<title>FastGithub for Linux</title>#<title>FastGithub for macOS</title>#' internal/webui/page.go
sed -i.bak 's#Linux 版#macOS 版#' internal/webui/page.go
find internal -name '*.go.bak' -delete

echo "已同步 core / server / webui / selftest；请跑 ./build.sh 与 fastgithub selftest 验证。"
