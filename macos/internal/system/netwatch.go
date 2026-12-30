package system

import (
	"crypto/md5"
	"encoding/hex"
	"os/exec"
	"strings"
	"time"
)

// NetWatcher 检测"网络路径变了"（换 WiFi、插拔网线、连上 VPN、切换蜂窝）。
//
// macOS 上没有 /proc/net/route，但 `scutil --nwi` 是系统维护的"网络信息"
// 快照：包含当前主接口名、接口 IP、IPv4/IPv6 是否可达、DNS 配置代次。
// 它天然把"换网"体现为接口名或地址变化，比 `route -n get default` 更全：
// 后者在"接口名不变但地址/上游变了"（比如切到另一个 WiFi 热点同 SSID 不同 AP）
// 时指纹完全不变，会漏掉真实的换网事件。
//
// 代价：每次要 fork 一次 scutil（~5ms）。默认 10 秒一次，可忽略。
type NetWatcher struct {
	last  string
	poll  time.Duration
	OnNet func()
}

func NewNetWatcher(poll time.Duration, onNet func()) *NetWatcher {
	if poll <= 0 {
		poll = 10 * time.Second
	}
	return &NetWatcher{poll: poll, OnNet: onNet, last: routeFingerprint()}
}

func (w *NetWatcher) Run(stop <-chan struct{}) {
	t := time.NewTicker(w.poll)
	defer t.Stop()
	for {
		select {
		case <-stop:
			return
		case <-t.C:
			fp := routeFingerprint()
			if fp != w.last {
				w.last = fp
				if w.OnNet != nil {
					w.OnNet()
				}
			}
		}
	}
}

// routeFingerprint 取网络信息里"决定路径"的字段做指纹，刻意丢掉易变字段
// （scutil --nwi 里带时间戳/计数器，直接整段哈希会每分钟误报一次换网）。
func routeFingerprint() string {
	out, err := exec.Command("scutil", "--nwi").Output()
	if err != nil {
		return ""
	}
	var keep []string
	for _, line := range strings.Split(string(out), "\n") {
		l := strings.TrimSpace(line)
		if l == "" {
			continue
		}
		switch {
		case strings.HasPrefix(l, "Network interfaces:"),
			strings.HasPrefix(l, "Network information"),
			strings.HasPrefix(l, "Reachability Flags"):
			keep = append(keep, strings.Join(strings.Fields(l), " "))
		}
	}
	if len(keep) == 0 {
		// 兜底：退化到默认路由的网关+接口，仍然能捕捉"换网"这个主要事件。
		if b, err := exec.Command("route", "-n", "get", "-inet", "default").Output(); err == nil {
			for _, line := range strings.Split(string(b), "\n") {
				l := strings.TrimSpace(line)
				if strings.HasPrefix(l, "gateway:") || strings.HasPrefix(l, "interface:") {
					keep = append(keep, strings.Join(strings.Fields(l), " "))
				}
			}
		}
	}
	sum := md5.Sum([]byte(strings.Join(keep, "|")))
	return hex.EncodeToString(sum[:8])
}
