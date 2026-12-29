# GitHub 加速（Windows 版）

一个**只接管 DNS** 的 GitHub 加速小工具：把 GitHub 相关域名解析到"当前网络里实际能完成 TLS 握手、且响应最快"的 IP 上，从而绕开 DNS 污染与劣质边缘节点。

它**不做** TLS 中间人、不装根证书、不装驱动、不代理你的流量。

---

## 系统要求

- Windows 10 / 11，64 位
- 需要管理员权限（改系统 DNS 必须提权），启动时会弹 UAC
- 运行时占用一个本地端口：`127.0.0.1:53`（仅回环，不对外开放）

## 快速开始

1. 双击 `FastGithubWin.exe`。
   - 首次运行 Windows 会拦一下：点 **更多信息 → 仍要运行**。
   - exe 未做代码签名，这是因为本项目没有签名证书，不影响功能。
2. 在弹出 UAC 时点 **是**。
3. 点 **启用加速**。状态变成绿色"运行中（已接管 N 张网卡的 DNS）"即生效。
4. 打开浏览器访问 `https://github.com` 验证。若仍有旧解析缓存，点一下 **刷新 IP 池**，或手动执行 `ipconfig /flushdns`。

停止：点 **停止加速**，或直接关窗口——退出前会自动把 DNS 还原。

## 界面上的几个按钮

| 按钮 | 作用 |
| --- | --- |
| 启用加速 / 停止加速 | 启动或停止接管；停止时按启动前快照精确还原 DNS |
| 刷新 IP 池 | 重新拉取 GitHub 官方网段、重新测速并清空选路缓存 |
| 日志文件 | 打开 `%LOCALAPPDATA%\FastGithubWin\app.log` |
| 复制日志 | 把当前日志复制到剪贴板（反馈问题用） |

## 它到底做了什么

```
浏览器 → 系统 DNS(127.0.0.1:53，本程序) → 判定域名
                                    ├─ GitHub 族：DoH 拿候选 + 内置 IP 池 → TCP/TLS/HTTP 三段实测 → 按 RTT 排序 → 回最优 2 个 A
                                    └─ 其它域名：原样转发给原来的 DNS 服务器（一个字都不改）
```

关键点：**TLS 证书校验绑定的是域名而不是 IP**，所以客户端连到"能握手成功的最优 IP"时证书依然合法，也就无需中间人解密。

## 必须注意的几件事

1. **Windows 11 的「加密 DNS（DoH）」要关掉**。如果系统里配置了指定的加密 DNS 服务器，部分解析会绕过本程序。
   路径：设置 → 网络和 Internet → 以太网/Wi-Fi → 硬件属性（或 DNS 服务器分配）→ 加密 DNS 选择"关"。
2. **不要同时开两个实例**（程序已做单实例限制）——两个进程抢着改 DNS 会互相踩。
3. **53 端口被占用时无法启动**。最常见的是 Windows 的「Internet 连接共享 (ICS)」，它在 `services.msc` 里，停掉即可；错误提示会直接告诉你原因。
4. **公司/校园网如果被组策略锁定 DNS**，本程序改不动，日志里会写明"被组策略锁定"。

## 断网风险与兜底（重要）

加速期间你的网卡 DNS 指向 `127.0.0.1`，也就是说：**本程序一旦被强杀，DNS 就没人应答了**。为此做了三层兜底：

1. 改动前先把原配置写入 `%ProgramData%\FastGithubWin\state.json`，正常停止时删除；
2. 下次启动如果发现这个文件还在，先自动还原再干活；
3. 程序内任何未处理异常都会先尝试还原，再弹错误框。

如果哪天真的残留了、又不想再开程序：手动把网卡 DNS 改回「自动获得 DNS 服务器地址」，或删掉 `state.json` 后重启一次网速正常即可。

## 常见问题

**改完 GitHub 还是慢？**
本方案解决的是"域名被污染 / 解析到劣质边缘节点"。如果你连到的 IP **TCP 能通、但带宽被限流**，DNS 层面无能为力（那要做反向代理 + 本地 TLS 终结，代价是要信任一张自签证书，本项目刻意不做）。

**能用来看 GitHub 网页、clone、下载 Release 吗？**
能。`github.com`、`api.github.com`、`codeload.github.com`、`raw.githubusercontent.com`、`objects.githubusercontent.com`、`github.githubassets.com`、`*.github.io` 都在接管范围内。

**会拖慢其它网站吗？**
不会。非 GitHub 域名是**原样转发**给原来的 DNS 服务器，不做任何加工。唯一代价是多了一跳本地转发（约 1ms）。

## 卸载

没有安装器，删掉 exe 即可。可选清理：

- `%ProgramData%\FastGithubWin\`（DNS 快照）
- `%LOCALAPPDATA%\FastGithubWin\`（日志）

## 从源码构建

```bash
./build.sh          # 需要 .NET 8 SDK；在 Linux/macOS 上也能交叉编译
# 产物：publish/FastGithubWin.exe
```

`build.sh` 会先用 `tools/make_icon.py` 生成 `app.ico`（图标是二进制文件，不入库；需要 `pip install pillow`，没装也不影响编译，只是 exe 没有自定义图标）。

自测（不需要 Windows，可在 Linux 上跑真实网络验证）：

```bash
dotnet run -c Release --project tools/FastGithub.SelfTest
```
