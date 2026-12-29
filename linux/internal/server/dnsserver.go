package server

import (
	"net"
	"sync"
	"time"

	"github.com/greatdiviner/fastgithub/linux/internal/core"
)

// Handler 处理一条 DNS 查询，返回应答；返回 nil 表示"丢弃"（客户端自己会重试）。
type Handler func(query []byte) []byte

// Server 是本机 UDP DNS 服务器。
//
// 与 Android 版在 TUN 上自己解析 IP 头不同，Linux 上我们直接监听
// 127.0.0.1:53 —— 系统把 resolv.conf 指向我们，内核就把查询当成普通 UDP
// 报文投递过来，不需要任何虚拟网卡、不需要 TUN、不需要 root 之外的权限。
//
// 这也是 Linux 版比 Windows/Android 版都轻的原因：没有报文截获，没有转发，
// 只处理"域名 → IP"这一件事。
type Server struct {
	pc      *net.UDPConn
	handler Handler
	log     *core.Logger

	workers chan struct{}

	mu      sync.Mutex
	running bool
	wg      sync.WaitGroup
}

// 并发上限：DNS 查询里最长会阻塞 900ms（选路预算），
// 太少会让冷启动期间的并发查询排队，太多会把探测预算摊薄。
const maxInflight = 64

func New(addr string, handler Handler, log *core.Logger) (*Server, error) {
	ua, err := net.ResolveUDPAddr("udp", addr)
	if err != nil {
		return nil, err
	}
	pc, err := net.ListenUDP("udp", ua)
	if err != nil {
		return nil, err
	}
	return &Server{
		pc:      pc,
		handler: handler,
		log:     log,
		workers: make(chan struct{}, maxInflight),
	}, nil
}

func (s *Server) Addr() string { return s.pc.LocalAddr().String() }

func (s *Server) Start() {
	s.mu.Lock()
	if s.running {
		s.mu.Unlock()
		return
	}
	s.running = true
	s.mu.Unlock()

	s.wg.Add(1)
	go s.readLoop()
}

func (s *Server) Stop() {
	s.mu.Lock()
	if !s.running {
		s.mu.Unlock()
		return
	}
	s.running = false
	s.mu.Unlock()

	_ = s.pc.Close()
	s.wg.Wait()
}

func (s *Server) readLoop() {
	defer s.wg.Done()
	buf := make([]byte, 4096)
	for {
		n, raddr, err := s.pc.ReadFromUDP(buf)
		if err != nil {
			s.mu.Lock()
			running := s.running
			s.mu.Unlock()
			if running {
				s.log.Warnf("DNS 读取失败：%v", err)
			}
			return
		}
		pkt := make([]byte, n)
		copy(pkt, buf[:n])

		select {
		case s.workers <- struct{}{}:
		default:
			// 全部 worker 忙：直接丢弃。客户端会自己重试，
			// 比在这里排队排到超时更好（排队会让用户等两次 5 秒）。
			s.log.Debugf("并发上限，丢弃一条查询")
			continue
		}

		s.wg.Add(1)
		go func() {
			defer s.wg.Done()
			defer func() { <-s.workers }()
			defer func() {
				if r := recover(); r != nil {
					s.log.Warnf("DNS worker panic：%v", r)
				}
			}()

			start := time.Now()
			resp := s.handler(pkt)
			if resp == nil {
				return
			}
			if err := s.pc.SetWriteDeadline(time.Now().Add(2 * time.Second)); err != nil {
				return
			}
			if _, err := s.pc.WriteToUDP(resp, raddr); err != nil {
				s.log.Debugf("应答写回失败：%v", err)
			}
			if d := time.Since(start); d > 500*time.Millisecond {
				s.log.Debugf("慢查询 %v", d)
			}
		}()
	}
}
