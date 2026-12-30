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
	// public 是 dig 式公共明文 53（候选补充来源，与 Android 同口径）
	public *PlainDns

	cache     map[string]*entry
	locks     map[string]*sync.Mutex
	cacheMu   sync.Mutex
	blacklist map[string]time.Time
	blMu      sync.Mutex

	// negatives 负缓存：这个域名刚探过、确实一个能用的都没有，10s 内不再重探。
	// 否则探测全灭的域名会被上层每问一次就重探 24 个候选，一秒能烧几百 KB，结果还是回退上游。
	negatives map[string]time.Time
	// staleHosts 刚过期、等后台补刷一轮的域名（stale-while-revalidate）。
	staleHosts map[string]struct{}

	probeSem chan struct{}
	// singleflight 的互斥表本身也需要一把锁
	locksMu sync.Mutex

	// confirmed 是"已坐实结论"的轮换复验账本（host → 按排名排好的结果）。
	// 有了它，每轮只需要复验首选 + 轮换几条最老的 + 少量探索，不必把整池 24 个重探一遍。
	confMu    sync.Mutex
	confirmed map[string][]*Result
	roundSeq  map[string]int
	// 成功探测的握手时延 EWMA（毫秒），给自适应 DNS 预算用。
	latMu   sync.Mutex
	latEWMA float64

	// 探测压力闸：对端在对我们说"太频繁了"（429/403/503/风控页）时的全局退避。
	// 同一个出口 IP 上一轮探测会连打十几个握手，共享出口（公司/校园/大 NAT 的 WiFi）
	// 上很容易撞到 GitHub 的匿名配额；旧逻辑把 403 当"IP 坏了"拉黑 15 分钟、
	// 还升级成整池补探，于是越探越封，最后只剩被污染的上游答案。
	thMu       sync.Mutex
	thUntil    time.Time
	thHits     int
	thLoggedAt time.Time

	// rateMemo：IP → (kbps, at)。吞吐是"IP + 出口链路"的属性而不是域名属性，
	// github.com / api.github.com / codeload 常落同一批边缘 IP，各下一遍 24KB 完全重复。
	rateMu   sync.Mutex
	rateMemo map[string]rateMemoEntry
}

type rateMemoEntry struct {
	kbps int
	at   time.Time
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

// Throttled 是否正处在"被限流"的退避窗口里（预热节奏与探测计划都据此降压力）。
func (a *Accelerator) Throttled() bool {
	a.thMu.Lock()
	defer a.thMu.Unlock()
	return time.Now().Before(a.thUntil)
}

// noteThrottle 对端在限流/封禁：指数退避（5→10→20→30 分钟封顶）。
func (a *Accelerator) noteThrottle() {
	a.thMu.Lock()
	a.thHits++
	level := a.thHits - 1
	if level > 3 {
		level = 3
	}
	d := throttleBaseMs << uint(level)
	if d > throttleMaxMs {
		d = throttleMaxMs
	}
	a.thUntil = time.Now().Add(d)
	a.thMu.Unlock()
}

// notePressureOK 一轮既没被限流、又坐实了结论：压力正常，逐步恢复全量探测。
func (a *Accelerator) notePressureOK() {
	a.thMu.Lock()
	if a.thHits > 0 {
		a.thHits--
	}
	if a.thHits == 0 {
		a.thUntil = time.Time{}
	}
	a.thMu.Unlock()
}

// memoRate 取某 IP 的测速结论（TTL 内有效）。
func (a *Accelerator) memoRate(ip string) (int, time.Time, bool) {
	a.rateMu.Lock()
	defer a.rateMu.Unlock()
	m, ok := a.rateMemo[ip]
	if !ok {
		return 0, time.Time{}, false
	}
	if time.Since(m.at) >= ProfileRateTTL() {
		return 0, time.Time{}, false
	}
	return m.kbps, m.at, true
}

func (a *Accelerator) putRate(ip string, kbps int, at time.Time) {
	a.rateMu.Lock()
	a.rateMemo[ip] = rateMemoEntry{kbps: kbps, at: at}
	a.rateMu.Unlock()
}

// logThrottleState 一个退避窗口只打一条，不在每轮每域名上刷屏。
func (a *Accelerator) logThrottleState(throttledRound, throttledNow bool) {
	a.thMu.Lock()
	hits, until, loggedAt := a.thHits, a.thUntil, a.thLoggedAt
	if throttledRound && !loggedAt.Equal(until) {
		a.thLoggedAt = until
	}
	if !throttledNow && !loggedAt.IsZero() {
		a.thLoggedAt = time.Time{}
	}
	a.thMu.Unlock()
	if throttledRound && !loggedAt.Equal(until) {
		sec := int(time.Until(until).Seconds())
		if sec < 0 {
			sec = 0
		}
		a.log.Warnf("探测被限流（429/403/503）：对端在掐探测频率（累计 %d 次），已降到最低压力 %ds，期间沿用已坐实结论 mode=%s", hits, sec, ProfileKey())
	} else if !throttledNow && !loggedAt.IsZero() {
		a.log.Infof("限流解除：恢复常规探测压力 mode=%s", ProfileKey())
	}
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
	// verified 表示这份答案来自"至少一条坐实结果"的选路（落盘时只持久化这类）。
	verified bool
}

// 与 Windows / Android 版一致的参数：改任何一项都要同步三端文档。
const (
	probeParallel = 12
	// sourceQuota 单个候选来源最多贡献几条地址，保证多源都有机会进入探测。
	sourceQuota = 8
	// 缓存有效期。60s 太短：预热一退避（空闲 5 分钟起）就必然过期，每个查询都要重探一整轮。
	// 有效期本身在 Profiles（120s / 省流量档 180s）；这里只留宽限与短 TTL。
	graceTTL = 60 * time.Second
	// 探测有结果但一条都没坐实时的短 TTL
	ttlRetry     = 10 * time.Second
	blacklistTTL = 15 * time.Minute
	// 被限流后的第一次退避 5 分钟，之后翻倍，30 分钟封顶。
	throttleBaseMs = 5 * time.Minute
	throttleMaxMs  = 30 * time.Minute
	// 被限流期间冷启动只探 2 个（够验证"是不是真的全封了"，又不继续加压）。
	coldThrottleBatch = 2
	// DNS 线程预算：必须显著小于客户端常见的 5s 重试间隔。
	defaultBudget = 900 * time.Millisecond

	// 定量测速只对握手最快的这几个做：并发测速会互相抢带宽，
	// 12 个一起测出来的只是"分配后的份额"，不是各自的真实链路能力。
	// 测速字节数：32KB 足够跨过 TCP 慢启动，再大就成了替用户预下载。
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
		public:       NewPlainDns(),
		cache:        make(map[string]*entry, 128),
		locks:        make(map[string]*sync.Mutex, 32),
		blacklist:    make(map[string]time.Time, 64),
		negatives:    make(map[string]time.Time, 32),
		staleHosts:   map[string]struct{}{},
		probeSem:     make(chan struct{}, probeParallel),
		confirmed:    make(map[string][]*Result, 16),
		roundSeq:     make(map[string]int, 16),
		rateMemo:     make(map[string]rateMemoEntry, 64),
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
	// 刚过期但还在宽限内：先给旧答案（客户端立刻能连），并把域名记进待补刷集合。
	// 这样"过期那一刻"不用走满 DNS 预算，也不用为一个域名重探一整套预热域名。
	if ips, ok := a.cachedStale(host); ok {
		a.markStale(host)
		return ips
	}
	if a.isNegative(host) {
		return nil
	}

	lock := a.hostLock(host)
	lock.Lock()
	defer lock.Unlock()

	// 拿锁后再查一次：并发查询应当共享同一份结果。
	if ips, ok := a.cached(host); ok {
		return ips
	}
	if ips, ok := a.cachedStale(host); ok {
		a.markStale(host)
		return ips
	}
	if a.isNegative(host) {
		return nil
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

	// 三路候选来源必须并发：DNS 应答预算只有 ~1s，串行问完（DoH + 系统 + 公共）
	// 冷启动必然超预算、直接回空；并发后总耗时约等于最慢的那一路。
	dohCh := make(chan []net.IP, 1)
	sysCh := make(chan []net.IP, 1)
	pubCh := make(chan []net.IP, 1)
	go func() {
		ips, err := a.doh.Query(ctx, host)
		if err != nil {
			a.log.Debugf("DoH 失败 %s: %v", host, err)
			dohCh <- nil
			return
		}
		dohCh <- ips
	}()
	// 系统上游解析器：DoH 在国内对部分域名返回空时，这里给出的往往就是
	// "关掉加速时能用的那个答案"。
	go func() {
		ips, err := a.bypass.LookupHost(ctx, host)
		if err != nil {
			a.log.Debugf("系统解析失败 %s: %v", host, err)
			sysCh <- nil
			return
		}
		sysCh <- ips
	}()
	// dig 式公共解析器（明文 53）：不同解析器看到的边缘不同，只信一路会漏地址；
	// 被污染的地址会在后面的 TLS / 内容指纹校验里被剔掉。
	go func() { pubCh <- a.public.Query(ctx, host) }()

	fromDoh := <-dohCh
	fromSys := <-sysCh
	fromPub := <-pubCh
	if len(fromDoh) > 0 {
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
	// 每个来源单独设配额：否则一个给出 10 条地址的解析器会挤满候选位，
	// 探测名额（maxCandidates）被它独占，其它来源的地址根本排不上队。
	pushQuota := func(ips []net.IP, quota int) {
		n := 0
		for _, ip := range ips {
			if n >= quota {
				break
			}
			if ip == nil || ip.To4() == nil {
				continue
			}
			push(ip)
			n++
		}
	}
	pushQuota(fromDoh, sourceQuota)
	pushQuota(fromSys, sourceQuota)
	pushQuota(fromPub, sourceQuota)
	pushQuota(a.pool.Snapshot(fam), sourceQuota)
	if old := a.stale(host); len(old) > 0 {
		pushQuota(old, 4)
	}

	var usable []net.IP
	for _, k := range order {
		if a.isBlacklisted(host, k) {
			continue
		}
		usable = append(usable, cand[k])
		if len(usable) >= ProfileMaxCandidates() {
			break
		}
	}

	// 压力闸：上一次探测被对端限流/封禁时，这一轮只做最小复验，绝不再加压。
	throttling := a.Throttled()

	canConfirm := len(Rules[fam].Needles) > 0
	trustedFn := func(r *Result) bool {
		if r == nil {
			return false
		}
		if !canConfirm {
			return r.Verdict == VerdictAccept
		}
		return r.Verified
	}

	// ---- 轮换复验计划（1.0.12）----
	// 冷启动：整池探一遍。此后每轮只做三件事：
	//   ① 首选 IP 当场复验一次（保证"首选可用率"账本每轮都是真验过的）；
	//   ② 其余已坐实结论里最老的几条轮换复验（预算内），新鲜的直接沿用；
	//   ③ 少量探索没坐实过的新候选（池子健康时隔轮才探 1 个）。
	now := time.Now()
	prev := a.confirmedList(host)
	// 只验 TLS+SAN 的族（RAW / ASSETS / PAGES）没有内容指纹可比，结论衰减慢，复验周期按 2 倍算。
	hasHTTPRule := func() bool {
		r, ok := Rules[fam]
		return ok && !r.SkipHTTP()
	}()
	confirmTTL := ProfileConfirmTTLFor(hasHTTPRule)
	var probeIPs []net.IP
	probed := map[string]bool{}
	rateEligible := map[string]bool{}
	var carried []*Result

	addProbe := func(ip net.IP, rate bool) {
		if ip == nil {
			return
		}
		v4 := ip.To4()
		if v4 == nil {
			return
		}
		k := v4.String()
		if a.isBlacklisted(host, k) {
			return
		}
		if probed[k] {
			if rate {
				rateEligible[k] = true
			}
			return
		}
		if len(probeIPs) >= ProfileMaxCandidates() {
			return
		}
		probed[k] = true
		probeIPs = append(probeIPs, v4)
		if rate {
			rateEligible[k] = true
		}
	}

	if len(prev) == 0 {
		// 冷启动：先只探第一批（标准 6 / 省流量 4）。DNS 一次只回 6 条，
		// 探到 6 条坐实就够用；不够再补第二批，剩下的交给后续轮次的探索。
		// 被限流期间只探 2 条、不测速：只为确认"现在还是不是全被封着"。
		batch := ProfileColdStartBatch()
		if throttling {
			batch = coldThrottleBatch
		}
		for i, ip := range usable {
			if i >= batch {
				break
			}
			addProbe(ip, !throttling)
		}
	} else {
		// ① 首选
		if p0 := prev[0]; p0 != nil && p0.IP != nil {
			needRate := !throttling && (p0.RateKbps == 0 || p0.RateAt.IsZero() || now.Sub(p0.RateAt) > ProfileRateTTL())
			addProbe(p0.IP, needRate)
		}
		if throttling {
			// 被限流：其余已坐实结论全部沿用（不再握手），也不探索新候选、不借用、不整池补探。
			for _, r := range prev {
				if r != nil && r.IP != nil && (prev[0] == nil || r != prev[0]) {
					carried = append(carried, r)
				}
			}
		} else {

		// ② 其余已坐实：按 VerifiedAt 最老的先排
		others := make([]*Result, 0, len(prev))
		for _, r := range prev {
			if r == nil || r.IP == nil || (prev[0] != nil && r == prev[0]) {
				continue
			}
			others = append(others, r)
		}
		sort.SliceStable(others, func(i, j int) bool { return others[i].VerifiedAt.Before(others[j].VerifiedAt) })
		reverifyBudget := ProfileReverifyPerRound() - len(probeIPs)
		if reverifyBudget < 0 {
			reverifyBudget = 0
		}
		reverified, freshCount := 0, 0
		for _, r := range others {
			if a.isBlacklisted(host, r.IP.String()) {
				continue
			}
			age := now.Sub(r.VerifiedAt)
			expired := age > confirmTTL
			oldEnough := age > confirmTTL/2
			if expired || (oldEnough && reverified < reverifyBudget) {
				before := len(probeIPs)
				addProbe(r.IP, false) // 复验不重新测速：RateKbps 沿用，够用
				if len(probeIPs) > before {
					reverified++
				}
				continue
			}
			carried = append(carried, r)
			freshCount++
		}
		// ③ 探索新候选
		seq := a.nextRound(host)
		budget := ProfileDiscoverPerRound()
		if freshCount+reverified >= ProfileDiscoverHealthy {
			budget = 1
			if seq%2 == 1 {
				budget = 0 // 池子健康：隔轮探索
			}
		}
		explored := 0
		for _, ip := range usable {
			if explored >= budget || len(probeIPs) >= ProfileMaxCandidates() {
				break
			}
			k := ip.String()
			if probed[k] || a.isBlacklisted(host, k) {
				continue
			}
			inPrev := false
			for _, r := range prev {
				if r != nil && r.IP != nil && r.IP.Equal(ip) {
					inPrev = true
					break
				}
			}
			if inPrev {
				continue
			}
			addProbe(ip, true)
			explored++
		}
		}
	}

	results := a.probeAllRated(ctx, host, probeIPs, fam, rateEligible)
	results = append(results, carried...)

	// 冷启动缺额补齐：第一批坐实不足 6 条时再补探第二批（最多补两波），
	// 而不是一开始就把整池候选全探一遍。
	throttledNow := a.Throttled()
	throttledRound := false
	for _, r := range results {
		if r != nil && r.Throttled {
			throttledRound = true
			break
		}
	}
	if len(prev) == 0 && !throttledNow {
		for wave := 0; wave < 2 && countTrusted(results, trustedFn) < ProfileDiscoverHealthy; wave++ {
			batch := ProfileColdStartBatch()
			var next []net.IP
			rateSet := map[string]bool{}
			for _, ip := range usable {
				if len(next) >= batch {
					break
				}
				k := ip.String()
				if probed[k] || a.isBlacklisted(host, k) {
					continue
				}
				probed[k] = true
				next = append(next, ip)
				rateSet[k] = true
			}
			if len(next) == 0 {
				break
			}
			results = append(results, a.probeAllRated(ctx, host, next, fam, rateSet)...)
		}
	}

	// 本轮一条可信结论都没有（首选挂了 / 轮换全灭 / 冷启动全灭）→ 立即整池补探，
	// 与原行为一致，失败路径上的流量该花就花。
	if !anyTrusted(results, trustedFn) && !throttledNow {
		var rest []net.IP
		re := map[string]bool{}
		for _, ip := range usable {
			k := ip.String()
			if probed[k] || a.isBlacklisted(host, k) {
				continue
			}
			probed[k] = true
			rest = append(rest, ip)
			re[k] = true
		}
		if len(rest) > 0 {
			results = append(results, a.probeAllRated(ctx, host, rest, fam, re)...)
		}
	}

	// 跨族借用：本族候选为空、或一个都没坐实时，从别的族的地址池借几个按本族规则探。
	// Fastly / Cloudflare 边缘是 anycast + SNI 路由，同一边缘 IP 常同时服务多个族；
	// 只走失败路径、按档位上限借用（标准 3 / 省流量 2）、每条只做 1KB 指纹，成功域名一分钱不多花。
	borrowed := 0
	if !throttledNow && (len(usable) == 0 || (canConfirm && !anyVerified(results))) {
		var extra []net.IP
		for _, ip := range a.borrowIPs(fam) {
			if a.isBlacklisted(host, ip.String()) {
				continue
			}
			extra = append(extra, ip)
			if len(extra) >= ProfileBorrowMax() {
				break
			}
		}
		if len(extra) > 0 {
			borrowed = len(extra)
			results = append(results, a.probeAllRated(ctx, host, extra, fam, nil)...)
		}
	}

	// 测速平滑：同一 IP 的新测速结果与上一轮加权（2 新 1 旧），单次抖动不该让排名乱跳。
	priorByIP := map[string]*Result{}
	for _, r := range prev {
		if r != nil && r.IP != nil {
			priorByIP[r.IP.String()] = r
		}
	}
	for _, r := range results {
		if r == nil || r.IP == nil || r.RateAt.IsZero() {
			continue // 沿用（carried）的结果没有新测速，不动
		}
		if p := priorByIP[r.IP.String()]; p != nil && p.RateKbps > 0 {
			r.RateKbps = (p.RateKbps + 2*r.RateKbps) / 3
		}
	}

	// 排序优先级：内容坐实 > 实测吞吐 > 握手时延。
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

	// 首选迟滞：上一轮首选这轮仍坐实、且吞吐没跌到最佳的 60% 以下，就继续让它排第一。
	// 避免"首选每轮换人"——每换一次都要多测一次速，连通率账本也会变成噪声。
	if len(prev) > 0 && prev[0] != nil && prev[0].IP != nil {
		bestRate := 0
		for _, r := range results {
			if trustedFn(r) && r.RateKbps > bestRate {
				bestRate = r.RateKbps
			}
		}
		pk := prev[0].IP.String()
		for i := 1; i < len(results); i++ {
			r := results[i]
			if r.IP.String() == pk && trustedFn(r) && (bestRate == 0 || r.RateKbps*10 >= bestRate*6) {
				copy(results[1:i+1], results[0:i])
				results[0] = r
				break
			}
		}
	}

	chosen := make([]net.IP, 0, len(results))
	for _, r := range results {
		chosen = append(chosen, r.IP)
	}
	// 前两条不能落在同一个 /24：同机房的同一段地址会一起挂，客户端拿两条去试只是把失败重复一遍。
	chosen = reorderDiverse(chosen)
	ttl := ProfileTTL()
	if !anyVerified(results) {
		// 一个都没坐实：按"离你最近的真实解析器"兜底——系统的 > 公共的 > 加密 DoH 的 > 未测速结果。
		// 关掉加速时用的就是系统解析器的答案，所以它比我们瞎猜的 DoH 结果可信。
		fallback := make([]net.IP, 0, 32)
		seenF := map[string]struct{}{}
		addF := func(ip net.IP) {
			if ip == nil || ip.To4() == nil {
				return
			}
			k := ip.String()
			if _, ok := seenF[k]; ok {
				return
			}
			seenF[k] = struct{}{}
			fallback = append(fallback, ip.To4())
		}
		if throttledNow && len(prev) > 0 {
			// 被限流：上一轮已坐实的答案 > 本轮探测结果 > 解析器原始答案。
			// 上游解析器在污染网络里给的地址本就是错的，把它排前面正是"WiFi 打不开 GitHub"的直接原因。
			for _, r := range prev {
				if r != nil && r.IP != nil {
					addF(r.IP)
				}
			}
			for _, ip := range chosen {
				addF(ip)
			}
		}
		for _, lst := range [][]net.IP{fromSys, fromPub, fromDoh} {
			for _, ip := range lst {
				addF(ip)
			}
		}
		if !(throttledNow && len(prev) > 0) {
			for _, ip := range chosen {
				addF(ip)
			}
		}
		chosen = fallback
	}
	if len(chosen) == 0 {
		ttl = ttlRetry
	}

	if len(chosen) > 0 {
		a.store(host, chosen, ttl, anyTrusted(results, trustedFn))
		a.clearNegative(host)
		// 刷新颖换账本：只留可信结果，按本轮最终顺序
		if anyTrusted(results, trustedFn) {
			byIP := map[string]*Result{}
			for _, r := range results {
				if trustedFn(r) {
					byIP[r.IP.String()] = r
				}
			}
			next := make([]*Result, 0, len(chosen))
			for _, ip := range chosen {
				if r, ok := byIP[ip.String()]; ok {
					next = append(next, r)
				}
			}
			a.setConfirmed(host, next)
		} else {
			a.setConfirmed(host, nil)
		}
		// 连通率账本：这一轮给出的首选 IP 有没有被坐实（无内容指纹的族=TLS+SAN 通过）
		first := chosen[0]
		var r0 *Result
		for _, r := range results {
			if r.IP.Equal(first) {
				r0 = r
				break
			}
		}
		Health.RecordRound(true, r0 != nil && (r0.Verified || !canConfirm))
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
		borrowText := ""
		if borrowed > 0 {
			borrowText = fmt.Sprintf("，借用 %d", borrowed)
		}
		confirmText := "仅验 TLS+证书"
		if canConfirm {
			confirmText = fmt.Sprintf("内容确认 %d", confirmed)
		}
		a.logThrottleState(throttledRound, throttledNow)
		if !throttledRound && anyTrusted(results, trustedFn) {
			a.notePressureOK()
		}
		a.log.Infof("%s → %s  [%d 可用，本轮测 %d，%s，%s%s] mode=%s", host, joinIPs(chosen, 3), len(results), len(probeIPs), confirmText, rateText, borrowText, ProfileKey())
	} else {
		// 记负缓存：10 秒内同类查询直接走上游转发，不再重探这一轮。
		a.setNegative(host)
		Health.RecordRound(false, false)
		a.log.Warnf("%s 无可用候选（DoH 与种子池均失败），%d 秒内不重探，直接走上游 mode=%s", host, int(ProfileNegativeTTL().Seconds()), ProfileKey())
	}
	return chosen
}

// probeAll 是 probeAllRated 的无测速包装（IPv6 通道等只做校验的调用方沿用这个签名）。
func (a *Accelerator) probeAll(ctx context.Context, host string, ips []net.IP, fam Family) []*Result {
	return a.probeAllRated(ctx, host, ips, fam, nil)
}

func (a *Accelerator) probeAllRated(ctx context.Context, host string, ips []net.IP, fam Family, rateEligible map[string]bool) []*Result {
	if len(ips) == 0 {
		return nil
	}
	type dialed struct {
		ip   net.IP
		conn net.Conn
		ms   int64
	}
	var wg sync.WaitGroup
	var mu sync.Mutex
	dials := make([]dialed, 0, len(ips))

	// 第一段：只做 TCP 建连（零应用层字节）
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
			conn, ms, err := dialIP(ctx, ip)
			if err != nil {
				a.blacklistIP(host, ip.String())
				return
			}
			mu.Lock()
			dials = append(dials, dialed{ip, conn, ms})
			mu.Unlock()
		}()
	}
	wg.Wait()

	// 按建连耗时挑出值得定量测速的几个；它们与校验共用同一条 TCP 连接，
	// 不再像旧版那样重开一次 TCP+TLS（省掉一整个握手）。
	rateSet := map[string]bool{}
	if rateEligible != nil && len(dials) >= 2 {
		sorted := make([]dialed, len(dials))
		copy(sorted, dials)
		sort.Slice(sorted, func(i, j int) bool { return sorted[i].ms < sorted[j].ms })
		for _, d := range sorted {
			if len(rateSet) >= ProfileRateCandidates() {
				break
			}
			k := d.ip.String()
			if rateEligible[k] {
				// 这个 IP 刚在别的域名上测过速 → 直接沿用，不再重复下一遍 24/16KB
				if _, _, ok := a.memoRate(k); ok {
					continue
				}
				rateSet[k] = true
			}
		}
	}

	// 第二段：在已建好的连接上 TLS + HTTP 校验（测速对象顺带多读点到 rateBytes）
	out := make([]*Result, 0, len(dials))
	for _, d := range dials {
		d := d
		wg.Add(1)
		go func() {
			defer wg.Done()
			select {
			case a.probeSem <- struct{}{}:
				defer func() { <-a.probeSem }()
			case <-ctx.Done():
				d.conn.Close()
				return
			}
			rateBytes := 0
			if rateSet[d.ip.String()] {
				rateBytes = ProfileRateProbeBytes()
			}
			r := a.prober.ProbeConn(ctx, host, d.ip, fam, d.conn, d.ms, rateBytes)
			if r == nil {
				a.blacklistIP(host, d.ip.String())
				return
			}
			mu.Lock()
			out = append(out, r)
			mu.Unlock()
		}()
	}
	wg.Wait()
	throttled := 0
	for _, r := range out {
		a.noteLatency(r.ScoreMs)
		if r.Throttled {
			throttled++
		}
		if r.RateKbps > 0 && !r.RateAt.IsZero() {
			a.putRate(r.IP.String(), r.RateKbps, r.RateAt)
		}
	}
	// 被限流的结果不拉黑（上面只在 r == nil 时拉黑）：这里只记"对端在掐我们"。
	if throttled > 0 {
		a.noteThrottle()
	}
	for _, r := range out {
		if r.RateKbps > 0 {
			continue
		}
		if kbps, at, ok := a.memoRate(r.IP.String()); ok {
			r.RateKbps = kbps
			r.RateAt = at
		}
	}
	return out
}

// RefreshWarm 供 60 秒循环调用：同步 meta（6h 节流）+ 强制刷新预热域名。
func (a *Accelerator) RefreshWarm() {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := a.meta.Sync(ctx, a.pool, false); err != nil {
		a.log.Debugf("meta 同步跳过：%v", err)
	}
	for _, h := range ProfileWarmHosts() {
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

	a.cacheMu.Lock()
	a.negatives = make(map[string]time.Time, 32)
	a.staleHosts = map[string]struct{}{}
	a.cacheMu.Unlock()

	a.confMu.Lock()
	a.confirmed = make(map[string][]*Result, 16)
	a.roundSeq = make(map[string]int, 16)
	a.confMu.Unlock()
	a.latMu.Lock()
	a.latEWMA = 0
	a.latMu.Unlock()
	// 换了出口 IP，限流压力与测速账本一并重来：新出口可能根本不被限流。
	a.thMu.Lock()
	a.thHits = 0
	a.thUntil = time.Time{}
	a.thLoggedAt = time.Time{}
	a.thMu.Unlock()
	a.rateMu.Lock()
	a.rateMemo = make(map[string]rateMemoEntry, 64)
	a.rateMu.Unlock()
	a.clearPoolCacheFile()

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

// cachedStale 在"过期但未超出宽限"时返回旧答案。
func (a *Accelerator) cachedStale(host string) ([]net.IP, bool) {
	a.cacheMu.Lock()
	defer a.cacheMu.Unlock()
	e, ok := a.cache[host]
	if !ok || time.Since(e.at) > e.ttl+graceTTL {
		return nil, false
	}
	return e.ips, true
}

func (a *Accelerator) markStale(host string) {
	a.cacheMu.Lock()
	if a.staleHosts == nil {
		a.staleHosts = map[string]struct{}{}
	}
	a.staleHosts[host] = struct{}{}
	a.cacheMu.Unlock()
}

// ConsumeStaleHosts 取走并清空"等补刷"的域名。
func (a *Accelerator) ConsumeStaleHosts() []string {
	a.cacheMu.Lock()
	defer a.cacheMu.Unlock()
	if len(a.staleHosts) == 0 {
		return nil
	}
	out := make([]string, 0, len(a.staleHosts))
	for h := range a.staleHosts {
		out = append(out, h)
	}
	a.staleHosts = map[string]struct{}{}
	return out
}

// RefreshHosts 只补刷指定域名（stale-while-revalidate 的后台那半），不跑一整套预热域名。
func (a *Accelerator) RefreshHosts(hosts []string) {
	for _, h := range hosts {
		a.dropCache(h)
		func() {
			defer func() { _ = recover() }()
			a.Resolve(h)
		}()
	}
}

func (a *Accelerator) isNegative(host string) bool {
	a.cacheMu.Lock()
	defer a.cacheMu.Unlock()
	at, ok := a.negatives[host]
	if !ok {
		return false
	}
	if time.Since(at) >= ProfileNegativeTTL() {
		delete(a.negatives, host)
		return false
	}
	return true
}

func (a *Accelerator) setNegative(host string) {
	a.cacheMu.Lock()
	if a.negatives == nil {
		a.negatives = map[string]time.Time{}
	}
	a.negatives[host] = time.Now()
	a.cacheMu.Unlock()
}

func (a *Accelerator) clearNegative(host string) {
	a.cacheMu.Lock()
	delete(a.negatives, host)
	a.cacheMu.Unlock()
}

// reorderDiverse 按 /24 分组轮转：先每组各取一条，再回头取第二、第三条。
// 客户端会按顺序/并行重试，前几条落在不同 /24 才真正分散"同一段地址一起挂"的风险。
// 零流量：只重排已有结果。
func reorderDiverse(ips []net.IP) []net.IP {
	if len(ips) < 2 {
		return ips
	}
	idx := map[string]int{}
	var groups [][]net.IP
	for _, ip := range ips {
		k := subnet24(ip)
		if i, ok := idx[k]; ok {
			groups[i] = append(groups[i], ip)
		} else {
			idx[k] = len(groups)
			groups = append(groups, []net.IP{ip})
		}
	}
	out := make([]net.IP, 0, len(ips))
	for {
		added := false
		for _, g := range groups {
			if len(g) > 0 {
				out = append(out, g[0])
				g = g[1:]
				added = true
			}
		}
		if !added {
			break
		}
		// 把每组剩余的部分写回（切片头更新）
		for i := range groups {
			if len(groups[i]) > 0 {
				groups[i] = groups[i][1:]
			}
		}
	}
	return out
}

// DiversifyAnswers 供自检/测试调用：对外的 /24 轮转重排入口。
func DiversifyAnswers(ips []net.IP) []net.IP { return reorderDiverse(ips) }

func subnet24(ip net.IP) string {
	v4 := ip.To4()
	if v4 == nil {
		return ip.String()
	}
	return fmt.Sprintf("%d.%d.%d", v4[0], v4[1], v4[2])
}

// anyTrusted 有没有任何一条"可信结论"（有指纹族=内容坐实；无指纹族=TLS+SAN 通过）。
func countTrusted(results []*Result, fn func(*Result) bool) int {
	n := 0
	for _, r := range results {
		if fn(r) {
			n++
		}
	}
	return n
}

func anyTrusted(results []*Result, fn func(*Result) bool) bool {
	for _, r := range results {
		if fn(r) {
			return true
		}
	}
	return false
}

// confirmedList 取某域名的已坐实账本副本（按上轮排名顺序）。
func (a *Accelerator) confirmedList(host string) []*Result {
	a.confMu.Lock()
	defer a.confMu.Unlock()
	src := a.confirmed[host]
	if len(src) == 0 {
		return nil
	}
	out := make([]*Result, len(src))
	copy(out, src)
	return out
}

func (a *Accelerator) setConfirmed(host string, rs []*Result) {
	a.confMu.Lock()
	if len(rs) == 0 {
		delete(a.confirmed, host)
	} else {
		a.confirmed[host] = rs
	}
	a.confMu.Unlock()
}

func (a *Accelerator) nextRound(host string) int {
	a.confMu.Lock()
	defer a.confMu.Unlock()
	n := a.roundSeq[host]
	a.roundSeq[host] = n + 1
	return n
}

// noteLatency 记录一次成功探测的握手时延（EWMA），供自适应预算使用。
func (a *Accelerator) noteLatency(ms int64) {
	if ms <= 0 || ms > 3000 {
		return
	}
	a.latMu.Lock()
	if a.latEWMA == 0 {
		a.latEWMA = float64(ms)
	} else {
		a.latEWMA = 0.7*a.latEWMA + 0.3*float64(ms)
	}
	a.latMu.Unlock()
}

// BudgetFor 按实测握手时延放宽 DNS 应答预算：弱网不再把真可用的 IP 误判成不可用。
func (a *Accelerator) BudgetFor(base time.Duration) time.Duration {
	a.latMu.Lock()
	e := a.latEWMA
	a.latMu.Unlock()
	if e <= 0 {
		return base
	}
	return ProfileAdaptiveBudget(base, time.Duration(e)*time.Millisecond)
}

// anyVerified 有没有任何一个候选被内容指纹坐实。
func anyVerified(results []*Result) bool {
	for _, r := range results {
		if r.Verified {
			return true
		}
	}
	return false
}

// borrowIPs 从"其它族"的地址池借候选：本族没可用地址时，同一边缘往往还能服务别的族。
func (a *Accelerator) borrowIPs(fam Family) []net.IP {
	out := make([]net.IP, 0, ProfileBorrowMax())
	seen := map[string]struct{}{}
	for _, f := range AllFamilies {
		if f == fam {
			continue
		}
		for _, ip := range a.pool.Snapshot(f) {
			k := ip.String()
			if _, ok := seen[k]; ok {
				continue
			}
			seen[k] = struct{}{}
			out = append(out, ip)
			if len(out) >= ProfileBorrowMax() {
				return out
			}
		}
	}
	return out
}

func (a *Accelerator) stale(host string) []net.IP {
	a.cacheMu.Lock()
	defer a.cacheMu.Unlock()
	if e, ok := a.cache[host]; ok {
		return e.ips
	}
	return nil
}

func (a *Accelerator) store(host string, ips []net.IP, ttl time.Duration, verified bool) {
	a.cacheMu.Lock()
	a.cache[host] = &entry{ips: ips, at: time.Now(), ttl: ttl, verified: verified}
	a.cacheMu.Unlock()
	if verified {
		a.savePoolCache()
	}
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
