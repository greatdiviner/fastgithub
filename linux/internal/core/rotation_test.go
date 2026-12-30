package core

import (
	"net"
	"path/filepath"
	"testing"
	"time"
)

func ips(ss ...string) []net.IP {
	out := make([]net.IP, 0, len(ss))
	for _, s := range ss {
		out = append(out, net.ParseIP(s).To4())
	}
	return out
}

// 应答按 /24 分组轮转：同段地址不能挤在前几条。
func TestReorderDiverseRoundRobin(t *testing.T) {
	in := ips("1.1.1.1", "1.1.1.2", "1.1.1.3", "2.2.2.1", "2.2.2.2", "3.3.3.1")
	got := reorderDiverse(in)
	want := []string{"1.1.1.1", "2.2.2.1", "3.3.3.1", "1.1.1.2", "2.2.2.2", "1.1.1.3"}
	if len(got) != len(want) {
		t.Fatalf("len=%d want %d", len(got), len(want))
	}
	for i := range want {
		if got[i].String() != want[i] {
			t.Fatalf("pos %d = %s want %s (all=%v)", i, got[i], want[i], got)
		}
	}
	// 单条 / 空 输入原样返回
	if out := reorderDiverse(ips("9.9.9.9")); len(out) != 1 || out[0].String() != "9.9.9.9" {
		t.Fatalf("single input broken: %v", out)
	}
}

func TestAdaptiveBudgetClamp(t *testing.T) {
	base := 900 * time.Millisecond
	if b := ProfileAdaptiveBudget(base, 50*time.Millisecond); b != base {
		t.Fatalf("fast net should keep base budget, got %v", b)
	}
	if b := ProfileAdaptiveBudget(base, 250*time.Millisecond); b <= base || b > 2500*time.Millisecond {
		t.Fatalf("slow net budget out of range: %v", b)
	}
	if b := ProfileAdaptiveBudget(base, 2000*time.Millisecond); b != 2500*time.Millisecond {
		t.Fatalf("budget should clamp at 2.5s, got %v", b)
	}
}

// 落盘缓存往返：验证过的答案能恢复、能秒开，并且灌进轮换账本。
func TestPoolCacheRoundTrip(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "pool-cache.json")

	a := NewAccelerator(NewLogger(50, false, nil), NewBypass([]string{"127.0.0.1:53"}), NewIpPool())
	a.SetPoolCachePath(path)
	a.store("github.com", ips("20.1.1.1", "20.2.2.2"), 2*time.Minute, true)
	a.store("api.github.com", ips("20.3.3.3"), 2*time.Minute, false) // 未坐实的不落盘

	b := NewAccelerator(NewLogger(50, false, nil), NewBypass([]string{"127.0.0.1:53"}), NewIpPool())
	b.SetPoolCachePath(path)

	if got, ok := b.cachedStale("github.com"); !ok || len(got) != 2 {
		t.Fatalf("restored cache missing: ok=%v ips=%v", ok, got)
	}
	if _, ok := b.cachedStale("api.github.com"); ok {
		t.Fatalf("unverified entry should not be persisted")
	}
	conf := b.confirmedList("github.com")
	if len(conf) != 2 || !conf[0].Verified || conf[0].VerifiedAt.IsZero() {
		t.Fatalf("confirmed ledger not seeded from cache: %+v", conf)
	}

	// 换网清空：落盘文件与内存账本都要清
	b.OnNetworkChanged()
	if len(b.confirmedList("github.com")) != 0 {
		t.Fatalf("network change should clear confirmed ledger")
	}
	if _, err := filepath.Glob(path); err != nil {
		t.Fatal(err)
	}
	c := NewAccelerator(NewLogger(50, false, nil), NewBypass([]string{"127.0.0.1:53"}), NewIpPool())
	c.SetPoolCachePath(path)
	if _, ok := c.cachedStale("github.com"); ok {
		t.Fatalf("cleared cache file should not restore entries")
	}
}
