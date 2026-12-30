# GitHub 加速（macOS）

参考 [FastGithub](https://github.com/dotnetcore/FastGithub) 的选路思路做的 GitHub 访问加速器，macOS 版。**单文件可执行，零依赖**（不需要 cgo、不需要 Xcode、不需要安装 pkg）。

**做法**：在 `/etc/resolver/` 下写几个按域名生效的解析器文件，把 GitHub 系域名交给本机 53 端口上的本程序；本程序只回答这些域名，并解析到"当前网络下真能完成 TLS 握手、内容指纹对得上、下载又最快"的 IP 上。**其它域名一个字节都不碰。**

当前版本 `1.0.13`。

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

四端共用同一套选路参数（候选上限 24 / LEAN 12、并发 12、缓存 120s、拉黑 15min、DNS 预算 900ms 且按握手时延自适应放宽到 ≤2.5s、应答 6 条且全部按 /24 轮转错开），改其中一端必须同步其它端。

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
| `fastgithub selftest` | 离线自检 |

**面板**：`run` 之后打开 <http://127.0.0.1:8787> —— 状态、缓存域名数、探测流量（移动数据 / WiFi / 合计）、连通率账本、实时日志、重新测速。不想要面板加 `--web=""`。

## 4. 日志量大时的表现

与三端完全一致：默认粘底跟随；手动滚动即暂停（顶部出现"已暂停跟随"，点一下回最新）；滚回底部恢复；向上滚到顶懒加载 200 行并补偿滚动位置；切标签页 / 页面从冻结恢复 / bfcache 命中一律复位粘底；未跟随时静止 10 秒无操作自动回底；DOM 最多 3000 行。日志文件始终全量在 `/var/log/fastgithub.log`。

## 5. 预热节奏、流量与网络变化

与 Linux 版同一套实现（同一份 core 代码）：

- **按需预热四档**：距上次真实 GitHub 查询 <3 分钟 → 60 秒一轮；3–15 分钟 → 5 分钟；15–60 分钟 → 30 分钟；>60 分钟 → 2 小时。有人用时 1 秒内补一轮。
- **计费自适应两档**：检测到计费网络（iPhone 热点 / 蜂窝网卡）自动切"省流量档"（候选 12、测速 2 个 × ≤16KB、预热 5 分钟、TTL 180 秒），否则走标准档。
- **网络变化**：`scutil --nwi` 指纹 10 秒轮询（接口 / 地址 / IPv4v6 可达性变化都会命中），一变就清缓存与拉黑表、从接管前快照重读上游 DNS，只有 3 分钟内有人用过才立刻重测。`kill -HUP` 走同一路径。
- **探测流量统计**：只算探测自己收发的字节（HTTP 探测、DoH、`/meta` 同步），移动数据与 WiFi 分桶，累计值落 `/usr/local/var/fastgithub/probe-traffic.json`。

## 6. 已知限制（必须先读）

- **会写 `/etc/resolver/`**（需要 `sudo`）。只写 `github.com`、`githubusercontent.com`、`githubassets.com`、`github.io` 四个文件，每个文件里带标记行；撤销时**只删带标记的文件**，你自己手工建的同名文件会被完整备份到状态文件、撤销时原样写回。
- **被 `kill -9` 不会立刻恢复**：文件还在指向 `127.0.0.1`，此时 GitHub 打不开（**其它网站完全正常**）。下次启动会自动自愈，也可 `sudo fastgithub restore` 立刻清理。这也是推荐装成 launchd 服务而不是 `nohup` 裸跑的原因。
- **`127.0.0.1:53` 被占用**：dnsmasq / AdGuardHome / 其它 DNS 工具占用时启动会明确报错，用 `--listen 127.0.0.1:5353` 换端口，或先停掉占用者。
- **`/etc/resolver` 是后缀匹配**：`github.com` 一个文件覆盖 `api.` / `codeload.` / `uploads.` 等全部子域；同一个域后缀无法只接管其中一部分主机。
- **IPv6 是可选的、按需的、且只给坐实过的地址**：加速域名收到 AAAA 查询时才去探 IPv6 候选（每源 3 条、总量上限 6 条，与 IPv4 同一套四段校验：TCP → TLS(SNI=host) → HTTP 状态行 → 真读 1KB 内容指纹），最多回 2 条 AAAA；一条都坐不实就回 NODATA，客户端按 RFC 8305（Happy Eyeballs）会立刻退回 IPv4。v6 **不进预热循环**——没有 v6 客户端的网络这块流量为 0。连续两轮一条 v6 都不可达（典型特征：拿到 v6 地址但没有 v6 出口）会全局熔断 30 分钟，换网立即解除。
- **非 A/AAAA 查询原样转发**（PTR / MX / TXT 等）。
- **不能绕过 IP 层封锁**：只能选出"当前网络下可用的 IP"，全不可用时退回 DoH 原始结果。
- **不做 TLS 中间人、不做代理、不转发用户流量**。只改"域名 → IP"这一步，代价是无法优化"IP 可达但被限速"的场景。

## 7. 首次在真机上跑，建议按这个顺序验证

```bash
# 1) 自检（离线）
fastgithub selftest

# 2) 高位端口 + 不接管，先确认它能解析
fastgithub run --no-resolv --listen 127.0.0.1:5353 --web 127.0.0.1:8787
dig @127.0.0.1 -p 5353 github.com A +short     # 应返回 6 个 IP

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

> Android / Windows 尚未移植以上优化（本环境无对应工具链），保持旧行为，功能不受影响。
