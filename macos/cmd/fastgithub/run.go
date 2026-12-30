package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/greatdiviner/fastgithub/macos/internal/core"
	"github.com/greatdiviner/fastgithub/macos/internal/server"
	"github.com/greatdiviner/fastgithub/macos/internal/system"
	"github.com/greatdiviner/fastgithub/macos/internal/webui"
)

type runOptions struct {
	listen      string
	noResolv    bool
	verbose     bool
	logFile     string
	doh         []string
	resolverDir string
	web         string
}

const (
	pidPath       = "/var/run/fastgithub.pid"
	defaultListen = "127.0.0.1:53"
	answerTTL     = 60 // DNS 应答 TTL（秒），与内部缓存对齐
	dnsBudget     = 900 * time.Millisecond
	// 一次应答给几条 A 记录：6 条，全部按 /24 分组轮转错开（1.0.13）。
	// 客户端（浏览器）对同族多条地址可以自行重试，多给 2 条备胎是零流量的成功率。
	maxAnswers   = 6
	// AAAA 只回 2 条：Happy Eyeballs 先用排头那条，第二条留作一次重试。
	v6Answers = 2
	upstreamWait = 2 * time.Second
)

// runForeground 是前台主循环。launchd 与手工 `sudo fastgithub run` 都走这里。
func runForeground(o runOptions) int {
	var st system.Resolver
	if o.resolverDir != "" {
		st.Dir = o.resolverDir
		st.StatePath = filepath.Join(filepath.Dir(o.resolverDir), "fastgithub-dns-state.json")
	} else {
		r := system.DefaultResolver()
		st = *r
	}
	host, _, err := net.SplitHostPort(o.listen)
	if err != nil {
		fmt.Fprintf(os.Stderr, "监听地址不合法 %q：%v\n", o.listen, err)
		return 2
	}
	st.ListenIP = host

	// 日志：同时进 stderr 与文件（文件是为了 `fastgithub logs` 好用）
	var writers []io.Writer
	writers = append(writers, os.Stderr)
	if o.logFile != "" {
		if err := os.MkdirAll(filepath.Dir(o.logFile), 0o755); err == nil {
			if f, err := os.OpenFile(o.logFile, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644); err == nil {
				writers = append(writers, f)
				defer f.Close()
			}
		}
	}
	log := core.NewLogger(500, o.verbose, io.MultiWriter(writers...))
	core.ProfileLog = func(msg string) { log.Infof("%s", msg) }

	// 探测流量统计：落盘到与 DNS 状态同一目录，进程重启（launchd 崩溃重启、升级）接着累加
	core.Traffic.Load(filepath.Join(filepath.Dir(st.StatePath), "probe-traffic.json"))
	core.Health.Load(filepath.Join(filepath.Dir(st.StatePath), "health.json"))
	core.NetWatcher.Refresh(true)
	log.Infof("探测流量统计：%s（当前 %s）", core.Traffic.Summary(), core.Traffic.NetworkName())

	banner(log, o)

	// ---- 1. 先自愈：上次若异常退出，/etc/resolver 里还留着我们写的文件，
	//         必须先清掉，再读真实上游——否则会把被我们污染的解析路径当成上游。
	if st.Pending() {
		log.Warnf("检测到上次异常退出（残留状态文件），先还原系统 DNS")
		if err := st.Restore(); err != nil {
			log.Warnf("还原失败：%v", err)
		}
	}

	upstreamServers := st.UpstreamCandidates()
	if len(upstreamServers) == 0 {
		upstreamServers = []string{"223.5.5.5:53", "119.29.29.29:53"}
		log.Warnf("未能从 scutil --dns 读到 nameserver，使用公共 DNS 作为上游")
	}

	bypass := core.NewBypass(upstreamServers)
	pool := core.NewIpPool()
	accel := core.NewAccelerator(log, bypass, pool)
	// 上次坐实的可用池落盘：启动即秒开、省掉一轮冷启动探测（换网/退出会自动清）
	accel.SetPoolCachePath(filepath.Join(filepath.Dir(st.StatePath), "pool-cache.json"))
	if len(o.doh) > 0 {
		accel.Doh().SetEndpoints(o.doh)
	}
	upstream := server.NewUpstream(upstreamServers)

	// ---- 2. 起 DNS 服务器（先起，再改系统配置：宁可"监听了但没接管"，
	//         也不要"接管了但没人应答"——后者会让 GitHub 系域名直接解析失败）
	srv, err := server.New(o.listen, makeHandler(log, accel, upstream), log)
	if err != nil {
		log.Warnf("无法监听 %s：%v", o.listen, err)
		log.Warnf("53 端口可能已被占用（dnsmasq / AdGuardHome / 其它 DNS 工具）。")
		log.Warnf("可用 --listen 127.0.0.1:5353 换端口，或在 --no-resolv 模式下自行配置转发。")
		return 3
	}
	srv.Start()
	log.Infof("DNS 服务器已监听 %s", srv.Addr())

	// ---- 3. 写 /etc/resolver/<domain>
	installed := false
	if !o.noResolv {
		if err := st.Install(); err != nil {
			log.Warnf("写入 %s 失败：%v", st.Dir, err)
			log.Warnf("需要 root 权限；或使用 --no-resolv 并自行把上游指向 %s", o.listen)
		} else {
			installed = true
			log.Infof("已接管 GitHub 系域名（/etc/resolver，指向 %s）", o.listen)
		}
	} else {
		log.Infof("--no-resolv：未写 /etc/resolver，请自行把上游指向 %s", o.listen)
	}

	// ---- 4. 本地面板（可选）
	if o.web != "" {
		ui := webui.New(log, accel, func() webui.Status {
			return webui.Status{
				Running:   true,
				Listen:    o.listen,
				Upstream:  upstreamServers,
				CacheSize: accel.CacheSize(),
				Total:     log.Total(),
				Version:   version,
				Traffic:   core.Traffic.Overview(),
				Health:    healthWithV6(accel),
			}
		})
		if err := ui.Start(o.web); err != nil {
			log.Warnf("无法启动面板 %s：%v（可用 --web 换端口，或 --web=\"\" 关闭）", o.web, err)
		} else {
			log.Infof("面板已启动：http://%s", o.web)
			defer ui.Stop()
		}
	}

	writePid()
	defer removePid()

	// ---- 4. 预热 + 周期性刷新
	stopCh := make(chan struct{})
	go warmLoop(log, accel, stopCh)

	// ---- 5. 网络变化监听
	watcher := system.NewNetWatcher(10*time.Second, func() {
		log.Infof("检测到网络变化，作废旧选路")
		accel.OnNetworkChanged()
		core.ResetV6Channel() // 新网络可能有 v6 出口，熔断必须一并作废
		// 有人正在用才立刻重测；空闲时换网只作废、不烧流量，等下一个请求再叫醒。
		if accel.Idle() < core.ActiveWindow() {
			go accel.RefreshWarm()
		}
		// 换网后上游 DNS 也可能变（比如从一个 WiFi 换到另一个）。优先用接管前快照。
		if servers := st.UpstreamCandidates(); len(servers) > 0 {
			bypass.SetServers(servers)
			log.Infof("上游 DNS 更新为 %s", strings.Join(servers, ","))
		}
	})
	go watcher.Run(stopCh)

	// ---- 6. 等信号，退出前必须清理 /etc/resolver
	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM, syscall.SIGHUP)
	for {
		sig := <-sigCh
		if sig == syscall.SIGHUP {
			log.Infof("收到 SIGHUP：重新测速")
			accel.NoteDemand()
			go func() {
				accel.OnNetworkChanged()
				core.ResetV6Channel()
				accel.RefreshWarm()
			}()
			continue
		}
		log.Infof("收到 %v，正在退出", sig)
		break
	}

	close(stopCh)
	srv.Stop()
	if installed {
		if err := st.Restore(); err != nil {
			log.Warnf("清理 %s 失败：%v", st.Dir, err)
			log.Warnf("请手工执行 `sudo fastgithub restore`")
		} else {
			log.Infof("已清理 %s", st.Dir)
		}
	}
	log.Infof("已停止")
	return 0
}

func banner(log *core.Logger, o runOptions) {
	log.Infof("FastGithub for macOS 启动")
	log.Infof("模式：只接管 DNS（不改 TLS、不做代理、不转发用户流量）")
	log.Infof("监听 %s，%s", o.listen, ternary(o.noResolv, "不接管域名", "将接管 GitHub 系域名"))
}

func ternary(c bool, a, b string) string {
	if c {
		return a
	}
	return b
}

// makeHandler 是查询分发网关。
//
//	非加速域名 / 非 A·AAAA 查询 → 原样转发上游
//	加速域名的 AAAA          → NODATA（把客户端逼到 IPv4）
//	加速域名的 A              → 选路结果（最多 6 条，全部按 /24 分组轮转错开）
// alpnSuppressed 记录本进程抑制了多少次 SVCB/HTTPS 查询；同一个值只打第一条日志，
// 因为抑制是常态（每个域名每次解析都会问一次），逐条输出只会把日志刷满。
var alpnSuppressed struct {
	once sync.Once
	n    atomic.Uint64
}

func noteAlpnSuppressed(log *core.Logger, host string) {
	alpnSuppressed.n.Add(1)
	alpnSuppressed.once.Do(func() {
		log.Infof("SVCB/HTTPS 记录本地抑制（NODATA）%s；避免伪造 ALPN 触发 ERR_DNS_NO_MATCHING_SUPPORTED_ALPN", host)
	})
}

func makeHandler(log *core.Logger, accel *core.Accelerator, upstream *server.Upstream) server.Handler {
	return func(query []byte) []byte {
		q, err := core.ParseQuery(query)
		if err != nil {
			log.Debugf("无法解析的查询（%d 字节）：%v", len(query), err)
			return nil
		}
		host := strings.ToLower(q.Name)
		fam := core.FamilyOf(host)

		isA := q.QType == core.TypeA
		isAAAA := q.QType == core.TypeAAAA
		isAlpnMeta := q.QType == core.TypeHTTPS || q.QType == core.TypeSVCB

		// 加速域名的 SVCB/HTTPS 记录：本地回 NODATA，绝不转发。
		// 这两条记录里装的是 ALPN、ipv4hint、ECH——三样都和我们"DNS 层选 IP、不碰 TLS"的前提冲突：
		//   * 明文 53 上被注入的应答常常是"一条 A 记录塞进 HTTPS 查询"，浏览器按 SVCB 解析后
		//     ALPN 变成垃圾，整条解析以 ERR_DNS_NO_MATCHING_SUPPORTED_ALPN 失败（A 可用也打不开）；
		//   * 就算拿到真记录，ipv4hint 会把客户端拽回真实（可能被封的）地址，ECH 在链路上也过不去。
		// 回 NODATA 等于告诉客户端"这个域名没有 HTTPS 记录"，它会老老实实用我们给的 A/AAAA。
		if fam != "" && isAlpnMeta {
			noteAlpnSuppressed(log, host)
			return core.BuildEmpty(q, 0)
		}
		if fam == "" || (!isA && !isAAAA) {
			resp, err := upstream.Forward(query, upstreamWait)
			if err != nil {
				log.Debugf("上游转发失败 %s：%v", host, err)
				return core.BuildEmpty(q, core.RCodeSERVFAIL)
			}
			return resp
		}
		// 上层真的在问 GitHub：这就是预热该不该跑的判据（A 与 AAAA 都算）
		accel.NoteDemand()

		if isAAAA {
			// Happy Eyeballs 的服务端一侧：客户端拿到 A 与 AAAA 会自己并行竞速，
			// 我们只需保证给出的每条 AAAA 都是实测坐实过的。
			// 拿不到（无 v6 出口 / 熔断中 / 该域名无 AAAA）就回 NODATA —— 这正是
			// RFC 8305 期望的"这个族不可用"，客户端会立刻退回 A，不会卡住。
			// 注意 v6 通道是**按需**探测的，不进预热循环：没有 v6 客户端的网络这块流量为 0。
			v6ips := accel.ResolveAAAAWithin(host, accel.BudgetFor(dnsBudget))
			if len(v6ips) > v6Answers {
				v6ips = v6ips[:v6Answers]
			}
			if len(v6ips) == 0 {
				return core.BuildResponse(q, nil, answerTTL, 0)
			}
			log.Infof("AAAA %s → %s", host, joinIPs(v6ips))
			return core.BuildResponse(q, v6ips, answerTTL, 0)
		}

		ips := accel.ResolveWithin(host, accel.BudgetFor(dnsBudget))
		if len(ips) == 0 {
			log.Warnf("%s 暂无可用 IP，回退上游", host)
			resp, err := upstream.Forward(query, upstreamWait)
			if err != nil {
				return core.BuildEmpty(q, core.RCodeSERVFAIL)
			}
			return resp
		}
		if len(ips) > maxAnswers {
			ips = ips[:maxAnswers]
		}
		return core.BuildResponse(q, ips, answerTTL, 0)
	}
}

// healthWithV6 在连通率账本上补三个 IPv6 通道字段，面板和日志都能一眼看出
// "v6 在不在用、还是被熔断了"。v6 是可选通道，不参与首选可用率计算。
func healthWithV6(accel *core.Accelerator) map[string]any {
	h := core.Health.Overview()
	enabled, fuseFor, lastOK := accel.V6Status()
	h["ipv6Enabled"] = enabled
	if !enabled {
		h["ipv6FusedForSec"] = int(fuseFor.Seconds())
	}
	if !lastOK.IsZero() {
		h["ipv6LastOK"] = lastOK.Format("15:04:05")
	}
	return h
}

func joinIPs(ips []net.IP) string {
	parts := make([]string, 0, len(ips))
	for _, ip := range ips {
		parts = append(parts, ip.String())
	}
	return strings.Join(parts, "/")
}

func warmLoop(log *core.Logger, accel *core.Accelerator, stop <-chan struct{}) {
	// 启动时先同步一次官方网段（force），再预热热点域名
	var nextWarmAt time.Time
	var lastPace = ""
	// 1 秒粒度检查：空闲退避时几乎空转（一次时钟比较），
	// 但任何真实请求都能在 1 秒内把预热叫醒。
	t := time.NewTicker(time.Second)
	defer t.Stop()
	for {
		select {
		case <-stop:
			return
		case now := <-t.C:
			idle := accel.Idle()
			throttled := accel.Throttled()
			interval := core.WarmInterval(idle, throttled)
			// 只用"节奏状态"当键：抖动每次都不一样，拿间隔当键会每轮都打日志
			pace := "normal"
			if throttled {
				pace = "throttled"
			}
			if pace != lastPace {
				lastPace = pace
				if idle < core.ActiveWindow() && throttled {
					log.Infof("预热节奏：%s一轮（被限流，压力降到最低，%s档）", core.WarmIntervalText(interval), core.ProfileLabel(core.CurrentProfile()))
				} else if idle < core.ActiveWindow() {
					log.Infof("预热节奏：%s一轮（检测到 GitHub 请求，%s档）", core.WarmIntervalText(interval), core.ProfileLabel(core.CurrentProfile()))
				} else {
					log.Infof("空闲 %d 分钟，预热间隔放宽到 %s", int(idle.Minutes()), core.WarmIntervalText(interval))
				}
			}
			// 过期补刷优先：只刷刚过期的那几个域名，比跑一整套预热域名省得多
			if stale := accel.ConsumeStaleHosts(); len(stale) > 0 {
				accel.RefreshHosts(stale)
			}
			if accel.ConsumeWarmRequest() || !now.Before(nextWarmAt) {
				accel.RefreshWarm()
				nextWarmAt = time.Now().Add(interval)
			}
		}
	}
}

func writePid() {
	// macOS 没有 /run，pid 落在 /var/run（pidPath 的目录就是它）
	if err := os.MkdirAll(filepath.Dir(pidPath), 0o755); err == nil {
		_ = os.WriteFile(pidPath, []byte(fmt.Sprintf("%d\n", os.Getpid())), 0o644)
	}
}

func removePid() { _ = os.Remove(pidPath) }

// 用于 status 子命令
func pidRunning() (int, bool) {
	b, err := os.ReadFile(pidPath)
	if err != nil {
		return 0, false
	}
	var pid int
	if _, err := fmt.Sscanf(string(b), "%d", &pid); err != nil {
		return 0, false
	}
	p, err := os.FindProcess(pid)
	if err != nil {
		return 0, false
	}
	// 信号 0：只探测进程是否存在
	if err := p.Signal(syscall.Signal(0)); err != nil {
		return 0, false
	}
	return pid, true
}

// dialSelf 用于 run 启动后自检"本机 DNS 是否真的能应答"。
func dialSelf(addr string) error {
	c, err := net.DialTimeout("udp", addr, time.Second)
	if err != nil {
		return err
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(2 * time.Second))
	_, err = c.Write(core.BuildQuery("github.com", core.TypeA, 1232))
	if err != nil {
		return err
	}
	buf := make([]byte, 512)
	n, err := c.Read(buf)
	if err != nil {
		return err
	}
	if n < 12 {
		return fmt.Errorf("short response")
	}
	return nil
}

var _ = context.Background
