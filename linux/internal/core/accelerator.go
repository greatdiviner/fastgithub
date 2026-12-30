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
	// sourceQuota 单个候选来源最多贡献几条地址，保证多源都有机会进入探测。
	sourceQuota = 8
	// 缓存有效期。60s 太短：预热一退避（空闲 5 分钟起）就必然过期，每个查询都要重探一整轮。
	// 有效期本身在 Profiles（120s / 省流量档 180s）；这里只留宽限与短 TTL。
	graceTTL = 60 * time.Second
	// 探测有结果但一条都没坐实时的短 TTL
	ttlRetry     = 10 * time.Second
	blacklistTTL = 15 * time.Minute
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

	results := a.probeAll(ctx, host, usable, fam)

	// 跨族借用：本族候选为空、或一个都没坐实时，从别的族的地址池借几个按本族规则探。
	// Fastly / Cloudflare 边缘是 anycast + SNI 路由，同一边缘 IP 常同时服务多个族；
	// 只走失败路径、只借 4 个、每条只做 2KB 指纹，成功域名一分钱不多花。
	borrowed := 0
	// 只对本族"有内容指纹、能坐实"的族按未坐实触发；
	// RAW / ASSETS / PAGES 只验 TLS + 证书 SAN，永远不会有 verified，对它们借用等于白花流量。
	canConfirm := len(Rules[fam].Needles) > 0
	if len(usable) == 0 || (canConfirm && !anyVerified(results)) {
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
			results = append(results, a.probeAll(ctx, host, extra, fam)...)
		}
	}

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
		for _, lst := range [][]net.IP{fromSys, fromPub, fromDoh} {
			for _, ip := range lst {
				addF(ip)
			}
		}
		for _, ip := range chosen {
			addF(ip)
		}
		chosen = fallback
	}
	if len(chosen) == 0 {
		ttl = ttlRetry
	}

	if len(chosen) > 0 {
		a.store(host, chosen, ttl)
		a.clearNegative(host)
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
		a.log.Infof("%s → %s  [%d/%d 可用，%s，%s%s]", host, joinIPs(chosen, 3), len(results), len(usable), confirmText, rateText, borrowText)
	} else {
		// 记负缓存：10 秒内同类查询直接走上游转发，不再重探这一轮。
		a.setNegative(host)
		Health.RecordRound(false, false)
		a.log.Warnf("%s 无可用候选（DoH 与种子池均失败），%d 秒内不重探，直接走上游", host, int(ProfileNegativeTTL().Seconds()))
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
	if len(top) > ProfileRateCandidates() {
		top = top[:ProfileRateCandidates()]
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
			again := a.prober.ProbeRate(ctx, host, old.IP, fam, rateBytesFor(old))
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

// rateBytesFor 按探测阶段（2KB 指纹）实测速率分档决定测速读多少字节。
// 慢链路上读 32KB 要好几秒、大概率超时，测出来的是"超时"不是"慢"，等于白花 32KB；
// 这类链路 8KB 足够排先后。净省：慢网省 3/4，中速省一半。
func rateBytesFor(r *Result) int {
	switch {
	case r.RateKbps <= 0:
		return 16 * 1024
	case r.RateKbps < 150:
		return 8 * 1024
	case r.RateKbps < 800:
		return 16 * 1024
	default:
		return ProfileRateProbeBytes()
	}
}

// reorderDiverse 按 /24 把前两条错开；后面顺序原样保留。零流量。
func reorderDiverse(ips []net.IP) []net.IP {
	if len(ips) < 2 {
		return ips
	}
	out := make([]net.IP, 0, len(ips))
	out = append(out, ips[0])
	first24 := subnet24(ips[0])
	var second net.IP
	for _, ip := range ips {
		if subnet24(ip) != first24 {
			second = ip
			break
		}
	}
	if second != nil {
		out = append(out, second)
	}
	for _, ip := range ips {
		dup := false
		for _, o := range out {
			if o.Equal(ip) {
				dup = true
				break
			}
		}
		if !dup {
			out = append(out, ip)
		}
	}
	return out
}

func subnet24(ip net.IP) string {
	v4 := ip.To4()
	if v4 == nil {
		return ip.String()
	}
	return fmt.Sprintf("%d.%d.%d", v4[0], v4[1], v4[2])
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
