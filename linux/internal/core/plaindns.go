package core

import (
	"context"
	"fmt"
	"net"
	"time"
)

// PlainDns 是 dig 式明文 53 查询：直接向公共 DNS 发普通 UDP 报文，并行问多家取并集。
//
// 为什么要它：同一域名在不同解析器上的答案不一样——系统给的、阿里/腾讯的、加密 DoH 的
// 各自看到的边缘可能不同，只信一路会漏掉能用的地址。Android 一直有这一路，Linux 之前只有
// DoH 单源，这是"raw [0/0]"那类空候选的根因之一。
//
// 明文 53 在国内会被污染，所以这一路只当"补充候选"、绝不当最终答案：
// 污染的地址会在后面的 TLS + 内容指纹校验里被剔掉。
type PlainDns struct {
	servers []string // ip:53
	timeout time.Duration
}

// 国内可达的公共明文 DNS（不加密）。
var plainPublicServers = []string{
	"223.5.5.5:53",
	"119.29.29.29:53",
	"114.114.114.114:53",
}

// NewPlainDns 用默认公共 DNS 列表构造。
func NewPlainDns() *PlainDns {
	return &PlainDns{servers: plainPublicServers, timeout: 900 * time.Millisecond}
}

// Query 并发问多家，返回 A 记录并集（失败的那一路直接忽略）。
func (p *PlainDns) Query(ctx context.Context, host string) []net.IP {
	return p.QueryType(ctx, host, TypeA)
}

// QueryType 同理，可指定记录类型（AAAA 用于 IPv6 候选）。
func (p *PlainDns) QueryType(ctx context.Context, host string, qtype uint16) []net.IP {
	msg := BuildQuery(host, qtype, 1232)

	type res struct{ ips []net.IP }
	ch := make(chan res, len(p.servers))
	for _, srv := range p.servers {
		go func(srv string) {
			ips, _ := p.queryOne(ctx, srv, msg, qtype)
			ch <- res{ips}
		}(srv)
	}

	seen := map[string]struct{}{}
	var out []net.IP
	for range p.servers {
		r := <-ch
		for _, ip := range r.ips {
			k := ip.String()
			if _, ok := seen[k]; ok {
				continue
			}
			seen[k] = struct{}{}
			out = append(out, ip)
		}
	}
	return out
}

func (p *PlainDns) queryOne(ctx context.Context, server string, msg []byte, qtype uint16) ([]net.IP, error) {
	d := net.Dialer{Timeout: p.timeout}
	c, err := d.DialContext(ctx, "udp", server)
	if err != nil {
		return nil, err
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(p.timeout))
	if _, err := c.Write(msg); err != nil {
		return nil, err
	}
	buf := make([]byte, 2048)
	n, err := c.Read(buf)
	if err != nil {
		return nil, err
	}
	if rcode := ParseRCode(buf[:n]); rcode != 0 {
		return nil, fmt.Errorf("%s: rcode %d", server, rcode)
	}
	return ParseAnswers(buf[:n], qtype), nil
}
