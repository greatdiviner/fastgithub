package core

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"net"
	"net/http"
	"sync"
	"time"
)

// Bypass 是"绕开自身"的解析器与 HTTP 客户端。
//
// 这是整个程序最容易写出死循环的地方，必须显式处理：
//
//	我们把系统 DNS 指向 127.0.0.1:53（自己）→ 自己要发 DoH 请求 → 需要解析
//	DoH 端点域名 → 又走系统 DNS → 又打回自己 → 循环。
//
// 解法与 Android 版 addDisallowedApplication(自己) 同一个思路：程序自身的
// 出站流量一律使用"启动时快照到的真实上游 DNS"，绝不使用系统解析器。
type Bypass struct {
	servers []string // ip:53，来自启动时的原始 resolv.conf（已排除自身监听地址）
	res     *net.Resolver
	client  *http.Client
	mu      sync.RWMutex
}

// NewBypass 用一组上游地址构造。servers 为空时回退到几个公共 DNS。
func NewBypass(servers []string) *Bypass {
	up := make([]string, 0, len(servers))
	up = append(up, servers...)
	if len(up) == 0 {
		up = []string{"223.5.5.5:53", "119.29.29.29:53"}
	}

	b := &Bypass{servers: up}
	var idx int
	b.res = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			b.mu.RLock()
			srv := b.servers[idx%len(b.servers)]
			b.mu.RUnlock()
			idx++
			d := net.Dialer{Timeout: 2 * time.Second}
			return d.DialContext(ctx, "udp", srv)
		},
	}

	tr := &http.Transport{
		DialContext: (&net.Dialer{
			Timeout:   5 * time.Second,
			KeepAlive: 30 * time.Second,
			Resolver:  b.res,
		}).DialContext,
		TLSClientConfig:       &tls.Config{MinVersion: tls.VersionTLS12},
		ForceAttemptHTTP2:     true,
		MaxIdleConnsPerHost:   4,
		IdleConnTimeout:       60 * time.Second,
		TLSHandshakeTimeout:   5 * time.Second,
		ResponseHeaderTimeout: 5 * time.Second,
	}
	b.client = &http.Client{Transport: tr, Timeout: 6 * time.Second}
	return b
}

// Servers 返回当前上游快照，供日志与自检。
func (b *Bypass) Servers() []string {
	b.mu.RLock()
	defer b.mu.RUnlock()
	out := make([]string, len(b.servers))
	copy(out, b.servers)
	return out
}

// SetServers 在网络切换后替换上游。
func (b *Bypass) SetServers(servers []string) {
	if len(servers) == 0 {
		return
	}
	b.mu.Lock()
	b.servers = append([]string(nil), servers...)
	b.mu.Unlock()
}

// LookupHost 用真实上游解析域名，返回 IPv4 列表。
func (b *Bypass) LookupHost(ctx context.Context, host string) ([]net.IP, error) {
	return b.LookupHostType(ctx, host, TypeA)
}

// LookupHostType 按记录类型取地址：A 只留 v4，AAAA 只留 v6（其它一律丢弃）。
func (b *Bypass) LookupHostType(ctx context.Context, host string, qtype uint16) ([]net.IP, error) {
	addrs, err := b.res.LookupIPAddr(ctx, host)
	if err != nil {
		return nil, err
	}
	out := make([]net.IP, 0, len(addrs))
	for _, a := range addrs {
		if qtype == TypeAAAA {
			if a.IP.To4() == nil && a.IP.To16() != nil {
				out = append(out, a.IP.To16())
			}
			continue
		}
		if v4 := a.IP.To4(); v4 != nil {
			out = append(out, v4)
		}
	}
	if len(out) == 0 {
		return nil, errors.New("no address for requested type")
	}
	return out, nil
}

// HTTP 返回使用 bypass 解析的 HTTP 客户端（DoH 与 /meta 共用）。
func (b *Bypass) HTTP() *http.Client { return b.client }

// DialHost 直连某个主机名（内部用 bypass 解析），返回连接。
// 探测阶段不用它——探测要连指定 IP，见 prober.go。
func (b *Bypass) DialHost(ctx context.Context, host, network string, timeout time.Duration) (net.Conn, error) {
	ips, err := b.LookupHost(ctx, host)
	if err != nil {
		return nil, fmt.Errorf("lookup %s: %w", host, err)
	}
	d := net.Dialer{Timeout: timeout}
	var last error
	for _, ip := range ips {
		c, err := d.DialContext(ctx, network, net.JoinHostPort(ip.String(), "443"))
		if err == nil {
			return c, nil
		}
		last = err
	}
	return nil, fmt.Errorf("dial %s: %w", host, last)
}
