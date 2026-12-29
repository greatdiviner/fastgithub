package core

import (
	"fmt"
	"io"
	"sort"
	"sync"
	"time"
)

// Logger 是一个带环形缓存的日志器：既写 stderr（便于 journalctl / 重定向），
// 也保留最近 N 行供 `fastgithub logs` 与界面查看。
//
// 为什么要有内存副本：这个程序以 root 跑在后台，用户排查问题时通常不想
// 去翻 journal，而是直接 `fastgithub logs` 看最近发生了什么。
// Line 是带序号的日志行。序号让界面可以"只取比上次更新的部分"，
// 也让懒加载能按 before/after 精确切片。
type Line struct {
	Seq  int64
	Text string
}

type Logger struct {
	mu      sync.Mutex
	seq     int64
	lines   []Line
	max     int
	verbose bool
	out     io.Writer // nil 表示只留在内存里
}

// NewLogger 构造日志器。out 为 nil 时只在内存保留（供 `fastgithub logs` 读）。
func NewLogger(max int, verbose bool, out io.Writer) *Logger {
	if max <= 0 {
		max = 30000
	}
	return &Logger{max: max, verbose: verbose, out: out}
}

func (l *Logger) Infof(format string, a ...any) {
	l.add("", fmt.Sprintf(format, a...))
}

func (l *Logger) Debugf(format string, a ...any) {
	if !l.verbose {
		return
	}
	l.add("· ", fmt.Sprintf(format, a...))
}

// Warnf 用于"必须让用户看见"的异常，即使不开 verbose 也输出。
func (l *Logger) Warnf(format string, a ...any) {
	l.add("! ", fmt.Sprintf(format, a...))
}

func (l *Logger) add(prefix, msg string) {
	line := prefix + time.Now().Format("15:04:05") + "  " + msg
	l.mu.Lock()
	l.seq++
	l.lines = append(l.lines, Line{Seq: l.seq, Text: line})
	if len(l.lines) > l.max {
		l.lines = l.lines[len(l.lines)-l.max:]
	}
	w := l.out
	l.mu.Unlock()

	if w != nil {
		fmt.Fprintln(w, line)
	}
}

// Lines 返回日志文本副本（从旧到新）。
func (l *Logger) Lines() []string {
	l.mu.Lock()
	defer l.mu.Unlock()
	out := make([]string, len(l.lines))
	for i, ln := range l.lines {
		out[i] = ln.Text
	}
	return out
}

// Since 返回序号 > after 的所有行（供界面轮询增量）。
func (l *Logger) Since(after int64) []Line {
	l.mu.Lock()
	defer l.mu.Unlock()
	// 日志是环形缓冲，after 可能已被裁掉；取第一个 Seq > after 的位置
	lo := sort.Search(len(l.lines), func(i int) bool { return l.lines[i].Seq > after })
	out := make([]Line, len(l.lines)-lo)
	copy(out, l.lines[lo:])
	return out
}

// Before 返回序号 < before 的最近 limit 行（供"向上滚动懒加载"）。
func (l *Logger) Before(before int64, limit int) []Line {
	l.mu.Lock()
	defer l.mu.Unlock()
	hi := sort.Search(len(l.lines), func(i int) bool { return l.lines[i].Seq >= before })
	lo := hi - limit
	if lo < 0 {
		lo = 0
	}
	if hi < 0 {
		hi = 0
	}
	out := make([]Line, hi-lo)
	copy(out, l.lines[lo:hi])
	return out
}

// Last 返回最近 n 行（首屏渲染用）。
func (l *Logger) Last(n int) []Line {
	l.mu.Lock()
	defer l.mu.Unlock()
	lo := len(l.lines) - n
	if lo < 0 {
		lo = 0
	}
	out := make([]Line, len(l.lines)-lo)
	copy(out, l.lines[lo:])
	return out
}

// Total 返回当前保留的总行数。
func (l *Logger) Total() int {
	l.mu.Lock()
	defer l.mu.Unlock()
	return len(l.lines)
}
