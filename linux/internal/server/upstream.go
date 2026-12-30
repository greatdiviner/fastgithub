package server

import (
	"errors"
	"net"
	"sync/atomic"
	"time"

	"github.com/greatdiviner/fastgithub/linux/internal/core"
)

// Upstream 把非加速域名原样转发给"真实的"上游 DNS。
//
// 这一段绝不能省略：我们接管了系统 DNS，如果只回答 GitHub 域名，
// 其它所有域名（微信、银行、内网）都会解析失败——整个系统的网络就废了。
type Upstream struct {
	servers []string
	idx     uint32
}

func NewUpstream(servers []string) *Upstream {
	out := make([]string, 0, len(servers))
	for _, s := range servers {
		if s == "" {
			continue
		}
		// 只接受 ip:port 形式；纯 IP 补 :53
		if _, _, err := net.SplitHostPort(s); err != nil {
			s = net.JoinHostPort(s, "53")
		}
		out = append(out, s)
	}
	return &Upstream{servers: out}
}

func (u *Upstream) Servers() []string {
	return append([]string(nil), u.servers...)
}

func (u *Upstream) Empty() bool { return len(u.servers) == 0 }

// Forward 依次尝试各上游，返回第一个有效应答。
func (u *Upstream) Forward(query []byte, timeout time.Duration) ([]byte, error) {
	if len(u.servers) == 0 {
		return nil, errors.New("no upstream dns")
	}
	n := len(u.servers)
	start := int(atomic.AddUint32(&u.idx, 1)) % n

	var last error
	for i := 0; i < n; i++ {
		srv := u.servers[(start+i)%n]
		conn, err := net.DialTimeout("udp", srv, timeout)
		if err != nil {
			last = err
			continue
		}
		_ = conn.SetDeadline(time.Now().Add(timeout))
		if _, err := conn.Write(query); err != nil {
			conn.Close()
			last = err
			continue
		}
		// 同一个 socket 上可能先到伪造包、后到真包：一直读到超时，挑第一条自洽的。
		// 伪造包（尤其是"给 HTTPS 查询塞 A 记录"这种）会在 ValidateResponse 里被拒。
		var q *core.Query
		if parsed, perr := core.ParseQuery(query); perr == nil {
			q = parsed
		}
		buf := make([]byte, 4096)
		for {
			nread, err := conn.Read(buf)
			if err != nil {
				last = err
				break
			}
			if nread < 12 {
				last = errors.New("short upstream response")
				continue
			}
			if q == nil || core.ValidateResponse(q, buf[:nread]) {
				conn.Close()
				return buf[:nread], nil
			}
			last = errors.New("unexpected upstream answer (possible injection)")
		}
		conn.Close()
	}
	if last == nil {
		last = errors.New("all upstream dns failed")
	}
	return nil, last
}
