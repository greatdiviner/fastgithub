package selftest

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/greatdiviner/fastgithub/linux/internal/system"
)

// platformCases 是 Linux 专属的自检：接管/还原 /etc/resolv.conf 的四个语义。
func platformCases() []Case {
	return []Case{
		{"resolv：备份→接管→还原 保持原内容", caseResolvRoundTrip},
		{"resolv：重复接管不会覆盖备份（幂等）", caseResolvIdempotent},
		{"resolv：符号链接原样还原", caseResolvSymlink},
		{"resolv：只替换 nameserver，保留 search/options", caseResolvKeepsSearch},
	}
}

// ---------------------------------------------------------------- resolv

func caseResolvRoundTrip() error {
	dir, err := os.MkdirTemp("", "fg-rt-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	rc := &system.ResolvConf{
		Path:      filepath.Join(dir, "resolv.conf"),
		StatePath: filepath.Join(dir, "state.json"),
		ListenIP:  "127.0.0.1",
	}
	original := "# 用户原配置\nnameserver 192.168.1.1\nnameserver 223.5.5.5\n"
	if err := os.WriteFile(rc.Path, []byte(original), 0o644); err != nil {
		return err
	}
	if err := rc.Install(); err != nil {
		return err
	}
	got, _ := os.ReadFile(rc.Path)
	if !strings.Contains(string(got), "nameserver 127.0.0.1") {
		return fmt.Errorf("接管后未包含 127.0.0.1：%q", got)
	}
	// 接管后文件里只有我们自己的 nameserver，因此"可用上游"应为空
	// （真实上游必须来自接管前的快照，不能现场读文件——这正是要防自环的点）
	if servers := rc.UpstreamCandidates(); len(servers) != 0 {
		return fmt.Errorf("接管后上游候选 = %v，期望空", servers)
	}
	if err := rc.Restore(); err != nil {
		return err
	}
	back, _ := os.ReadFile(rc.Path)
	if string(back) != original {
		return fmt.Errorf("还原内容不一致：\n got=%q\nwant=%q", back, original)
	}
	return nil
}

func caseResolvIdempotent() error {
	dir, err := os.MkdirTemp("", "fg-idem-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	rc := &system.ResolvConf{
		Path:      filepath.Join(dir, "resolv.conf"),
		StatePath: filepath.Join(dir, "state.json"),
		ListenIP:  "127.0.0.1",
	}
	original := "nameserver 192.168.0.1\nsearch corp.local\n"
	if err := os.WriteFile(rc.Path, []byte(original), 0o644); err != nil {
		return err
	}
	// 连续两次接管：第二次不应把"自己写的配置"当成原始配置备份下来
	if err := rc.Install(); err != nil {
		return err
	}
	if err := rc.Install(); err != nil {
		return err
	}
	if err := rc.Restore(); err != nil {
		return err
	}
	back, _ := os.ReadFile(rc.Path)
	if string(back) != original {
		return fmt.Errorf("重复接管后还原出错：\n got=%q\nwant=%q", back, original)
	}
	return nil
}

func caseResolvSymlink() error {
	dir, err := os.MkdirTemp("", "fg-link-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	realPath := filepath.Join(dir, "stub-resolv.conf")
	if err := os.WriteFile(realPath, []byte("nameserver 127.0.0.53\n"), 0o644); err != nil {
		return err
	}
	linkPath := filepath.Join(dir, "resolv.conf")
	if err := os.Symlink(realPath, linkPath); err != nil {
		return err
	}
	rc := &system.ResolvConf{
		Path:      linkPath,
		StatePath: filepath.Join(dir, "state.json"),
		ListenIP:  "127.0.0.1",
	}
	if err := rc.Install(); err != nil {
		return err
	}
	if fi, err := os.Lstat(linkPath); err != nil || fi.Mode()&os.ModeSymlink != 0 {
		return fmt.Errorf("接管后应变成普通文件")
	}
	if err := rc.Restore(); err != nil {
		return err
	}
	fi, err := os.Lstat(linkPath)
	if err != nil {
		return err
	}
	if fi.Mode()&os.ModeSymlink == 0 {
		return fmt.Errorf("还原后应恢复为符号链接")
	}
	target, _ := os.Readlink(linkPath)
	if target != realPath {
		return fmt.Errorf("链接目标 = %q，期望 %q", target, realPath)
	}
	return nil
}

func caseResolvKeepsSearch() error {
	dir, err := os.MkdirTemp("", "fg-keep-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	rc := &system.ResolvConf{
		Path:      filepath.Join(dir, "resolv.conf"),
		StatePath: filepath.Join(dir, "state.json"),
		ListenIP:  "127.0.0.1",
	}
	original := "nameserver 192.168.1.1\nsearch corp.local example.com\noptions edns0\n"
	if err := os.WriteFile(rc.Path, []byte(original), 0o644); err != nil {
		return err
	}
	if err := rc.Install(); err != nil {
		return err
	}
	got, _ := os.ReadFile(rc.Path)
	s := string(got)
	if !strings.Contains(s, "search corp.local example.com") {
		return fmt.Errorf("丢失 search 行：%q", s)
	}
	if !strings.Contains(s, "options edns0") {
		return fmt.Errorf("丢失 options 行：%q", s)
	}
	if !strings.Contains(s, "nameserver 127.0.0.1") {
		return fmt.Errorf("缺少自己的 nameserver：%q", s)
	}
	return nil
}
