# GitHub 加速（Linux）

参考 [FastGithub](https://github.com/dotnetcore/FastGithub) 的选路思路，为 Linux 重写的 GitHub 访问加速器。**单文件静态二进制，零依赖**。

**做法**：把系统 DNS 指向本机 53 端口上的本程序；本程序只回答 GitHub 系域名，并把这些域名解析到"当前网络下真能完成 TLS 握手、下载又最快"的 IP 上，其它域名原样转发给真实上游。

当前版本 `1.0.11`。

---

## 1. 四端差异（先看这张表）

| | Windows 版 | Android 版 | **Linux 版（本目录）** | macOS 版 |
| --- | --- | --- | --- | --- |
| 接管手段 | 改网卡 DNS 指向 `127.0.0.1` | VpnService 建 TUN，只路由一个 /32 | 改 `/etc/resolv.conf` 指向本机 53 | 写 `/etc/resolver/<域名>` |
| 需要 root/管理员 | 是 | 否（一次 VPN 授权） | 是 | 是 |
| 是否碰 TLS | 否 | 否 | 否 | 否 |
| 日志界面 | WinForms TextBox | Compose/View + TextView | 本地网页面板（127.0.0.1） | 本地网页面板（127.0.0.1） |
| 常驻形态 | 单实例窗口程序 | 前台服务 | **systemd 服务** | **launchd LaunchDaemon** |

四端共用同一套选路参数（候选上限 24、并发 12、缓存 120s、拉黑 15min、DNS 预算 900ms），改动其中一端时必须同步其它端的文档。

## 2. 安装

需要一个 Linux 发行版（x86_64 或 arm64）+ systemd（可选）。

```bash
# 1) 放到 PATH
sudo install -m 755 fastgithub-linux-amd64 /usr/local/bin/fastgithub

# 2) 前台试跑（Ctrl+C 退出会自动还原 DNS）
sudo fastgithub run --verbose

# 3) 交给 systemd（开机自启、崩溃重启、停止时自动还原 DNS）
sudo fastgithub install
systemctl status fastgithub
journalctl -u fastgithub -f
```

卸载并还原：

```bash
sudo fastgithub uninstall
```

> 只在本机 53 端口上跑、不改系统 DNS 调试：
> `sudo fastgithub run --no-resolv --listen 127.0.0.1:5353`（此时可以不用 root）。

## 版本号在哪看

- 面板标题：`GitHub 加速 Linux 版` 后面有一个徽章 `v1.0.11`（由 `/api/state` 的 `version` 填充）；
- 命令行：`fastgithub version`。

## 3. 使用

| 命令 | 作用 |
| --- | --- |
| `sudo fastgithub run` | 前台运行并接管 DNS |
| `sudo fastgithub install` / `uninstall` | 安装 / 卸载 systemd 服务（卸载会还原 DNS） |
| `sudo fastgithub restore` | **急救**：只还原 `/etc/resolv.conf` |
| `fastgithub status` | 运行状态、DNS 接管状态、上游 DNS |
| `fastgithub logs -f` | 跟随日志（等价 `tail -f`，Ctrl+C 停止跟随） |
| `fastgithub selftest` | 离线自检（不联网、不改系统配置） |

**面板**：`run` 之后打开 <http://127.0.0.1:8787> —— 状态、缓存域名数、探测流量、实时日志、重新测速、复制日志。
远程机器用 `ssh -L 8787:127.0.0.1:8787 user@host` 转发即可。不想要面板加 `--web=""`。

## 4. 日志量大时的表现

日志区域不会因为日志变多而变卡，四端规则一致：

- **默认粘底**：新日志到达时自动滚到最新一行；
- **手动滚动即暂停跟随**：只要下方还有内容就停在原处（面板顶部会出现"已暂停跟随"的黄色提示，点一下回到最新）；
- **滚回底部自动恢复跟随**；
- **向上滚到顶自动懒加载**：每次补 200 行更早的日志，插入后补偿滚动位置，视口不跳动；
- **切回标签页 / 浏览器从冻结恢复 / 前进后退命中 bfcache**：一律复位为粘底并滚到底（离开期间可能发生重排或内容补齐）；
- **未跟随时静止 10 秒且无任何操作**：自动回到底部，恢复跟随（滚轮、按住拖动、触摸、按键都算活动，每次都重置静止计时）；
- **渲染窗口有界**：面板 DOM 最多 3000 行，Windows 版视图最多 8000 行、全量 2 万行；更早的行没有渲染过，不占控件资源；
- **单行超长内存上限**：超过 1MB 的行在视图层面不进 DOM，向上滚动时才按需补出。

日志文件始终是全量的（`/var/log/fastgithub.log`），`fastgithub logs` 与"复制日志"不受窗口限制。

## 5. 预热节奏与网络变化

### 按需预热：没人用 GitHub 就不重测

一轮全量预热要对 6 个热点域名各跑一遍候选探测 + 定量测速，量级 0.6–1MB。若每 60 秒一轮，常驻一天就是上 GB 流量，而绝大部分发生在根本没有 GitHub 请求的时段。

判定只用一个信号：**上层最近一次查加速域名是什么时候**（DNS 处理入口每次查询调用一次 `NoteDemand`，预热自己的查询不计）。

| 距上次真实查询 | 预热间隔 |
| --- | --- |
| < 3 分钟（正在用） | 60 秒 |
| 3–15 分钟 | 5 分钟 |
| 15–60 分钟 | 30 分钟 |
| > 60 分钟 | 2 小时 |

- 空闲期间来了真实查询：置 `warmRequest`，预热循环（1 秒粒度 ticker）会在 1 秒内补一轮并恢复 60 秒节奏；
- 档位变化会写日志：`预热节奏：60 秒一轮` / `空闲 N 分钟，预热间隔放宽到 5 分钟`。

### 网络变化

`/proc/net/route` 指纹 10 秒轮询；默认路由一变就：`OnNetworkChanged()` 清缓存与拉黑表 + `ResetV6Channel()` 解除 IPv6 熔断 → 从备份配置重读上游 DNS → **只有 3 分钟内有人用过才立刻重测**。`kill -HUP` 走同一路径（并显式记一次 demand）。

## 5.5 探测流量统计

面板第二行显示探测本身花了多少流量，每秒刷新一次：

```
探测流量：移动数据 0 B · WiFi 46.8 MB · 合计 46.8 MB （当前 WiFi/有线 · 已累计 3 小时 20 分）
```

- **只算探测自己收发的字节**：HTTP 探测（请求 + 状态行 + 响应头 + 2KB 指纹或 32KB 测速体）、DoH 查询与应答、`api.github.com/meta` 同步。给系统客户端的 DNS 应答、非 GitHub 域名的上游转发不算——那是你正常上网的流量。
- 显示值是**下限**，链路上还有 TLS 记录头与 TCP/IP 头，实际多 5% 上下。
- 移动数据与 WiFi 分开记，切网后新流量进新桶，不搬旧账。
- **移动数据判定**：扫 `/sys/class/net`，`DEVTYPE=wwan` 或接口名 `wwan*` / `rmnet*` 才算移动数据（4G/5G 模块）。手机热点、USB 共享在 Linux 眼里是普通以太网/WiFi，会记进 WiFi 桶——这是口径的上限。
- 累计值落 `/var/lib/fastgithub/probe-traffic.json`，服务重启接着算。面板是只读的（唯一的写操作仍是"重新测速"），要清零直接删这个文件再 `systemctl restart fastgithub`。

## 6. 已知限制（必须先读）

- **会改 `/etc/resolv.conf`**。程序备份原文件（含符号链接目标）到 `/var/lib/fastgithub/dns-state.json`，退出时还原；进程被 `kill -9` 也会在下次启动时自愈。仍建议装成 systemd 服务，不要 `nohup` 裸跑。
- **systemd-resolved 用户**：接管期间 `/etc/resolv.conf` 不再是符号链接，`resolvectl` 的 per-link 设置不再生效。停止后会自动恢复链接。若你在意这点，用 `--no-resolv` 并把上游手动指向本程序。
- **53 端口占用**：dnsmasq / AdGuardHome / 其它占用 `127.0.0.1:53` 的程序会让启动失败（会明确报错）。换端口 `--listen 127.0.0.1:5353` 或先停掉占用者。
- **IPv6 是可选的、按需的、且只给坐实过的地址**：加速域名收到 AAAA 查询时才去探 IPv6 候选（每源 3 条、总量上限 6 条，与 IPv4 同一套四段校验：TCP → TLS(SNI=host) → HTTP 状态行 → 真读 2KB 内容指纹），最多回 2 条 AAAA；一条都坐不实就回 NODATA，客户端按 RFC 8305（Happy Eyeballs）会立刻退回 IPv4。v6 **不进预热循环**——没有 v6 客户端的网络这块流量为 0。连续两轮一条 v6 都不可达（典型特征：拿到 v6 地址但没有 v6 出口）会全局熔断 30 分钟，换网立即解除。
- **非 A/AAAA 查询原样转发**（PTR / MX / TXT 等）。
- **不能绕过 IP 层封锁**：只能选出"当前网络下可用的 IP"，全不可用时退回 DoH 原始结果。
- **容器里** `/etc/resolv.conf` 常是 bind mount，写入时无法 rename（已做原地覆盖兜底），但重启容器后配置会丢——容器场景请用 `--no-resolv`，把上游指向本程序。
- **不做 TLS 中间人、不做代理、不转发用户流量**。只改"域名 → IP"这一步，代价是无法优化"IP 可达但被限速"的场景。
- **IPv6 目前只在 Go 两端（Linux / macOS）生效**：Android（Kotlin）与 Windows（C#）对 AAAA 仍一律 NODATA，等价于"该族不可用"，HE 会直接退回 IPv4，行为与旧版一致、无流量增长，待下一轮补齐。
- **候选来源**：DoH + 系统解析器 + dig 式明文公共 53 三路取并集（每源配额 8）+ 种子池 + `/meta`。

## 7. 目录结构

```
cmd/fastgithub/      入口：run / install / uninstall / restore / status / logs / selftest
internal/core/       域名族、DNS 编解码、候选池、DoH、探测、/meta 同步、选路中枢、预热档位、日志、IPv6 通道
internal/server/     本机 UDP DNS 服务器、上游转发
internal/system/     resolv.conf 接管与还原、路由变化监听、systemd unit
internal/webui/      本地面板（内嵌 HTML，无外部依赖）
internal/selftest/   离线自检（含 IPv6 编解码用例）
```

算法参数、安全边界与硬约束见 [DESIGN.md](DESIGN.md)。

### 打开率与提速（1.0.16 / 1.0.10 / 1.0.8）

只做不增加流量的优化：测速字节按实测带宽分档（8K/16K/32K）、应答前两条错开 /24、缓存 120 秒 + 过期宽限 60 秒（过期先用旧答案、后台只补刷这一个域名）、探测全灭的域名 10 秒内不重探、证书再核 SAN、本族没候选时从别的族借用最多 4 个、全灭时原样转发上游。细节与流量账见 `DESIGN.md` 的"打开率与提速优化包"。

### 网络计费自适应两档（1.0.17 / 1.0.11 / 1.0.9）

移动网络（蜂窝 / 计费热点）自动切"省流量档"：候选 12、测速 2 个 × ≤16KB、预热 5 分钟一轮、只预热 3 个核心域名、TTL 180 秒——一轮预热的字节数砍半以上。WiFi / 有线走"标准档"保持原有强度。判据、参数表见 `DESIGN.md`。

### 连通率账本 / 多源候选 / 4 条应答（1.0.18 / 1.0.12 / 1.0.10）

零净增流量：界面显示"首选可用 X%（a/b 轮）"（每轮探测给出的首选 IP 是否被内容指纹/证书 SAN 坐实）；桌面端补上三路候选并集（DoH + 系统解析器 + dig 式公共 53，每源配额 8，候选上限不变）；应答条数 2 → 4（按 /24 错开）。细节见 `DESIGN.md`。

### IPv6 按需通道（Linux 1.0.11 / macOS 1.0.12）

服务端只负责"同时给出可用的 AAAA"，竞速交给客户端（RFC 8305）。四道闸门：按需、坐实、熔断、零测速。

| 门 | 含义 |
| --- | --- |
| 按需 | 只有客户端真发 AAAA 查询才探 v6，不进预热循环；无 v6 客户端的网络流量净增 0 |
| 坐实 | 与 v4 同一套四段校验（TCP → TLS SNI=host → HTTP 状态行 → 真读 2KB 指纹），最多回 2 条 |
| 熔断 | 连续 2 轮"有候选但全灭"= 没有 v6 出口，停探 30 分钟；无候选（域名本身无 AAAA）不计入，域名负缓存 2 分钟；换网立即解除 |
| 零测速 | v6 不做 32KB 定量测速（AAAA 只回 2 条，按 "坐实 > 握手时延" 排序足够），省掉 2×32KB |

参数：每源配额 3、候选上限 6、应答条数 2、探测预算 900ms（与 v4 同一预算）。面板 `health.ipv6Enabled` / `ipv6FusedForSec` / `ipv6LastOK` 可直观看状态。
