package core

import (
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

// TestTrafficMeterSplitsByNetwork 钉住"流量记进当时那条网络的桶"。
func TestTrafficMeterSplitsByNetwork(t *testing.T) {
	m := NewTrafficMeter("")
	m.SetNetwork(NetWifi, "WiFi/有线")
	m.Add(1000)
	if m.Wifi() != 1000 || m.Mobile() != 0 {
		t.Fatalf("WiFi 桶应为 1000、移动桶应为 0，实际 wifi=%d mobile=%d", m.Wifi(), m.Mobile())
	}

	m.SetNetwork(NetMobile, "移动数据")
	m.Add(2500)
	if m.Mobile() != 2500 {
		t.Fatalf("移动桶应记 2500，实际 %d", m.Mobile())
	}
	if m.Wifi() != 1000 {
		t.Fatalf("切网后不应把旧账搬到新桶，wifi=%d", m.Wifi())
	}
	if m.Total() != 3500 {
		t.Fatalf("合计应为两桶之和 3500，实际 %d", m.Total())
	}
}

// TestTrafficMeterIgnoresNonPositive 零与负数不该把计数搅乱。
func TestTrafficMeterIgnoresNonPositive(t *testing.T) {
	m := NewTrafficMeter("")
	m.Add(0)
	m.Add(-5)
	if m.Total() != 0 {
		t.Fatalf("非正数不应计入，实际 %d", m.Total())
	}
	if m.SinceMs() != 0 {
		t.Fatalf("没记过账时起始时间应为 0，实际 %d", m.SinceMs())
	}
}

// TestTrafficMeterReset 清零要清到 0，且起始时间一起归零。
func TestTrafficMeterReset(t *testing.T) {
	m := NewTrafficMeter("")
	m.SetNetwork(NetMobile, "移动数据")
	m.Add(4096)
	m.SetNetwork(NetWifi, "WiFi/有线")
	m.Add(8192)
	if m.SinceMs() == 0 {
		t.Fatal("记过账后起始时间应非 0")
	}
	m.Reset()
	if m.Mobile() != 0 || m.Wifi() != 0 || m.Total() != 0 || m.SinceMs() != 0 {
		t.Fatalf("清零不彻底：mobile=%d wifi=%d total=%d since=%d",
			m.Mobile(), m.Wifi(), m.Total(), m.SinceMs())
	}
}

// TestTrafficMeterPersistsAcrossRestart 落盘再读回：systemd 崩溃重启不能把账清零。
func TestTrafficMeterPersistsAcrossRestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), "probe-traffic.json")

	m := NewTrafficMeter(path)
	m.SetNetwork(NetMobile, "移动数据")
	m.Add(5000)
	m.SetNetwork(NetWifi, "WiFi/有线")
	m.Add(7000)
	m.Reset() // reset 会强制落盘一次（清空），所以先重置再重新记账验证往返
	m.SetNetwork(NetMobile, "移动数据")
	m.Add(1234)
	// 手动落盘：正常运行时靠节流，测试里直接触发
	m.mu.Lock()
	m.lastSaved = 0
	m.lastSaveAt = time.Time{}
	m.mu.Unlock()
	m.maybeSave()

	reloaded := NewTrafficMeter(path)
	if reloaded.Mobile() != 1234 {
		t.Fatalf("重启后移动桶应为 1234，实际 %d", reloaded.Mobile())
	}
	if reloaded.SinceMs() == 0 {
		t.Fatal("重启后起始时间应保留")
	}
}

// TestTrafficMeterConcurrentAdd 12 路并发探测会同时记账，不能丢账也不能竞态。
func TestTrafficMeterConcurrentAdd(t *testing.T) {
	m := NewTrafficMeter("")
	m.SetNetwork(NetMobile, "移动数据")

	const workers, per = 12, 100
	var wg sync.WaitGroup
	wg.Add(workers)
	for i := 0; i < workers; i++ {
		go func() {
			defer wg.Done()
			for j := 0; j < per; j++ {
				m.Add(100)
			}
		}()
	}
	wg.Wait()

	want := int64(workers * per * 100)
	if m.Mobile() != want {
		t.Fatalf("并发记账丢了字节：want=%d got=%d", want, m.Mobile())
	}
}

func TestFormatBytes(t *testing.T) {
	cases := map[int64]string{
		0:               "0 B",
		512:             "512 B",
		1024:            "1.0 KB",
		1536:            "1.5 KB",
		2 * 1024 * 1024: "2.0 MB",
	}
	for in, want := range cases {
		if got := FormatBytes(in); got != want {
			t.Fatalf("FormatBytes(%d)=%q，want %q", in, got, want)
		}
	}
}

func TestFormatDuration(t *testing.T) {
	if got := FormatDuration(0); got != "0 分钟" {
		t.Fatalf("零时长格式化错误：%q", got)
	}
	if got := FormatDuration(30 * time.Second); got != "不足 1 分钟" {
		t.Fatalf("30 秒应显示不足 1 分钟，实际 %q", got)
	}
	if got := FormatDuration(5 * time.Minute); got != "5 分钟" {
		t.Fatalf("5 分钟格式化错误：%q", got)
	}
	if got := FormatDuration(75 * time.Minute); got != "1 小时 15 分" {
		t.Fatalf("75 分钟格式化错误：%q", got)
	}
}

// TestNetKindDetectorReadsSysfs 用假 sysfs 目录验证判定：只有蜂窝 → 移动数据。
func TestNetKindDetectorReadsSysfs(t *testing.T) {
	root := t.TempDir()
	write := func(name, operstate, uevent string) {
		dir := filepath.Join(root, name)
		if err := os.MkdirAll(dir, 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, "operstate"), []byte(operstate+"\n"), 0o644); err != nil {
			t.Fatal(err)
		}
		if uevent != "" {
			if err := os.WriteFile(filepath.Join(dir, "uevent"), []byte(uevent), 0o644); err != nil {
				t.Fatal(err)
			}
		}
	}
	write("lo", "up", "")
	write("wwan0", "up", "DEVTYPE=wwan\n")

	if got := netKind(t, root); got != NetMobile {
		t.Fatalf("只有蜂窝在线时应判为移动数据，实际 %v", got)
	}

	// 再插一张 WiFi：流量会走 WiFi，必须判成非移动
	write("wlan0", "up", "DEVTYPE=wlan\n")
	if got := netKind(t, root); got != NetWifi {
		t.Fatalf("蜂窝 + WiFi 同时在线时应判为 WiFi，实际 %v", got)
	}
}

func netKind(t *testing.T, root string) NetKind {
	t.Helper()
	d := NewNetKindDetector()
	d.root = root
	d.Refresh(true)
	return Traffic.Kind()
}
