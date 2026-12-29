package core

import (
	"context"
	"fmt"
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
	// 最近一次"上层真的来问 GitHub 域名"的时刻；预热节奏只看它。
	lastDemandAt time.Time
	demandMu     sync.Mutex
	warmRequest  bool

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

// NoteDemand 上层来查加速域名时调用（每次 DNS 查询，不是预热自己）。
func (a *Accelerator) NoteDemand() {
	now := time.Now()
	a.demandMu.Lock()
	prev := a.lastDemandAt
	a.lastDemandAt = now
	if now.Sub(prev) >= activeWindow {
		// 从空闲被唤醒：用户又开始用了，立刻补一轮，别等退避间隔到点
		a.warmRequest = true
	}
	a.demandMu.Unlock()
}

// IdleMs 距上次真实查询过了多久。
func (a *Accelerator) Idle() time.Duration {
	a.demandMu.Lock()
	defer a.demandMu.Unlock()
	return time.Since(a.lastDemandAt)
}

// ConsumeWarmRequest 取出并清除"需要立刻预热"的标志。
func (a *Accelerator) ConsumeWarmRequest() bool {
	a.demandMu.Lock()
	defer a.demandMu.Unlock()
	if !a.warmRequest {
		return false
	}
	a.warmRequest = false
	return true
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

	// 定量测速只对握手最快的这几个做：并发测速会互相抢带宽，
	// 12 个一起测出来的只是"分配后的份额"，不是各自的真实链路能力。
	rateCandidates = 4
	// 测速字节数：32KB 足够跨过 TCP 慢启动，再大就成了替用户预下载。
	rateProbeBytes = 32 * 1024
)

func NewAccelerator(log *Logger, bypass *Bypass, pool *IpPool) *Accelerator {
	return &Accelerator{
		lastDemandAt: time.Now(),
		warmRequest:  true,
		log:          log,
		bypass:       bypass,
		doh:          NewDohClient(bypass),
		prober:       NewProber(),
		meta:         NewGithubMeta(bypass),
		pool:         pool,
		cache:        make(map[string]*entry, 128),
		locks:        make(map[string]*sync.Mutex, 32),
		blacklist:    make(map[string]time.Time, 64),
		probeSem:     make(chan struct{}, probeParallel),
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

	// 握手快 ≠ 下载快：跨洲低 RTT 的边缘可能是拥挤的小水管，反过来也成立。
	// 所以对握手最快的几个候选再跑一轮定量下载，用实测吞吐重排。
	// 这一轮用独立预算（2.5s），不跟着 DNS 应答预算一起被取消：
	// 900ms 连握手都紧张，再加 4 个 32KB 下载必然超时。超预算时 DNS 先按握手顺序应答，
	// 60 秒预热循环会在后台把顺序修正过来。
	rctx, rcancel := context.WithTimeout(context.Background(), 2500*time.Millisecond)
	a.measureRate(rctx, host, results, fam)
	rcancel()

	// 排序优先级：内容坐实 > 实测吞吐 > 握手时延。
	// 之前"只按握手排"的结论在这里被推翻是有条件的：那时手里没有吞吐数据，
	// 现在有——真能下载且真快的，就该排第一。
	sort.Slice(results, func(i, j int) bool {
		ia, ib := results[i], results[j]
		if ia.Verified != ib.Verified {
			return ia.Verified
		}
		if ia.RateKbps != ib.RateKbps {
			return ia.RateKbps > ib.RateKbps
		}
		return ia.ScoreMs < ib.ScoreMs
	})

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
		// 日志里带上坐实数量和最高实测速率：否则用户看到 5 个 IP 也不知道
		// 哪个真下载过首页、哪个真快。
		confirmed := 0
		for _, r := range results {
			if r.Verified {
				confirmed++
			}
		}
		best := 0
		for _, r := range results {
			if r.RateKbps > best {
				best = r.RateKbps
			}
		}
		rateText := "未测速"
		if best > 0 {
			rateText = fmt.Sprintf("最快 %d kbps", best)
		}
		a.log.Infof("%s → %s  [%d/%d 可用，内容确认 %d，%s]", host, joinIPs(chosen, 3), len(results), len(usable), confirmed, rateText)
	} else {
		a.log.Warnf("%s 无可用候选（DoH 与种子池均失败）", host)
	}
	return chosen
}

// measureRate 对握手最快的几个候选做一次定量下载测速，把实测吞吐写回结果。
// 测速失败（nil）不淘汰该 IP——它握手是通的，只是这一轮没测出速率。
func (a *Accelerator) measureRate(ctx context.Context, host string, results []*Result, fam Family) {
	if len(results) < 2 {
		return // 只有一个候选时排序没有意义，省掉这一轮流量
	}

	top := make([]*Result, len(results))
	copy(top, results)
	sort.Slice(top, func(i, j int) bool { return top[i].ScoreMs < top[j].ScoreMs })
	if len(top) > rateCandidates {
		top = top[:rateCandidates]
	}

	var wg sync.WaitGroup
	var mu sync.Mutex
	for _, old := range top {
		old := old
		wg.Add(1)
		go func() {
			defer wg.Done()
			select {
			case a.probeSem <- struct{}{}:
				defer func() { <-a.probeSem }()
			case <-ctx.Done():
				return
			}
			again := a.prober.ProbeRate(ctx, host, old.IP, fam, rateProbeBytes)
			if again == nil {
				return
			}
			// 别把已经坐实的降级成没坐实（测速轮可能读得快、没读够而没拿到指纹）
			if !again.Verified && old.Verified {
				return
			}
			mu.Lock()
			for i, r := range results {
				if r == old {
					results[i] = again
					break
				}
			}
			mu.Unlock()
		}()
	}
	wg.Wait()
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
