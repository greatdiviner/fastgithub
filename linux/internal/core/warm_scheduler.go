package core

import (
	"fmt"
	"time"
)

// 预热节奏：只在"真的有人在用 GitHub"时才按 60 秒一轮重测。
//
// 为什么必须按需：一轮全量预热要对 6 个域名各跑一遍候选探测 + 定量测速，
// 量级在数百 KB 到 1MB。常驻时每 60 秒一轮，一天就是上 GB 的流量——
// 而其中绝大多数探测发生在根本没有 GitHub 请求的时段，纯浪费。
//
// 判定只用一个信号：上层最近一次查询 GitHub 域名是什么时候（Accelerator.NoteDemand）。
const (
	activeWindow = 3 * time.Minute
	// 活跃期间隔由 Profiles 给：标准档 60 秒，省流量档 5 分钟。
	shortIdleInterval = 5 * time.Minute
	longIdleInterval  = 30 * time.Minute
	deepIdleInterval  = 2 * time.Hour
)

// WarmInterval 按空闲时长给出下一轮预热的间隔：越久没人用，间隔越长。
func WarmInterval(idle time.Duration) time.Duration {
	switch {
	case idle < activeWindow:
		return ActiveIntervalNow()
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
	switch {
	case d < time.Minute:
		return fmt.Sprintf("%d 秒", int(d.Seconds()))
	case d < time.Hour:
		// 放宽后的 120 秒 / 600 秒也要说得出来，所以按量级通用描述，不逐个枚举常量
		return fmt.Sprintf("%d 分钟", int(d.Minutes()))
	default:
		return fmt.Sprintf("%d 小时", int(d.Hours()))
	}
}

// ActiveWindow 是"视为正在使用"的窗口。
func ActiveWindow() time.Duration { return activeWindow }

// ActiveInterval 是活跃期的基准预热间隔（标准档 60 秒，省流量档 5 分钟）。
func ActiveInterval() time.Duration {
	if IsLean() {
		return 5 * time.Minute
	}
	return 60 * time.Second
}

// ActiveIntervalNow 是活跃期实际用的间隔：连续多轮"首选坐实"之后放宽一倍
// （60→120 秒 / 300→600 秒），任何一次失败立刻回到原节奏。
// 链路稳定时少探一半，出问题时灵敏度不受影响。
func ActiveIntervalNow() time.Duration {
	if Health.Streak() >= HealthyRoundsBeforeSlowdown {
		return ActiveInterval() * 2
	}
	return ActiveInterval()
}
