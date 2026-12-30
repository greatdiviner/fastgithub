package core

import (
	"encoding/json"
	"net"
	"os"
	"path/filepath"
	"sync"
	"time"
)

// 已坐实答案的落盘缓存（1.0.12）。
//
// 旧版可用池只在内存里：进程重启、崩溃拉起之后冷启动那几十秒用户拿到的是兜底答案，
// 而且冷启动必然要把整池候选重探一遍（白烧一轮流量）。
// 落盘之后：启动即能给出上次坐实的 IP（标记为 stale，后台立刻补验），
// 同时省掉一整轮冷启动探测——连通率与流量双赢。
//
// 只在"答案来自至少一条坐实结果"时落盘；换网立即清掉（旧网络的最优 IP 对新网络无意义）。

const poolCacheMaxAge = 24 * time.Hour

type poolCacheFile struct {
	Entries map[string]poolCacheEntry `json:"entries"`
}

type poolCacheEntry struct {
	IPs []string `json:"ips"`
	At  int64    `json:"at"` // unix 秒
}

var (
	poolCacheMu   sync.Mutex
	poolCachePath string
)

// SetPoolCachePath 设置落盘路径并在随后首次调用时加载（由 cmd 层调用）。
func (a *Accelerator) SetPoolCachePath(path string) {
	poolCacheMu.Lock()
	poolCachePath = path
	poolCacheMu.Unlock()
	a.loadPoolCache()
}

func (a *Accelerator) loadPoolCache() {
	poolCacheMu.Lock()
	path := poolCachePath
	poolCacheMu.Unlock()
	if path == "" {
		return
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return
	}
	var f poolCacheFile
	if err := json.Unmarshal(raw, &f); err != nil {
		return
	}
	now := time.Now()
	n := 0
	for host, e := range f.Entries {
		if FamilyOf(host) == "" {
			continue
		}
		if now.Sub(time.Unix(e.At, 0)) > poolCacheMaxAge {
			continue
		}
		ips := make([]net.IP, 0, len(e.IPs))
		for _, s := range e.IPs {
			if ip := net.ParseIP(s); ip != nil && ip.To4() != nil {
				ips = append(ips, ip.To4())
			}
		}
		if len(ips) == 0 {
			continue
		}
		// at=now、ttl=1s：启动瞬间可用（宽限期内），随即便标为 stale 走后台补验，
		// 不会假装"刚测过"而跳过验证。
		a.cacheMu.Lock()
		_, exists := a.cache[host]
		if !exists {
			a.cache[host] = &entry{ips: ips, at: now, ttl: time.Second, verified: true}
		}
		a.cacheMu.Unlock()
		if !exists {
			// 同时灌进轮换账本：当作"上一进程刚坐实"的结论，本轮首选会被当场复验，
			// 其余沿用——这样恢复后第一轮只花 1 条复验的流量，而不是整池重探。
			rs := make([]*Result, 0, len(ips))
			for _, ip := range ips {
				rs = append(rs, &Result{IP: ip, Verdict: VerdictAccept, Verified: true, VerifiedAt: now})
			}
			a.setConfirmed(host, rs)
		}
		n++
	}
	if n > 0 {
		a.log.Infof("已加载上次坐实的可用池：%d 个域名（秒开，同时后台补验）", n)
	}
}

// savePoolCache 把当前"可信"缓存条目落盘（原子写：临时文件 + rename）。
func (a *Accelerator) savePoolCache() {
	poolCacheMu.Lock()
	path := poolCachePath
	poolCacheMu.Unlock()
	if path == "" {
		return
	}
	f := poolCacheFile{Entries: map[string]poolCacheEntry{}}
	a.cacheMu.Lock()
	for host, e := range a.cache {
		if e == nil || !e.verified || len(e.ips) == 0 {
			continue
		}
		strs := make([]string, 0, len(e.ips))
		for _, ip := range e.ips {
			if ip != nil && ip.To4() != nil {
				strs = append(strs, ip.String())
			}
		}
		if len(strs) == 0 {
			continue
		}
		f.Entries[host] = poolCacheEntry{IPs: strs, At: e.at.Unix()}
	}
	a.cacheMu.Unlock()
	if len(f.Entries) == 0 {
		return
	}
	raw, err := json.Marshal(f)
	if err != nil {
		return
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, raw, 0o644); err != nil {
		return
	}
	_ = os.Rename(tmp, path)
}

// clearPoolCacheFile 换网 / SIGHUP 时清掉落盘缓存。
func (a *Accelerator) clearPoolCacheFile() {
	poolCacheMu.Lock()
	path := poolCachePath
	poolCacheMu.Unlock()
	if path == "" {
		return
	}
	_ = os.Remove(path)
}
