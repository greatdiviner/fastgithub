package core

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"sync"
	"time"
)

// DoH（RFC 8484）多源并发查询。
//
// 为什么用 DoH 而不是普通 UDP DNS：普通 53 在这个场景里常常被污染或劫持，
// 拿到的候选全是错的。DoH 走 443 + TLS，能拿到相对可信的解析结果，我们再
// 对结果做实测——两者结合才可靠：DoH 负责"给候选"，探测负责"验真伪"。
// dohReqOverhead 是 TLS 上的 HTTP 请求行与各头部的估算字节数。
const dohReqOverhead = 360

var DefaultDoHEndpoints = []string{
	"https://dns.alidns.com/dns-query",
	"https://doh.pub/dns-query",
	"https://doh.360.cn/dns-query",
}

type DohClient struct {
	bypass    *Bypass
	endpoints []string
	mu        sync.RWMutex
}

func NewDohClient(bypass *Bypass) *DohClient {
	return &DohClient{bypass: bypass, endpoints: DefaultDoHEndpoints}
}

func (d *DohClient) SetEndpoints(eps []string) {
	if len(eps) == 0 {
		return
	}
	d.mu.Lock()
	d.endpoints = eps
	d.mu.Unlock()
}

func (d *DohClient) Endpoints() []string {
	d.mu.RLock()
	defer d.mu.RUnlock()
	return append([]string(nil), d.endpoints...)
}

// Query 并发问所有端点，合并去重后返回。任何一个成功即可。
func (d *DohClient) Query(ctx context.Context, host string) ([]net.IP, error) {
	return d.QueryType(ctx, host, TypeA)
}

// QueryType 与 Query 相同，但可指定记录类型（AAAA 用于 IPv6 候选）。
func (d *DohClient) QueryType(ctx context.Context, host string, qtype uint16) ([]net.IP, error) {
	eps := d.Endpoints()
	type res struct {
		ips []net.IP
		err error
	}
	ch := make(chan res, len(eps))
	for _, ep := range eps {
		go func(ep string) {
			ips, err := d.queryOne(ctx, ep, host, qtype)
			ch <- res{ips, err}
		}(ep)
	}

	seen := map[string]struct{}{}
	var out []net.IP
	var firstErr error
	got := 0
	for range eps {
		r := <-ch
		got++
		if r.err != nil {
			if firstErr == nil {
				firstErr = fmt.Errorf("%v", r.err)
			}
			continue
		}
		for _, ip := range r.ips {
			k := ip.String()
			if _, ok := seen[k]; ok {
				continue
			}
			seen[k] = struct{}{}
			out = append(out, ip)
		}
		if len(out) >= 8 && got < len(eps) {
			// 已经攒够候选，剩下的端点结果价值不大，但仍收完以便统一返回
		}
	}
	if len(out) == 0 {
		if firstErr == nil {
			firstErr = errors.New("all doh endpoints failed")
		}
		return nil, firstErr
	}
	return out, nil
}

func (d *DohClient) queryOne(ctx context.Context, endpoint, host string, qtype uint16) ([]net.IP, error) {
	msg := BuildQuery(host, qtype, 1232)

	// DoH 的请求头（请求行 + content-type/accept/host）与 POST 报文也是真实流量；
	// 失败也要记——请求已经发出去了。
	received := 0
	defer func() { Traffic.Add(int64(dohReqOverhead + len(msg) + received)) }()

	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(msg))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/dns-message")
	req.Header.Set("Accept", "application/dns-message")

	resp, err := d.bypass.HTTP().Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("%s: http %d", endpoint, resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 4096))
	received = len(body)
	if err != nil {
		return nil, err
	}
	if rcode := ParseRCode(body); rcode != 0 {
		return nil, fmt.Errorf("%s: rcode %d", endpoint, rcode)
	}
	ips := ParseAnswers(body, qtype)
	if len(ips) == 0 {
		return nil, fmt.Errorf("%s: no record for type %d", endpoint, qtype)
	}
	return ips, nil
}

// Warmup 用一次短超时的查询探测"哪个 DoH 端点当前可用"，用于启动日志。
func (d *DohClient) Warmup(ctx context.Context) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	for _, ep := range d.Endpoints() {
		if _, err := d.queryOne(ctx, ep, "github.com", TypeA); err == nil {
			return ep, nil
		}
	}
	return "", errors.New("no doh endpoint reachable")
}
