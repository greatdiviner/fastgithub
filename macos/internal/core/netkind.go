package core

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// NetKindDetector 判定"接下来的探测流量该记进哪个桶"，结果写进 Traffic。
//
// Linux 上没有 Windows 那样的"连接费用"查询接口，也没有 Android 的 ConnectivityManager，
// 所以用内核暴露的事实近似：/sys/class/net/<if>/uevent 里 DEVTYPE=wwan，或接口名以 wwan/rmnet 开头。
// 手机热点、USB 共享、WiFi 在 Linux 眼里都是普通以太网/WiFi，会被记进 WiFi 桶——口径的上限，文档已写明。
type NetKindDetector struct {
	mu          sync.Mutex
	lastCheckAt time.Time
	root        string // /sys/class/net，测试可替换
	interval    time.Duration
	// lastDecision 是上一次决定（网络标签|自动判档|是否强制省流量）。只在变化时打日志：
	// 面板每个刷新周期都会调 Refresh()，不去重就会每隔几秒刷一行"保持省流量档"。
	lastDecision string
}

// NetWatcher 是进程内全局探测器（与 Traffic、Accelerator 一样，单进程单实例）。
var NetWatcher = NewNetKindDetector()

// NewNetKindDetector 用默认 sysfs 路径与 5 秒节流创建一个探测器。
func NewNetKindDetector() *NetKindDetector {
	return &NetKindDetector{root: "/sys/class/net", interval: 5 * time.Second}
}

// Refresh 刷新 Traffic 的网络类别。面板会频繁调用，所以内部节流，force 用于网络变化时立即重判。
func (d *NetKindDetector) Refresh(force bool) {
	d.mu.Lock()
	if !force && time.Since(d.lastCheckAt) < d.interval {
		d.mu.Unlock()
		return
	}
	d.lastCheckAt = time.Now()
	root := d.root
	d.mu.Unlock()

	mobile, wired := classifyInterfaces(root)
	kind := NetWifi
	label := "WiFi/有线"
	if mobile && !wired {
		kind = NetMobile
		label = "移动数据"
	}
	Traffic.SetNetwork(kind, label)

	// 同一套判据同时决定"探测档位"：蜂窝走省流量档。
	// 流量记账仍然只分 移动数据 / WiFi 两桶，档位是另一回事。
	profile := ProfileStandard
	if kind == NetMobile {
		profile = ProfileLean
	}
	switched := SetProfile(profile)
	// 不把 ForceLean 编进判定键：开关本身已经各打一条日志，这里只管"网络种类/判档"变化。
	decision := fmt.Sprintf("%s|%s", label, profile)
	d.mu.Lock()
	changed := decision != d.lastDecision
	d.lastDecision = decision
	d.mu.Unlock()
	if !changed {
		return
	}
	if switched {
		where := "不限量"
		if profile == ProfileLean {
			where = "计费"
		}
		ProfileLog(fmt.Sprintf("网络变为%s（%s），探测切到%s档", where, label, ProfileLabel(profile)))
	} else if ForceLean() && profile == ProfileStandard {
		// 用户钉了"强制省流量"：判成不限量也不切回去，但要让他知道为什么没切（每个网络状态只说一次）
		ProfileLog(fmt.Sprintf("网络变为不限量（%s），但已强制省流量档，保持省流量档", label))
	}
}

// classifyInterfaces 扫一遍网卡，返回"有没有蜂窝"和"有没有 WiFi/有线"。
// 只认 up 状态且不是 lo/tun 的接口：否则虚拟网卡会把结论带偏。
func classifyInterfaces(root string) (mobile, wired bool) {
	ents, err := os.ReadDir(root)
	if err != nil {
		return false, false
	}
	for _, e := range ents {
		name := e.Name()
		if name == "lo" {
			continue
		}
		if !interfaceUp(filepath.Join(root, name)) {
			continue
		}
		switch {
		case isCellular(name, root):
			mobile = true
		case isWireless(name, root):
			wired = true
		default:
			// 名字看不出无线特征的物理口按有线处理；tun/tap/veth 之类虚拟口跳过
			if isVirtual(name, root) {
				continue
			}
			wired = true
		}
	}
	return mobile, wired
}

func interfaceUp(dir string) bool {
	// /sys/class/net/<if>/operstate: up / down / unknown。unknown 常见于虚拟口，按 up 处理会让
	// 一堆没流量的接口参与判定，所以只认 up。
	data, err := os.ReadFile(filepath.Join(dir, "operstate"))
	if err != nil {
		return false
	}
	return strings.TrimSpace(string(data)) == "up"
}

func isCellular(name, root string) bool {
	if strings.HasPrefix(name, "wwan") || strings.HasPrefix(name, "rmnet") || strings.HasPrefix(name, "cdc-wdm") {
		return true
	}
	data, err := os.ReadFile(filepath.Join(root, name, "uevent"))
	if err != nil {
		return false
	}
	return strings.Contains(string(data), "DEVTYPE=wwan")
}

func isWireless(name, root string) bool {
	// 有 wireless 子目录就是 WiFi 网卡
	if _, err := os.Stat(filepath.Join(root, name, "wireless")); err == nil {
		return true
	}
	data, err := os.ReadFile(filepath.Join(root, name, "uevent"))
	if err != nil {
		return false
	}
	s := string(data)
	return strings.Contains(s, "DEVTYPE=wlan") || strings.Contains(s, "DEVTYPE=wifi")
}

func isVirtual(name, root string) bool {
	lower := strings.ToLower(name)
	for _, p := range []string{"tun", "tap", "veth", "docker", "br-", "virbr", "wg", "zt", "tailscale", "vmnet"} {
		if strings.HasPrefix(lower, p) {
			return true
		}
	}
	return false
}
