# GitHub 加速（Android / Windows）

参考 [FastGithub](https://github.com/dotnetcore/FastGithub) 的选路思路，为 **Android** 和 **Windows** 分别实现的 GitHub 访问加速工具。

**一句话原理**：GitHub 的证书校验绑定的是**域名**而不是 IP。所以只要把这个域名解析到一个"实测能完成 TLS 握手、且响应最快"的 IP 上，浏览器 / git 客户端自然就连通了。

因此两个平台都**只接管 DNS**：

- 不做 TLS 中间人，不装根证书；
- 不装驱动（Windows 不用 WinDivert，Android 不用 root）；
- 不代理流量，非 GitHub 域名原样转发给原来的 DNS。

---

## 目录

```
android/   Android 版（Kotlin + VpnService，只把 DNS 流量引入 TUN）
windows/   Windows 版（C# / .NET 8 + WinForms，只改网卡 DNS 指向 127.0.0.1）
```

各平台的使用方法、实现细节、已知限制见各自目录下的 `README.md` 与 `DESIGN.md`：

- [android/README.md](android/README.md) · [android/DESIGN.md](android/DESIGN.md)
- [windows/README.md](windows/README.md) · [windows/DESIGN.md](windows/DESIGN.md)

## 两个平台的共同点

| 环节 | 行为 |
| --- | --- |
| 域名识别 | `github.com`、`api.github.com`、`codeload.github.com`、`uploads.github.com`、`*.githubusercontent.com`、`*.githubassets.com`、`*.github.io` |
| 候选收集 | DoH 多源解析 + 内置种子 + `api.github.com/meta` 官方网段 |
| 选路 | 逐 IP 做 TCP 连接 → TLS 握手（SNI 用域名，证书链必须验通）→ 族级 HTTP 校验 → 按耗时排序 |
| 应答 | 只回 A 记录（最多 2 条，TTL 60s）；AAAA 查询回 NODATA，把客户端立刻逼到 IPv4 |
| 其它域名 | 原样转发给底层网络的真实 DNS，保证全机解析不被打断 |
| 预热 | 后台每 60 秒刷新 6 个热点域名，真实查询几乎总是命中缓存 |

## 两个平台的差异

| | Android | Windows |
| --- | --- | --- |
| 接管方式 | `VpnService`，只把 `10.111.111.1/32` 这一条 DNS 路由进 TUN | 把活动网卡 DNS 改成 `127.0.0.1`，本程序在 53 端口应答 |
| 权限 | 普通应用 + 一次 VPN 授权 | 管理员（改系统 DNS 必须提权） |
| 还原 | 断开 VPN 即结束 | 启动前快照（区分静态 / DHCP），停止、关窗、崩溃三条路径都会还原 |
| 额外风险 | 无新增信任根 | 同左 |

## 能力边界（两个平台都一样）

本方案解决的是**域名被污染 / 被解析到连不通的边缘节点**。

如果你连到的 IP **TCP 能通但带宽被限**，DNS 层面无能为力 —— 那需要反向代理 + 本地 TLS 终结，代价是让系统信任一张自签证书（等于把全机 TLS 流量交给程序解密），本项目刻意不做。
