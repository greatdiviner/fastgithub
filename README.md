# GitHub 加速（Android / Windows / Linux / macOS）

参考 [FastGithub](https://github.com/dotnetcore/FastGithub) 的选路思路做的 GitHub 访问加速器，四个平台各一份实现：**只接管 DNS，不改 TLS**。

把 GitHub 相关域名解析到"当前网络里真能完成 TLS 握手、内容对得上、下载又最快"的 IP 上——浏览器、`git clone`、`raw.githubusercontent.com` 下载就能从"打不开 / 很慢"变成正常可用。

- **不做 TLS 中间人**，不装根证书；
- **不装驱动**（Windows 不用 WinDivert，Android 不用 root）；
- **不代理流量**，非 GitHub 域名一个字节都不碰；
- 四端同一套算法、同一份参数表，移动端和桌面端行为一致。

| Android | Windows | Linux | macOS |
| --- | --- | --- | --- |
| `1.0.25` | `1.0.18` | `1.0.18` | `1.0.19` |
| [android/README.md](android/README.md) | [windows/README.md](windows/README.md) | [linux/README.md](linux/README.md) | [macos/README.md](macos/README.md) |

---

## 1. 四端一览

| | Android | Windows | Linux | macOS |
| --- | --- | --- | --- | --- |
| 接管手段 | `VpnService` 建 TUN，只把 `10.111.111.1/32` 这一条 DNS 路由进去 | 把活动网卡 DNS 改成 `127.0.0.1`，本程序监听 53 | 把 `/etc/resolv.conf` 指向 `127.0.0.1:53` | 写 `/etc/resolver/<域名>`（按域名接管） |
| 影响面 | 仅 GitHub 域名 | 全机 DNS | 全机 DNS | **仅 GitHub 域名** |
| 权限 | 普通应用 + 一次 VPN 授权 | 管理员（UAC） | root（`sudo`） | root（`sudo`） |
| 常驻形态 | 前台服务 | 单实例 WinForms 窗口 | systemd 服务 | launchd LaunchDaemon |
| 界面 | 主界面开关 + 日志 | WinForms 窗口 + 日志框 | 本地网页面板 `127.0.0.1:8787` | 本地网页面板 `127.0.0.1:8787` |
| 崩溃后的最坏影响 | GitHub 打不开 | 全机上不了网 | 全机上不了网 | GitHub 打不开（其它域名正常） |
| 产物 | `app-debug.apk` | `publish/FastGithubWin.exe` | `dist/fastgithub-linux-{amd64,arm64}` | `dist/fastgithub-macos-{arm64,amd64}` |

**为什么 macOS 不改 `/etc/resolv.conf`**：macOS 上 `configd` 会覆盖那个文件；真正生效的是 `/etc/resolver/`，而且它恰好是**按域名**的，影响面从天级降到"只影响 GitHub 这几个域名"。

## 2. 快速开始

**Android**（Android Studio Hedgehog+ / JDK 17，或本机有 Android SDK 34）

```bash
cd android
# 用 Android Studio 直接 Build APK；命令行先补一次 wrapper（仓库不带 gradle-wrapper.jar）：
gradle wrapper --gradle-version 8.2
./gradlew :app:assembleDebug        # 产物：app/build/outputs/apk/debug/app-debug.apk
```

打开应用 → 打开「启用加速」→ 允许一次 VPN 授权即可。

**Windows**（.NET 8 SDK；在 Linux / macOS 上也能交叉编译）

```bash
cd windows
./build.sh                          # 产物：publish/FastGithubWin.exe
```

双击 exe → UAC 点「是」→ 点「启用加速」。

**Linux / macOS**（Go 1.23+）

```bash
cd linux  && ./build.sh             # 产物：dist/fastgithub-linux-{amd64,arm64}
cd macos  && ./build.sh             # 产物：dist/fastgithub-macos-{arm64,amd64}

sudo install -m 755 dist/fastgithub-linux-amd64 /usr/local/bin/fastgithub
sudo fastgithub run --verbose       # 前台试跑，Ctrl+C 自动还原
sudo fastgithub install             # 装成 systemd / launchd 服务（开机自启、崩溃重启）
sudo fastgithub status
fastgithub selftest                 # 离线自检，不联网、不改系统配置
```

其它名字、端口和选项（`--no-resolv --listen 127.0.0.1:5353`、`--force-lean`、`--web=""` 等）见各端 README。

## 3. 它是怎么工作的

```
客户端查 GitHub 域名
        │
        ▼
本机 DNS（只回答 GitHub 族域名，其余原样转发真实上游）
        │
        ├─ 三路并发取候选：DoH（阿里 / 腾讯 / 360）∥ 系统解析器 ∥ 明文公共 53
        │   每源配额 8 条，再并上内置种子池与新拉到的 api.github.com/meta 网段
        │
        ├─ 并发探测（最多 12 条同时）：TCP → TLS(SNI=域名，验链 + 核 SAN)
        │   → 族级 HTTP 状态行 → 真读前 1KB 核对内容指纹
        │
        ├─ 定量测速：只对握手最快的几个再读一段正文
        │   标准档 3 个 × 24KB；省流量档 2 个 × 16KB（与校验共用同一条连接）
        │
        └─ 排序取优：内容坐实 > 实测吞吐 > 握手时延
            应答 A 记录最多 6 条（按 /24 轮转错开）；AAAA 最多 2 条（只给坐实过的）
```

- **域名族**：`WEB`（github.com 等）、`API`、`CODELOAD`、`UPLOADS`、`RAW`（`*.githubusercontent.com`）、`ASSETS`（`*.githubassets.com`）、`PAGES`（`*.github.io`）。候选池、缓存、拉黑表都按族隔离，避免"假边缘"跨族串用。
- **为什么排序看吞吐而不是握手时延**：同一时刻 5 个边缘的握手可能全在 37–38ms，而实测吞吐能差上百倍；只看握手等于随机选。
- **为什么候选要三路取并集**：国内 DoH 对 `raw.githubusercontent.com`、`objects.githubusercontent.com` 这类域名经常返回空或被污染；三路并发（预算 900ms，按时延 EWMA 最多放宽到 2.5s）才不会漏地址。
- **假边缘过滤**：除了验证书链与 SAN，还按族做 HTTP 校验（首页 / `api/rate_limit` / `codeload` 的 zip 路径 / uploads），并核对响应体指纹；RAW / ASSETS / PAGES 只验 TLS+SAN。
- **IPv6 / Happy Eyeballs**：只有客户端来问 AAAA 才按需探 v6（每源 3 条、上限 6 条，同一套四段校验），最多回 2 条坐实地址，坐不实就回 NODATA 让客户端退回 IPv4；v6 不进预热循环，连续两轮全灭全局熔断 30 分钟，换网立即解除。
- **SVCB / HTTPS 记录（qtype 64 / 65）本地抑制**：加速域名的这两类记录一律回 NODATA、不转发。明文 53 上的注入常见形态是"给 HTTPS 查询塞一条 A 记录"，浏览器按 SVCB 解析那 4 字节后 ALPN 变垃圾，整条解析直接以 `net::ERR_DNS_NO_MATCHING_SUPPORTED_ALPN` 失败——A 记录明明可用也打不开。真记录同样有害（`ipv4hint` 拽回真实地址、`ECH` 过不去、`alpn=h3` 诱发注定失败的 QUIC），与"DNS 层选 IP、不碰 TLS"冲突。
- **其它查询**（PTR / MX / TXT 等）原样转发上游，但转发回来的应答必须区段自洽（ID、QR、opcode、question 逐字一致，answer 类型只能是查询类型本身或 CNAME / DNAME / RRSIG）；一直读到超时取第一条自洽包，全失败回 `SERVFAIL` 让客户端立刻换路。

## 4. 省流量：两档参数表

移动网络（蜂窝 / 计费热点）**始终**走省流量档；WiFi / 有线下可手动选择"省流量模式"（Android 主界面开关、Windows 右上角「WiFi 省流」按钮、Linux / macOS 启动参数 `--force-lean`）。

| 参数 | 标准档（WiFi / 有线） | 省流量档（移动网络 / 手动开启） |
| --- | --- | --- |
| 每轮候选上限 | 16 | 12 |
| 定量测速 | 3 个 × 24KB | 2 个 × 16KB |
| 跨族借用上限（仅失败路径） | 3 | 2 |
| IP 缓存 TTL | 120 秒 | 180 秒 |
| 负缓存（探测全灭） | 10 秒 | 30 秒 |
| 复验结论可信期 | 5 分钟（只验 TLS 的族 10 分钟） | 8 分钟（16 分钟） |
| 每轮复验（含首选） | 4 条 | 3 条 |
| 每轮探索新候选 | 1 个（池子健康时隔轮） | 1 个（隔轮） |
| 冷启动第一批 | 6 个 | 4 个 |
| 测速结论有效期 | 10 分钟 | 15 分钟 |
| 预热的域名 | 6 个 | 3 个核心域名（github.com / api.github.com / raw.githubusercontent.com） |
| 活跃期预热间隔 | 90 秒（连续 3 轮健康后 180 秒） | 5 分钟（连续 3 轮健康后 10 分钟） |

移动网络下 Android 的省流开关被禁用、Windows 的按钮显示「移动网络·始终省流」，不允许切回标准档。

## 5. 按需预热与限流退避

预热只看一个信号：**上层最近一次真实查询 GitHub 域名是什么时候**（预热自己发的查询不算）。没人用就不探。

| 距上次真实查询 | 预热间隔 |
| --- | --- |
| < 3 分钟（正在用） | 活跃档：标准 90 秒 / 省流 5 分钟（连续 3 轮"首选坐实"后翻倍，任何一次失败立刻回落） |
| 3–15 分钟 | 5 分钟 |
| 15–60 分钟 | 30 分钟 |
| > 60 分钟 | 2 小时 |

- **轮换复验**：每轮只当场复验首选 IP、按"上次坐实时间"轮换几条、再探索 1 个新候选，不把整池全探一遍；本轮一条可信结论都没有时立即整池补探（失败路径不省流量）。
- **抖动 ±15%**：节奏不再永远踩在同一秒，多设备共享出口时不至于叠成突发流量被 CDN 判成爬虫。
- **被限流 ≠ IP 坏了**：探测收到 429 / 403 / 503，或 200 但挂风控页（`rate limit` / `Access denied` / CAPTCHA），判定为"对端在限流我们"——不拉黑这个 IP、不触发整池补探和跨族借用，改为全局退避：**5 → 10 → 20 → 30 分钟封顶**。退避窗口内只复验首选一条，不测速、不探索；预热间隔 ×3（封顶 2 小时）；一轮干净坐实后逐级解除；换网即清空压力闸与测速账本。
- **回退顺序**：正常情况本轮没有坐实结果时按 `系统解析器 > 公共 53 > DoH > 未测速探测结果` 兜底；被限流时改为 `上一轮已坐实 IP > 本轮探测结果 > 系统 > 公共 > DoH`——被限流不代表网络坏，污染解析器的原始答案不能顶到首选。
- **换网即重测**：清缓存与拉黑表、重采上游 DNS；只有 3 分钟内有真实请求才立刻重测一轮，空闲时只作废不烧流量。
- **首条秒回**：DNS 预算 900ms（慢网自适应放宽到 2.5s），超时先用过期宽限内的旧答案，后台只补刷这一个域名。

## 6. 探测流量统计

只统计**探测自己**收发的字节，按"当时走哪条网络"分两桶并给合计：移动数据 / WiFi / 合计。四端界面都实时显示（每秒刷新）。

- **计**：TLS 握手（每次按 2KB 入账）、HTTP 探测（请求 + 状态行 + 响应头 + 1KB 指纹或 16KB / 24KB 测速体）、DoH 查询与应答、`api.github.com/meta` 同步的响应体。
- **不计**：给系统客户端的 DNS 应答、非 GitHub 域名的上游转发（那是你正常上网的流量）。
- 显示值是**下限**：链路上还有 TLS 记录头与 TCP/IP 头，真实值多 5% 上下。
- **移动数据判定**：Android 看 `ConnectivityManager`（蜂窝单独在线才算移动，双卡+WiFi 在线算 WiFi；计费 WiFi 也走省流档但记 WiFi 桶）；Windows 只有 WWAN 网卡算移动；Linux 看 `/sys/class/net` 里 `wwan*` / `rmnet*` / `DEVTYPE=wwan`；macOS 没有蜂窝口径，统一记 WiFi 桶。手机热点在桌面端表现为 WiFi，这是口径上限。

| | Android | Windows | Linux | macOS |
| --- | --- | --- | --- | --- |
| 展示 | 主界面 3 行，每秒刷新 | 窗口 3 行，每秒刷新 | 面板卡片，1 秒轮询 | 面板卡片，1 秒轮询 |
| 清零 | 长按那行文字 | 双击那行文字 | 删 `/var/lib/fastgithub/probe-traffic.json` 后重启 | 删 `/usr/local/var/fastgithub/probe-traffic.json` 后重启 |
| 落盘 | `SharedPreferences` | `%LOCALAPPDATA%\FastGithubWin\traffic.txt` | `/var/lib/fastgithub/probe-traffic.json` | `/usr/local/var/fastgithub/probe-traffic.json` |

界面同时显示**连通率账本**「首选可用 X%（a/b 轮）」：每轮给出的首选 IP 是否被当场坐实。

## 7. 日志与版本号

**日志规则四端一致**：默认粘底跟随；手动往上滚即暂停（顶部出现"已暂停跟随"，点一下回最新）；滚回底部恢复；滚到顶懒加载更早的日志并补偿位置；切后台 / 最小化 / 切回标签页一律复位粘底；未跟顿时静止 10 秒无操作自动回底。渲染窗口有界（Android 400 行环形缓冲、Windows 视图 8000 / 全量 2 万行、网页面板 DOM 最多 3000 行）；桌面端日志文件始终全量（Windows `%LOCALAPPDATA%\FastGithubWin\app.log`，Linux / macOS `/var/log/fastgithub.log`）。

**日志带 `mode=lean` / `mode=standard`**：每个开关切换只写一条（`加速：开 …`、`加速：关 …`、`省流量模式：开/关 …`），探测结果、AAAA、预热节奏、限流与解除日志末尾都带当前档位，一眼看出这一轮按哪档在跑。一个退避窗口只写一条限流日志，不刷屏。

**版本号**一眼可见：

| 平台 | 位置 |
| --- | --- |
| Android | 标题右侧徽章（取自 `PackageManager`）；启动日志第一行 `应用启动 v…` |
| Windows | 标题栏 `GitHub 加速 v…`、窗口右上角徽章、日志第一行 `应用启动 v…` |
| Linux | 面板标题徽章 `v…`、命令行 `fastgithub version` |
| macOS | 面板标题徽章 `v…`、命令行 `fastgithub version` |

## 8. 能力边界

- 解决的是**域名被污染 / 被解析到连不通或劣质的边缘节点**；如果连到的 IP TCP 能通但被限速，DNS 层面无能为力（那需要中继，代价是让系统信任自签证书，本项目刻意不做）。
- 不能绕过 IP 层封锁：全不可用时按上面的回退顺序给出答案，成功率不低于"关掉加速"。
- **Android**：系统「私人 DNS」开启时查询绕过本应用，加速会失效；只处理 IPv4 UDP DNS，不接 TCP DNS。
- **Windows**：Windows 11 的「加密 DNS」要关掉；53 端口被占用时会明确报错；被强杀后 DNS 可能还指着 `127.0.0.1`，下次启动自动还原，也可删状态文件或手动改回自动获取。
- **Linux**：会改 `/etc/resolv.conf`（备份原文件，退出还原，`kill -9` 后下次启动自愈）；容器里请用 `--no-resolv`。
- **macOS**：会写 `/etc/resolver/` 下四个带标记的文件，撤销时只删带标记的，用户自己建的同名文件会原样还原。

## 9. 目录与文档

```
android/   Android 版（Kotlin + VpnService）
windows/   Windows 版（C# / .NET 8 + WinForms）
linux/     Linux 版（Go，单文件静态二进制）—— core / server / webui 的唯一真相源
macos/     macOS 版（Go，launchd + /etc/resolver）；构建时由 sync-core.sh 从 linux/ 同步 core / server / webui
```

- 各端用法、限制与版本记录：[android/README.md](android/README.md) · [windows/README.md](windows/README.md) · [linux/README.md](linux/README.md) · [macos/README.md](macos/README.md)
- 算法参数、安全边界与设计取舍：[android/DESIGN.md](android/DESIGN.md) · [windows/DESIGN.md](windows/DESIGN.md) · [linux/DESIGN.md](linux/DESIGN.md) · [macos/DESIGN.md](macos/DESIGN.md)

## 10. 最近版本

| 版本（Android / Windows / Linux / macOS） | 内容 |
| --- | --- |
| 1.0.26 ×4（四端首次统一） | 修复 `net::ERR_DNS_NO_MATCHING_SUPPORTED_ALPN`：加速域名的 SVCB/HTTPS 记录本地抑制为 NODATA、转发应答严格区段自洽校验、上游全失败回 SERVFAIL；新增 DNS 加固回归用例 |
| 1.0.25 / 1.0.18 / 1.0.18 / 1.0.19 | 把「被限流」和「IP 坏了」分开：限流退避与回退顺序、标准档降压力（候选 16、测速 3×24KB、复验 4、探索 1、冷启动 6、活跃 90 秒）、节奏抖动 ±15%、测速结论跨域名复用；Linux / macOS 补齐漏同步的两处（活跃间隔 90 秒、限流期回退顺序）并统一 AAAA 日志的 `mode=` |
| 1.0.24 / 1.0.17 / 1.0.16 / 1.0.17 | 移动网络锁定省流量档、WiFi 下可选（Android 开关 / Windows「WiFi 省流」按钮 / Linux、macOS `--force-lean`） |
| 1.0.23 / 1.0.16 / 1.0.15 / 1.0.16 | 开关切换各一条日志，探测日志统一带 `mode=` 键值 |
| 1.0.22 / 1.0.15 / 1.0.14 / 1.0.15 | 修复关闭加速后打开省流模式时日志每秒刷屏 |
| 1.0.21 / 1.0.14 / 1.0.13 / 1.0.14 | 流量核算补齐 TLS 握手（2KB/次）、只验 TLS 的族复验周期 ×2、冷启动"够用即停"、稳态自适应降频、强制省流量 |

更早的轮换复验、多源候选、IPv6 / Happy Eyeballs、可用池落盘、自适应 DNS 预算、`/meta` 条件请求等改动见各端 README 的版本记录。
