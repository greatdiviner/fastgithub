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
	// forceLean 是用户在 WiFi / 有线下选择的"省流量模式"：打开则钉死在省流量档。
	// 移动网络（蜂窝）无论此开关如何都只能是省流量档；这个开关只影响 WiFi / 有线
	// （热点 / 5G CPE 会被判成不限量，那种场景需要手动钉住）。
	forceLean bool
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

// SetForceLean 开关"强制省流量"。打开时立刻钉到省流量档，此后的不限量判定不再切回去。
func SetForceLean(on bool) {
	profileMu.Lock()
	forceLean = on
	if on {
		currentProfile = ProfileLean
	}
	profileMu.Unlock()
}

// ProfileKey 当前档位的 k=v 键值：日志里统一写 mode=lean / mode=standard。
func ProfileKey() string {
	if CurrentProfile() == ProfileLean {
		return "lean"
	}
	return "standard"
}

// ForceLean 返回是否处于"强制省流量"。
func ForceLean() bool {
	profileMu.RLock()
	defer profileMu.RUnlock()
	return forceLean
}

// SetProfile 切换档位；返回是否真的变了。强制省流量期间忽略标准档请求。
func SetProfile(p Profile) bool {
	profileMu.Lock()
	defer profileMu.Unlock()
	if forceLean && p == ProfileStandard {
		return false
	}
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
	return 16
}

// ProfileRateCandidates 定量测速挑几个候选。
func ProfileRateCandidates() int {
	if IsLean() {
		return 2
	}
	return 3
}

// ProfileRateProbeBytes 测速字节上限；实际字节还要再按探测阶段实测带宽分档。
func ProfileRateProbeBytes() int {
	if IsLean() {
		return 16 * 1024
	}
	return 24 * 1024
}

// ProfileBorrowMax 跨族借用上限（仅在失败路径触发）。
func ProfileBorrowMax() int {
	if IsLean() {
		return 2
	}
	return 3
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

// ---- 轮换复验（1.0.12 起）----
//
// 旧做法：每轮到点就把整池 24 个候选全量重探一遍、再给最快的 4 个各下一遍 32KB 测速，
// 一侧约 290KB/轮。可实际上"已验证过的结论"在几分钟内是稳定的：
// 每轮只需要把首选 IP 复验一次、再把最老的几条轮换着复验，新候选少量探索即可。
// 结论：流量降一个量级，连通率不降（首选每轮都是当场验过的）。

// ProfileConfirmTTL 一条"已坐实"结论可以信多久（超过就安排轮换复验）。
func ProfileConfirmTTL() time.Duration {
	if IsLean() {
		return 8 * time.Minute
	}
	return 5 * time.Minute
}

// ProfileReverifyPerRound 每轮最多复验几条已坐实结论（含首选那一条）。
func ProfileReverifyPerRound() int {
	if IsLean() {
		return 3
	}
	return 4
}

// ProfileDiscoverPerRound 每轮最多探索几个"还没坐实过"的新候选。
func ProfileDiscoverPerRound() int {
	if IsLean() {
		return 1
	}
	return 1
}

// ProfileDiscoverHealthy 已坐实数量达到这个数，就认为池子够用：
// 探索降到隔轮 1 个，把流量省下来。
const ProfileDiscoverHealthy = 6

// ProfileColdStartBatch 冷启动第一批探几个：整池 24 个全探一遍是纯浪费——
// DNS 一次只回 6 条，探到 6 条坐实就够用，剩下的等后续轮次的探索慢慢补。
func ProfileColdStartBatch() int {
	if IsLean() {
		return 4
	}
	return 6
}

// ProfileConfirmTTLFor 按族给出"结论可信多久"：只做 TLS+SAN 校验的族
// （RAW / ASSETS / PAGES）没有内容指纹可比，结论衰减更慢，复验周期按 2 倍算。
func ProfileConfirmTTLFor(hasHTTPRule bool) time.Duration {
	if hasHTTPRule {
		return ProfileConfirmTTL()
	}
	return ProfileConfirmTTL() * 2
}

// HealthyRoundsBeforeSlowdown 连续这么多轮"首选坐实"之后，活跃期节奏放宽一倍；
// 任何一次失败立刻回到原节奏。
const HealthyRoundsBeforeSlowdown = 3

// ProfileRateTTL 定量测速结论的有效期：期内不再重复下载 32KB。
func ProfileRateTTL() time.Duration {
	if IsLean() {
		return 15 * time.Minute
	}
	return 10 * time.Minute
}

// ProfileAdaptiveBudget 按实测握手时延给出 DNS 应答预算：
// 慢网（RTT 200ms+）里 900ms 连 TCP+TLS+HTTP 都不够，会把真可用的 IP 误判为不可用。
// 慢网放宽（最多 2.5s，仍远小于客户端 5s 重试），快网保持 900ms。
func ProfileAdaptiveBudget(base, ewmaMs time.Duration) time.Duration {
	b := 3*ewmaMs + 400*time.Millisecond
	if b < base {
		b = base
	}
	if b > 2500*time.Millisecond {
		b = 2500 * time.Millisecond
	}
	return b
}
