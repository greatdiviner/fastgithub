package webui

import (
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"strconv"
	"time"

	"github.com/greatdiviner/fastgithub/linux/internal/core"
)

// UI 是 Linux 版的本地面板。
//
// 为什么需要它：Linux 版是以服务（systemd）形态常驻的，命令行 `fastgithub logs`
// 只能看一次性快照。把它做成"本机 127.0.0.1 上的一个网页"，既能实时看日志，
// 又不引入任何 GUI 依赖（不用 GTK/Qt，不需要 X11，服务器上也能用；
// 远程机器通过 ssh -L 转发即可）。
//
// 安全边界：只绑 127.0.0.1，只允许同源请求，不提供任何"修改系统配置"的接口——
// 唯一的写操作是"重新测速"。
type UI struct {
	log    *core.Logger
	accel  *core.Accelerator
	state  func() Status
	server *http.Server
}

// Status 是面板要展示的运行状态。
type Status struct {
	Running   bool     `json:"running"`
	Listen    string   `json:"listen"`
	Upstream  []string `json:"upstream"`
	CacheSize int      `json:"cacheSize"`
	Total     int      `json:"totalLines"`
	Version   string   `json:"version"`
	// Traffic 是探测流量三桶快照（移动数据 / WiFi / 合计 + 当前网络），前端直接贴字符串。
	Traffic core.TrafficOverview `json:"traffic"`
	// Health 是连通率账本快照（首选可用率 = 首选的 IP 被坐实的轮次 / 给出答案的轮次）。
	Health map[string]any `json:"health"`
}

// LinesPayload 是 /api/logs 的响应。
type LinesPayload struct {
	Lines    []core.Line `json:"lines"`
	Total    int         `json:"total"`
	HasOlder bool        `json:"hasOlder"`
	FirstSeq int64       `json:"firstSeq"`
	LastSeq  int64       `json:"lastSeq"`
}

func New(log *core.Logger, accel *core.Accelerator, state func() Status) *UI {
	return &UI{log: log, accel: accel, state: state}
}

// Start 在 addr 上启动面板；返回 nil 表示可以监听。
func (u *UI) Start(addr string) error {
	mux := http.NewServeMux()
	mux.HandleFunc("/", u.handleIndex)
	mux.HandleFunc("/api/state", u.handleState)
	mux.HandleFunc("/api/logs", u.handleLogs)
	mux.HandleFunc("/api/refresh", u.handleRefresh)

	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return err
	}
	u.server = &http.Server{
		Handler:           sameOrigin(mux),
		ReadHeaderTimeout: 5 * time.Second,
	}
	go func() { _ = u.server.Serve(ln) }()
	return nil
}

func (u *UI) Addr() string {
	if u.server == nil {
		return ""
	}
	return u.server.Addr
}

func (u *UI) Stop() {
	if u.server != nil {
		_ = u.server.Close()
	}
}

// sameOrigin 拒绝跨站写操作：面板能被本机任何网页 iframe 到的话，
// 一个恶意页面就能触发"重新测速"把缓存打空。
func sameOrigin(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPost {
			origin := r.Header.Get("Origin")
			if origin != "" {
				host := r.Host
				if origin != "http://"+host && origin != "https://"+host {
					http.Error(w, "cross-origin request rejected", http.StatusForbidden)
					return
				}
			}
		}
		next.ServeHTTP(w, r)
	})
}

func (u *UI) handleIndex(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	_, _ = w.Write([]byte(pageHTML))
}

// Page 返回内嵌面板的 HTML。自检据此断言关键行为（如回前台复位粘底）确实在页面里，
// 避免改 JS 时把这些规则漏掉。
func Page() string { return pageHTML }

func (u *UI) handleState(w http.ResponseWriter, _ *http.Request) {
	// 面板每 2 秒轮询一次，顺手刷新"当前算不算移动数据"（内部 5 秒节流），
	// 这样流量快照里的网络标签永远是新的，而不用另开一个后台循环。
	core.NetWatcher.Refresh(false)
	writeJSON(w, u.state())
}

// handleLogs 支持三种取法：
//
//	?after=<seq>              增量（轮询新行）
//	?before=<seq>&limit=<n>   懒加载更早的行（用户把滚动条拖到顶部时）
//	无参数                     最近 500 行（首屏）
func (u *UI) handleLogs(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	var lines []core.Line
	hasOlder := false

	if s := q.Get("after"); s != "" {
		after, _ := strconv.ParseInt(s, 10, 64)
		lines = u.log.Since(after)
	} else if s := q.Get("before"); s != "" {
		before, _ := strconv.ParseInt(s, 10, 64)
		limit := 500
		if v, err := strconv.Atoi(q.Get("limit")); err == nil && v > 0 && v <= 2000 {
			limit = v
		}
		lines = u.log.Before(before, limit)
		hasOlder = len(lines) > 0 && lines[0].Seq > 1
	} else {
		lines = u.log.Last(500)
		hasOlder = len(lines) > 0 && lines[0].Seq > 1
	}

	var first, last int64
	if len(lines) > 0 {
		first, last = lines[0].Seq, lines[len(lines)-1].Seq
	}
	writeJSON(w, LinesPayload{
		Lines:    lines,
		Total:    u.log.Total(),
		HasOlder: hasOlder,
		FirstSeq: first,
		LastSeq:  last,
	})
}

func (u *UI) handleRefresh(w http.ResponseWriter, _ *http.Request) {
	if u.accel == nil {
		http.Error(w, "accelerator not running", http.StatusServiceUnavailable)
		return
	}
	go func() {
		u.accel.OnNetworkChanged()
		u.accel.RefreshWarm()
	}()
	writeJSON(w, map[string]string{"result": "started"})
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	if err := json.NewEncoder(w).Encode(v); err != nil {
		_, _ = fmt.Fprintf(w, `{"error":%q}`, err.Error())
	}
}
