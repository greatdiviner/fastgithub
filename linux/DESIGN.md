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
