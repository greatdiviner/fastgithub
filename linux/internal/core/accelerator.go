package core

import (
	"context"
	"net"
	"sort"
	"sync"
	"time"
)

// Accelerator 是加速决策中枢：候选收集 → 并发探测 → 按族排名 → 缓存。
//
// 缓存策略与另两版一致：命中即返回；未命中做一次完整选路。TTL 内不重复探测，
// 由 60 秒预热循环负责"快到期"的域名，因此真实查询几乎总是命中缓存。
type Accelerator struct {
	log    *Logger
	bypass *Bypass
	doh    *DohClient
	prober *Prober
	meta   *GithubMeta
	pool   *IpPool

	cache     map[string]*entry
	locks     map[string]*sync.Mutex
	cacheMu   sync.Mutex
	blacklist map[string]time.Time
	blMu      sync.Mutex

	probeSem chan struct{}
	// singleflight 的互斥表本身也需要一把锁
	locksMu sync.Mutex
}

type entry struct {
	ips []net.IP
	at  time.Time
	ttl time.Duration
}

// 与 Windows / Android 版一致的参数：改任何一项都要同步三端文档。
const (
	probeParallel = 12
	maxCandidates = 24
	ttlOK         = 60 * time.Second
	ttlRetry      = 30 * time.Second
	blacklistTTL  = 15 * time.Minute
	// DNS 线程预算：必须显著小于客户端常见的 5s 重试间隔。
	defaultBudget = 900 * time.Millisecond
)

func NewAccelerator(log *Logger, bypass *Bypass, pool *IpPool) *Accelerator {
	return &Accelerator{
		log:       log,
		bypass:    bypass,
		doh:       NewDohClient(bypass),
		prober:    NewProber(),
		meta:      NewGithubMeta(bypass),
		pool:      pool,
		cache:     make(map[string]*entry, 128),
		locks:     make(map[string]*sync.Mutex, 32),
		blacklist: make(map[string]time.Time, 64),
		probeSem:  make(chan struct{}, probeParallel),
	}
}

func (a *Accelerator) Pool() *IpPool     { return a.pool }
func (a *Accelerator) Doh() *DohClient   { return a.doh }
func (a *Accelerator) Meta() *GithubMeta { return a.meta }

// Resolve 返回某域名的可用 IP 列表（按 score 升序）。非加速域名返回空。
func (a *Accelerator) Resolve(host string) []net.IP {
	fam := FamilyOf(host)
	if fam == "" {
		return nil
	}
	if ips, ok := a.cached(host); ok {
		return ips
	}

	lock := a.hostLock(host)
	lock.Lock()
	defer lock.Unlock()

	// 拿锁后再查一次：并发查询应当共享同一份结果。
	if ips, ok := a.cached(host); ok {
		return ips
	}
	return a.compute(host, fam)
}

// ResolveWithin 在预算内解析；超时退回已有缓存（哪怕过期），再退空。
func (a *Accelerator) ResolveWithin(host string, budget time.Duration) []net.IP {
	ctx, cancel := context.WithTimeout(context.Background(), budget)
	defer cancel()

	type res struct{ ips []net.IP }
	ch := make(chan res, 1)
	go func() { ch <- res{a.Resolve(host)} }()

	select {
	case r := <-ch:
		if len(r.ips) > 0 {
			return r.ips
		}
		return a.stale(host)
	case <-ctx.Done():
		if ips := a.stale(host); len(ips) > 0 {
			return ips
		}
		return nil
	}
}

func (a *Accelerator) compute(host string, fam Family) []net.IP {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	fromDoh, err := a.doh.Query(ctx, host)
	if err != nil {
		a.log.Debugf("DoH 失败 %s: %v", host, err)
	} else {
		a.pool.Add(fam, fromDoh)
	}

	cand := map[string]net.IP{}
	order := make([]string, 0, 32)
	push := func(ip net.IP) {
		if ip == nil || ip.To4() == nil {
			return
		}
		k := ip.String()
		if _, ok := cand[k]; ok {
			return
		}
		cand[k] = ip.To4()
		order = append(order, k)
	}
	for _, ip := range fromDoh {
		push(ip)
	}
	for _, ip := range a.pool.Snapshot(fam) {
		push(ip)
	}
	if old := a.stale(host); len(old) > 0 {
		for _, ip := range old {
			push(ip)
		}
	}

	var usable []net.IP
	for _, k := range order {
		if a.isBlacklisted(host, k) {
			continue
		}
		usable = append(usable, cand[k])
		if len(usable) >= maxCandidates {
			break
		}
	}

	results := a.probeAll(ctx, host, usable, fam)
	sort.Slice(results, func(i, j int) bool { return results[i].ScoreMs < results[j].ScoreMs })

	chosen := make([]net.IP, 0, len(results))
	for _, r := range results {
		chosen = append(chosen, r.IP)
	}
	ttl := ttlOK
	if len(chosen) == 0 {
		// 全部探测失败时退回未测速的 DoH 结果：宁可慢，也不要让用户完全打不开。
		chosen = fromDoh
		ttl = ttlRetry
	}

	if len(chosen) > 0 {
		a.store(host, chosen, ttl)
		// 排序仍以 tcp+tls 为准：内容校验是"坐实可用",不是"更快"。
		// 但要把坐实数量打进日志，否则用户看到 5 个 IP 也不知道哪个真下载过首页。
		confirmed := 0
		for _, r := range results {
			if r.Verified {
				confirmed++
			}
		}
		a.log.Infof("%s → %s  [%d/%d 可用，内容确认 %d]", host, joinIPs(chosen, 3), len(results), len(usable), confirmed)
	} else {
		a.log.Warnf("%s 无可用候选（DoH 与种子池均失败）", host)
	}
	return chosen
}

func (a *Accelerator) probeAll(ctx context.Context, host string, ips []net.IP, fam Family) []*Result {
	var wg sync.WaitGroup
	out := make([]*Result, 0, len(ips))
	var mu sync.Mutex

	for _, ip := range ips {
		ip := ip
		wg.Add(1)
		go func() {
			defer wg.Done()
			select {
			case a.probeSem <- struct{}{}:
				defer func() { <-a.probeSem }()
			case <-ctx.Done():
				return
			}
			r := a.prober.Probe(ctx, host, ip, fam)
			if r == nil {
				a.blacklistIP(host, ip.String())
				return
			}
			mu.Lock()
			out = append(out, r)
			mu.Unlock()
		}()
	}
	wg.Wait()
	return out
}

// RefreshWarm 供 60 秒循环调用：同步 meta（6h 节流）+ 强制刷新预热域名。
func (a *Accelerator) RefreshWarm() {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := a.meta.Sync(ctx, a.pool, false); err != nil {
		a.log.Debugf("meta 同步跳过：%v", err)
	}
	for _, h := range WarmHosts {
		a.dropCache(h)
		a.Resolve(h)
	}
}

// OnNetworkChanged 在网络切换（插拔网线 / 换 WiFi / 换 4G）后调用：
// 所有旧测速结论都作废——换网后最优 IP 完全不同，留着反而是误导。
func (a *Accelerator) OnNetworkChanged() {
	a.cacheMu.Lock()
	n := len(a.cache)
	a.cache = make(map[string]*entry, 128)
	a.cacheMu.Unlock()

	a.blMu.Lock()
	a.blacklist = make(map[string]time.Time, 64)
	a.blMu.Unlock()

	a.log.Infof("网络变更，清空 %d 个域名缓存与假边缘拉黑表", n)
}

func (a *Accelerator) CacheSize() int {
	a.cacheMu.Lock()
	defer a.cacheMu.Unlock()
	return len(a.cache)
}

// ------------------------------------------------------------------ 内部

func (a *Accelerator) cached(host string) ([]net.IP, bool) {
	a.cacheMu.Lock()
	defer a.cacheMu.Unlock()
	e, ok := a.cache[host]
	if !ok || time.Since(e.at) > e.ttl {
		return nil, false
	}
	return e.ips, true
}

func (a *Accelerator) stale(host string) []net.IP {
	a.cacheMu.Lock()
	defer a.cacheMu.Unlock()
	if e, ok := a.cache[host]; ok {
		return e.ips
	}
	return nil
}

func (a *Accelerator) store(host string, ips []net.IP, ttl time.Duration) {
	a.cacheMu.Lock()
	a.cache[host] = &entry{ips: ips, at: time.Now(), ttl: ttl}
	a.cacheMu.Unlock()
}

func (a *Accelerator) dropCache(host string) {
	a.cacheMu.Lock()
	delete(a.cache, host)
	a.cacheMu.Unlock()
}

func (a *Accelerator) hostLock(host string) *sync.Mutex {
	a.locksMu.Lock()
	defer a.locksMu.Unlock()
	l, ok := a.locks[host]
	if !ok {
		l = &sync.Mutex{}
		a.locks[host] = l
	}
	return l
}

func (a *Accelerator) blacklistIP(host, ip string) {
	a.blMu.Lock()
	a.blacklist[host+"|"+ip] = time.Now().Add(blacklistTTL)
	a.blMu.Unlock()
}

func (a *Accelerator) isBlacklisted(host, ip string) bool {
	k := host + "|" + ip
	a.blMu.Lock()
	defer a.blMu.Unlock()
	until, ok := a.blacklist[k]
	if !ok {
		return false
	}
	if time.Now().After(until) {
		delete(a.blacklist, k)
		return false
	}
	return true
}

func joinIPs(ips []net.IP, n int) string {
	out := ""
	for i, ip := range ips {
		if i >= n {
			break
		}
		if i > 0 {
			out += "/"
		}
		out += ip.String()
	}
	return out
}
