# 设计说明（Windows 版）

## 1. 目标与边界

目标：让 Windows 上的 GitHub 网页访问、`clone`、Release 下载变快且稳定。

明确不做（都是**有意为之**，不是没做完）：

| 不做 | 为什么 |
| --- | --- |
| TLS 中间人 / 自签 CA | MITM 需要用户把一张自签证书装进"受信任的根证书颁发机构"，等于把全机 TLS 流量交给本程序解密；加速场景不需要改内容，收益为零、风险极大。 |
| WinDivert / TUN / 驱动 | 需要驱动签名与内核权限，且会拦走全机流量。本方案只动 DNS，系统其余部分照常。 |
| 反向代理 + 本地 SNI 劫持 | 与 MITM 同源的问题：要接管 `443` 并伪造证书。 |
| 改 hosts 文件 | 静态绑定无法随网络变化自适应，且 IPv6/多域名维护成本高；DNS 接管天然支持动态选路。 |

## 2. 为什么"只改 DNS"就够

HTTPS 客户端（浏览器、git）校验的是**证书里的域名**与**SNI/期望主机名**是否一致，不关心对端 IP。因此只要：

1. 域名解析到某个 IP；
2. 该 IP 上确实有 GitHub 的证书、且 TCP+TLS 能通；

连接就成立。而 DNS 污染的典型表现正是"解析到一个连不通或握手失败/返回错误页的 IP"。所以把域名解析换到"实测可用的 IP"就能解决问题，无需解密任何流量。

对应的能力边界也要说清楚：**如果某 IP 能握手但带宽被限**，DNS 层无能为力。这类问题只能靠代理转发，超出本方案范围。

## 3. 分层结构

```
FastGithub.Core      net8.0          纯跨平台逻辑（可在 Linux 上跑真实验证）
 ├─ Domains.cs        域名族判定 + 各族"可用性"校验规则
 ├─ Dns/DnsCodec.cs    DNS 报文编解码（查询解析 / A 应答构造 / DoH 应答提取）
 ├─ Dns/DohClient.cs   DoH 候选收集（阿里/腾讯/360 三端点并发+合并去重）
 ├─ Probe/IpPool.cs    候选池（内置种子 + 官方网段 + DoH 结果，按族分桶）
 ├─ Probe/Prober.cs    TCP / TLS / HTTP / 响应体指纹 四段探测，支持定量测速
 ├─ Probe/GithubMeta.cs 同步 https://api.github.com/meta 的官方网段（6h 节流）
 ├─ Accelerator.cs     选路：缓存 / 单飞 / 并发闸门 / 定量测速 / 失败拉黑
 ├─ DnsPacketServer.cs 极简 UDP DNS 服务器（收包不阻塞）
 └─ DnsGateway.cs      查询分发（GitHub 走加速，其余原样转发）

FastGithub.App       net8.0-windows  Windows 专有部分
 ├─ Windows/WindowsDns.cs   WMI 读写网卡 DNS + 快照持久化 + 崩溃兜底
 ├─ UpstreamForwarder.cs    非 GitHub 域名的原样透传
 ├─ MainForm.cs             界面（按钮式开关，不用自定义 Switch 控件）
 └─ Program.cs              单实例 + 全局异常兜底

FastGithub.SelfTest  net8.0          构建机上的端到端自测（跑真实网络）
```

把 `DnsGateway` 放进 Core 而不是 WinForms 层，是为了让"最容易出错、最影响用户"的分发判据能被真实报文验证——上一版 Android 的教训是：只在真机上才暴露的问题，代价太高。

## 4. DNS 接管与还原（最容易出人命的部分）

### 4.1 接管方式

用 WMI `Win32_NetworkAdapterConfiguration.SetDNSServerSearchOrder(["127.0.0.1"])` 逐张活动网卡改主 DNS。

选 WMI 而不是 PowerShell `Set-DnsClientServerAddress` 的原因：不依赖外部进程、无编码/引号/执行策略问题、有**明确的数字返回码**可判断成败（`0` 成功，`1` 成功但需重启，`64/70/71/84/2147749896` 分别是"不支持/无效/被组策略锁定"等）。程序会把每个失败网卡的具体返回码写进日志。

### 4.2 还原的语义（不能用"重置为自动"一刀切）

`SetDNSServerSearchOrder(null)` 等价于"交回 DHCP"。若用户原本**手动**配过静态 DNS（例如 `1.1.1.1`、公司内网 DNS），一律重置就会把他的配置改成"自动获取"——这是改用户配置，不可接受。

因此快照里对每张网卡记录两件事：

- `HasStatic`：WMI 的 `DNSServerSearchOrder` 是否非空（非空 = 手动指定过）；
- `StaticServers`：原本的列表。

还原时：`HasStatic == true` → 按原列表逐条写回；否则 → 传 `null` 交回 DHCP。

同时快照里还存了「当时实际生效的 DNS」（用 `NetworkInterface.GetAllNetworkInterfaces().GetIPProperties().DnsAddresses` 读，这是 WMI 读不到的 DHCP 下发值），用途是**当上游转发**，并在回环地址被排除后自动补 `223.5.5.5 / 119.29.29.29 / 180.76.76.76` 兜底。

### 4.3 启动顺序（有讲究）

```
1. 先 bind 127.0.0.1:53（失败就报错退出，绝不动系统 DNS）
2. 抓快照（必须在改动之前）
3. 写 state.json（崩溃兜底）
4. 应用 127.0.0.1
5. 回读 WMI 自检：统计有多少网卡真的指向 127.0.0.1；为 0 则整体回滚
6. ipconfig /flushdns
```

顺序反了会出现"系统 DNS 已经指向一个没人监听的端口"的窗口期，那期间用户会瞬断。

### 4.4 三层崩遗兜底

| 层 | 触发 | 动作 |
| --- | --- | --- |
| 正常停止 | 点停止 / 关窗 | 按快照还原 + flush + 删 state.json |
| 启动自检 | 下次启动发现 state.json 残留 | 先还原，再让用户点启动 |
| 未处理异常 | `ThreadException` / `UnhandledException` | 先尝试按 state.json 还原，再弹错误框 |

## 5. 报文处理

### 5.1 收

`DnsPacketServer` 用 `UdpClient` 绑回环，收包循环只做"收 + 丢给线程池"，绝不 `await` 处理逻辑——否则一次冷启动（要跑 8 个 IP 的四段探测加一轮定量测速，几百毫秒）会把整机 DNS 一起拖住。并发处理上限 24，超出排队。

### 5.2 分发（`DnsGateway`）

- **畸形报文**：丢弃不回复（回复反而可能被用于放大攻击）。
- **非 GitHub 域名**：原始字节原样转发上游，再把应答原样返回。不解析、不重组，因此 EDNS0 / DNSSEC / 私有 QTYPE 都不会被阉割。转发时校验事务 ID，避免串包。
- **GitHub 域名 + A**：`ResolveWithinAsync(host, 1200ms)`，超出预算就退回已有缓存（允许过期）。
- **GitHub 域名 + AAAA/其它类型**：显式回 NODATA（`rcode=0, ANCOUNT=0`）。这点很关键——若对 AAAA 返回空却让客户端等超时，浏览器会先卡几百毫秒才回落 IPv4。回 NODATA 是标准语义，客户端立刻走 A。
- **探测全灭**：回空应答（TTL 30s），让客户端快速失败，而不是把污染 IP 交给它去握手失败。

### 5.3 应答构造

标准 12 字节头 + 原样回写的 QUESTION 段 + 最多 2 条 A 记录（名字压缩指针 `0xC0 0x0C`）+ 必要时回显 OPT（声明我方 UDP 载荷 1232，远大于应答体积，客户端不会退到 TCP）。TTL 60 秒，让网络变化能在 1 分钟内被系统重新问到。

## 6. 选路算法（`Accelerator`）

1. **候选**：DoH 结果（三端点并发，合并去重）→ 该族的 IP 池 → 该域名上次的结果，去重后按"未拉黑"过滤，上限 24 个。
2. **并发探测**：全局并发闸门 12；每个 IP 做 TCP 连接 → TLS 握手（SNI 用域名，证书链必须验通，允许 `RemoteCertificateNameMismatch`，因为我们在验证的是"这个 IP 能不能当 GitHub 用"）→ HTTP 状态行 → **响应体内容指纹**：真读前 2KB，只有指纹命中才算 `Verified`。
3. **各族校验规则**：
   - Web：`GET /` + `Range: bytes=0-2047`，指纹 `<!DOCTYPE` / `<html`
   - Api：`GET /rate_limit`，指纹 `"resources"`——官方明示该端点不计入速率配额，是唯一能反复打的免费端点（原先打 `/meta`，未认证配额 60 次/小时，几分钟就被 403 干净）
   - Codeload / Uploads：只认状态行（HEAD 拿不到 body，上传路径本来就会被 4xx 顶回）
   - Raw / Assets / Pages：只验 TLS（任意路径都可能 404，做内容校验会成片误杀）
4. **定量测速**：只对**握手最快的 4 个**再做一轮 `32KB` 下载，用 `字节数 × 8 / 耗时(ms)` 得到实测 kbps。三条理由：2KB 跨不过 TCP 慢启动（初始拥塞窗口约 14KB），读出来的只是 RTT 的代理；12 个并发一起下载只是在抢同一段带宽，测出来是"分配后的份额"而不是各自的容量；再大就变成替用户预下载。
5. **排序**：`Verified` 优先 → `RateKbps` 降序 → `ScoreMs` 升序，取前 2 个应答。实测依据：同一时刻 5 个边缘的握手全在 37–38ms（完全无法区分），而 32KB 实测吞吐是 16480 kbps 对 113 kbps——差 145 倍，只看握手等于随机选。
6. **失败拉黑**：`host|ip` 15 分钟，避免每次都去撞同一个假边缘。测速轮失败（返回 null）**不**拉黑：它握手是通的，只是这一轮没测出速率。
7. **缓存**：成功 60s；全灭 30s。每域名单飞（同一域名并发查询只会触发一次探测）。
8. **预热**：运行期间每 60s 强制刷新 6 个热点域名，用户主动访问时基本都在缓存命中路径上（实测冷启 869ms → 命中 2ms）。测速轮用独立 2.5s 预算，不跟 DNS 应答预算一起被取消：900ms 连握手都紧张，超预算时先按握手顺序应答，预热周期随后把顺序修正。

## 7. 构建机上的验证（为什么敢交付）

本环境是 Linux，没有 Windows 机器也没有 KVM，无法跑 WinForms。策略是**把能验证的全验证掉**：

`dotnet run -c Release --project tools/FastGithub.SelfTest` 实测输出（真实网络）：

```
PASS  DNS 编解码：A 查询 → 2 条 A 应答往返一致
PASS  DNS 编解码：AAAA 查询必须回 NODATA（ANCOUNT=0）
PASS  DNS 编解码：畸形报文必须抛 DnsFormatException 而不是越界
PASS  域名族匹配：精确 / 后缀 / 非 GitHub 域名
PASS  候选池：内置种子可用，且过滤私有地址
PASS  DoH：github.com 能解析出至少 1 个 A 记录            （643 ms）
PASS  四段式探测：对 DoH 结果中最靠前的 IP 完成 TCP+TLS+HTTP 并核对内容指纹（tcp=5ms tls=10ms code=200 Verified）
PASS  假边缘识别：把 example.com 的 IP 冒充 github.com → 已否决
PASS  端到端：DnsGateway + 本地 DNS 服务器 → 选路 → 应答真实 A 记录
      github.com → 20.205.243.166,20.6.7.17  用时 869 ms；第二次（缓存）2 ms
      www.baidu.com（转发）→ 180.101.51.73,180.101.49.44  用时 10 ms
PASS  端到端：非 GitHub 域名走 handler 的 null 分支
```

其中第二项曾**真的抓到 bug**：`ParseAAnswers` 把头部 `QDCOUNT(offset 4)` 和 `ANCOUNT(offset 6)` 读反了，导致所有 DoH 应答只被解析出 1 条记录、我们自己的应答被解析出 0 条。纯代码审阅很难发现，端到端报文一跑就暴露。

**无法在此验证、需要用户在真机上确认的部分**（诚实说明）：

- WinForms 界面的实际渲染与 DPI 表现；
- WMI `SetDNSServerSearchOrder` 在该机器上的实际返回码（尤其被组策略/安全软件干预时）；
- `requireAdministrator` 清单的效果（UAC 弹窗）。

这些失败模式都设计成"**有日志、有提示、能回滚**"，而不是静默失效。

## 8. 已知限制

1. 只加速 IPv4（AAAA 一律 NODATA）。GitHub 的 IPv6 走不通时本来就该回落 IPv4，主动 NODATA 反而更快。
2. 不做 TCP 承载的 DNS：应答恒定 ≤ 100 字节左右，不会有截断风险。
3. 不处理 CNAME 链：DoH 上游通常已展平，A 记录直接给出。
4. 单进程单实例；不支持作为 Windows 服务常驻（服务里没有交互界面，且改 DNS 的时机应与用户意图绑定）。
5. 未做代码签名，首次运行需过 SmartScreen。
6. 定量测速每轮会多消耗约 4×32KB（仅预热周期，不影响应答延迟）。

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
