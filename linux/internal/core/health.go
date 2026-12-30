package core

import (
	"encoding/json"
	"fmt"
	"os"
	"sync"
	"time"
)

// HealthMeter 是连通率账本：把"我们这一层能控制的那部分"真正测出来。
//
// 为什么必须有它：说"连通率 99.99%"没有意义，除非它是个能被数出来的数。
// 端到端的"打开 GitHub 成功率"里混着 GitHub 自身故障与环境封锁（不归我们管），
// 所以这里只统计可控层：每一轮探测给出的**首选 IP 有没有被坐实**。
//
// 四条计数（与 Android / Windows 逐字一致）：
//   - Rounds        探测轮次总数（每跑完一次 compute 算一轮）
//   - Served        其中有给出答案的轮次
//   - PreferredOk   其中首选 IP 本轮被坐实的轮次（有内容指纹的族：指纹命中 + 证书 SAN 对；
//     无内容指纹的族：通过 TLS + SAN）
//   - 首选可用率 = PreferredOk / Served
//
// 零流量：全部取自本来就要做的探测结果，不额外发一个包。
type HealthMeter struct {
	mu     sync.Mutex
	rounds int64
	served int64
	prefOk int64
	// streak 是连续"首选坐实"的轮次，任何一次失败清零。只为决定预热节奏要不要放宽。
	streak int64

	path       string
	lastSaved  int64
	lastSaveAt time.Time
}

// Health 是进程内全局实例。
var Health = &HealthMeter{}

type healthFile struct {
	Rounds int64 `json:"rounds"`
	Served int64 `json:"served"`
	PrefOk int64 `json:"pref_ok"`
}

// Load 读回上次的累计值；文件不存在或损坏就从头计。
func (h *HealthMeter) Load(path string) {
	h.mu.Lock()
	h.path = path
	h.lastSaveAt = time.Now()
	h.mu.Unlock()

	data, err := os.ReadFile(path)
	if err != nil {
		return
	}
	var f healthFile
	if json.Unmarshal(data, &f) != nil {
		return
	}
	h.mu.Lock()
	h.rounds = max64(f.Rounds, 0)
	h.served = max64(f.Served, 0)
	h.prefOk = max64(f.PrefOk, 0)
	h.lastSaved = h.rounds
	h.mu.Unlock()
}

const (
	healthSaveInterval = 60 * time.Second
	healthSaveRounds   = 200
)

// RecordRound 记一轮探测结果。served=false 表示这一轮一个可用候选都没有。
func (h *HealthMeter) RecordRound(served, preferredOk bool) {
	h.mu.Lock()
	h.rounds++
	if served && preferredOk {
		h.streak++
	} else {
		h.streak = 0
	}
	if served {
		h.served++
		if preferredOk {
			h.prefOk++
		}
	}
	due := h.rounds-h.lastSaved >= healthSaveRounds || time.Since(h.lastSaveAt) >= healthSaveInterval
	if due {
		h.lastSaved = h.rounds
		h.lastSaveAt = time.Now()
	}
	h.mu.Unlock()
	if due {
		h.persist()
	}
}

// Streak 返回连续"首选坐实"的轮次。[WarmInterval] 用它决定是否放宽活跃期节奏。
func (h *HealthMeter) Streak() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	return int(h.streak)
}

func (h *HealthMeter) Rounds() int64 {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.rounds
}

func (h *HealthMeter) Served() int64 {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.served
}

func (h *HealthMeter) PreferredOk() int64 {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.prefOk
}

// PreferredRate 首选可用率（0..1）；还没有样本时返回 -1。
func (h *HealthMeter) PreferredRate() float64 {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.served <= 0 {
		return -1
	}
	return float64(h.prefOk) / float64(h.served)
}

// PreferredRateText 人话："99.9700%"；无样本时 "—"。
func (h *HealthMeter) PreferredRateText() string {
	r := h.PreferredRate()
	if r < 0 {
		return "—"
	}
	return fmt.Sprintf("%.4f%%", r*100)
}

// Overview 给面板用的快照。
func (h *HealthMeter) Overview() map[string]any {
	h.mu.Lock()
	defer h.mu.Unlock()
	// 注意：不能在持锁时调 PreferredRate()（它自己也要锁，会自死锁），直接算。
	rateText := "—"
	if h.served > 0 {
		rateText = fmt.Sprintf("%.4f%%", float64(h.prefOk)/float64(h.served)*100)
	}
	return map[string]any{
		"rounds":      h.rounds,
		"served":      h.served,
		"preferredOk": h.prefOk,
		"preferred":   rateText,
	}
}

func (h *HealthMeter) persist() {
	h.mu.Lock()
	path := h.path
	f := healthFile{Rounds: h.rounds, Served: h.served, PrefOk: h.prefOk}
	h.lastSaved = h.rounds
	h.lastSaveAt = time.Now()
	h.mu.Unlock()
	if path == "" {
		return
	}
	data, err := json.Marshal(f)
	if err != nil {
		return
	}
	_ = os.WriteFile(path, data, 0o644)
}

func max64(a, b int64) int64 {
	if a > b {
		return a
	}
	return b
}
