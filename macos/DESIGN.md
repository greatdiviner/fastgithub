# macOS 版设计说明

面向想改代码或想知道"为什么这么做"的人。只写 macOS 特有的决策；选路算法本身与
`linux/DESIGN.md` 完全同一套（共用同一份 `internal/core`），不在这里重复。

## 0. 边界

只做一件事：**把 GitHub 系域名的 A 记录解析成"当前网络最可用的 IP"**。

- 不碰 TLS，不装根证书，不做中间人；
- 不做代理、不转发用户流量、不改路由表；
- 不接管其它任何域名（这一点在 macOS 上比 Linux 更彻底，见 §1）。

## 1. 为什么用 `/etc/resolver/<domain>`，而不是 `/etc/resolv.conf`

Linux 版的方案是改 `/etc/resolv.conf`，在 macOS 上照抄是错的：

1. **不生效**。macOS 的 DNS 配置归 `configd` / `mDNSResponder` 管，`/etc/resolv.conf`
   只是给 Unix 层留的兼容文件，`configd` 会按自己的模型重写它。改了不一定被使用。
2. **影响面太大**。`resolv.conf` 只有一组全局 nameserver，改它等于接管全机 DNS。
   一旦进程被 `kill -9`，留下的 `nameserver 127.0.0.1` 会让**整机**解析失败。
3. **macOS 本来就有更合适的机制**。`resolver(5)` 支持按域名分区的解析器配置：
   `/etc/resolver/<domain>` 只对 `<domain>` 及其子域生效，其余域名走系统原配置。
   `mDNSResponder` 监听这个目录，文件写入/删除即生效，**不需要重启任何服务、
   不需要 `networksetup`、不需要重建配置**。

于是接管动作退化成"写 4 个小文件"，撤销动作退化成"删 4 个小文件"：

| 文件 | 覆盖范围 |
| --- | --- |
| `/etc/resolver/github.com` | `github.com` 及 `api.` / `codeload.` / `uploads.` 等全部子域 |
| `/etc/resolver/githubusercontent.com` | `raw.` / `objects.` 等 |
| `/etc/resolver/githubassets.com` | `github.githubassets.com` 等静态资源域 |
| `/etc/resolver/github.io` | `*.github.io` |

文件格式（`resolver(5)`）：

```
# 由 FastGithub 生成；停止服务后会自动删除。请勿手工编辑。
nameserver 127.0.0.1
port 53
```

第一条注释是**标记行**，撤销时靠它判断"这个文件是不是我们写的"。

### 代价（必须承认）

- **后缀匹配**：`github.com` 一写就覆盖它全部子域，无法只接管其中一部分主机。
  对我们无害（要加速的本来就是整族），但如果有人只想加速 `raw.` 一个主机，做不到。
- **`port` 字段**：`--listen` 用高位端口时（免 root 调试），resolver 文件里的
  `port` 必须跟着改，否则 `mDNSResponder` 会去 53 找我们。代码里两者取自同一个值。

## 2. 崩溃安全：写与撤的顺序不能换

状态文件 `/usr/local/var/fastgithub/dns-state.json`，字段：

```json
{
  "dir": "/etc/resolver",
  "listen_ip": "127.0.0.1",
  "port": 53,
  "domains": ["github.com", "..."],
  "upstream": ["192.168.1.1:53", "223.5.5.5:53"],
  "written_at": "2026-12-30T11:00:00+08:00",
  "backed_up": { "github.com": "nameserver 10.0.0.53\n" }
}
```

**接管顺序**（严格）：

1. 若有残留状态 → 先 `Restore()`，把上一次的烂摊子清干净（自愈）；
2. 记录被我们覆盖的、非本程序写的同名文件内容（`backed_up`）；
3. 落状态文件（含**接管前的上游快照**）；
4. 才写 `/etc/resolver/*`。

第 3 步必须在第 4 步之前：否则会出现"域名已接管、但没有任何上游快照"的窗口，
而这期间我们自己的出站解析请求已经被导向自己，形成解析死循环。

**撤销顺序**：删带标记的文件 → 把 `backed_up` 原样写回 → 删状态文件。
半途失败会保留状态文件，下次启动继续自愈（宁可多试一次，也不留脏状态）。

**为什么不直接备份整个 `/etc/resolver` 目录**：那个目录里可能有别人（公司 MDM、
用户自己）放的配置，整体备份/还原会把并发写入的内容一起回滚。只处理自己那 4 个
文件名，冲突面最小。

## DNS 加固：为什么必须抑制 SVCB/HTTPS 记录

**症状**：加速开着、A 记录也给了对的地址，浏览器却报 `net::ERR_DNS_NO_MATCHING_SUPPORTED_ALPN`，页面打不开。

**成因**：Chromium 拿到 `HTTPS` / `SVCB`（qtype 64 / 65）记录后，会按 SVCB 结构解析其中的 `alpn` 参数；只要记录里的 ALPN 不含它支持的协议，**整条解析直接失败**，连已经拿到的 A 记录都不用了。而明文 UDP 53 上常见的注入形态，正是"给一个 HTTPS 查询塞一条 A 记录"：4 字节 rdata 被当 SVCB 解析，ALPN 随即变成垃圾字节。（实测 `github.com` 在 223.5.5.5 / 119.29.29.29 / 8.8.8.8 上 type 65 全部是 NODATA，说明用户看到的 HTTPS 记录只可能来自伪造。）

**为什么连真记录也不能用**：`github.com` 若真有了 HTTPS 记录，里面的 `ipv4hint` 会把客户端拽回真实（可能已被封的）地址、`ECH` 在链路上过不去、`alpn=h3` 会诱发一次注定失败的 QUIC 尝试——三样都和我们"DNS 层选 IP、不碰 TLS"的前提冲突。

**做法（四端同一口径）**：

1. 加速域名收到 qtype 64 / 65 → **本地回 NODATA**（rcode 0、ANCOUNT 0、question 原样回显、有 EDNS 则回显 OPT），绝不转发；首次触发打一条日志（`SVCB/HTTPS 记录本地抑制（NODATA）`）。
2. 其它查询、其它域名照常转发，但转发回来的应答必须**区段自洽**：事务 ID 匹配、QR 置位、opcode=QUERY、QDCOUNT≥1、rcode ∈ {0,3}、question 的 name / qtype / qclass 逐字一致、每条 answer 的 RR 类型只能是查询类型本身或 CNAME(5) / DNAME(39) / RRSIG(46)。同一个 socket 上一直读到超时，取第一条通过校验的包——伪造包先到也不会被采信。
3. 全部上游失败（或只收到伪造包）→ 回 **SERVFAIL(2)**，让客户端立刻换路，而不是丢包让客户端干等到超时。

代价为零：不增加任何请求，只是不再把"注定有害的元记录"转给浏览器。

## 3. 上游 DNS：`scutil --dns` 快照优先

- **来源**：`scutil --dns`（mDNSResponder 的真实视图），不读 `/etc/resolv.conf`
  ——后者在 macOS 上常常滞后，甚至还是运营商旧地址。
- **自环保护**：`UpstreamCandidates()` 永远排除 `127.0.0.1:53`（我们自己的监听地址）。
- **快照优先**：接管期间现场再读 `scutil --dns`，读到的可能已经被我们自己的
  resolver 文件影响。所以按"状态文件里的 upstream 快照 → 现场结果"的顺序取，
  去重后返回。换网时会从快照重读（`bypass.SetServers`）。
- 一个上游都读不到时退到公共 DNS（`223.5.5.5` / `119.29.29.29`），并打日志。

## 4. 网络变化：为什么是 `scutil --nwi` 而不是 `route -n get default`

Linux 用 `/proc/net/route` 指纹。macOS 上要探测"网络路径变了"，候选是：

| 方案 | 漏报场景 |
| --- | --- |
| `route -n get -inet default` | 接口与网关都不变、但换了 AP / 换了 DHCP 上游 DNS |
| `netstat -rn` | 同上，且输出长、解析脆 |
| **`scutil --nwi`** | 基本没有：接口名、接口 IPv4/v6 地址、IPv4/v6 是否可达都进了指纹 |

`--nwi` 的输出里带时间戳/计数器类字段，整段哈希会周期性误报"换网"，所以只取
`Network interfaces:` / `Network information` / `Reachability Flags` 三行拼指纹。
读失败时退化为 `route -n get -inet default` 的 `gateway:` + `interface:`。

轮询间隔 10 秒（`--nwi` 一次约 5ms）。命中后的动作与 Linux 完全一致：
清缓存与拉黑表 → 重读上游 → 只有 3 分钟内有人用过才立刻重测。

## 5. 常驻形态：LaunchDaemon，而不是 `nohup`

`nohup fastgithub run &` 在 macOS 上是危险的：终端一关进程就收到 SIGHUP，
而 `run` 里 SIGHUP 是"重新测速"而不是退出——看起来还活着，实际已经和终端一起
被回收；更糟的是进程真死掉时 `/etc/resolver` 里的文件还指向 `127.0.0.1`。

所以 `install` 写 `/Library/LaunchDaemons/io.github.greatdiviner.fastgithub.plist`：

- `RunAtLoad` + `KeepAlive`：开机自启、崩溃重启；
- `ProcessType=Background`：不进 App Nap 的高优先级队列；
- `StandardOutPath/StandardErrorPath` → `/var/log/fastgithub.log`；
- `ThrottleInterval=3`：崩溃循环时限速，别把 CPU 打满；
- 加载用 `launchctl bootstrap system <plist>`，失败退化到 `load -w`（老系统）；
- 卸载 `bootout` + 删 plist + `Restore()`。

`run` 里对 SIGTERM/SIGINT 的处理保证"被 launchd 停掉时一定清理 resolver 文件"。

## 6. 端口

默认 `127.0.0.1:53`。macOS 上 53 通常空闲（mDNSResponder 走 `:5353` 与 Unix socket），
但要 root 才能绑。被 dnsmasq / AdGuardHome 占用时启动会明确报错，可选：

- `--listen 127.0.0.1:5353`（同时写 `port 5353` 到 resolver 文件）；
- `--no-resolv`：只起服务，不写 resolver，自己配上游。

## 7. 与 Linux 版的代码共享策略

`internal/core`、`internal/server`、`internal/webui`、`internal/selftest` 在两端
**逐字一致**（只差品牌文案）。原因是 Go 的 `internal` 包规则不允许跨 module 导入，
而两端又必须是独立可构建的 module（各自的 `go.mod` + `build.sh`）。

于是约定：**`linux/` 是算法层唯一真相源**，`macos/sync-core.sh` 负责复制并改写
module 路径与品牌串。要改算法：改 `linux/` → 跑 `macos/sync-core.sh` → 两端一起提交。

平台相关部分（`internal/system`、`cmd/fastgithub`）各写一份：

| 能力 | linux | macos |
| --- | --- | --- |
| 接管 | 改 `/etc/resolv.conf`（全局） | 写 `/etc/resolver/<domain>`（按域名） |
| 撤销 | 还原备份内容/符号链接 | 删自己写的文件 + 还原被覆盖的用户文件 |
| 上游来源 | resolv.conf 的 nameserver | `scutil --dns` |
| 网络变化 | `/proc/net/route` 指纹 | `scutil --nwi` 指纹 |
| 常驻 | systemd unit | launchd plist |
| PID | `/run/fastgithub.pid` | `/var/run/fastgithub.pid` |
| 状态 | `/var/lib/fastgithub/` | `/usr/local/var/fastgithub/` |

## 8. 已知限制与未验证边界

- **崩溃残留**：`kill -9` 后 resolver 文件仍在，GitHub 系域名解析会失败（其它域名
  不受影响）。下次启动自愈，或 `sudo fastgithub restore`。这是"只接管、不做代理"
  架构下无法消除的窗口，但影响面已从天级压到"几个域名"。
- **IPv6 通道四端均已接入（Android 1.0.21 / Windows 1.0.14 / Linux 1.0.13 / macOS 1.0.14）**：加速域名的 AAAA 会按需探测、
  只回实测坐实的地址（≤2 条），一条不成就 NODATA。
  **为什么不凑数**：随手填满 AAAA 会让 Happy Eyeballs 掉进 v6 失败分支，反而比不给更慢。
- **本仓库的产物是在 Linux 上交叉编译的**（`CGO_ENABLED=0`，纯 Go）。构建与 12 项
  离线自检都已通过，但**没有在真机 macOS 上跑过**：`launchctl bootstrap`、
  `scutil --nwi` 的字段、`/etc/resolver` 生效时延都需要在真机确认。README 第 7 节
  给了逐步验证顺序。
- **System Extension / Network Extension 一律不用**：那需要开发者签名、
  用户授权、系统扩展批准，且会让"只改解析"的轻量假设彻底破产。

## 9. 真机上要重点看的三件事

1. `sudo fastgithub run` 之后 `scutil --dns` 里是否出现我们的 `resolver` 段
   （按域名分区，而非改写全局 `resolver #1`）；
2. `dscacheutil -q host -a name raw.githubusercontent.com` 是否返回探测出的 IP
   （而不是 DoH 原始结果）；
3. Ctrl+C / `bootout` 之后 `ls /etc/resolver` 是否为空（只剩用户自己的文件）。

---

## 轮换复验与降流量（macOS 1.0.13）

与 Linux 1.0.12 同一实现、同一参数表（core 由 `sync-core.sh` 同步）：轮换复验账本、两阶段探测（测速复用同一条连接）、测速平滑与首选迟滞、`pool-cache.json` 落盘、自适应 DNS 预算、`/meta` 的 `If-None-Match`、1KB 指纹读取、6 条 /24 轮转应答。详见 `../linux/DESIGN.md`。

## 流量核算与稳态降频（macOS 1.0.14）

四端同一口径，分两半：先把账算准，再把频率降下来。

**A. 统计口径补齐（零行为变化）**：`Prober` 在 TLS 握手成功后记入 2KB（实测 1.87–1.97KB：客户端 hello 0.6KB + 证书链 1.4KB）。过去只记 HTTP 请求与响应，只做 TLS+SAN 校验的族（RAW / ASSETS / PAGES / HEAD 类）等于完全不计字节，界面数字比链路少约 20%。

**B1. 只验 TLS 的族复验周期 ×2**：`ProfileConfirmTTLFor(hasHTTPRule)` / `Profiles.ConfirmTtlFor(hasHttpRule)`，有指纹族 5/8 分钟不变，只验 TLS 的族放宽到 10/16 分钟——这类族没有内容指纹可比，结论衰减慢。

**B2. 冷启动分批**：`ColdStartBatch`（标准 8 / 省流量 4）/ `ProfileColdStartBatch()` / `Profiles.ColdStartBatch`，坐实不足 6 条才补第二批，最多补两波。

**B3. 稳态自适应降频**：`HealthStats` / `HealthMeter` 增加"连续健康轮次"（首选坐实才 +1，任何失败清零），`WarmScheduler` / `WarmInterval` 在 ≥3 轮后把活跃期间隔 ×2（60→120 秒、300→600 秒）。

**B4. 强制省流量**：`Profiles.ForceLean` / `ProfileLean` 钉住开关，网络监听判成不限量时不切回标准档，并打日志说明原因。

界面入口：`--force-lean` 参数。
