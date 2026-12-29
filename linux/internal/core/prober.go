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
}

// 探测超时。与 Windows / Android 版保持相同量级：
// 2s + 2.5s 是"跨洲可用边缘的最坏握手时间"，再长就该换 IP 而不是等。
const (
	tcpTimeout  = 2 * time.Second
	tlsTimeout  = 2500 * time.Millisecond
	httpTimeout = 2 * time.Second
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
	addr := net.JoinHostPort(ip.String(), "443")

	// 第一段：TCP
	t0 := time.Now()
	d := net.Dialer{Timeout: tcpTimeout}
	conn, err := d.DialContext(ctx, "tcp", addr)
	if err != nil {
		return nil
	}
	tcpMs := time.Since(t0).Milliseconds()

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
		code, err := httpCheck(tlsConn, host, rule)
		if err != nil {
			// 读不到状态行 = 对端不按 HTTP 应答。降级通过，不否决：
			// 否则会把"正常但慢"的边缘全部误杀，整族候选被清空。
			res.Verdict = VerdictDegraded
		} else {
			res.Code = code
			res.Verdict = rule.Classify(code)
		}
	}
	tlsConn.Close()

	if res.Verdict == VerdictReject {
		return nil
	}
	return res
}

// httpCheck 在已握手的 TLS 连接上发一个最小 HTTP 请求，返回状态码。
func httpCheck(c *tls.Conn, host string, rule Rule) (int, error) {
	c.SetDeadline(time.Now().Add(httpTimeout))

	path := rule.Path
	if path == "" {
		path = "/"
	}
	reqHost := rule.Host
	if reqHost == "" {
		reqHost = host
	}
	var sb strings.Builder
	method := rule.Method
	if method == "" {
		method = "GET"
	}
	sb.WriteString(method + " " + path + " HTTP/1.1\r\n")
	sb.WriteString("Host: " + reqHost + "\r\n")
	sb.WriteString("User-Agent: FastGithub-Linux/1.0\r\n")
	sb.WriteString("Accept: */*\r\n")
	sb.WriteString("Connection: close\r\n")
	if method == "POST" || method == "PUT" {
		sb.WriteString("Content-Length: " + strconv.Itoa(len(rule.Body)) + "\r\n")
	}
	sb.WriteString("\r\n")
	sb.WriteString(rule.Body)

	if _, err := io.WriteString(c, sb.String()); err != nil {
		return 0, err
	}

	br := bufio.NewReader(io.LimitReader(c, 512))
	line, err := br.ReadString('\n')
	if err != nil {
		return 0, err
	}
	// 形如 "HTTP/1.1 200 OK"
	parts := strings.Fields(strings.TrimRight(line, "\r\n"))
	if len(parts) < 2 || !strings.HasPrefix(parts[0], "HTTP/") {
		return 0, fmt.Errorf("bad status line: %q", line)
	}
	code, err := strconv.Atoi(parts[1])
	if err != nil {
		return 0, err
	}
	return code, nil
}
