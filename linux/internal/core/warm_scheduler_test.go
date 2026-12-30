package core

import (
	"testing"
	"time"
)

func TestWarmIntervalBackoff(t *testing.T) {
	// 间隔带 ±15% 抖动（多设备共享出口时不要锁步打 CDN），所以按范围断言。
	near := func(got, want time.Duration) bool {
		lo := time.Duration(float64(want) * 0.84)
		hi := time.Duration(float64(want) * 1.16)
		return got >= lo && got <= hi
	}
	if got := WarmInterval(0, false); !near(got, ActiveInterval()) {
		t.Fatalf("活跃期应约 %v 一轮，得到 %v", ActiveInterval(), got)
	}
	if got := WarmInterval(5*time.Minute, false); !near(got, shortIdleInterval) {
		t.Fatalf("空闲 5 分钟应为 %v，得到 %v", shortIdleInterval, got)
	}
	if got := WarmInterval(20*time.Minute, false); !near(got, longIdleInterval) {
		t.Fatalf("空闲 20 分钟应为 %v，得到 %v", longIdleInterval, got)
	}
	if got := WarmInterval(90*time.Minute, false); !near(got, deepIdleInterval) {
		t.Fatalf("空闲 90 分钟应为 %v，得到 %v", deepIdleInterval, got)
	}
	// 被限流时拉长到 3 倍（封顶 2 小时）
	if got := WarmInterval(0, true); !near(got, ActiveInterval()*3) {
		t.Fatalf("被限流时应约 %v，得到 %v", ActiveInterval()*3, got)
	}
	if got := WarmInterval(90*time.Minute, true); got > deepIdleInterval {
		t.Fatalf("被限流时也不该超过 %v，得到 %v", deepIdleInterval, got)
	}
}
