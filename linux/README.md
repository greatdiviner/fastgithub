# GitHub 加速（Linux）

参考 [FastGithub](https://github.com/dotnetcore/FastGithub) 的选路思路，为 Linux 重写的 GitHub 访问加速器。**单文件静态二进制，零依赖**。

**做法**：把系统 DNS 指向本机 53 端口上的本程序；本程序只回答 GitHub 系域名，并把这些域名解析到"当前网络下真能完成 TLS 握手的 IP"上，其它域名原样转发给真实上游。

---

## 1. 三端差异（先看这张表）

| | Windows 版 | Android 版 | **Linux 版（本目录）** |
| --- | --- | --- | --- |
| 接管手段 | WinDivert 驱动 + 改网卡 DNS | VpnService 建 TUN，只路由一个 /32 | 改 `/etc/resolv.conf` 指向本机 53 |
| 需要 root/管理员 | 是 | 否（一次 VPN 授权） | 是 |
| 是否碰 TLS | 否 | 否 | 否 |
| 日志界面 | WinForms TextBox | Compose/View + TextView | 本地网页面板（127.0.0.1） |
| 常驻形态 | 托盘程序 | 前台服务 | **systemd 服务** |

三端共用同一套选路参数（候选上限 24、并发 12、缓存 60s、拉黑 15min、DNS 预算 900ms），改动其中一端时必须同步另外两端的文档。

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

## 3. 使用

| 命令 | 作用 |
| --- | --- |
| `sudo fastgithub run` | 前台运行并接管 DNS |
| `sudo fastgithub install` / `uninstall` | 安装 / 卸载 systemd 服务（卸载会还原 DNS） |
| `sudo fastgithub restore` | **急救**：只还原 `/etc/resolv.conf` |
| `fastgithub status` | 运行状态、DNS 接管状态、上游 DNS |
| `fastgithub logs -f` | 跟随日志（等价 `tail -f`，Ctrl+C 停止跟随） |
| `fastgithub selftest` | 离线自检（不联网、不改系统配置） |

**面板**：`run` 之后打开 <http://127.0.0.1:8787> —— 状态、缓存域名数、实时日志、重新测速、复制日志。
远程机器用 `ssh -L 8787:127.0.0.1:8787 user@host` 转发即可。不想要面板加 `--web=""`。

## 4. 日志量大时的表现

日志区域不会因为日志变多而变卡，三端规则一致：

- **默认粘底**：新日志到达时自动滚到最新一行；
- **手动滚动即暂停跟随**：只要下方还有内容就停在原处（面板顶部会出现"已暂停跟随"的黄色提示，点一下回到最新）；
- **滚回底部自动恢复跟随**；
- **向上滚到顶自动懒加载**：每次补 200 行更早的日志，插入后补偿滚动位置，视口不跳动；
- **渲染窗口有界**：面板 DOM 最多 3000 行，Windows 版视图最多 8000 行、全量 2 万行；更早的行没有渲染过，不占控件资源。

日志文件始终是全量的（`/var/log/fastgithub.log`），`fastgithub logs` 与"复制日志"不受窗口限制。

## 5. 已知限制（必须先读）

- **会改 `/etc/resolv.conf`**。程序备份原文件（含符号链接目标）到 `/var/lib/fastgithub/dns-state.json`，退出时还原；进程被 `kill -9` 也会在下次启动时自愈。仍建议装成 systemd 服务，不要 `nohup` 裸跑。
- **systemd-resolved 用户**：接管期间 `/etc/resolv.conf` 不再是符号链接，`resolvectl` 的 per-link 设置不再生效。停止后会自动恢复链接。若你在意这点，用 `--no-resolv` 并把上游手动指向本程序。
- **53 端口占用**：dnsmasq / AdGuardHome / 其它占用 `127.0.0.1:53` 的程序会让启动失败（会明确报错）。换端口 `--listen 127.0.0.1:5353` 或先停掉占用者。
- **只加速 A 记录**：加速域名的 AAAA 一律 NODATA；非 A/AAAA 查询原样转发。
- **不能绕过 IP 层封锁**：只能选出"当前网络下可用的 IP"，全不可用时退回 DoH 原始结果。
- **容器里** `/etc/resolv.conf` 常是 bind mount，写入时无法 rename（已做原地覆盖兜底），但重启容器后配置会丢——容器场景请用 `--no-resolv`，把上游指向本程序。
- **不做 TLS 中间人、不做代理、不转发用户流量**。只改"域名 → IP"这一步，代价是无法优化"IP 可达但被限速"的场景。

## 6. 目录结构

```
cmd/fastgithub/      入口：run / install / uninstall / restore / status / logs / selftest
internal/core/       域名族、DNS 编解码、候选池、DoH、探测、/meta 同步、选路中枢、日志
internal/server/     本机 UDP DNS 服务器、上游转发
internal/system/     resolv.conf 接管与还原、路由变化监听、systemd unit
internal/webui/      本地面板（内嵌 HTML，无外部依赖）
internal/selftest/   离线自检
```

算法参数、安全边界与硬约束见 [DESIGN.md](DESIGN.md)。
