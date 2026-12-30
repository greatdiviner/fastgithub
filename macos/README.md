# GitHub 加速（macOS）

参考 [FastGithub](https://github.com/dotnetcore/FastGithub) 的选路思路做的 GitHub 访问加速器，macOS 版。**单文件可执行，零依赖**（不需要 cgo、不需要 Xcode、不需要安装 pkg）。

**做法**：在 `/etc/resolver/` 下写几个按域名生效的解析器文件，把 GitHub 系域名交给本机 53 端口上的本程序；本程序只回答这些域名，并解析到"当前网络下真能完成 TLS 握手、内容指纹对得上、下载又最快"的 IP 上。**其它域名一个字节都不碰。**

当前版本 `1.0.26`。

---

## 1. 四端差异（先看这张表）

| | Windows 版 | Android 版 | Linux 版 | **macOS 版（本目录）** |
| --- | --- | --- | --- | --- |
| 接管手段 | 改网卡 DNS 指向 `127.0.0.1` | VpnService 建 TUN，只路由一个 /32 | 改 `/etc/resolv.conf` | **写 `/etc/resolver/<域名>`（按域名接管）** |
| 影响面 | 全机 DNS | 仅 GitHub 网段 | 全机 DNS | **仅 GitHub 系域名** |
| 需要 root/管理员 | 是 | 否（一次 VPN 授权） | 是 | 是（`sudo`） |
| 是否碰 TLS | 否 | 否 | 否 | 否 |
| 日志界面 | WinForms | Compose/View | 本地网页面板 | 本地网页面板 |
| 常驻形态 | 单实例窗口程序 | 前台服务 | systemd 服务 | **launchd LaunchDaemon** |
| 崩溃后的最坏影响 | 全机上不了网 | GitHub 打不开 | **全机上不了网** | **GitHub 打不开**（其它域名正常） |

四端共用同一套选路参数（候选上限标准 16 / 省流量 12、并发 12、缓存 120 / 180 秒、拉黑 15 分钟、DNS 预算 900ms 且按握手时延自适应放宽到 ≤2.5s、应答最多 6 条 A + 2 条 AAAA 且 A 记录按 /24 轮转错开、测速 3×24KB / 2×16KB、活跃期预热 90 秒 / 5 分钟），改其中一端必须同步其它端。macOS 的 core / server / webui 与 `linux/` 是同一份代码（`sync-core.sh` 逐字同步）。

**为什么 macOS 不用改 `/etc/resolv.conf`**：macOS 上那是给 Unix 层留的兼容文件，`configd` 会按自己的模型覆盖它，改了不生效还可能引起状态分裂。真正生效的机制是 `/etc/resolver/`，而且恰好是**按域名**的——影响面从天级降到"只影响 GitHub 这几个域名"。细节见 [DESIGN.md](DESIGN.md)。

## 2. 安装

支持 macOS 11+（Big Sur 及以后），Apple Silicon 与 Intel 都有对应产物。

```bash
# 1) 放到 PATH
sudo install -m 755 fastgithub-macos-arm64 /usr/local/bin/fastgithub   # Intel 机器用 -amd64

# 2) 离线自检（不联网、不改系统配置，16 项应全 PASS）
fastgithub selftest

# 3) 前台试跑（Ctrl+C 退出会自动清理 /etc/resolver）
sudo fastgithub run --verbose

# 4) 交给 launchd（开机自启、崩溃重启、停止时自动清理 /etc/resolver）
sudo fastgithub install
sudo fastgithub status
sudo fastgithub logs -f
```

卸载并清理：

```bash
sudo fastgithub uninstall
```

> 只在本机高位端口跑、不动系统解析、免 root 调试：
> `fastgithub run --no-resolv --listen 127.0.0.1:5353`

## 3. 使用

| 命令 | 作用 |
| --- | --- |
| `sudo fastgithub run` | 前台运行并接管 GitHub 系域名 |
| `sudo fastgithub install` / `uninstall` | 安装 / 卸载 launchd 服务（卸载会清理 `/etc/resolver`） |
| `sudo fastgithub restore` | **急救**：只删 `/etc/resolver` 下本程序写的文件 |
| `fastgithub status` | 服务状态、接管状态、上游 DNS |
| `fastgithub logs -f` | 跟随 `/var/log/fastgithub.log` |
| `fastgithub selftest` | 离线自检（16 项） |
| `sudo fastgithub run --force-lean` | WiFi / 有线也走省流量档（移动网络始终省流） |

**面板**：`run` 之后打开 <http://127.0.0.1:8787> —— 状态、缓存域名数、上游 DNS、探测流量（移动数据 / WiFi / 合计）、连通率账本（首选可用）、实时日志、重新测速、复制全部日志。不想要面板加 `--web=""`。

## 4. 日志量大时的表现

与其它三端完全一致：默认粘底跟随；手动滚动即暂停（顶部出现"已暂停跟随"，点一下回最新）；滚回底部恢复；向上滚到顶懒加载 200 行并补偿滚动位置；切标签页 / 页面从冻结恢复 / bfcache 命中一律复位粘底；未跟随时静止 10 秒无操作自动回底；DOM 最多 3000 行。日志文件始终全量在 `/var/log/fastgithub.log`。

## 5. 预热节奏、流量与网络变化

与 Linux 版同一套实现（同一份 core 代码）：

- **按需预热四档**：距上次真实 GitHub 查询 <3 分钟 → 活跃档（标准 90 秒 / 省流量档 5 分钟，连续 3 轮健康后翻倍）；3–15 分钟 → 5 分钟；15–60 分钟 → 30 分钟；>60 分钟 → 2 小时。有人用时 1 秒内补一轮；每轮间隔带 ±15% 随机抖动，被限流时 ×3（封顶 2 小时）且只复验首选。
- **两档探测**：标准档（候选 16、测速 3 个 × 24KB、活跃 90 秒、TTL 120 秒、预热 6 个域名）；省流量档（候选 12、测速 2 个 × 16KB、活跃 5 分钟、只预热 3 个核心域名、TTL 180 秒）。macOS 没有蜂窝网卡，也判不出 iPhone 热点是否计费（网络探测器实际始终判为 WiFi/有线），所以默认走标准档；需要省流时启动加 `--force-lean`，WiFi/有线也走省流量档。
- **网络变化**：`scutil --nwi` 指纹 10 秒轮询（接口 / 地址 / IPv4v6 可达性变化都会命中），一变就清缓存、拉黑表、限流压力闸与测速账本，从接管前快照重读上游 DNS，只有 3 分钟内有人用过才立刻重测。`kill -HUP` 走同一路径。
- **探测流量统计**：只算探测自己收发的字节（TLS 握手约 2KB/次、HTTP 探测请求 + 状态行 + 响应头 + 1KB 指纹或 16KB / 24KB 测速体、DoH、`/meta` 同步），移动数据与 WiFi 分桶；macOS 上探测流量统一记 WiFi 桶；累计值落 `/usr/local/var/fastgithub/probe-traffic.json`。

## 6. 已知限制（必须先读）

- **会写 `/etc/resolver/`**（需要 `sudo`）。只写 `github.com`、`githubusercontent.com`、`githubassets.com`、`github.io` 四个文件，每个文件里带标记行；撤销时**只删带标记的文件**，你自己手工建的同名文件会被完整备份到状态文件、撤销时原样写回。
- **被 `kill -9` 不会立刻恢复**：文件还在指向 `127.0.0.1`，此时 GitHub 打不开（**其它网站完全正常**）。下次启动会自动自愈，也可 `sudo fastgithub restore` 立刻清理。这也是推荐装成 launchd 服务而不是 `nohup` 裸跑的原因。
- **`127.0.0.1:53` 被占用**：dnsmasq / AdGuardHome / 其它 DNS 工具占用时启动会明确报错，用 `--listen 127.0.0.1:5353` 换端口，或先停掉占用者。
- **`/etc/resolver` 是后缀匹配**：`github.com` 一个文件覆盖 `api.` / `codeload.` / `uploads.` 等全部子域；同一个域后缀无法只接管其中一部分主机。
- **IPv6 是可选的、按需的、且只给坐实过的地址**：加速域名收到 AAAA 查询时才去探 IPv6 候选（每源 3 条、总量上限 6 条，与 IPv4 同一套四段校验：TCP → TLS(SNI=host) → HTTP 状态行 → 真读 1KB 内容指纹），最多回 2 条 AAAA；一条都坐不实就回 NODATA，客户端按 RFC 8305（Happy Eyeballs）会立刻退回 IPv4。v6 **不进预热循环**——没有 v6 客户端的网络这块流量为 0。连续两轮一条 v6 都不可达（典型特征：拿到 v6 地址但没有 v6 出口）会全局熔断 30 分钟，换网立即解除。
- **非 A/AAAA 查询原样转发**（PTR / MX / TXT 等）。
- **不能绕过 IP 层封锁**：只能选出"当前网络下可用的 IP"；全都没坐实时按 `系统 > 公共 > DoH > 未测速探测结果` 兜底，被限流时改为 `上一轮已坐实 IP > 本轮探测结果 > 系统 > 公共 > DoH`。
- **不做 TLS 中间人、不做代理、不转发用户流量**。只改"域名 → IP"这一步，代价是无法优化"IP 可达但被限速"的场景。

## 7. 首次在真机上跑，建议按这个顺序验证

```bash
# 1) 自检（离线）
fastgithub selftest

# 2) 高位端口 + 不接管，先确认它能解析
fastgithub run --no-resolv --listen 127.0.0.1:5353 --web 127.0.0.1:8787
dig @127.0.0.1 -p 5353 github.com A +short     # 应返回最多 6 个 IP（按 /24 错开）

# 3) 正式接管（另开一个终端）
sudo fastgithub run --verbose
scutil --dns | grep -A2 'resolver #' | grep github   # 应能看到 /etc/resolver 生效
dscacheutil -q host -a name raw.githubusercontent.com   # 应返回可用 IP

# 4) 端到端
curl -sS -o /dev/null -w '%{http_code} %{time_total}\n' https://github.com

# 5) Ctrl+C 退出后确认已清理
ls /etc/resolver        # 本程序的四个文件应已消失
```

## 8. 目录结构

```
cmd/fastgithub/      入口：run / install / uninstall / restore / status / logs / selftest
internal/core/       域名族、DNS 编解码、候选池、DoH、探测、/meta 同步、选路中枢、预热档位、日志
internal/server/     本机 UDP DNS 服务器、上游转发
internal/system/     /etc/resolver 接管与还原、scutil 上游与网络监听、launchd plist
internal/webui/      本地面板（内嵌 HTML，无外部依赖）
internal/selftest/   离线自检
```

`internal/core`、`internal/server`、`internal/webui`、`internal/selftest` 与 `linux/` 下的同名目录**逐字一致**（仅品牌文案不同），因此**不在本目录重复入库**：仓库里只放 macOS 特有的 `internal/system`、`cmd`、自检与元数据，构建前由 `build.sh` 自动从 `../linux` 同步（`./sync-core.sh` 也可手动跑）。这样算法只有一份真相源，改动一定会同时作用于两端；`internal/system` 与 `cmd` 是平台相关部分，各自独立实现。

从仓库 clone 后直接 `cd macos && ./build.sh` 即可，`macos/` 与 `linux/` 必须同级。

算法参数、安全边界与硬约束见 [DESIGN.md](DESIGN.md)。

## 9. 1.0.13：轮换复验与降流量

与 Linux 1.0.12 同一份 core 代码（`./sync-core.sh` 逐字同步），新增：**轮换复验**（首选每轮复验、其余按 `VerifiedAt` 轮换、新候选少量探索；实测稳态六域名合计约 20KB/轮，旧版同场景约 1MB）、**测速复用校验连接**、**测速平滑与首选迟滞**、**可用池落盘**（`pool-cache.json`，换网即清）、**自适应 DNS 预算**、**`/meta` 条件请求**、**指纹读取 1KB**。细节与参数表见 `../linux/DESIGN.md` 的"轮换复验与降流量（1.0.12）"。

> 以上优化已在四端对齐：Android 1.0.21 / Windows 1.0.14 / Linux 1.0.13 / macOS 1.0.14；IPv6 / Happy Eyeballs、轮换复验、多源候选、可用池落盘、自适应 DNS 预算、`/meta` 条件请求在四端都生效。

## 1.0.26：修复 ERR_DNS_NO_MATCHING_SUPPORTED_ALPN（四端一致）

- **症状**：加速开着、A 记录也对，浏览器却报"网页无法打开"，错误码 `net::ERR_DNS_NO_MATCHING_SUPPORTED_ALPN`。
- **成因**：Chromium 会按 SVCB 解析 `HTTPS` / `SVCB`（64 / 65）记录里的 `alpn` 参数；ALPN 不含它支持的协议就整条解析失败。明文 53 上常见的注入形态正是"给 HTTPS 查询塞一条 A 记录"，4 字节 rdata 被当 SVCB 解析后 ALPN 变垃圾。实测 `github.com` 在 223.5.5.5 / 119.29.29.29 / 8.8.8.8 上 type 65 全为 NODATA，用户看到的记录只能来自伪造。
- **加速域名的 SVCB / HTTPS 记录本地抑制**：直接回 NODATA（rcode 0、ANCOUNT 0、question 回显），不转发；首次触发打一条 `SVCB/HTTPS 记录本地抑制（NODATA）`。真记录一样有害——`ipv4hint` 把客户端拽回真实（可能被封）的地址、`ECH` 过不了链路、`alpn=h3` 诱发注定失败的 QUIC。
- **转发应答严格校验**：事务 ID、QR、opcode、QDCOUNT、rcode ∈ {0,3}、question 逐字一致、answer 类型只能是查询类型本身或 CNAME / DNAME / RRSIG；同一个 socket 读到超时取第一条自洽包。
- **上游全失败回 `SERVFAIL`**：让客户端立刻换路，而不是丢包干等超时。
- **四端版本号统一为 `1.0.26`**；新增回归用例（Android `DnsCodecTest`、Linux / macOS `dnscodec_test.go`、Windows 自测「DNS 加固」一项）。

## 1.0.19：补齐 1.0.18 在 core 的漏同步

- 标准档活跃期预热间隔补回 90 秒（与 Android / Windows 一致）。
- 被限流时的回退顺序与 Android / Windows 一致：`上一轮已坐实 IP > 本轮探测结果 > 系统 > 公共 > DoH`。
- AAAA 与 IPv6 日志末尾补上 `mode=lean` / `mode=standard`。

## 1.0.18：把「被限流」和「IP 坏了」分开，WiFi 探测不再被封（四端一致）

- **把"被限流"和"IP 坏了"分开**：探测响应 429 / 403 / 503，或 200 但挂风控页（`rate limit` / `Access denied` / CAPTCHA），判定为"对端在限流我们"，**不再把这个 IP 拉黑 15 分钟**、也不再触发整池补探和跨族借用。旧逻辑把 403 当假边缘，一条封禁就能把整族候选黑掉、还升级成补探，越探越封——这是"WiFi 下打不开、手机流量正常"的主因。
- **限流退避**：命中即全局降压力 5 分钟，之后 10 / 20 / 30 分钟封顶；窗口内只复验首选一条、不测速、不探索，预热间隔 ×3（封顶 2 小时）；一轮成功坐实后再逐级解除。
- **限流期间的回退顺序**：改为"上一轮已坐实 IP > 探测结果 > 上游 / 公共 / DoH 原始答案"。被限流不代表网络坏，只代表"别再探了"；把污染解析器的答案顶到首选才是真正打不开的原因。
- **标准档（WiFi / 有线）降压力**：候选 24→16、测速 4→3 个且 32KB→24KB、复验 6→4、探索 2→1、冷启动 8→6、活跃间隔 60→90 秒。降的是"每轮打多少握手"，不是发现新 IP 的能力。
- **节奏抖动 ±15%**：探测请求不再永远踩在同一秒。多设备共享同一个出口（办公室 / 校园 WiFi）时，锁步探测会叠成一道突发流量，这类突发最容易被 CDN 判成爬虫。
- **测速结论跨域名复用**：吞吐是"IP + 出口链路"的属性而不是域名属性，`github.com` / `api.github.com` / `codeload` 常落同一批边缘，TTL 内不再重复下载测速。
- **换网即清空压力闸与测速账本**（新出口可能根本不被限流）。
- **日志**：一个退避窗口只打一条 `探测被限流（429/403/503）：对端在掐探测频率（累计 N 次），已降到最低压力 Ns…`，解除时一条 `限流解除：恢复常规探测压力`，不刷屏。

## 1.0.17：移动网络锁定省流量档，WiFi 下可选（四端一致）

- 移动网络（蜂窝 / 计费热点）始终是省流量档（Android 开关禁用、Windows 按钮显示「移动网络·始终省流」）；macOS 没有蜂窝口径，默认标准档，需要省流用 `--force-lean`。
- WiFi / 有线下由用户决定：Android 开关 / Windows「WiFi 省流：开/关」按钮，开 → 省流量档（`省流量模式：开 mode=lean`），关 → 标准档（`省流量模式：关 mode=standard`）；Linux / macOS 用 `--force-lean` 启动参数表示同样含义。
- 桌面端按钮同步改为“WiFi 省流：开/关”，移动网络下禁用；Linux / macOS 的 `--force-lean` 含义改为“WiFi/有线也走省流量档”，移动网络始终省流。

## 1.0.16：开关各一条日志 + 探测日志带 mode 键值（四端一致）

- 「启用加速」开 / 关各只输出一条：`加速：开 mode=lean dns=10.111.111.1:53 upstream=…`、`加速：关 mode=lean`（Windows / Linux / macOS 同格式，桌面端 dns 部分换成监听说明）。
- 「强制省流量」开 / 关各一条：`强制省流量：开 mode=lean interval=300s`、`强制省流量：关 mode=standard`；关闭时立刻按当前网络重新判档并写入 mode，网络判定不再因为开关本身多补一条。
- 探测结果行统一在末尾追加 `mode=lean` 或 `mode=standard`（含 AAAA、无可用候选、预热节奏日志），一眼看出这一轮按哪档在跑。

## 1.0.15：修复强制省流量下的日志刷屏（四端一致）

关闭加速、打开"强制省流量"时，界面统计每秒触发一次网络判定，旧逻辑每次都会写一行"网络变为不限量（WiFi/有线），但已强制省流量档，保持省流量档"，导致日志每秒刷一条。现在四端（Android / Windows / Linux / macOS）都记住上一次"网络标签 + 自动判档 + 是否强制省流量"的决定，只在变化时打日志；切换开关时的提示由开关本身给出，不再重复。

## 1.0.14：流量核算与稳态降频（四端同一口径）

1.0.13 把 IPv6 / 多源候选 / 轮换复验补齐之后，界面上的流量数字和链路真实值对不上：TLS 握手（每次约 2KB）没计入，只做 TLS+SAN 校验的族几乎不计字节。这一版先把**账算准**，再把**能省的省掉**，口径在 Android / Windows / Linux / macOS 四端一致。

**A. 统计口径补齐（不改探测行为）**

- 加计 TLS 握手：实测 1.87–1.97KB/次（客户端 hello 约 0.6KB、证书链回包约 1.4KB），按 2KB 入账。
- 只做 TLS+SAN 校验的族（RAW / ASSETS / PAGES / HEAD 类）以前几乎不计字节，现在按同一笔握手入账。
- 效果：卡片上的数字与链路真实值基本一致，只剩 TCP/IP 头没算（约 2–3%）。

**B1. 只验 TLS 的族复验周期 ×2**

RAW / ASSETS / PAGES 没有内容指纹可比，结论衰减慢。`confirmTTL` 对这类族从 5 分钟（省流量档 8 分钟）放宽到 10 分钟（16 分钟），有内容指纹的族不变。

**B2. 冷启动"够用即停"**

以前冷启动把整池候选全探一遍（多源并集后常见 17–24 个），可 DNS 一次只回 6 条。现在先探第一批（标准 8 / 省流量 4），坐实不足 6 条才补第二批，最多补两波；失败路径上的"整池补探"保持不变。

**B3. 稳态自适应降频**

连续 3 轮"首选坐实"后，活跃期节奏放宽一倍（60→120 秒；省流量档 300→600 秒）；任何一次失败（首选没坐实 / 整轮全灭）立刻回到原节奏。链路稳定时少探一半，出问题时的灵敏度不变。

**B4. 强制省流量**

热点 / 5G CPE / 某些运营商 APN 在系统眼里就是"不限量"，自动判档在这种场景下会错。新增 `--force-lean` 参数，网络判成不限量也不切回标准档。

**改前改后对照（本机真实网络，统计口径；6 个预热域名）**

| 场景 | 改前显示 | 改后显示 | 真实小时量 |
|---|---|---|---|
| 冷启动一轮 | 82.9KB | 约 140KB | 一次性，差额主要是补上的 33 次握手（33×2KB） |
| 标准档稳态一轮 | 20.3KB | 32.2KB | 未降频 1.9MB/小时，降频后 **0.97MB/小时** |
| 省流量档稳态一轮 | 14.3KB | 20.3KB | 未降频 0.24MB/小时，降频后 **0.12MB/小时** |

"改后显示变大"不是流量涨了，是过去少算的部分被补上了；真实链路的字节数基本没变（B2 还略有下降），真正减下来的是 B3 的频率。
