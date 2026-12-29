package system

import (
	"crypto/md5"
	"encoding/hex"
	"os"
	"time"
)

// NetWatcher 通过 /proc/net/route 的内容变化检测"默认路由变了"。
//
// 为什么不用 netlink（RTMGRP_ROUTE）：那需要引入第三方库或手写 netlink 报文，
// 而这个程序唯一关心的是"默认路由被谁承载"——它变了就意味着换网（插拔网线、
// 换 WiFi、连上 VPN），旧的最优 IP 全部作废。读一个 30 行的伪文件足够，
// 而且零依赖、零特权。
type NetWatcher struct {
	last  string
	poll  time.Duration
	OnNet func()
}

func NewNetWatcher(poll time.Duration, onNet func()) *NetWatcher {
	if poll <= 0 {
		poll = 10 * time.Second
	}
	return &NetWatcher{poll: poll, OnNet: onNet, last: routeFingerprint()}
}

func (w *NetWatcher) Run(stop <-chan struct{}) {
	t := time.NewTicker(w.poll)
	defer t.Stop()
	for {
		select {
		case <-stop:
			return
		case <-t.C:
			fp := routeFingerprint()
			if fp != w.last {
				w.last = fp
				if w.OnNet != nil {
					w.OnNet()
				}
			}
		}
	}
}

func routeFingerprint() string {
	data, err := os.ReadFile("/proc/net/route")
	if err != nil {
		return ""
	}
	sum := md5.Sum(data)
	return hex.EncodeToString(sum[:8])
}
