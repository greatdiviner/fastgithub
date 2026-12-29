# 设计说明

本文记录实现层面的决策、参数与边界。改代码前先读第 7 节的「硬约束」与第 8 节的「禁止事项」。

---

## 1. 为什么只做 DNS

一次 HTTPS 访问的可分解步骤：

```
DNS 解析域名 → TCP 连到某个 IP:443 → TLS 握手(SNI=域名, 校验证书链与域名匹配) → HTTP 请求
```

第二步之后，**服务器只根据 SNI 里的域名决定返回哪个站点**，IP 只是"路由到哪台边缘"。因此把 `github.com` 解析到任意一台"SNI 对得上、证书对得上"的边缘，请求就是合法的、可用的。GFW 的干扰主要发生在 DNS（污染）、TCP（RST/黑洞）与 TLS 握手（SNI 阻断）三处，其中前两处都可以通过"换一个没被干扰的 IP"绕开。

反过来，**做中间人解密是纯负担**：需要自签 CA、需要用户信任该 CA（等于把全机流量交给应用解密）、需要处理证书固定（HPKP/pinning）失败、需要实现 HTTP 代理与 SSH 隧道。收益仅是能改 HTTP 内容，而加速场景不需要改内容。

所以本应用的边界是：**只影响"域名 → IP"这一步**，绝不触碰 TLS 之后的一切。

代价（必须在文档中明示）：
- 无法优化"IP 可达但带宽被限"的场景（这需要真正的中继服务器，DNS 层只能从中挑实测吞吐最高的那一个）。
- 无法处理证书固定到具体 IP 的客户端（GitHub 官方客户端不使用此类固定）。

## 2. 组件与数据流

```
                        ┌──────────────────────────────┐
   任意 App 的 DNS 查询 →│ TUN (10.111.111.2/32)        │
                        │ 唯一路由: 10.111.111.1/32    │
                        └──────────────┬───────────────┘
                                       │ IPv4/UDP 报文
                                       ▼
                              TunDnsServer (tun-reader 线程)
                                       │ 解析出 DNS query 字节
                                       ▼
                              dns-worker 线程池 (4)
                                       │
                     ┌─────────────────┴──────────────────┐
                     │ handleDnsQuery(host, qtype)        │
                     └───┬──────────────┬─────────────┬───┘
            非加速域名/非A │      加速域名 AAAA│   加速域名 A │
                         ▼              ▼             ▼
                 UpstreamDns     NODATA 应答    Accelerator.resolveWithin
                (底层网络DNS)        (0 条A)          (预算 900ms)
                                                       │
                                        ┌──────────────┴──────────────┐
                                        ▼                             ▼
                                  缓存命中 → 立即返回        未命中 → 全量选路
                                                                     │
                                       DoH 多源 ∥ 池 ∥ 旧缓存 → 过滤拉黑
                                                                     │
                                       并发探测(≤12) → 对最快 4 个 32KB 定量测速
                                                                     │
                                           按 verified → rateKbps → scoreMs 排序
                                                                     ▼
                                                            写入缓存(TTL 60s)
```

预热循环（服务内独立协程，60 秒）：

```
syncMeta(6h 节流) → for h in warmHosts: cache.remove(h); resolve(h)
```

## 3. 选路算法（`Accelerator`）

### 3.1 候选来源

| 来源 | 作用 | 说明 |
| --- | --- | --- |
| DoH 结果 | 冷启动与网络漂移时的主要来源 | 3 个国内可达端点并发，合并去重 |
| 候选池 `IpPool` | 长期记忆 | 按族隔离，每族上限 64 |
| 内置种子 | 保证"永远有候选" | 140.82.x 主站/API、185.199.108–111 用户内容与 Pages |
| `/meta` 官方网段 | 纠正种子过期 | 每 6 小时同步，抽样后注入（每段 5 个，最多 24） |
| 旧缓存 | 网络抖动时的兜底 | 参与探测，好于空 |

### 3.2 四段式探测（`Prober`）

```
TCP connect(ip:443, 2s)            → 不通即淘汰
TLS handshake(SNI=host, 2.5s)      → 失败即淘汰（证书链必须可验，但关闭主机名校验）
族级 HTTP 校验                      → 明确错误码即淘汰
响应体内容指纹                      → 命中才算 verified（没读全 = 未坐实，但仍可用）
scoreMs = tcpMs + tlsMs            → 仅作同一吞吐档内的细分
```

为什么要关闭主机名校验却保留证书链校验：探测时我们连的是 `ip`，但用 `host` 做 SNI。服务端返回的证书覆盖 `*.github.com` 等域名，链能验通；此时再把 `endpointIdentificationAlgorithm` 置 null，是为了避免 JSSE 因"连接地址是 IP 而证书是域名"直接抛错。**这不是放松安全性**——真正的安全校验发生在用户客户端，本应用从不参与 TLS。

为什么要 HTTP 校验（`Family.rule`）：存在"TCP 通、TLS 也能握手，但返回 301/404"的**假边缘**（常见于 CDN 回源错误、错误的 anycast 节点）。仅看握手时延会把这种 IP 选为最快，导致用户下到错误内容。只看状态行仍不够——假边缘能给一个漂亮的 200 再断流，所以最后还要真读一段内容核对指纹。各族规则：

| 族 | 请求 | 接受 + 指纹 |
| --- | --- | --- |
| WEB | `GET /` + `Range: bytes=0-2047` | 200–399、429，指纹 `<!DOCTYPE` / `<html` |
| API | `GET /rate_limit` | 200、429，指纹 `"resources"`（该端点不计入速率配额） |
| CODELOAD | `HEAD /octocat/Hello-World/zip/refs/heads/master` | 仅 200、429（HEAD 拿不到 body） |
| UPLOADS | `POST /`（Content-Length: 0） | 排除 301 与 5xx |
| RAW / ASSETS / PAGES | 不做 HTTP 校验 | 只验 TLS（任意路径可能 404，做内容校验会成片误杀） |

API 为何打 `/rate_limit` 而不是 `/meta`：未认证配额只有 60 次/小时，而探测是一轮 12 并发；打 `/meta` 几分钟就把配额耗尽成 403，整族被判不可用。`/rate_limit` 是官方明示不计入配额的端点，是目前唯一能反复打的免费端点。

读不到状态行（超时 / 对端不按 HTTP 应答）视为"降级通过"，不否决——否则会把正常但慢的边缘全部误杀。

### 3.2.1 定量测速（`probeRate`）

握手快 ≠ 下载快：跨洲低 RTT 的边缘可能是拥挤的小水管，反过来也成立。所以对**握手最快的 4 个**候选再跑一轮定量下载（`rateBytes = 32KB`，读预算 `1200ms`，`bytes × 8 / ms` → kbps）。

三条理由（都是数值选择依据）：
1. **2KB 跨不过 TCP 慢启动**：初始拥塞窗口约 10 MSS（≈ 14KB），读 2KB 就是在测 RTT，不是带宽。2KB 轮实测 481–585 kbps，32KB 轮同一批 IP 是 113–16480 kbps。
2. **不能 12 个并发一起测**：它们共享同一条本地链路，同时下载只是在抢同一段带宽，测出来是"分配后的份额"，不是各自的容量。
3. **不能无限读大**：再大就不是"验证可用"，而是替用户预下载。

两个边界行为：
- 测速轮用**独立 2.5s 预算**，不跟着 DNS 应答预算（900ms）一起被取消；超预算就先按握手顺序应答，60 秒预热循环随后修正。
- 测速失败（`probeRate` 返回 null）**不**拉黑该 IP；已坐实（`verified`）的结果不会被未坐实的测速轮覆盖（读得快、没读够就核不到指纹）。

### 3.3 并发与预算

- 候选上限 24，并发信号量 12：24 × (2s + 2.5s) 的最坏情况被压到约 10s 内，且不会因为一次查询打出几十个连接。
- DNS 线程里的预算是 **900ms**：超时先回退到过期缓存，再回退上游转发。900ms 远小于客户端常见的 5s 重试间隔，用户侧感受是"稍慢但一定出结果"，而不是"解析失败"。
- `resolve()` 用每 host 一把 `Mutex` 做单飞（single-flight），避免同一域名的并发查询把同一批 IP 探测 N 遍。
- 探测失败的 `host|ip` 组合拉黑 15 分钟；网络切换时全清（换网后最优 IP 完全不同，留着反而是误导）。

### 3.4 缓存

| 状态 | TTL |
| --- | --- |
| 有探测结果 | 60s |
| 全部探测失败、退回未测速 DoH 结果 | 30s（更快重试） |

DNS 应答 TTL 固定 60s，与内部缓存对齐：客户端缓存到期时，我们这边的测速结论也刚好到期，不会出现"客户端拿着 5 分钟前的旧 IP"的情况。

## 4. TUN 与 DNS 服务

### 4.1 路由只开一条

```kotlin
Builder()
  .addAddress("10.111.111.2", 32)
  .addDnsServer("10.111.111.1")
  .addRoute("10.111.111.1", 32)   // 关键：只把 DNS 地址拉进隧道
  .addDisallowedApplication(packageName)
```

只有目标是 `10.111.111.1` 的报文会进 TUN。用户的所有 TCP/HTTPS 流量走原始网卡，所以：不增加转发开销、不改 MTU 行为（仍设 1500 以便 DNS 报文通过）、不影响游戏/视频类低时延流量、耗电几乎为零。

### 4.2 `addDisallowedApplication(自己)` 是必需的

本应用需要发 DoH 请求来解析 DoH 端点自己 —— 如果它自己的流量也在 VPN 里，就会形成"要解析 `dns.alidns.com` 才能发 DoH，而解析 `dns.alidns.com` 需要 DoH"的死循环。把自己排除后，应用自身的 socket 走底层网络，用系统 DNS 解析 DoH 端点，**引导问题一次性消失**，无需硬编码 IP 或做 IP 直连。

### 4.3 报文处理

`TunDnsServer` 只接受同时满足下列条件的报文，否则静默丢弃：

```
IPv4(0x40) · ihl≥20 · proto=17 · dst=10.111.111.1 · dstPort=53 · 长度自洽
```

回包自行构造 20 字节 IP 头 + 8 字节 UDP 头，并**重算两个校验和**：
- IP 头校验和（仅头部 20 字节）
- UDP 校验和（伪首部 `src|dst|0|17|udpLen` + UDP 头 + 载荷），结果为 0 时替换为 `0xFFFF`（0 在 UDP 中表示"未计算"）

不做 TCP DNS。理由：应答最大约 `12 + QNAME + 4 + 2×16 + 11`，典型 100 字节以内，远小于 512，不会触发截断重试；EDNS0 里自报 1232 只是为了不引起来自客户端的额外协商。

### 4.4 线程模型

| 线程 | 职责 | 为何这样切 |
| --- | --- | --- |
| `tun-reader` | 唯一读者，阻塞 `FileInputStream.read` | TUN 是单队列，多线程读会撕裂报文 |
| `dns-worker` ×4 | 解析 + 可能阻塞 900ms 的选路 | 选路必须离开读线程，否则一次冷启动会卡住全机 DNS |
| 预热协程（IO） | 60s 循环 | 与上面完全解耦 |
| 探测（IO 调度器） | 最多 12 并发 | 信号量限制 |

写回 TUN 需要 `synchronized`：4 个 worker 共用同一个 `FileOutputStream`，而 `FileOutputStream.write` 对单包大小不保证原子。

### 4.5 上游 DNS 直通

`UpstreamDns` 在启用前与每次网络变化时，从 `ConnectivityManager.allNetworks` 中筛选：

```
NET_CAPABILITY_NOT_VPN ∧ NET_CAPABILITY_INTERNET ∧ (WiFi ∨ Cellular ∨ Ethernet)
```

取该网络的 `LinkProperties.dnsServers` 里的 IPv4 地址。**必须过滤 `NOT_VPN`**，否则会拿到我们自己的 `10.111.111.1`，导致转发回流。

由于本应用被排除在 VPN 之外，普通 `DatagramSocket` 天然走底层网络，无需 `bindSocket`。

## 5. 启动与生命周期

```
MainActivity 开关 on
  → VpnService.prepare(this) 非空 → 弹系统授权 → RESULT_OK → start()
  → 空（已授权过）         → 直接 start()

GithubVpnService.onStartCommand(START)
  → 快照上游 DNS → 建通知渠道 → startForeground(...)（API34 带 SPECIAL_USE 类型）
  → Builder.establish()  → null 则记日志并 teardown（授权被拒/被其它 VPN 占用）
  → TunDnsServer.start() → NetMonitor.start() → 预热协程 start
  → AppState.setRunning(true)

系统撤回授权 / STOP / onDestroy
  → 取消协程 → 停监听 → 停 TUN → 清空 AppState.accelerator
  → stopForeground(REMOVE) → stopSelf()
```

`startForeground` 必须在 `establish()` 之前：Android 12+ 要求在服务启动后极短时间内进入前台状态，否则 ANR/崩溃。

## 6. 失败模式与回退链

| 失败点 | 表现 | 回退 |
| --- | --- | --- |
| DoH 全部不可达 | 无新候选 | 用池内种子继续探测；仍失败则转发上游 DNS |
| 探测全部失败 | 无"最优 IP" | 退回未测速的 DoH 结果（TTL 30s） |
| 测速轮超时 | 拿不到吞吐数据 | 先按握手顺序应答，预热周期随后修正顺序 |
| 选路超过 900ms | 单次查询慢 | 回过期缓存 → 上游转发 |
| 上游 DNS 未知 | 非加速域名无法解析 | 空返回，客户端超时重试（并打日志） |
| `establish()` = null | 服务起不来 | 记日志 + 关通知 + `stopSelf`，开关回弹 |
| 私人 DNS 开启 | 加速无效 | UI 黄色提示，引导关闭 |

**任何一条路径都不允许"静默失败"**：要么给客户端合法应答，要么丢弃让客户端重试，且必须打日志。

**日志区的滚动行为（三端一致）**：默认粘底跟随最新；用户手动滑走后暂停，滑回底部恢复；**从后台回到前台一律复位为粘底并强制滚到底**（后台期间视图可能被系统重建，`onStart` 复位状态机、`onResume` 再补一次滚动）；日志内容未变化时跳过 `setText`，避免回前台时无谓重绘把滚动位置带回顶部。

## 7. 硬约束

1. `TunDnsServer` 的应答必须保持在 512 字节以内。超过就必须实现 TCP DNS，否则会静默截断。
2. `addRoute` 只允许 `DNS_ADDR/32`。多加一条就等于把自己变成全局 VPN，功耗与兼容性立刻恶化，且与"只改 DNS"的设计前提冲突。
3. `addDisallowedApplication(packageName)` 不可移除（见 4.2）。
4. 探测必须带正确 SNI 的 TLS 握手，不能只测 TCP：只测 TCP 会选中"能连但不提供 GitHub 服务"的 IP。
5. 候选池、缓存、拉黑表必须按 `Family` 隔离。跨族复用是假边缘的主要来源。
6. AAAA 一律 NODATA。给加速域名返回 IPv6 会让客户端绕过整套 IPv4 选路。
7. DNS 线程里任何外部调用都必须有上限（当前 900ms）。禁止无超时的阻塞。
8. **开关必须用 `SwitchMaterial`（M2）+ `app:showText="false"`**。两个坑都在这里：
   - 用 M3 的 `materialswitch.MaterialSwitch`：M2 主题解析不出它的 thumb/track，控件宽度为 0，界面上完全看不见开关；
   - 不写 `showText="false"`：appcompat 1.6.x 把该属性默认值改成 `true`，`onMeasure` 会用未设置的 `textOn/textOff` 建 `StaticLayout`，`null` 直接 NPE，表现为「点开就闪回桌面」。
   这两点由 `MainActivitySmokeTest` 守着，改布局后务必跑一次 `:app:testDebugUnitTest`。

## 8. 禁止事项

- **禁止做 TLS 中间人**：不安装 CA、不生成证书、不解密任何用户流量。
- **禁止修改用户的其他流量**：不做 tun2socks、不做透明代理、不改 SNI、不劫持 80/443/22/9418。
- **禁止把选择结果上报**：不上传用户访问了哪些域名、选中了哪个 IP。
- **禁止硬编码 DoH 端点 IP**：端点失效应当自然回退到下一个端点，而不是钉死某个 IP。
- **禁止把 `/meta` 里的 IPv6 当 IPv4 用**：代码里遇到含 `:` 的条目直接跳过。

## 9. 可扩展方向（按性价比排序）

1. **TCP DNS**：目前不需要；一旦要支持大应答或多 A 记录就必须补。
2. **族级 DoH 定制**：`*.github.io` 这类 Pages 域名用国内递归解析器得到的边缘往往不是最优，可改成先问权威或专用 DoH。
3. **持久化测速结论**：把 `host → ip,rateKbps,scoreMs` 落盘，冷启动第一秒就能命中，代价是要处理"IP 已过期"的判定。
4. **按网络类型分桶缓存**：WiFi 与蜂窝下的最优 IP 常常不同，当前用"网络变化即清空"这种粗粒度策略，可细化为两套桶。
5. **MTU/EDNS 动态化**：若将来引入 TCP 或更大应答，需要按客户端 EDNS 值裁剪。
6. **多轮递进测速**：只对冠军做第三轮更大的下载，用来区分"两个 IP 吞吐接近"的场景。
