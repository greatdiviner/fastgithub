package core

import (
	"bufio"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"
	"time"
)

// Result 是一次成功探测的结论。
type Result struct {
	IP      net.IP
	TCPMs   int64
	TLSMs   int64
	ScoreMs int64 // tcp + tls
	Code    int   // HTTP 校验状态码，0 表示未做/未读到
	Verdict Verdict
	// Verified 表示内容指纹真的命中了：不光状态行对，还真读到了该族应有的内容。
	// false 不代表不可用（可能只是 body 没读全），只代表"没坐实"。
	Verified bool
	// RateKbps 是实测下载速率（kbps），0 表示只做了握手 + 1KB 校验、没测。
	// 单位换算：bytes*8 / ms 就是 kbps（1 bit/ms = 1 kbps）。
	RateKbps int
	// VerifiedAt 是"最近一次坐实（内容指纹命中 / 无指纹族的 TLS+SAN 通过）"的时刻；
	// 轮换复验靠它判断某条结论还能信多久。
	VerifiedAt time.Time
	// RateAt 是"最近一次定量测速"的时刻；TTL 内不再重新下载测速。
	RateAt time.Time
	// Throttled 表示对端在限流/封禁我们，而不是这个 IP 坏了。
	Throttled bool
}

// 探测超时。与 Windows / Android 版保持相同量级：
// 2s + 2.5s 是"跨洲可用边缘的最坏握手时间"，再长就该换 IP 而不是等。
const (
	tcpTimeout  = 2 * time.Second
	tlsTimeout  = 2500 * time.Millisecond
	httpTimeout = 2 * time.Second

	// bodyCap 是一次探测最多读的响应体字节数；bodyReadMs 是读它的独立小预算。
	// 读不到就降级（Verified=false），绝不因为它拖垮整次探测。
	// bodyCap 1024：指纹都出现在响应体最开头（<!DOCTYPE / <html / "resources"），
	// 读 1KB 已足够核验，且比 2KB 省一半正文流量。
	bodyCap    = 1024
	bodyReadMs = 400 * time.Millisecond

	// 定量测速时 body 的预算：32KB 在 1Mbps 上也要 260ms，400ms 会误判成慢。
	rateBodyTimeout = 1200 * time.Millisecond
)

// 请求头与 Windows / Android 版逐字一致：必须是完整的桌面 Chrome 头。
// 自定义 UA、空 UA、"Accept: */*" 这三样凑在一起，几乎必然被 CDN 归入非浏览器流量。
const (
	browserUA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
		"(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
	acceptHeader   = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
	acceptLanguage = "zh-CN,zh;q=0.9,en;q=0.8"
)

// Prober 对单个 IP 做三段式探测：TCP → TLS(SNI=host) → 族级 HTTP 校验。
//
// 为什么必须带 SNI 做 TLS 而不是只测 TCP：只测 TCP 会选中"能连但不提供
// GitHub 服务"的 IP（例如同机房的反向代理、失效的 anycast 节点），用户拿到
// 这种 IP 会看到证书错误或 404，比"慢"更糟。
type Prober struct{}

func NewProber() *Prober { return &Prober{} }

// Probe 返回 nil 表示该 IP 不可用（任何一种失败都淘汰）。
func (p *Prober) Probe(ctx context.Context, host string, ip net.IP, fam Family) *Result {
	return p.probeWith(ctx, host, ip, fam, 0)
}

// ProbeRate 做一次定量下载测速：读最多 rateBytes 字节，用实测吞吐算 RateKbps。
//
// 为什么要单独一轮：2KB 跨不过 TCP 慢启动，读出来的"速率"只是 RTT 的代理，
// 不能当带宽用；真要区分"谁下载快"，必须多读一些。
// sanMatchesHost 证书的 SAN 是否包含目标域名（支持 *. 一级通配）。
// 拿不到证书时返回 true：没有证据说它不对，就不该因此降级——这条只用来"发现"可疑连接。
func sanMatchesHost(c *tls.Conn, host string) bool {
	cs := c.ConnectionState()
	if len(cs.PeerCertificates) == 0 {
		return true
	}
	cert := cs.PeerCertificates[0]
	target := strings.ToLower(host)
	if len(cert.DNSNames) == 0 {
		return true
	}
	for _, v := range cert.DNSNames {
		name := strings.ToLower(v)
		if name == target {
			return true
		}
		if strings.HasPrefix(name, "*.") {
			suffix := name[1:] // ".github.com"
			if strings.HasSuffix(target, suffix) && strings.Index(target, ".") == len(target)-len(suffix) {
				return true
			}
		}
	}
	return false
}

func (p *Prober) ProbeRate(ctx context.Context, host string, ip net.IP, fam Family, rateBytes int) *Result {
	return p.probeWith(ctx, host, ip, fam, rateBytes)
}

func (p *Prober) probeWith(ctx context.Context, host string, ip net.IP, fam Family, rateBytes int) *Result {
	conn, tcpMs, err := dialIP(ctx, ip)
	if err != nil {
		return nil
	}
	return p.probeConn(ctx, host, ip, fam, conn, tcpMs, rateBytes)
}

// tlsHandshakeBytes 是一次 TLS 握手的链路字节（本机实测 1.87–1.97KB：
// 客户端 hello 约 0.6KB、证书链回包约 1.4KB），取 2KB。这段以前完全没计入统计，
// 界面数字因此比真实链路少约 20%。
const tlsHandshakeBytes = 2048

// dialIP 只做 TCP 建连（零应用层字节），把耗时与连接交回给调用方。
// 两阶段探测里先对全部候选建连、按建连耗时挑出测速对象，再把这条连接
// 直接交给 probeConn 继续 TLS —— 测速与校验共用同一条连接，不再重开一次握手。
func dialIP(ctx context.Context, ip net.IP) (net.Conn, int64, error) {
	addr := net.JoinHostPort(ip.String(), "443")
	t0 := time.Now()
	d := net.Dialer{Timeout: tcpTimeout}
	conn, err := d.DialContext(ctx, "tcp", addr)
	if err != nil {
		return nil, 0, err
	}
	return conn, time.Since(t0).Milliseconds(), nil
}

// ProbeConn 在调用方已建好的 TCP 连接上继续 TLS + 族级 HTTP 校验。
// rateBytes > 0 时这一次读取同时充当定量测速（不再另开连接、不再重复下载）。
func (p *Prober) ProbeConn(ctx context.Context, host string, ip net.IP, fam Family, conn net.Conn, tcpMs int64, rateBytes int) *Result {
	return p.probeConn(ctx, host, ip, fam, conn, tcpMs, rateBytes)
}

func (p *Prober) probeConn(ctx context.Context, host string, ip net.IP, fam Family, conn net.Conn, tcpMs int64, rateBytes int) *Result {
	// 第二段：TLS。ServerName 既做 SNI 也做主机名校验：
	// 我们连的是 IP，但要求证书对 host 有效——这正是真实客户端的行为，
	// 所以这里不做任何"放行"（不设 InsecureSkipVerify）。
	t1 := time.Now()
	tlsConn := tls.Client(conn, &tls.Config{
		ServerName: host,
		MinVersion: tls.VersionTLS12,
	})
	tlsConn.SetDeadline(time.Now().Add(tlsTimeout))
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		conn.Close()
		return nil
	}
	tlsMs := time.Since(t1).Milliseconds()
	// 握手本身的字节也算探测开销：只做 TLS 校验的族（RAW/ASSETS/PAGES）就靠这一笔入账。
	Traffic.Add(tlsHandshakeBytes)

	res := &Result{
		IP:      ip,
		TCPMs:   tcpMs,
		TLSMs:   tlsMs,
		ScoreMs: tcpMs + tlsMs,
		Verdict: VerdictAccept,
	}

	// 第三段：族级 HTTP 校验（RAW / ASSETS / PAGES 跳过）
	rule, ok := Rules[fam]
	if ok && !rule.SkipHTTP() {
		capBytes := bodyCap
		readMs := bodyReadMs
		if rateBytes > 0 {
			capBytes = rateBytes
			readMs = rateBodyTimeout
		}
		code, body, n, ms, err := httpCheck(tlsConn, host, rule, capBytes, readMs)
		if n > 0 && ms > 0 {
			res.RateKbps = int(int64(n) * 8 / ms)
			if rateBytes > 0 {
				res.RateAt = time.Now()
			}
		}
		if err != nil {
			// 读不到状态行 = 对端不按 HTTP 应答。降级通过，不否决：
			// 否则会把"正常但慢"的边缘全部误杀，整族候选被清空。
			res.Verdict = VerdictDegraded
		} else {
			res.Code = code
			res.Verdict = rule.Classify(code)
			switch {
			case res.Verdict == VerdictThrottled:
				// 限流/封禁先于"假边缘"判定：403/429/503 说明对端在掐探测频率，
				// 不是这个 IP 不能用。当成 IP 坏了会拉黑整族、还会升级成整池补探，越探越封。
				res.Throttled = true
				res.Verified = false
			case res.Verdict == VerdictAccept:
				// 没有内容指纹的族（HEAD/POST）状态行通过即算坐实
				res.Verified = len(rule.Needles) == 0 || containsAny(body, rule.Needles)
				// 200 但挂的是风控页（rate limit / Access denied / 验证码）：同样算被限流
				if !res.Verified && len(rule.Needles) > 0 && looksBlocked(body) {
					res.Throttled = true
					res.Verdict = VerdictThrottled
				}
			}
			// 证书必须"是给这个域名的"：只验链会被装根证书的企业/运营商代理骗过去，
			// 内容指纹能拦网页，却拦不住 API 的 JSON。核 SAN 不花流量。
			if res.Verified && !sanMatchesHost(tlsConn, host) {
				res.Verified = false
			}
		}
	}
	tlsConn.Close()

	if res.Verdict == VerdictReject {
		return nil
	}
	if res.Verified {
		res.VerifiedAt = time.Now()
	} else if !ok || rule.SkipHTTP() {
		// 无 HTTP 校验的族：TLS + 证书 SAN 通过即"可信"，没有内容指纹可比。
		if res.Verdict == VerdictAccept {
			res.VerifiedAt = time.Now()
		}
	}
	return res
}

// httpCheck 在已握手的 TLS 连接上发一个最小请求：读状态行，状态可接受时再读前 bodyCap 字节。
//
// 为什么不能只读状态行：200 只说明"对面愿意按 HTTP 应答"。假边缘、半死的 CDN 节点、
// 被中间设备劫持的连接都能先给一个漂亮的状态行再断流。真读一段内容来核对，
// 才是"这个 IP 现在确实能替我下载东西"。
func httpCheck(c *tls.Conn, host string, rule Rule, capBytes int, readMs time.Duration) (int, []byte, int, int64, error) {
	c.SetDeadline(time.Now().Add(httpTimeout))

	// 这一轮真实收发的字节数：任何早退都要计入——请求发出去，流量就已经花掉了，
	// 不能因为探测失败就不算账。
	var sent, received int
	defer func() { Traffic.Add(int64(sent + received)) }()

	path := rule.Path
	if path == "" {
		path = "/"
	}
	reqHost := rule.Host
	if reqHost == "" {
		reqHost = host
	}
	method := rule.Method
	if method == "" {
		method = "GET"
	}

	var sb strings.Builder
	sb.WriteString(method + " " + path + " HTTP/1.1\r\n")
	sb.WriteString("Host: " + reqHost + "\r\n")
	sb.WriteString("User-Agent: " + browserUA + "\r\n")
	sb.WriteString("Accept: " + acceptHeader + "\r\n")
	sb.WriteString("Accept-Language: " + acceptLanguage + "\r\n")
	// 不压缩：读到的必须是可核对的明文
	sb.WriteString("Accept-Encoding: identity\r\n")
	if rule.Range != "" {
		sb.WriteString("Range: " + rule.Range + "\r\n")
	}
	sb.WriteString("Connection: close\r\n")
	if method == "POST" || method == "PUT" {
		sb.WriteString("Content-Length: " + strconv.Itoa(len(rule.Body)) + "\r\n")
	}
	sb.WriteString("\r\n")
	sb.WriteString(rule.Body)

	req := sb.String()
	if _, err := io.WriteString(c, req); err != nil {
		sent += len(req)
		return 0, nil, 0, 0, err
	}
	sent += len(req)

	// 用带缓冲的 reader：状态行之后还要继续读响应头和 body，从裸 conn 读会丢缓冲里的字节。
	br := bufio.NewReaderSize(c, 4096)
	line, err := br.ReadString('\n')
	if err != nil {
		received += len(line)
		return 0, nil, 0, 0, err
	}
	received += len(line)
	if len(line) > 1024 {
		return 0, nil, 0, 0, fmt.Errorf("status line too long: %d", len(line))
	}
	parts := strings.Fields(strings.TrimRight(line, "\r\n"))
	if len(parts) < 2 || !strings.HasPrefix(parts[0], "HTTP/") {
		return 0, nil, 0, 0, fmt.Errorf("bad status line: %q", line)
	}
	code, err := strconv.Atoi(parts[1])
	if err != nil {
		return 0, nil, 0, 0, err
	}

	// 不需要内容、或状态已经明确不对：到此为止，不浪费带宽。
	if len(rule.Needles) == 0 || rule.Classify(code) != VerdictAccept {
		return code, nil, 0, 0, nil
	}

	// 跳过响应头（找到空行）
	for i := 0; i < 256; i++ {
		h, err := br.ReadString('\n')
		received += len(h)
		if err != nil {
			return code, nil, 0, 0, nil
		}
		if strings.TrimRight(h, "\r\n") == "" {
			break
		}
	}

	// 读满 capBytes 字节或 readMs 用完就放手（服务端忽略 Range 时也不会拖全量）。
	// 同时统计"字节数 / 耗时"，这就是这一轮的实测吞吐。
	c.SetReadDeadline(time.Now().Add(readMs))
	start := time.Now()
	buf := make([]byte, 512)
	head := make([]byte, 0, min(capBytes, bodyCap))
	total := 0
	for total < capBytes {
		want := capBytes - total
		if want > len(buf) {
			want = len(buf)
		}
		n, err := br.Read(buf[:want])
		if n > 0 {
			total += n
			if len(head) < bodyCap {
				head = append(head, buf[:n]...)
				if len(head) > bodyCap {
					head = head[:bodyCap]
				}
			}
		}
		if err != nil {
			break
		}
	}
	ms := time.Since(start).Milliseconds()
	if ms <= 0 {
		ms = 1
	}
	received += total
	return code, head, total, ms, nil
}

func min(a, b int) int {
	if a < b {
		return a
	}
	return b
}

// containsAny 做大小写不敏感的子串匹配（chunked 传输下内容前会夹 chunk 长度行，用包含判断即可）。
// blockMarkers 是风控/拦截页的特征词（小写）：命中了就说明对面在挡人，而不是内容不对。
var blockMarkers = []string{
	"rate limit",
	"too many requests",
	"access denied",
	"request blocked",
	"you have been blocked",
	"captcha",
	"verify you are human",
}

// looksBlocked 判断一段响应体是不是风控页（200 也可能挂拦截页）。
func looksBlocked(body []byte) bool {
	if len(body) == 0 {
		return false
	}
	low := strings.ToLower(string(body))
	for _, m := range blockMarkers {
		if strings.Contains(low, m) {
			return true
		}
	}
	return false
}

func containsAny(body []byte, needles []string) bool {
	if len(body) == 0 || len(needles) == 0 {
		return false
	}
	low := strings.ToLower(string(body))
	for _, n := range needles {
		if n == "" {
			continue
		}
		if strings.Contains(low, strings.ToLower(n)) {
			return true
		}
	}
	return false
}
