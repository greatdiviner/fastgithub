package system

import (
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// ResolvConf 负责 "把系统 DNS 指向本程序"，以及"可靠地还原"。
//
// 这是 Linux 版唯一会改动系统配置的地方，也是最容易把用户网络搞坏的地方，
// 因此处理逻辑必须满足三条：
//
//  1. 幂等：重复 Install 不会让备份被自己的配置覆盖（否则原始配置永久丢失）。
//  2. 可恢复：正常的 SIGTERM 会还原；进程被杀也会在下一次启动时自愈。
//  3. 保留语义：只改 nameserver，保留 search / options 等其它行。
type ResolvConf struct {
	Path      string // 默认 /etc/resolv.conf
	StatePath string // 备份与状态（默认 /var/lib/fastgithub/dns-state.json）
	ListenIP  string // 我们监听的地址，写入配置时用它
}

type dnsState struct {
	Path       string `json:"path"`
	WasSymlink bool   `json:"was_symlink"`
	LinkTarget string `json:"link_target"`
	Content    string `json:"content"`
	Mode       uint32 `json:"mode"`
	WrittenAt  string `json:"written_at"`
	ListenIP   string `json:"listen_ip"`
}

func DefaultResolvConf() *ResolvConf {
	return &ResolvConf{
		Path:      "/etc/resolv.conf",
		StatePath: "/var/lib/fastgithub/dns-state.json",
		ListenIP:  "127.0.0.1",
	}
}

// Nameservers 解析出当前生效的 nameserver 列表（ip:53 形式）。
func (r *ResolvConf) Nameservers() []string {
	data, err := os.ReadFile(r.Path)
	if err != nil {
		return nil
	}
	var out []string
	for _, line := range strings.Split(string(data), "\n") {
		f := strings.Fields(line)
		if len(f) >= 2 && f[0] == "nameserver" {
			ip := f[1]
			if net.ParseIP(ip) == nil {
				continue
			}
			out = append(out, net.JoinHostPort(ip, "53"))
		}
	}
	return out
}

// UpstreamCandidates 返回可作为"真实上游"的地址：
// 排除我们自己监听的地址（否则转发回流成死循环）。
func (r *ResolvConf) UpstreamCandidates() []string {
	var out []string
	self := net.JoinHostPort(r.ListenIP, "53")
	for _, s := range r.Nameservers() {
		if s == self {
			continue
		}
		out = append(out, s)
	}
	return out
}

// Pending 表示"上次没有正常还原"（存在状态文件）。
func (r *ResolvConf) Pending() bool {
	_, err := os.Stat(r.StatePath)
	return err == nil
}

// Install 备份原配置并把 nameserver 指向自己。
//
// 若发现残留状态（上次异常退出），先按旧状态还原，再重新备份——
// 这样备份永远是"用户原本的配置"，而不是我们自己写进去的那份。
func (r *ResolvConf) Install() error {
	if r.Pending() {
		if err := r.Restore(); err != nil {
			return fmt.Errorf("清理上次残留状态失败：%w", err)
		}
	}

	st := dnsState{Path: r.Path, ListenIP: r.ListenIP, WrittenAt: time.Now().Format(time.RFC3339)}

	fi, err := os.Lstat(r.Path)
	switch {
	case err == nil && fi.Mode()&os.ModeSymlink != 0:
		target, lerr := os.Readlink(r.Path)
		if lerr != nil {
			return lerr
		}
		st.WasSymlink = true
		st.LinkTarget = target
		st.Mode = 0o644
	case err == nil:
		data, rerr := os.ReadFile(r.Path)
		if rerr != nil {
			return rerr
		}
		st.Content = string(data)
		st.Mode = uint32(fi.Mode().Perm())
	case errors.Is(err, os.ErrNotExist):
		st.Content = ""
		st.Mode = 0o644
	default:
		return err
	}

	body := buildResolvBody(st.Content, r.ListenIP)
	// 先写状态再改配置：宁可留一个"多余的状态文件"（下次启动会自愈），
	// 也不能出现"配置已改但没有备份"的窗口。
	if err := writeState(r.StatePath, st); err != nil {
		return err
	}
	if err := writeFileAtomic(r.Path, body, os.FileMode(st.Mode)); err != nil {
		_ = os.Remove(r.StatePath)
		return err
	}
	return nil
}

// Restore 还原为备份的原始配置（幂等：没有状态文件就什么都不做）。
func (r *ResolvConf) Restore() error {
	data, err := os.ReadFile(r.StatePath)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	}
	var st dnsState
	if err := json.Unmarshal(data, &st); err != nil {
		// 状态文件损坏：无法确定原配置，保守地保留现状并报错，
		// 交由用户 `fastgithub restore --force-empty` 或手工处理。
		return fmt.Errorf("状态文件损坏：%w", err)
	}

	if st.WasSymlink {
		_ = os.Remove(r.Path)
		if err := os.Symlink(st.LinkTarget, r.Path); err != nil {
			// 目标可能已不存在（例如 systemd-resolved 被停用），退化成普通文件。
			if werr := writeFileAtomic(r.Path, st.Content, os.FileMode(st.Mode)); werr != nil {
				return err
			}
		}
	} else {
		mode := os.FileMode(st.Mode)
		if mode == 0 {
			mode = 0o644
		}
		if err := writeFileAtomic(r.Path, st.Content, mode); err != nil {
			return err
		}
	}
	return os.Remove(r.StatePath)
}

// buildResolvBody 在原始内容基础上替换 nameserver 行，保留 search / options。
func buildResolvBody(original, listenIP string) string {
	var kept []string
	for _, line := range strings.Split(original, "\n") {
		t := strings.TrimSpace(line)
		if t == "" {
			continue
		}
		if strings.HasPrefix(t, "nameserver") {
			continue
		}
		if strings.HasPrefix(t, "#") && strings.Contains(t, "fastgithub") {
			continue
		}
		kept = append(kept, line)
	}
	var sb strings.Builder
	sb.WriteString("# 由 FastGithub 生成；停止服务后会自动还原。请勿手工编辑。\n")
	sb.WriteString("nameserver " + listenIP + "\n")
	if len(kept) > 0 {
		sb.WriteString(strings.Join(kept, "\n") + "\n")
	}
	return sb.String()
}

func writeState(path string, st dnsState) error {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return err
	}
	b, err := json.MarshalIndent(st, "", "  ")
	if err != nil {
		return err
	}
	return writeFileAtomic(path, string(b)+"\n", 0o644)
}

// writeFileAtomic 先写临时文件再 rename：避免"写到一半断电"留下半个配置文件，
// 那会让整台机器的 DNS 直接坏掉。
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
	// rename 失败通常是容器里 /etc/resolv.conf 是 bind mount（EBUSY）或跨设备（EXDEV）。
	// 此时退化为原地覆盖：原子性丢失，但至少不会改坏配置。
	return os.WriteFile(path, []byte(content), mode)
}
