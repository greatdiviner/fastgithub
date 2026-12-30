package core

import (
	"context"
	"net"
	"sort"
	"sync"
	"time"
)

// IPv6 通道（Happy Eyeballs 的服务端一侧）。
//
// RFC 8305 的竞速发生在客户端：浏览器 / curl 拿到 A 与 AAAA 后会自己并行建连、
// 谁先握手成功用谁。所以我们要做的只有一件事——**同时给出可用的 AAAA**，
// 不需要自己实现竞速。
//
// 三条硬约束决定了这里的实现方式：
//
//  1. 只给"探测坐实过"的 v6 地址。国内很多网络有 v6 地址但没有 v6 出口
//     （或只有半段路由），把 AAAA 随手填满会让客户端掉进 Happy Eyeballs 的
//     失败分支——反而比不给更慢。所以 v6 与 v4 走同一套四段校验：
//     TCP → TLS(SNI=host) → HTTP 状态行 → 真读内容指纹。
//  2. **按需探测，不进预热循环**。只有客户端真的发起 AAAA 查询才去探 v6，
//     一次最多 6 个候选、每个只读 2KB 指纹。没有 v6 客户端的网络，
//     这部分流量是 0。
//  3. **全局熔断**。连续两轮一个 v6 都坐实不了，说明当前网络根本没有 v6 出口，
//     直接关掉 30 分钟不再尝试——否则每个 AAAA 查询都要白花一次探测流量。
//     换网（NetWatcher）会立刻解除熔断并清空 v6 缓存，因为新网络可能有 v6。
//
// 与 v4 的另一处刻意差异：v6 不做 32KB 定量测速。AAAA 只回 2 条，
// 排序按"内容坐实 > 握手时延"就够；为省流量不再多花 2×32KB。

const (
	// v6 每源配额比 v4 更小：v6 候选总量本来就少，配额大了只会把探测名额全给一家。
	v6SourceQuota = 3
	// v6 候选探测上限
	v6MaxCandidates = 6
	// AAAA 应答条数：HE 只会用排在最前的那条先试，给 2 条留一次重试机会。
	v6MaxAnswers = 2
	// 连续全灭多少轮触发熔断
	v6FuseFails = 2
	// 熔断时长
	v6FuseFor = 30 * time.Minute
)

// v6ch 是进程级单例，与 Traffic / Health 同一风格：本程序只有一个加速器实例，
// 而换网时（cmd 层）需要能直接作废它，不必再绕一层字段。
var v6ch = newV6State()

// ResetV6Channel 换网时由 cmd 层在 accel.OnNetworkChanged() 之后调用。
func ResetV6Channel() { v6ch.reset() }

type v6State struct {
	mu        sync.Mutex
	cache     map[string]*entry
	negatives map[string]time.Time
	locks     map[string]*sync.Mutex
	fuseUntil time.Time
	fails     int
	lastOK    time.Time
	resolves  int64
	hits      int64
}

func newV6State() *v6State {
	return &v6State{
		cache:     make(map[string]*entry, 32),
		negatives: make(map[string]time.Time, 16),
		locks:     make(map[string]*sync.Mutex, 16),
	}
}

func (s *v6State) lock(host string) *sync.Mutex {
	s.mu.Lock()
	m, ok := s.locks[host]
	if !ok {
		m = &sync.Mutex{}
		s.locks[host] = m
	}
	s.mu.Unlock()
	return m
}

// fused 报告当前是否处于熔断期。
func (s *v6State) fused() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return time.Now().Before(s.fuseUntil)
}

func (s *v6State) noteOK() {
	s.mu.Lock()
	s.fails = 0
	s.lastOK = time.Now()
	s.mu.Unlock()
}

// noteMiss 记录一轮"一个都没坐实"，达到阈值就熔断。
func (s *v6State) noteMiss() {
	s.mu.Lock()
	s.fails++
	if s.fails >= v6FuseFails && s.fuseUntil.IsZero() {
		s.fuseUntil = time.Now().Add(v6FuseFor)
	}
	s.mu.Unlock()
}

// reset 在换网时调用：熔断、负缓存、地址缓存全部作废。
func (s *v6State) reset() {
	s.mu.Lock()
	s.cache = make(map[string]*entry, 32)
	s.negatives = make(map[string]time.Time, 16)
	s.fuseUntil = time.Time{}
	s.fails = 0
	s.mu.Unlock()
}

// V6Status 给 WebUI / 日志用。
func (a *Accelerator) V6Status() (enabled bool, fuseFor time.Duration, lastOK time.Time) {
	s := v6ch
	s.mu.Lock()
	defer s.mu.Unlock()
	if d := time.Until(s.fuseUntil); d > 0 {
		return false, d, s.lastOK
	}
	return true, 0, s.lastOK
}

// ResolveAAAA 返回某域名实测可用的 v6 地址（最多 v6MaxAnswers 条，按可用性/时延排序）。
// 没有可用 v6、熔断中、或非加速域名时返回 nil —— 调用方据此回 NODATA，
// 客户端会自然退回 A（这就是"不给"的正确表达方式）。
func (a *Accelerator) ResolveAAAA(host string) []net.IP {
	fam := FamilyOf(host)
	if fam == "" {
		return nil
	}
	s := v6ch
	if s.fused() {
		return nil
	}

	s.mu.Lock()
	e, ok := s.cache[host]
	s.mu.Unlock()
	if ok && time.Since(e.at) < e.ttl {
		s.mu.Lock()
		s.hits++
		s.mu.Unlock()
		return e.ips
	}
	if ok && e.ips != nil {
		// 过期但仍在宽限内：先用旧的顶着，后台刷新由下一轮查询完成。
		if time.Since(e.at) < e.ttl+graceTTL {
			go a.computeV6(context.Background(), host, fam)
			return e.ips
		}
	}

	m := s.lock(host)
	if !m.TryLock() {
		// 同域名已有在途探测：直接等它的结果（缓存），不再并发烧一遍流量。
		if ok && e.ips != nil {
			return e.ips
		}
		return nil
	}
	defer m.Unlock()
	return a.computeV6(context.Background(), host, fam)
}

// ResolveAAAAWithin 带预算版本，超时退回缓存（与 v4 的 ResolveWithin 同语义）。
func (a *Accelerator) ResolveAAAAWithin(host string, budget time.Duration) []net.IP {
	ctx, cancel := context.WithTimeout(context.Background(), budget)
	defer cancel()
	type res struct{ ips []net.IP }
	ch := make(chan res, 1)
	go func() { ch <- res{a.ResolveAAAA(host)} }()
	select {
	case r := <-ch:
		if len(r.ips) > 0 {
			return r.ips
		}
	case <-ctx.Done():
	}

	v6ch.mu.Lock()
	defer v6ch.mu.Unlock()
	if e, ok := v6ch.cache[host]; ok && e.ips != nil {
		return e.ips
	}
	return nil
}

func (a *Accelerator) computeV6(ctx context.Context, host string, fam Family) []net.IP {
	s := v6ch
	s.mu.Lock()
	s.resolves++
	s.mu.Unlock()

	cctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()

	dohCh := make(chan []net.IP, 1)
	sysCh := make(chan []net.IP, 1)
	pubCh := make(chan []net.IP, 1)
	go func() {
		ips, err := a.doh.QueryType(cctx, host, TypeAAAA)
		if err != nil {
			a.log.Debugf("AAAA DoH 失败 %s: %v", host, err)
			dohCh <- nil
			return
		}
		dohCh <- ips
	}()
	go func() {
		ips, err := a.bypass.LookupHostType(cctx, host, TypeAAAA)
		if err != nil {
			a.log.Debugf("AAAA 系统解析失败 %s: %v", host, err)
			sysCh <- nil
			return
		}
		sysCh <- ips
	}()
	go func() { pubCh <- a.public.QueryType(cctx, host, TypeAAAA) }()

	fromDoh := <-dohCh
	fromSys := <-sysCh
	fromPub := <-pubCh

	cand := map[string]net.IP{}
	order := make([]string, 0, 12)
	push := func(ip net.IP) {
		if ip == nil || ip.To4() != nil || ip.To16() == nil {
			return
		}
		// 只接受全球可路由的 v6：链路本地 / 唯一本地(fc00::/7) / 环回 一律剔掉。
		if !isGlobalV6(ip) {
			return
		}
		k := ip.String()
		if _, ok := cand[k]; ok {
			return
		}
		cand[k] = ip.To16()
		order = append(order, k)
	}
	pushQuota := func(ips []net.IP, quota int) {
		n := 0
		for _, ip := range ips {
			if n >= quota {
				break
			}
			before := len(order)
			push(ip)
			if len(order) > before {
				n++
			}
		}
	}
	pushQuota(fromDoh, v6SourceQuota)
	pushQuota(fromSys, v6SourceQuota)
	pushQuota(fromPub, v6SourceQuota)

	usable := make([]net.IP, 0, v6MaxCandidates)
	for _, k := range order {
		if a.isBlacklisted(host, k) {
			continue
		}
		usable = append(usable, cand[k])
		if len(usable) >= v6MaxCandidates {
			break
		}
	}

	if len(usable) == 0 {
		// 没有任何 v6 候选：可能是该域名本来就没有 AAAA，也可能是网络拿不到。
		// 记负缓存，但不计入熔断——没有 AAAA 记录不等于没有 v6 出口。
		// 负缓存给 2 分钟而非 v4 的 10 秒：浏览器每个连接都会问一次 AAAA，
		// 无 v6 记录时若 10 秒就重问，等于每个页面白花几 KB 的 DNS 往返。
		// （有候选但全灭才是真正的"网络没 v6"，那条路径有全局熔断兜着。）
		a.log.Debugf("AAAA %s 无 v6 候选，2 分钟内不再问", host)
		a.storeV6(host, nil, 2*time.Minute)
		return nil
	}

	pctx, pcancel := context.WithTimeout(context.Background(), 4*time.Second)
	results := a.probeAll(pctx, host, usable, fam)
	pcancel()

	alive := make([]*Result, 0, len(results))
	for _, r := range results {
		if r != nil && r.Verdict == VerdictAccept && r.ScoreMs > 0 {
			alive = append(alive, r)
		}
	}
	if len(alive) == 0 {
		// 有候选但一条都连不上 → 这就是"网络没有 v6 出口"的特征，计入熔断。
		a.log.Infof("IPv6 全部不可达 %s（候选 %d 条），本轮按无 v6 处理 mode=%s", host, len(usable), ProfileKey())
		s.noteMiss()
		a.storeV6(host, nil, ttlRetry)
		return nil
	}

	s.noteOK()
	sort.Slice(alive, func(i, j int) bool {
		if alive[i].Verified != alive[j].Verified {
			return alive[i].Verified
		}
		return alive[i].ScoreMs < alive[j].ScoreMs
	})
	ips := make([]net.IP, 0, v6MaxAnswers)
	for _, r := range alive {
		ips = append(ips, r.IP)
		if len(ips) >= v6MaxAnswers {
			break
		}
	}
	a.storeV6(host, ips, ProfileTTL())
	a.log.Infof("AAAA %s → %d 条可用（%d 候选，%d 条坐实内容） mode=%s", host, len(ips), len(usable), countVerified(alive), ProfileKey())
	return ips
}

func (a *Accelerator) storeV6(host string, ips []net.IP, ttl time.Duration) {
	v6ch.mu.Lock()
	v6ch.cache[host] = &entry{ips: ips, at: time.Now(), ttl: ttl}
	v6ch.mu.Unlock()
}

func countVerified(rs []*Result) int {
	n := 0
	for _, r := range rs {
		if r.Verified {
			n++
		}
	}
	return n
}

// isGlobalV6 过滤掉不该出现在公网应答里的 v6 地址。
func isGlobalV6(ip net.IP) bool {
	v6 := ip.To16()
	if v6 == nil || ip.To4() != nil {
		return false
	}
	switch {
	case v6.IsLoopback(), v6.IsLinkLocalUnicast(), v6.IsLinkLocalMulticast(), v6.IsInterfaceLocalMulticast():
		return false
	case v6.IsUnspecified(), v6.Equal(net.IPv6zero):
		return false
	case v6.IsMulticast():
		return false
	}
	// fc00::/7 = 唯一本地地址（ULA），公网不可达
	if v6[0]&0xfe == 0xfc {
		return false
	}
	return true
}
