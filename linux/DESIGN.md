# 设计说明（Linux）

改代码前先读第 6 节「硬约束」。

---

## 1. 为什么不碰 TLS

```
DNS 解析域名 → TCP 连到某个 IP:443 → TLS 握手(SNI=域名, 校验证书链与域名匹配) → HTTP
```

服务器只看 SNI 决定返回哪个站，IP 只是"路由到哪台边缘"。所以把 `github.com` 指到一个"SNI 与证书都对得上"的边缘，请求就是合法的。干扰主要发生在 DNS 污染、TCP RST/黑洞、SNI 阻断三处，前两处都能靠"换一个没被干扰的 IP"绕开。

反过来做中间人解密是纯负担：自签 CA、用户信任该 CA（等于把全机流量交出去）、证书固定失败…… 收益只是能改 HTTP 内容，而加速不需要改内容。

所以边界：**只影响"域名 → IP"**。

## 2. 数据流

```
任意进程 → getaddrinfo → /etc/resolv.conf 指向 127.0.0.1:53
                                   │ UDP
                                   ▼
                        DnsServer (readLoop + 最多 64 并发 worker)
                                   │ 解析出 Query
                                   ▼
                        handleQuery(host, qtype)
        ┌──────────────────┬───────────────────────┬────────────────────┐
  非加速域名/非A·AAAA       加速域名 AAAA           加速域名 A
        ▼                  ▼                       ▼
  Upstream.Forward      NODATA 应答          Accelerator.ResolveWithin(900ms)
  (真实上游 DNS)        (ANCOUNT=0)                    │
                                         缓存命中 → 返回     未命中 → 全量选路
                                                                │
                                        DoH ∥ 候选池 ∥ 旧缓存 → 过滤拉黑 → 并发探测(≤12)
                                                                │
                              对握手最快的 4 个再跑一轮 32KB 定量测速（独立 2.5s 预算）
                                                                │
                                    按 坐实 → 实测吞吐 → 握手 排序 → 写缓存(60s)
```

预热循环（60 秒）：`/meta 同步（6h 节流）→ 6 个热点域名强制重测`。

## 3. 接管 DNS 的三条铁律

`internal/system/resolvconf.go` 是唯一会改动系统配置的地方，处理必须满足：

1. **幂等**：重复 `Install` 不能把"自己写的配置"当成原始配置备份下来 —— 否则原始配置永久丢失。实现：`Install` 发现残留状态文件（`/var/lib/fastgithub/dns-state.json`）就先 `Restore`，再重新备份。
2. **可恢复**：正常退出（SIGINT/SIGTERM）、`systemctl stop`（`ExecStopPost=restore`）、崩溃后下次启动（`Pending()` 检测）三条路径都能还原。
3. **保留语义**：只替换 `nameserver` 行，`search` / `options` 原样保留，否则内网域名解析会坏。

写入采用"临时文件 + rename"；rename 失败（容器里 bind mount 会 EBUSY）时退化为原地覆盖。

符号链接场景（systemd-resolved 的 `/etc/resolv.conf → /run/systemd/resolve/stub-resolv.conf`）：接管时替换为普通文件，还原时重建指向原目标的链接。

## 4. 防自环：Bypass 解析器

自己要把 `/etc/resolv.conf` 改成 127.0.0.1，而自己又要发 DoH 请求去解析 DoH 端点域名 —— 用系统解析器就会打回自己。

解法：启动时（**改配置之前**）快照真实上游，之后程序自身所有出站解析都走这个快照（`internal/core/bypass.go` 里的 `net.Resolver` + 自定义 `Dial`）。与 Android 版 `addDisallowedApplication(自己)` 是同一个思路。

另外 `UpstreamCandidates()` 会排除自身监听地址，防止"上游 = 自己"。

## 5. 选路（与另两版参数一致）

| 项 | 值 | 理由 |
| --- | --- | --- |
| 候选来源 | DoH 多源 ∥ 候选池 ∥ `/meta` ∥ 旧缓存 | DoH 给候选，探测验真伪 |
| 候选上限 | 24 | 超出则探测预算被摊薄 |
| 并发探测 | 12 | 最坏 24×(2s+2.5s) 压到约 10s |
| 探测四段 | TCP(2s) → TLS(2.5s, SNI=host) → 族级 HTTP 状态行 → 响应体内容指纹 | 只测 TCP 会选中"能连但不提供 GitHub 服务"的 IP；只看状态行会被假边缘骗过 |
| 定量测速 | 仅对握手最快的 4 个，再读 32KB，`bytes×8/ms` → kbps | 2KB 跨不过 TCP 慢启动；12 个并发一起测只是在抢带宽 |
| 测速预算 | 独立 2.5s，不跟 DNS 应答预算 | 900ms 连握手都紧张，超预算先按握手顺序应答，预热周期随后修正 |
| 证书校验 | **完整**（不跳过主机名） | Go 的 `tls.Config.ServerName=host` 与连接地址无关，比 .NET 版更严谨 |
| 排序 | Verified 优先 → RateKbps 降序 → ScoreMs 升序 | 实测：握手全在 37–38ms 时吞吐差 145 倍（16480 vs 113 kbps） |
| 缓存 TTL | 60s（全失败退回 DoH 结果时 30s） | 与应答 TTL 对齐 |
| 假边缘拉黑 | 15 min | 换网后全清 |
| DNS 预算 | 900ms | 远小于客户端 5s 重试 |

族级 HTTP 校验：WEB `GET /` + `Range: bytes=0-2047`（指纹 `<!DOCTYPE`/`<html`）、API `GET /rate_limit`（指纹 `"resources"`，该端点不计入速率配额）、CODELOAD `HEAD .../zip`、UPLOADS `POST /`；RAW/ASSETS/PAGES 只验 TLS。读不到状态行视为降级通过，不否决。

测速轮失败（`ProbeRate` 返回 nil）**不**拉黑该 IP：握手是通的，只是这轮没测出速率；已坐实（Verified）的结果也不会被未坐实的测速轮覆盖。

## 6. 硬约束

1. `Install` 之前必须已快照真实上游；顺序反了就是自环。
2. `UpstreamCandidates()` 必须排除自身监听地址。
3. 非加速域名必须转发上游 —— 漏一条就等于让全机 DNS 失效。
4. 加速域名的 AAAA 必须 NODATA。
5. DNS worker 里任何外部调用必须有超时（当前 900ms / 上游 2s）。
6. `/etc/resolv.conf` 的写入必须保留 `search` / `options`。
7. 面板只绑 `127.0.0.1`，POST 必须同源校验；除"重新测速"外不得提供任何写接口。
8. 日志视图必须"有界渲染 + 向上懒加载"，不允许把全部历史一次性塞进控件/DOM。

## 7. 禁止事项

- 禁止做 TLS 中间人（不装 CA、不解密）。
- 禁止劫持 80/443/22/9418，禁止 tun2socks / 透明代理。
- 禁止上报用户访问了哪些域名、选中了哪个 IP。
- 禁止硬编码 DoH 端点 IP（端点失效应自然回退）。
- 禁止把 `/meta` 里的 IPv6 条目当 IPv4 用。

## 8. 面板

`internal/webui` 内嵌单页，无外部依赖（离线可用）。日志区滚动规则与 Windows/Android 一致：默认粘底、手动滚动即暂停、回到底部恢复、**滚到顶自动 `?before=` 懒加载 200 行并补偿 scrollTop**、DOM 上限 3000 行。

安全边界：只绑回环地址；POST 校验 `Origin` 与 `Host` 同源（防恶意页面触发重测）；响应带 `Cache-Control: no-store`。

## 9. 可扩展方向

1. TCP DNS（当前应答恒小于 512 字节，不需要）。
2. 测速结果落盘，冷启动首秒即命中。
3. 按网络类型（有线/WiFi/蜂窝）分桶缓存。
4. netlink 精确感知路由变化（当前用 `/proc/net/route` 指纹，10s 轮询）。

## 运行期自愈：网络变化与日志跟随

这两条都是"用户能立刻感知"的行为，三端必须一致。

### 1. 网络变化即重选路

最优 IP 依附于当前出口：换 WiFi、换热点、插拔网线、起落 VPN 之后，旧结论不只是过期，而是**指向另一个网络的地址**。因此网络一变，做三件事：

1. 清空调速缓存与拉黑表（`InvalidateCache` / `OnNetworkChanged` / `onNetworkChanged`）；
2. 重新采集上游 DNS（换了路由器，上游解析器往往整套都变）；
3. **立刻在新网络上重测热点域名**，而不是把重算推迟到下一次用户查询或下一个 60 秒预热周期——换网后的第一分钟正是体感最差的时候。

事件本身会成串触发（网卡上下线、路由重算、VPN 起落各来一次），必须先收敛再处理，否则同一批 IP 会被连测好几遍：

- Windows：`NetworkChange.NetworkAddressChanged` + 1.5 s 防抖计时器，回调里换 `UpstreamForwarder.Update(...)` 的上游表再预热；手动"刷新 IP 池"改为**先作废再预热**（原顺序会把自己刚测好的结果立刻清掉）。
- Linux：`/proc/net/route` 指纹 10 s 轮询，回调里 `OnNetworkChanged` + `go RefreshWarm()` + 从备份配置重读上游；`SIGHUP` 走同一路径。
- Android：`registerDefaultNetworkCallback` 的 `available/lost/caps`，按 `(事件, 网络)` 指纹去重 + 800 ms 防抖，回调里 `upstream.refresh()` → `onNetworkChanged()` → `scope.launch { refreshWarm() }`。

### 2. 日志跟随：静止 10 秒自动回底

滚动规则完整版（三端同一口径）：

| 情形 | 行为 |
| --- | --- |
| 默认 / 新内容到达 | 粘底跟随最新一行 |
| 用户手动滚动离开底部 | 暂停跟随，并显示"已暂停跟随"提示 |
| 用户滚回底部 | 恢复跟随 |
| 滚到顶部 | 触发向上懒加载旧日志，插入后补偿滚动位置 |
| 从后台 / 最小化 / 冻结回来 | 一律复位为跟随并强制滚到底 |
| **未跟随时静止 10 秒且无任何操作** | **自动回到底部，恢复跟随** |

最后一条补的是"翻完就走开"这种情形：只暂停跟随会让界面永远吊在半截历史里。判定只看**人还在不在**——滚轮、按住拖动、触摸、方向键都算活动，每次都重置静止计时；按住滚动条不动不会被误判成"人走了"。阈值 10 s，实现上每秒检查一次（`OnLogIdleTick` / `setInterval` / `idleBackTicker`）。

## 候选来源与预热节奏（1.0.13 / 1.0.7 / 1.0.5）

### 1. 按需预热：没人用 GitHub 就不重测

一轮全量预热要对 6 个热点域名各跑一遍候选探测 + 定量测速，量级 0.6–1MB（38 个候选 × TLS+2KB，加 4 个域名 × 4 个候选 × 32KB）。60 秒一轮 = 约 40MB/小时、接近 1GB/天。后台常驻时绝大部分探测发生在根本没有 GitHub 请求的时段，纯浪费。

判定只有一个信号：**上层是否在查加速域名**（`NoteDemand`，DNS 处理入口每次查询调用一次；预热自己的查询不计）。

| 距上次真实查询 | 预热间隔 |
| --- | --- |
| < 3 分钟（正在用） | 60 秒 |
| 3–15 分钟 | 5 分钟 |
| 15–60 分钟 | 30 分钟 |
| > 60 分钟 | 2 小时 |

- 空闲期间来了真实查询：置 `warmRequest` 标志，预热循环 1 秒内补一轮并恢复 60 秒节奏（循环以 1 秒粒度检查，不靠长 `sleep`，否则请求来了也叫不醒）。
- 换网只作废缓存；只有 3 分钟内有人用过才立刻重测，空闲时不白跑那一轮。
- 档位变化会写日志（`空闲 N 分钟，预热间隔放宽到 …` / `预热节奏：60 秒一轮`）。
- 常量：`WarmScheduler`（Android Kotlin / Windows C# / Linux `core.WarmInterval`），三端同一套数值。

### 2. 候选来源：多源取并集（Android 已实现，Windows/Linux 待移植）

单靠 DoH 会漏地址：国内 DoH（阿里 / 腾讯 / 360）对 `raw.githubusercontent.com`、`objects.githubusercontent.com` 这类 Fastly 域名经常返回空或被污染成 NXDOMAIN，候选为 0 就会回 NODATA，表现是"关掉加速能上、开了反而上不了"。

Android 现为三路**并发**收集、每源配额 8 条，合并后统一做 TLS + 2KB 内容指纹 + 32KB 定量测速：

| 来源 | 机制 | 说明 |
| --- | --- | --- |
| DoH | 阿里 / 腾讯 / 360 | 加密抗污染；对 Fastly 域名可能为空 |
| 系统解析器 | 底层网络 LinkProperties 的真实 DNS | 就是"关掉加速时能用"的那一份 |
| dig 式公共解析器 | 明文 UDP 53 直问 223.5.5.5 / 119.29.29.29 / 180.76.76.76 | 补充候选；被污染的地址在证书校验那步被剔除 |

- 三路必须并发：DNS 预算 900ms，串行必然超预算回空。
- 每源配额 8：防止单个解析器给出的地址挤满 24 个候选位（探测并发只有 12）。
- 回退顺序：探到坐实结果 > 没坐实时按 `系统 > 公共 > DoH` 合并兜底（原来只退回未测速的 DoH，而那份往往是空的）。
- 日志带来源拆分：`来源：DoH 3 / 系统 2 / 公共 6 / 池 18`，未坐实时标 `多源兜底`。
