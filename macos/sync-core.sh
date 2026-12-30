#!/usr/bin/env bash
# 把 linux/ 下的平台无关代码同步到 macos/。
#
# 为什么要有这个脚本：macOS 版和 Linux 版共用同一套选路算法（core / server /
# webui / selftest），两边各存一份是"复制粘贴"，早晚会漂移；但 Go 的 internal
# 包规则不允许跨 module 导入，所以只能在仓库里各放一份、用脚本保证一致。
#
# 约定：**linux/ 是这些目录的唯一真相源**。要改进算法，先改 linux/，再跑本脚本，
# 然后两端一起提交。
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
  # 刻意不用 *_darwin.go：那会被 Go 的 GOOS 约束排除，导致在 Linux 上
  # 跑本模块的离线自检时找不到 platformCases（真机不可用时的唯一验证手段）。
  keep=$(mktemp -d)
  if [ -d "internal/$pkg" ]; then
    find "internal/$pkg" -name 'resolver_platform.go' -exec cp {} "$keep/" \; 2>/dev/null || true
  fi
  rm -rf "internal/$pkg"
  cp -r "$SRC/internal/$pkg" "internal/$pkg"
  cp "$keep"/*.go "internal/$pkg"/ 2>/dev/null || true
  rm -rf "$keep"
  # linux 专有的自检文件（*_linux.go）在 macOS 侧无意义，删掉避免两个 platformCases 冲突
  find "internal/$pkg" -name '*_linux.go' -delete
done

# 1) module 路径
find internal -name '*.go' -print0 | xargs -0 sed -i.bak \
  's#github.com/greatdiviner/fastgithub/linux/#github.com/greatdiviner/fastgithub/macos/#g'
find internal -name '*.go.bak' -delete

# 2) 品牌文案（只改面向用户的字符串，注释里提到 Linux 对比的地方保持原样）
sed -i.bak 's#"FastGithub-Linux/1.0#"FastGithub-Mac/1.0#' internal/core/http.go
sed -i.bak 's#<title>FastGithub for Linux</title>#<title>FastGithub for macOS</title>#' internal/webui/page.go
sed -i.bak 's#Linux 版#macOS 版#' internal/webui/page.go
sed -i.bak 's#三端（Android / Windows / Linux）同一张参数表，改任何一项都要三端同步。#四端（Android / Windows / Linux / macOS）同一张参数表，改任何一项都要四端同步。#' internal/core/profiles.go
find internal -name '*.go.bak' -delete

echo "已同步 core / server / webui / selftest；请跑 ./build.sh 与 fastgithub selftest 验证。"
