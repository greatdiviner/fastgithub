package core

import (
	"net"
	"sync"
)

// IpPool 是按族隔离的候选 IP 池。
//
// 为什么要按族隔离：github.com 的边缘与 codeload 的边缘不是同一批机器。
// 把一个族的 IP 拿去试另一个族，要么握手失败，要么拿到"假边缘"，既浪费探测
// 预算又可能返回错误内容。
type IpPool struct {
	mu    sync.RWMutex
	byFam map[Family][]net.IP
	seen  map[Family]map[string]struct{}
}

// 每族上限：太大则探测预算被摊薄，太小则丢掉历史有效边缘。
const poolCapPerFamily = 64

// 内置种子：保证"任何时刻都有候选可测"。
//
// 这些是 GitHub 长期稳定的官方网段（140.82.112.0/20 主站与 API、
// 185.199.108.0/22 用户内容与 Pages）。它们不保证在你当前网络下可用——
// 可用性由探测决定，种子只负责"有东西可测"。
var seeds = map[Family][]string{
	FamilyWeb: {
		"140.82.112.3", "140.82.113.3", "140.82.114.3", "140.82.116.3", "20.205.243.166",
	},
	FamilyAPI: {
		"140.82.112.6", "140.82.113.6", "140.82.114.6", "20.205.243.168",
	},
	FamilyCodeload: {
		"140.82.112.9", "140.82.113.9", "140.82.114.9", "20.205.243.165",
	},
	FamilyUploads: {
		"140.82.112.8", "140.82.113.8", "20.205.243.164",
	},
	FamilyRaw: {
		"185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133",
	},
	FamilyAssets: {
		"185.199.108.154", "185.199.109.154", "185.199.110.154", "185.199.111.154",
	},
	FamilyPages: {
		"185.199.108.153", "185.199.109.153", "185.199.110.153", "185.199.111.153",
	},
}

func NewIpPool() *IpPool {
	p := &IpPool{
		byFam: make(map[Family][]net.IP, len(seeds)),
		seen:  make(map[Family]map[string]struct{}, len(seeds)),
	}
	for fam, list := range seeds {
		for _, s := range list {
			if ip := net.ParseIP(s).To4(); ip != nil {
				p.addLocked(fam, ip)
			}
		}
	}
	return p
}

// Add 把一批 IP 并入某族（去重、截断到上限、保留最近加入的）。
func (p *IpPool) Add(fam Family, ips []net.IP) {
	if fam == "" || len(ips) == 0 {
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	for _, ip := range ips {
		if v4 := ip.To4(); v4 != nil {
			p.addLocked(fam, v4)
		}
	}
}

func (p *IpPool) addLocked(fam Family, ip net.IP) {
	key := ip.String()
	m := p.seen[fam]
	if m == nil {
		m = make(map[string]struct{}, poolCapPerFamily)
		p.seen[fam] = m
	}
	if _, ok := m[key]; ok {
		return
	}
	m[key] = struct{}{}
	list := append(p.byFam[fam], ip)
	if len(list) > poolCapPerFamily {
		drop := list[0]
		delete(m, drop.String())
		list = list[1:]
	}
	p.byFam[fam] = list
}

// Snapshot 返回某族当前候选的副本（探测会并发读，必须复制）。
func (p *IpPool) Snapshot(fam Family) []net.IP {
	p.mu.RLock()
	defer p.mu.RUnlock()
	src := p.byFam[fam]
	out := make([]net.IP, len(src))
	copy(out, src)
	return out
}

// Size 返回族数量与总条目数，供日志与自检使用。
func (p *IpPool) Size() (families, total int) {
	p.mu.RLock()
	defer p.mu.RUnlock()
	families = len(p.byFam)
	for _, v := range p.byFam {
		total += len(v)
	}
	return
}
