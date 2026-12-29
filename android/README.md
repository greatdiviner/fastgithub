# GitHub 加速（Android）

参考 [FastGithub](https://github.com/dotnetcore/FastGithub) 的选路思路，为 Android 重写的 GitHub 访问加速器。

**一句话原理**：GitHub 的证书校验绑定的是**域名**而不是 IP，所以只要把这个域名解析到一个"能完成 TLS 握手的可用 IP"上，浏览器/客户端自然就连通了 —— 不需要中间人、不需要装 CA 证书、不需要 root。本应用因此**只接管 DNS**。

---

## 1. 它做什么

| 环节 | 行为 |
| --- | --- |
| 接管范围 | 只把 `10.111.111.1/32` 这一个 DNS 地址路由进 TUN，**其余所有流量完全不经 VPN** |
| 域名识别 | `github.com`、`api.github.com`、`codeload.github.com`、`uploads.github.com`、`*.githubusercontent.com`、`*.githubassets.com`、`*.github.io` 等，按"族"分组 |
| 选路 | DoH 多源解析 + 内置种子 + `/meta` 官方网段 → 逐 IP 做 TCP 连接 → TLS 握手 → 族级 HTTP 校验 → 按耗时排序 |
| 应答 | 只回 A 记录（最多 2 条，TTL 60s）；AAAA 查询回 NODATA，把客户端逼到 IPv4 |
| 其它域名 | 原样转发给底层网络的真实 DNS，保证全机解析不被打断 |
| 预热 | 后台每 60 秒刷新 6 个热点域名，真实查询几乎总是命中缓存 |

## 2. 与 FastGithub 桌面版的差异（重要）

FastGithub 在 Windows 上靠 **WinDivert + 反向代理 + TLS 中间人**工作：它劫持 DNS、改写连接目标、自己签证书解密流量再转发。这套做法在 Android 上不可行，也没有必要：

| | FastGithub 桌面版 | 本应用 |
| --- | --- | --- |
| 拦截手段 | WinDivert 驱动劫持 53/80/443/22/9418 | VpnService 只接管 53 |
| TLS | 中间人解密（需装 CA 证书） | **完全不碰**，证书链由客户端自己验 |
| 代理 | Kestrel + YARP 反向代理 | 无（流量直连） |
| 权限 | 管理员 | 普通应用 + 一次 VPN 授权 |
| 额外风险 | 自签 CA 被信任后全局可解密 | 无新增信任根 |

结论：**Android 版比桌面版更安全**，代价是只能优化"连不上/连得慢"的域名，无法优化"IP 可用但传输被限速"的场景（那种场景需要真正的中继，不在本应用范围）。

## 3. 构建

要求：**Android Studio Hedgehog (2023.1.1) 或更新** + **JDK 17**（AGP 8.2 强制要求）。

```bash
# 用 Android Studio 打开本目录，等 Gradle sync 完成后 Build > Build APK(s)
# 或命令行（需本机已装 Android SDK 34 与 JDK 17）：
./gradlew :app:assembleDebug
```

> 仓库里只带了 `gradle/wrapper/gradle-wrapper.properties`，没有 `gradle-wrapper.jar` 与 `gradlew` 脚本。
> 首次用 Android Studio 打开时它会自动补齐；若要用命令行，先执行一次 `gradle wrapper --gradle-version 8.2`。

产物：`app/build/outputs/apk/debug/app-debug.apk`。直接安装即可，无需 root、无需框架。

改过布局或主题后，请跑一次界面冒烟测试（它会真正启动 Activity、完成 measure/layout）：

```bash
./gradlew :app:testDebugUnitTest
```

它专门拦截两类"一点开就崩 / 一点开就废"的问题——详见 DESIGN.md 第 7 节第 8 条。
网络受限时可用 `-ProbolectricOfflineDir=<含 android-all jar 的目录>` 让 Robolectric 走离线模式。

## 4. 使用

1. 打开应用，打开「启用加速」开关，系统会弹一次 VPN 授权（这是 `VpnService` 的固有流程）。
2. 状态显示「已启用 · DNS 加速中」即生效。
3. 浏览器访问 `github.com`、`git clone`、`raw.githubusercontent.com` 下载都应明显变快或从"打不开"变为可用。
4. 「刷新 IP 池」= 清空缓存并重新测速；「查看日志」= 把运行日志复制到剪贴板，排查用。

## 5. 已知限制（必须先读）

- **私人 DNS（Private DNS / DoT）会让加速完全失效**。Android 9+ 若在系统设置里开了「私人 DNS」，DNS 查询走加密连接，绕过本应用的接管。应用启动时会检测并给出黄色提示，请到 *设置 → 网络和互联网 → 私人 DNS* 选择「关闭」。
- **只处理 IPv4 / UDP / 无 TCP DNS**。应答恒定小于 512 字节（最多 2 条 A + EDNS0），客户端不会因 TC 位重试 TCP。
- **只加速 A 记录**。加速域名的 AAAA 一律 NODATA；非 A/AAAA 查询（TXT、HTTPS RR 等）原样转发上游。
- **不覆盖移动网络下的运营商透明 DNS 劫持**：若运营商在 UDP 53 上做内容劫持且拒绝转发，非 GitHub 域名的解析会出现异常，此时请关闭加速开关。
- **不能绕过 IP 层封锁**。如果某个 IP 段整体不可达，本应用只能选出"当前网络下可用的那些 IP"，无可用 IP 时会退回 DoH 原始结果。
- **Google Play 政策**：以 VPN 形式工作的应用需要在商店声明；自行分发不受影响。
- 首次启动时若后台还没有预热结果，首次查询可能等 ~900ms 才拿到加速应答（超时则回退上游，不会卡死）。

## 6. 目录结构

```
app/src/main/java/com/fastgithub/android/
├── core/
│   ├── AppState.kt        全局状态 + 环形日志（UI 与服务共享）
│   └── Domains.kt         域名族定义、匹配规则、族级 HTTP 校验规则
├── dns/
│   ├── Accelerator.kt     候选收集 → 并发探测 → 排名 → 缓存 / 拉黑
│   ├── DnsCodec.kt        DNS 报文解析与构造（含 EDNS0）
│   └── DohClient.kt       DoH（RFC 8484）多源并发查询
├── probe/
│   ├── IpPool.kt          按族隔离的候选 IP 池 + 内置种子
│   ├── Prober.kt          TCP → TLS(SNI) → HTTP 三段式探测
│   └── GithubMeta.kt      同步 api.github.com/meta 官方网段并抽样
├── vpn/
│   ├── GithubVpnService.kt  VpnService：建 TUN、启动 DNS 服务器与预热循环
│   ├── TunDnsServer.kt      TUN 上的极简 UDP DNS 服务器（自算 IP/UDP 校验和）
│   ├── UpstreamDns.kt      非加速域名直通底层网络真实 DNS
│   └── Ip4.kt              IPv4 头/UDP 校验和工具
├── net/NetMonitor.kt      默认网络变化监听（切换后清空测速结论）
├── ui/MainActivity.kt     开关、状态、警告、日志
└── FgApp.kt               Application
```

架构细节、算法参数与安全边界见 [DESIGN.md](DESIGN.md)。
