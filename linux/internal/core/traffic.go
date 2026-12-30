package core

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"time"
)

// NetKind 是探测流量归属的网络类别。桌面端没有蜂窝概念，判不出来的一律算 WiFi。
type NetKind int32

const (
	NetWifi NetKind = iota
	NetMobile
)

func (k NetKind) String() string {
	if k == NetMobile {
		return "mobile"
	}
	return "wifi"
}

// TrafficMeter 把探测真正收发的字节按"当时走的哪条网络"分两桶记（移动数据 / WiFi）。
//
// 为什么分桶：用户真正想知道的是两件事——"又偷吃了我多少手机流量"，以及"加起来一共花了多少"。
// 只统计移动数据会丢掉后一问，只统计总量又答不出前一问，所以分开记、再给合计。
//
// 计什么：TLS 握手（实测约 2KB/次）、TLS 上的 HTTP 请求与响应（状态行 / 响应头 / 1KB 指纹或 32KB 测速体）、
// DoH 查询与应答、/meta 同步的响应体。
// 不计什么：DNS 应答给系统客户端、非 GitHub 域名的上游转发（那是用户自己的上网流量，不是探测开销）。
// 1.0.13 起把过去漏计的 TLS 握手补上了（原来少算约 20%，用户会误以为"探测变便宜了"）；
// 现在只剩 TCP/IP 头没算，链路真实值比这里大 2–3%。
type TrafficMeter struct {
	mobile atomic.Int64
	wifi   atomic.Int64
	since  atomic.Int64 // Unix 毫秒，0 表示还没开始计过
	kind   atomic.Int32

	label atomic.Value // string

	mu         sync.Mutex // 只保护落盘节流，不参与计数
	path       string
	lastSaved  int64
	lastSaveAt time.Time
}

// 计数是高频路径（12 路并发探测），所以用 atomic 而不是把 mutex 放到每一笔账上。

const (
	// 落盘节流：累计每涨这么多字节、或每这么久，才写一次盘。
	trafficSaveBytes      = 256 * 1024
	trafficSaveInterval   = 30 * time.Second
	trafficDefaultPathFmt = "%s/probe-traffic.json"
)

// Traffic 是进程内全局实例（与 Accelerator 一样，单进程单实例）。
var Traffic = NewTrafficMeter("")

// NewTrafficMeter 创建计量器；path 非空时启动即读回上次的累计值。
func NewTrafficMeter(path string) *TrafficMeter {
	t := &TrafficMeter{lastSaveAt: time.Now()}
	t.label.Store("未知")
	if path != "" {
		t.Load(path)
	}
	return t
}

// Load 读回上次的累计值：进程重启（systemd 崩溃重启、升级）不该把账清零。
func (t *TrafficMeter) Load(path string) {
	t.mu.Lock()
	t.path = path
	t.mu.Unlock()

	data, err := os.ReadFile(path)
	if err != nil {
		return
	}
	var st struct {
		Mobile int64 `json:"mobile"`
		Wifi   int64 `json:"wifi"`
		Since  int64 `json:"since"`
	}
	if err := json.Unmarshal(data, &st); err != nil {
		return
	}
	if st.Mobile < 0 {
		st.Mobile = 0
	}
	if st.Wifi < 0 {
		st.Wifi = 0
	}
	t.mobile.Store(st.Mobile)
	t.wifi.Store(st.Wifi)
	if st.Mobile+st.Wifi > 0 && st.Since > 0 {
		t.since.Store(st.Since)
	}
	t.mu.Lock()
	t.lastSaved = st.Mobile + st.Wifi
	t.lastSaveAt = time.Now()
	t.mu.Unlock()
}

// SetNetwork 由网络监听调用：接下来的探测该记进哪个桶。
func (t *TrafficMeter) SetNetwork(kind NetKind, label string) {
	t.kind.Store(int32(kind))
	t.label.Store(label)
}

// Kind 返回当前网络类别。
func (t *TrafficMeter) Kind() NetKind { return NetKind(t.kind.Load()) }

// NetworkName 返回当前网络的显示名（移动数据 / WiFi/有线 / …）。
func (t *TrafficMeter) NetworkName() string {
	if v, ok := t.label.Load().(string); ok && v != "" {
		return v
	}
	return "未知"
}

// Add 记一笔探测流量，记进"当前网络"对应的桶。
func (t *TrafficMeter) Add(n int64) {
	if n <= 0 {
		return
	}
	if NetKind(t.kind.Load()) == NetMobile {
		t.mobile.Add(n)
	} else {
		t.wifi.Add(n)
	}
	if t.since.Load() == 0 {
		t.since.CompareAndSwap(0, time.Now().UnixMilli())
	}
	t.maybeSave()
}

// Mobile 返回移动数据下的累计探测流量。
func (t *TrafficMeter) Mobile() int64 { return t.mobile.Load() }

// Wifi 返回 WiFi/有线 下的累计探测流量。
func (t *TrafficMeter) Wifi() int64 { return t.wifi.Load() }

// Total 返回合计探测流量。
func (t *TrafficMeter) Total() int64 { return t.mobile.Load() + t.wifi.Load() }

// SinceMs 返回首次计入的时间（Unix 毫秒），0 表示还没开始计过。
func (t *TrafficMeter) SinceMs() int64 { return t.since.Load() }

// Reset 清零两桶与起始时间（只清统计，不动选路与缓存）。
func (t *TrafficMeter) Reset() {
	t.mobile.Store(0)
	t.wifi.Store(0)
	t.since.Store(0)
	t.mu.Lock()
	t.lastSaved = 0
	t.lastSaveAt = time.Now()
	t.mu.Unlock()
	t.save()
}

func (t *TrafficMeter) maybeSave() {
	t.mu.Lock()
	total := t.mobile.Load() + t.wifi.Load()
	enoughBytes := total-t.lastSaved >= trafficSaveBytes
	enoughTime := time.Since(t.lastSaveAt) >= trafficSaveInterval
	if !enoughBytes && !enoughTime {
		t.mu.Unlock()
		return
	}
	t.lastSaved = total
	t.lastSaveAt = time.Now()
	t.mu.Unlock()
	t.save()
}

func (t *TrafficMeter) save() {
	t.mu.Lock()
	path := t.path
	m, w, since := t.mobile.Load(), t.wifi.Load(), t.since.Load()
	t.lastSaved = m + w
	t.lastSaveAt = time.Now()
	t.mu.Unlock()

	if path == "" {
		return
	}
	data, err := json.Marshal(struct {
		Mobile int64 `json:"mobile"`
		Wifi   int64 `json:"wifi"`
		Since  int64 `json:"since"`
	}{m, w, since})
	if err != nil {
		return
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return
	}
	// 写不进去只丢统计，绝不能影响加速主流程
	_ = os.WriteFile(path, data, 0o644)
}

// FormatBytes 给人看的大小：B / KB / MB / GB，保留一位小数。
func FormatBytes(n int64) string {
	switch {
	case n < 1024:
		return fmt.Sprintf("%d B", n)
	case n < 1024*1024:
		return fmt.Sprintf("%.1f KB", float64(n)/1024)
	case n < 1024*1024*1024:
		return fmt.Sprintf("%.1f MB", float64(n)/(1024*1024))
	default:
		return fmt.Sprintf("%.2f GB", float64(n)/(1024*1024*1024))
	}
}

// FormatDuration 统计已持续多久：不足 1 小时按分钟，超过按小时。
func FormatDuration(d time.Duration) string {
	if d <= 0 {
		return "0 分钟"
	}
	m := int64(d / time.Minute)
	if m < 1 {
		return "不足 1 分钟"
	}
	if m < 60 {
		return fmt.Sprintf("%d 分钟", m)
	}
	return fmt.Sprintf("%d 小时 %d 分", m/60, m%60)
}

// Summary 是一行给人看的汇总。
func (t *TrafficMeter) Summary() string {
	return fmt.Sprintf("探测流量 移动数据 %s · WiFi %s · 合计 %s",
		FormatBytes(t.Mobile()), FormatBytes(t.Wifi()), FormatBytes(t.Total()))
}

// Detail 是第二行补充：当前走哪条网络、累计了多久。
func (t *TrafficMeter) Detail() string {
	if t.Total() <= 0 {
		return "当前 " + t.NetworkName() + "，等待首次探测"
	}
	return "当前 " + t.NetworkName() + " · 已累计 " +
		FormatDuration(time.Duration(time.Now().UnixMilli()-t.SinceMs())*time.Millisecond)
}

// TrafficOverview 是面板要的流量快照（前端直接贴字符串，避免两端各写一套格式化）。
type TrafficOverview struct {
	Mobile string `json:"mobile"`
	Wifi   string `json:"wifi"`
	Total  string `json:"total"`
	Net    string `json:"net"`
	Detail string `json:"detail"`
}

// Overview 生成面板用的快照。
func (t *TrafficMeter) Overview() TrafficOverview {
	return TrafficOverview{
		Mobile: FormatBytes(t.Mobile()),
		Wifi:   FormatBytes(t.Wifi()),
		Total:  FormatBytes(t.Total()),
		Net:    t.NetworkName(),
		Detail: t.Detail(),
	}
}
