package core

import (
	"testing"
	"time"
)

func TestWarmIntervalBackoff(t *testing.T) {
	if got := WarmInterval(0); got != ActiveInterval() {
		t.Fatalf("活跃期应为 60 秒一轮，得到 %v", got)
	}
	a := WarmInterval(5 * time.Minute)
	b := WarmInterval(20 * time.Minute)
	c := WarmInterval(90 * time.Minute)
	if !(a < b && b < c) {
		t.Fatalf("空闲越久间隔应越长：%v %v %v", a, b, c)
	}
	if a != shortIdleInterval || b != longIdleInterval || c != deepIdleInterval {
		t.Fatalf("退避档位不对：%v %v %v", a, b, c)
	}
}
