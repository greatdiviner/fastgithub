#!/usr/bin/env bash
# 构建 GitHub 加速（Windows 版）。需要 .NET 8 SDK；在 Linux / macOS 上交叉编译也没问题。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

echo "== 0/4 生成应用图标（若缺失） =="
if [ ! -f src/FastGithub.App/app.ico ]; then
  python3 tools/make_icon.py
fi

echo "== 1/4 编译并运行自测（真实网络，验证 DNS 编解码 / DoH / 探测 / 选路 / 转发） =="
dotnet run -c Release --project tools/FastGithub.SelfTest

echo "== 2/4 发布 win-x64 单文件 =="
rm -rf publish
dotnet publish src/FastGithub.App \
  -c Release -r win-x64 --self-contained true \
  -p:PublishSingleFile=true \
  -p:IncludeNativeLibrariesForSelfExtract=true \
  -o ./publish

echo "== 3/4 完成 =="
ls -lh publish/FastGithubWin.exe
