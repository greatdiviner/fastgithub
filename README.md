# GitHub 加速（Android / Windows / Linux）

参考 [FastGithub](https://github.com/dotnetcore/FastGithub) 的选路思路，为 **Android**、**Windows**、**Linux** 三端分别实现的 GitHub 访问加速工具。

**一句话原理**：GitHub 的证书校验绑定的是**域名**而不是 IP。所以只要把这个域名解析到一个"实测能完成 TLS 握手、且下载最快"的 IP 上，浏览器 / git 客户端自然就连通了。

因此三端都**只接管 DNS**：

- 不做 TLS 中间人，不装根证书；
- 不装驱动（Windows 不用 WinDivert，Android 不用 root）；
- 不代理流量，非 GitHub 域名原样转发给原来的 DNS。

---

## 目录

```
android/   Android 版（Kotlin + VpnService，只把 DNS 流量引入 TUN）
windows/   Windows 版（C# / .NET 8 + WinForms，只改网卡 DNS 指向 127.0.0.1）
linux/     Linux 版（Go，单文件静态二进制，改 /etc/resolv.conf）
```

各端的使用方法、实现细节、已知限制见各自目录下的 `README.md` 与 `DESIGN.md`：

- [android/README.md](android/README.md) · [android/DESIGN.md](android/DESIGN.md)
- [windows/README.md](windows/README.md) · [windows/DESIGN.md](windows/DESIGN.md)
- [linux/README.md](linux/README.md) · [linux/DESIGN.md](linux/DESIGN.md)

当前版本：Android `1.0.13` · Windows `1.0.7` · Linux `1.0.5`。

## 三端的共同点

| 环节 | 行为 |
| --- | --- |
| 域名识别 | `github.com`、`api.github.com`、`codeload.github.com`、`uploads.github.com`、`*.githubusercontent.com`、`*.githubassets.com`、`*.github.io` |
| 候选收集 | DoH 多源解析 + 内置种子 + `api.github.com/meta` 官方网段；Android 另把系统解析器与明文公共 DNS 一并取并集（见下） |
| 探测 | 每个 IP 走 TCP → TLS 握手（SNI 用域名、证书链必须验通）→ 族级 HTTP 状态行 → **真读前 2KB 核对响应体指纹** |
| 定量测速 | 只对握手最快的 4 个候选再读 32KB，用 `字节数 × 8 / 耗时` 算实测吞吐 |
| 排序 | 内容坐实（Verified）优先 → 实测吞吐降序 → 握手时延升序，取前 2 个应答 |
| 应答 | 只回 A 记录（最多 2 条，TTL 60s）；AAAA 查询回 NODATA，把客户端立刻逼到 IPv4 |
| 其它域名 | 原样转发给底层网络的真实 DNS，保证全机解析不被打断 |
| 失败拉黑 | 同一域名 + IP 组合拉黑 15 分钟；换网后清空 |
| 缓存 | 成功 60s；探不到可用 IP 时 30s 后重试 |

### 为什么排序看吞吐而不是握手时延

同一时刻 5 个边缘节点的握手可能全在 37–38ms（完全无法区分），而 32KB 实测吞吐能差 145 倍（16480 对 113 kbps）。只看握手等于随机选。

### 候选来自多源（Android 已实现，Windows / Linux 待移植）

国内 DoH（阿里 / 腾讯 / 360）对 `raw.githubusercontent.com`、`objects.githubusercontent.com` 这类 Fastly 域名经常返回空或被污染成 NXDOMAIN。候选为 0 就回 NODATA，表现正是"关掉加速能上、开了反而上不了"。

Android 现在三路**并发**收集、每源配额 8 条，合并后统一探测与测速：

| 来源 | 机制 |
| --- | --- |
| DoH | 阿里 / 腾讯 / 360 三端点并发，加密抗污染 |
| 系统解析器 | 底层网络的真实 DNS（就是"关掉加速时能用"的那一份） |
| 明文公共解析器 | 直接 UDP 53 问 `223.5.5.5` / `119.29.29.29` / `180.76.76.76`（等价于 `dig @`） |

## 按需预热：没人用 GitHub 就不重测

一轮全量预热要对 6 个热点域名各跑一遍候选探测 + 定量测速，量级 0.6–1MB。常驻时每 60 秒一轮 = 约 40MB/小时、接近 1GB/天，而其中绝大部分发生在根本没有 GitHub 请求的时段。

所以预热只看一个信号：**上层最近一次查加速域名是什么时候**（DNS 入口每次查询记一次，预热自己的查询不计）。

| 距上次真实查询 | 预热间隔 |
| --- | --- |
| < 3 分钟（正在用） | 60 秒 |
| 3–15 分钟 | 5 分钟 |
| 15–60 分钟 | 30 分钟 |
| > 60 分钟 | 2 小时 |

空闲期间来了真实查询，1 秒内补一轮并恢复 60 秒节奏；换网只在 3 分钟内有真实请求时才立刻重测。

## 网络变化即重测

换 WiFi / 插拔网线 / 切热点 / 起落 VPN 之后，旧结论不只是过期，而是指向另一个网络的地址。三端都会：清缓存与拉黑表 → 重采上游 DNS → （3 分钟内有真实请求时）立刻在新网络上重测。事件成串触发时先防抖再处理，避免同一批 IP 被连测好几遍。

## 日志跟随（三端同一口径）

| 情形 | 行为 |
| --- | --- |
| 默认 / 新内容到达 | 粘底跟随最新一行 |
| 手动滚动离开底部 | 暂停跟随（Windows / Linux 面板还会显示"已暂停跟随"提示） |
| 滚回底部 | 恢复跟随 |
| 滚到顶部 | Windows / Linux 面板向上懒加载更早的日志，插入后补偿滚动位置 |
| 从后台 / 最小化 / 切回标签页 | 一律复位为跟随并强制滚到底 |
| 未跟随时静止 10 秒且无任何操作 | 自动回到底部，恢复跟随 |

日志窗口都是有界的：Android 内存环形缓冲 400 行、Windows 视图 8000 行（全量 2 万行）、Linux 面板 DOM 3000 行，更早的行按需加载或丢弃，不会因为日志变多而卡顿。

## 三端的差异

| | Android | Windows | Linux |
| --- | --- | --- | --- |
| 接管方式 | `VpnService`，只把 `10.111.111.1/32` 这一条 DNS 路由进 TUN | 把活动网卡 DNS 改成 `127.0.0.1`，本程序在 53 端口应答 | 把 `/etc/resolv.conf` 的 `nameserver` 指向本机 53 |
| 权限 | 普通应用 + 一次 VPN 授权 | 管理员（改系统 DNS 必须提权） | root（或 `--no-resolv` + 高位端口调试） |
| 常驻形态 | 前台服务 | 单实例窗口程序 | systemd 服务 |
| 还原 | 断开 VPN 即结束 | 启动前快照（区分静态 / DHCP），停止、关窗、崩溃三条路径都会还原 | 备份原文件（含符号链接目标），退出 / `systemctl stop` / 崩溃后下次启动都会还原 |
| 界面 | 开关 + 日志文本 | WinForms 窗口 + 日志框 | 本地网页面板 `127.0.0.1:8787` |
| 额外风险 | 无新增信任根 | 同左 | 同左 |

## 能力边界（三端都一样）

本方案解决的是**域名被污染 / 被解析到连不通或劣质的边缘节点**。

如果你连到的 IP **TCP 能通但带宽被限流**，DNS 层面无能为力 —— 那需要反向代理 + 本地 TLS 终结，代价是让系统信任一张自签证书（等于把全机 TLS 流量交给程序解密），本项目刻意不做。
