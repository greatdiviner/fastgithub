package core

import "time"

// 预热节奏：只在"真的有人在用 GitHub"时才按 60 秒一轮重测。
//
// 为什么必须按需：一轮全量预热要对 6 个域名各跑一遍候选探测 + 定量测速，
// 量级在数百 KB 到 1MB。常驻时每 60 秒一轮，一天就是上 GB 的流量——
// 而其中绝大多数探测发生在根本没有 GitHub 请求的时段，纯浪费。
//
// 判定只用一个信号：上层最近一次查询 GitHub 域名是什么时候（Accelerator.NoteDemand）。
const (
	activeWindow      = 3 * time.Minute
	activeInterval    = 60 * time.Second
	shortIdleInterval = 5 * time.Minute
	longIdleInterval  = 30 * time.Minute
	deepIdleInterval  = 2 * time.Hour
)

// WarmInterval 按空闲时长给出下一轮预热的间隔：越久没人用，间隔越长。
func WarmInterval(idle time.Duration) time.Duration {
	switch {
	case idle < activeWindow:
		return activeInterval
	case idle < 15*time.Minute:
		return shortIdleInterval
	case idle < time.Hour:
		return longIdleInterval
	default:
		return deepIdleInterval
	}
}

// WarmIntervalText 间隔的人话说明，日志用。
func WarmIntervalText(d time.Duration) string {
	switch d {
	case activeInterval:
		return "60 秒"
	case shortIdleInterval:
		return "5 分钟"
	case longIdleInterval:
		return "30 分钟"
	default:
		return "2 小时"
	}
}

// ActiveWindow 是"视为正在使用"的窗口。
func ActiveWindow() time.Duration { return activeWindow }

// ActiveInterval 是活跃期的预热间隔。
func ActiveInterval() time.Duration { return activeInterval }
