package core

import (
	"context"
	"encoding/json"
	"io"
	"math/rand"
	"net"
	"sync"
	"time"
)

// GithubMeta 同步 api.github.com/meta 的官方网段，用来纠正内置种子过期。
//
// 6 小时节流：这个接口是 GitHub 官方文档化的，但没必要频繁拉——
// 网段变化以月为单位，频繁请求只会给 API 添噪声。
// metaReqOverhead 是 /meta 的请求行与头部（Accept / UA / Host）估算值。
const metaReqOverhead = 260

type GithubMeta struct {
	bypass *Bypass
	mu     sync.Mutex
	last   time.Time
	loaded bool
	// etag 是上一次 200 响应的 ETag：之后同步带 If-None-Match，网段没变时
	// 服务端回 304（几十字节），省掉每 6 小时一次整包 JSON。
	etag string
}

func NewGithubMeta(bypass *Bypass) *GithubMeta {
	return &GithubMeta{bypass: bypass}
}

type metaResp struct {
	Web   []string `json:"web"`
	API   []string `json:"api"`
	Git   []string `json:"git"`
	Pages []string `json:"pages"`
}

const metaInterval = 6 * time.Hour

// 每段最多抽样几个、总量上限：/meta 里 web 有 20+ 个 CIDR，
// 全量注入会把候选池撑爆、把探测预算摊薄。
const (
	samplePerCIDR = 5
	maxMetaIPs    = 24
)

// Sync 拉取并注入候选池。force 用于启动时（忽略 6 小时节流）。
func (g *GithubMeta) Sync(ctx context.Context, pool *IpPool, force bool) error {
	g.mu.Lock()
	if !force && g.loaded && time.Since(g.last) < metaInterval {
		g.mu.Unlock()
		return nil
	}
	g.mu.Unlock()

	reqCtx, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()

	req, err := newJSONRequest(reqCtx, "https://api.github.com/meta")
	if err != nil {
		return err
	}
	g.mu.Lock()
	etag := g.etag
	g.mu.Unlock()
	if etag != "" {
		req.Header.Set("If-None-Match", etag)
	}
	resp, err := g.bypass.HTTP().Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode == 304 {
		// 网段没变：只花了请求头 + 304 响应的几百字节
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 4096))
		Traffic.Add(int64(metaReqOverhead + 200))
		g.mu.Lock()
		g.last = time.Now()
		g.loaded = true
		g.mu.Unlock()
		return nil
	}
	if resp.StatusCode != 200 {
		return errBadMeta(resp.StatusCode)
	}
	// /meta 的响应体就是几 KB 的网段表：先整块读下来（顺手记账），再解析。
	raw, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return err
	}
	Traffic.Add(int64(metaReqOverhead + len(raw)))
	var m metaResp
	if err := json.Unmarshal(raw, &m); err != nil {
		return err
	}

	rnd := rand.New(rand.NewSource(time.Now().UnixNano()))
	sample := func(cidrs []string) []net.IP {
		var out []net.IP
		for _, s := range cidrs {
			if len(out) >= maxMetaIPs {
				break
			}
			_, ipnet, err := net.ParseCIDR(s)
			if err != nil || ipnet.IP.To4() == nil {
				continue // 跳过 IPv6：我们没有可用的 v6 选路
			}
			for i := 0; i < samplePerCIDR && len(out) < maxMetaIPs; i++ {
				out = append(out, randInNet(ipnet, rnd))
			}
		}
		return out
	}

	if ips := sample(m.Web); len(ips) > 0 {
		pool.Add(FamilyWeb, ips)
	}
	if ips := sample(m.Git); len(ips) > 0 {
		pool.Add(FamilyWeb, ips)
		pool.Add(FamilyCodeload, ips)
	}
	if ips := sample(m.API); len(ips) > 0 {
		pool.Add(FamilyAPI, ips)
	}
	if ips := sample(m.Pages); len(ips) > 0 {
		pool.Add(FamilyPages, ips)
	}

	g.mu.Lock()
	g.last = time.Now()
	g.loaded = true
	g.etag = resp.Header.Get("ETag")
	g.mu.Unlock()
	return nil
}

// randInNet 在 CIDR 内随机取一个地址（跳过网络地址与广播地址）。
func randInNet(n *net.IPNet, rnd *rand.Rand) net.IP {
	base := n.IP.To4()
	ones, bits := n.Mask.Size()
	hosts := uint32(1) << uint(bits-ones)
	if hosts <= 2 {
		return base
	}
	off := uint32(rnd.Intn(int(hosts-2))) + 1
	v := uint32(base[0])<<24 | uint32(base[1])<<16 | uint32(base[2])<<8 | uint32(base[3])
	v += off
	return net.IPv4(byte(v>>24), byte(v>>16), byte(v>>8), byte(v))
}
