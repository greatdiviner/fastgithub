package system

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

// Resolver 负责把 GitHub 系域名交给本程序解析，以及可靠地撤销。
//
// macOS 上的做法和 Linux 完全不同，这里刻意不复用"改 /etc/resolv.conf"的思路：
//
//	Linux：/etc/resolv.conf 只支持一组全局 nameserver，改它等于接管全机 DNS。
//	macOS：mDNSResponder 支持**按域名分区**的解析器（/etc/resolver/<domain>），
//	       写一个文件就只影响该域名及其子域，其余域名完全不受影响。
//
// 为什么必须用后者：
//
//  1. 影响面从天级降到"只影响 GitHub 这几个域名"。程序被 kill -9 之后，
//     最坏情况是 GitHub 打不开（因为文件指向一个没人应答的 127.0.0.1），
//     而不是全机断网——Linux 版那种"整机 DNS 挂掉"的风险在 macOS 上直接消失。
//  2. 不需要动网络服务、不需要 networksetup、不需要重建配置，文件写完即生效
//     （mDNSResponder 监听 /etc/resolver 目录），撤销就是删文件。
//
// 代价：/etc/resolver 只能按域名后缀匹配，所以每个要接管的域后缀写一个文件。
type Resolver struct {
	Dir       string   // 默认 /etc/resolver
	StatePath string   // 状态与备份（默认 /usr/local/var/fastgithub/dns-state.json）
	ListenIP  string   // 我们监听的地址
	Port      int      // 我们监听的端口（resolver 文件里的 port 字段）
	Domains   []string // 要接管的域后缀，每个对应一个 /etc/resolver/<domain> 文件

	// UpstreamFunc 返回"当前系统真正的上游 DNS"（ip:port）。
	// 单独抽出来是为了让离线自检能注入假值——自检不允许依赖本机网络状态。
	UpstreamFunc func() []string
}

type resolverState struct {
	Dir       string   `json:"dir"`
	ListenIP  string   `json:"listen_ip"`
	Port      int      `json:"port"`
	Domains   []string `json:"domains"`
	Upstream  []string `json:"upstream"` // 接管前快照的真实上游，用于换网兜底
	WrittenAt string   `json:"written_at"`

	// BackedUp 记录"接管前该位置已有的、不是我们写的"文件内容（键是域名）。
	// 少数用户会自己在 /etc/resolver/github.com 里把域名指到内网 DNS，
	// 我们覆盖后必须原样还回去，不能一删了之。
	BackedUp map[string]string `json:"backed_up,omitempty"`
}

// marker 是写进 resolver 文件的标记行：撤销时只删带标记的文件，
// 绝不碰用户自己手工建的 /etc/resolver 文件。
const marker = "# 由 FastGithub 生成；停止服务后会自动删除。请勿手工编辑。"

// DefaultDomains 是必须接管的域后缀。
//
// 注意 macOS 的匹配规则是"后缀匹配"，所以 github.com 一个文件就覆盖了
// api.github.com / codeload.github.com / uploads.github.com 等全部子域；
// githubusercontent.com 覆盖 raw. 与 objects.；githubassets.com 覆盖
// github.githubassets.com；github.io 覆盖 *.github.io。
func DefaultDomains() []string {
	return []string{"github.com", "githubusercontent.com", "githubassets.com", "github.io"}
}

func DefaultResolver() *Resolver {
	return &Resolver{
		Dir:          "/etc/resolver",
		StatePath:    "/usr/local/var/fastgithub/dns-state.json",
		ListenIP:     "127.0.0.1",
		Port:         53,
		Domains:      DefaultDomains(),
		UpstreamFunc: SystemUpstreams,
	}
}

func (r *Resolver) upstreamFunc() func() []string {
	if r.UpstreamFunc != nil {
		return r.UpstreamFunc
	}
	return SystemUpstreams
}

// Nameservers 返回当前系统上游 DNS（ip:port 形式）。
func (r *Resolver) Nameservers() []string {
	return r.upstreamFunc()()
}

// UpstreamCandidates 返回可作为"真实上游"的地址：排除自己。
//
// 顺序上优先用接管前的快照（state 文件里的 upstream）：接管期间现场查到的
// 上游可能已经被我们自己的 resolver 文件污染，只有快照是干净的。
func (r *Resolver) UpstreamCandidates() []string {
	self := net.JoinHostPort(r.ListenIP, strconv.Itoa(r.port()))
	var out []string
	seen := map[string]struct{}{}
	add := func(list []string) {
		for _, s := range list {
			if s == "" || s == self {
				continue
			}
			if _, ok := seen[s]; ok {
				continue
			}
			seen[s] = struct{}{}
			out = append(out, s)
		}
	}
	if st, err := r.readState(); err == nil {
		add(st.Upstream)
	}
	add(r.Nameservers())
	return out
}

func (r *Resolver) port() int {
	if r.Port <= 0 {
		return 53
	}
	return r.Port
}

// Pending 表示"上次没有正常撤销"（存在状态文件）。
func (r *Resolver) Pending() bool {
	_, err := os.Stat(r.StatePath)
	return err == nil
}

// Install 写 resolver 文件，把 GitHub 系域名指向自己。
//
// 若发现残留状态（上次异常退出），先按旧状态撤销，再重新写——
// 这样状态里的"上游快照"永远是用户真实的网络环境，而不是我们自己的地址。
func (r *Resolver) Install() error {
	if r.Pending() {
		if err := r.Restore(); err != nil {
			return fmt.Errorf("清理上次残留状态失败：%w", err)
		}
	}

	upstream := r.Nameservers()
	st := resolverState{
		Dir:       r.Dir,
		ListenIP:  r.ListenIP,
		Port:      r.port(),
		Domains:   append([]string(nil), r.domains()...),
		Upstream:  upstream,
		WrittenAt: time.Now().Format(time.RFC3339),
	}

	// 接管前先记录"已有的、不是我们的"文件，撤销时原样还回去。
	// 这一步必须在写状态之前做，否则崩溃窗口里会永久丢掉用户配置。
	for _, d := range st.Domains {
		data, err := os.ReadFile(filepath.Join(r.Dir, d))
		if err != nil {
			continue
		}
		if strings.Contains(string(data), "FastGithub") {
			continue // 我们上次写的，无需备份
		}
		if st.BackedUp == nil {
			st.BackedUp = map[string]string{}
		}
		st.BackedUp[d] = string(data)
	}

	// 先落状态再改文件：宁可留一个多余的状态文件（下次启动自愈），
	// 也不能出现"域名已接管但没有上游快照"的窗口——那会让我们自己的
	// 出站解析打到 127.0.0.1 上形成死循环。
	if err := r.writeState(st); err != nil {
		return err
	}
	if err := os.MkdirAll(r.Dir, 0o755); err != nil {
		_ = os.Remove(r.StatePath)
		return err
	}
	for _, d := range st.Domains {
		body := marker + "\n" +
			"nameserver " + r.ListenIP + "\n" +
			"port " + strconv.Itoa(st.Port) + "\n"
		if err := writeFileAtomic(filepath.Join(r.Dir, d), body, 0o644); err != nil {
			// 半途失败要回滚已写的文件，避免留下"部分域名指向空端口"
			_ = r.removeOurs(st.Domains)
			_ = os.Remove(r.StatePath)
			return err
		}
	}
	return nil
}

// Restore 删除我们自己写的 resolver 文件（幂等：没有状态文件就什么都不做）。
func (r *Resolver) Restore() error {
	st, err := r.readState()
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	}
	dir := st.Dir
	if dir == "" {
		dir = r.Dir
	}
	if err := r.removeOursIn(dir, st.Domains); err != nil {
		return err
	}
	// 把接管前被覆盖的用户文件原样写回去。
	for d, content := range st.BackedUp {
		if err := writeFileAtomic(filepath.Join(dir, d), content, 0o644); err != nil {
			return fmt.Errorf("还原被覆盖的解析器文件 %s 失败：%w", d, err)
		}
	}
	return os.Remove(r.StatePath)
}

func (r *Resolver) removeOurs(domains []string) error {
	return r.removeOursIn(r.Dir, domains)
}

// removeOursIn 只删"内容里有我们标记"的文件：万一用户自己在 /etc/resolver
// 建了同名文件（很常见的做法，比如把 github.com 指到内网 DNS），
// 我们无权删除，也不该删除。
func (r *Resolver) removeOursIn(dir string, domains []string) error {
	for _, d := range domains {
		path := filepath.Join(dir, d)
		data, err := os.ReadFile(path)
		if err != nil {
			if errors.Is(err, os.ErrNotExist) {
				continue
			}
			return err
		}
		if !strings.Contains(string(data), "FastGithub") {
			continue // 不是我们写的，保留
		}
		if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
	}
	return nil
}

func (r *Resolver) domains() []string {
	if len(r.Domains) > 0 {
		return r.Domains
	}
	return DefaultDomains()
}

func (r *Resolver) readState() (resolverState, error) {
	var st resolverState
	data, err := os.ReadFile(r.StatePath)
	if err != nil {
		return st, err
	}
	if err := json.Unmarshal(data, &st); err != nil {
		return st, fmt.Errorf("状态文件损坏：%w", err)
	}
	return st, nil
}

func (r *Resolver) writeState(st resolverState) error {
	if err := os.MkdirAll(filepath.Dir(r.StatePath), 0o755); err != nil {
		return err
	}
	b, err := json.MarshalIndent(st, "", "  ")
	if err != nil {
		return err
	}
	return writeFileAtomic(r.StatePath, string(b)+"\n", 0o644)
}

// SystemUpstreams 从 `scutil --dns` 里读出系统当前使用的递归解析器。
//
// 为什么不读 /etc/resolv.conf：在 macOS 上那是给 Unix 层留的兼容文件，
// 内容常常滞后甚至写的是运营商旧地址；scutil --dns 是 mDNSResponder 的真实视图。
func SystemUpstreams() []string {
	out, err := exec.Command("scutil", "--dns").Output()
	if err != nil {
		return nil
	}
	var list []string
	seen := map[string]struct{}{}
	for _, line := range strings.Split(string(out), "\n") {
		line = strings.TrimSpace(line)
		// 形如 "nameserver[0] : 192.168.1.1"
		if !strings.HasPrefix(line, "nameserver[") {
			continue
		}
		i := strings.Index(line, ":")
		if i < 0 {
			continue
		}
		ip := strings.TrimSpace(line[i+1:])
		if net.ParseIP(ip) == nil {
			continue
		}
		if ip == "127.0.0.1" || ip == "::1" {
			continue
		}
		hp := net.JoinHostPort(ip, "53")
		if _, ok := seen[hp]; ok {
			continue
		}
		seen[hp] = struct{}{}
		list = append(list, hp)
	}
	return list
}

// writeFileAtomic 先写临时文件再 rename：避免"写到一半"留下半个 resolver 文件。
func writeFileAtomic(path, content string, mode os.FileMode) error {
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, ".fastgithub-*")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)

	if _, err := tmp.WriteString(content); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Chmod(mode); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(tmpName, path); err == nil {
		return nil
	}
	// rename 失败（跨设备 / 权限受限）时退化为原地覆盖：原子性丢失但不改坏配置。
	return os.WriteFile(path, []byte(content), mode)
}
