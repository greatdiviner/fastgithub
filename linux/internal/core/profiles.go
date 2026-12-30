package core

import (
	"sync"
	"time"
)

// Profile 是探测档位：按"当前网络是否计费"自动切，用户不用手动开关。
//
//   - ProfileLean：蜂窝（以及计费热点）。目标是一轮预热的字节数砍半以上，
//     代价是排序精度略降、IP 结论更新略慢。
//   - ProfileStandard：不限量的 WiFi / 有线。保持原有强度。
//
// 三端（Android / Windows / Linux）同一张参数表，改任何一项都要三端同步。
type Profile string

const (
	ProfileLean     Profile = "LEAN"
	ProfileStandard Profile = "STANDARD"
)

var (
	profileMu      sync.RWMutex
	currentProfile = ProfileStandard
)

// ProfileLog 是切档位时的日志出口（run.go 启动时接上 logger）。
var ProfileLog = func(string) {}

// CurrentProfile 返回当前探测档位。
func CurrentProfile() Profile {
	profileMu.RLock()
	defer profileMu.RUnlock()
	return currentProfile
}

// IsLean 当前是否省流量档。
func IsLean() bool { return CurrentProfile() == ProfileLean }

// SetProfile 切换档位；返回是否真的变了。
func SetProfile(p Profile) bool {
	profileMu.Lock()
	defer profileMu.Unlock()
	if currentProfile == p {
		return false
	}
	currentProfile = p
	return true
}

// ProfileLabel 档位的人话名，日志用。
func ProfileLabel(p Profile) string {
	if p == ProfileLean {
		return "省流量"
	}
	return "标准"
}

// ProfileMaxCandidates 一轮探测最多取几个候选。
func ProfileMaxCandidates() int {
	if IsLean() {
		return 12
	}
	return 24
}

// ProfileRateCandidates 定量测速挑几个候选。
func ProfileRateCandidates() int {
	if IsLean() {
		return 2
	}
	return 4
}

// ProfileRateProbeBytes 测速字节上限；实际字节还要再按探测阶段实测带宽分档。
func ProfileRateProbeBytes() int {
	if IsLean() {
		return 16 * 1024
	}
	return 32 * 1024
}

// ProfileBorrowMax 跨族借用上限（仅在失败路径触发）。
func ProfileBorrowMax() int {
	if IsLean() {
		return 2
	}
	return 4
}

// ProfileTTL IP 缓存有效期。
func ProfileTTL() time.Duration {
	if IsLean() {
		return 180 * time.Second
	}
	return 120 * time.Second
}

// ProfileNegativeTTL 负缓存（探测全灭后多久不再重探）。
func ProfileNegativeTTL() time.Duration {
	if IsLean() {
		return 30 * time.Second
	}
	return 10 * time.Second
}

// ProfileWarmHosts 预热哪些域名：省流量档只预热最核心的 3 个。
func ProfileWarmHosts() []string {
	if IsLean() {
		return []string{"github.com", "api.github.com", "raw.githubusercontent.com"}
	}
	return WarmHosts
}
