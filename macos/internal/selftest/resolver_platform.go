package selftest

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/greatdiviner/fastgithub/macos/internal/system"
)

// platformCases 是 macOS 专属的自检。
//
// 与 Linux 那组"改 resolv.conf"的用例刻意不同：macOS 的接管是**按域名**
// 写 /etc/resolver/<domain>，语义差别集中在三点，所以只测这三点：
//   - 只写声明过的域名文件，不多不少；
//   - 撤销干净且幂等（进程被 kill -9 后残留也能自愈）；
//   - 用户自己的同名文件不能丢。
//
// 文件名不用 *_darwin.go：那会被 Go 的 GOOS 约束排除，导致在 Linux 上
// 跑本模块的离线自检时找不到 platformCases（本环境无真机 macOS 时的验证手段）。
func platformCases() []Case {
	return []Case{
		{"resolver：接管后只写声明域名的文件", caseResolverInstall},
		{"resolver：撤销后不留残留、重复接管幂等", caseResolverIdempotent},
		{"resolver：被覆盖的用户文件撤销时原样还原", caseResolverRestoreBackup},
		{"resolver：上游候选排除自身且去重", caseResolverUpstream},
	}
}

func tempResolver(t string) (*system.Resolver, string, error) {
	dir, err := os.MkdirTemp("", t)
	if err != nil {
		return nil, "", err
	}
	rc := &system.Resolver{
		Dir:       filepath.Join(dir, "resolver"),
		StatePath: filepath.Join(dir, "state.json"),
		ListenIP:  "127.0.0.1",
		Port:      53,
		Domains:   []string{"github.com", "githubusercontent.com"},
		UpstreamFunc: func() []string {
			return []string{"192.168.1.1:53", "223.5.5.5:53"}
		},
	}
	return rc, dir, nil
}

func caseResolverInstall() error {
	rc, dir, err := tempResolver("fg-mac-inst-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	if err := rc.Install(); err != nil {
		return err
	}
	for _, d := range rc.Domains {
		b, err := os.ReadFile(filepath.Join(rc.Dir, d))
		if err != nil {
			return fmt.Errorf("%s 未写入：%w", d, err)
		}
		body := string(b)
		if !strings.Contains(body, "nameserver 127.0.0.1") || !strings.Contains(body, "port 53") {
			return fmt.Errorf("%s 内容不对：%q", d, body)
		}
	}
	entries, _ := os.ReadDir(rc.Dir)
	if len(entries) != len(rc.Domains) {
		return fmt.Errorf("resolver 目录里多出了文件：%d != %d", len(entries), len(rc.Domains))
	}
	return nil
}

func caseResolverIdempotent() error {
	rc, dir, err := tempResolver("fg-mac-idem-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	if err := rc.Install(); err != nil {
		return err
	}
	// 模拟"进程被 kill -9，文件留在原地"：第二次启动应先自愈再接管
	if err := rc.Install(); err != nil {
		return err
	}
	if !rc.Pending() {
		return fmt.Errorf("接管期间应有待撤销状态")
	}
	if err := rc.Restore(); err != nil {
		return err
	}
	entries, _ := os.ReadDir(rc.Dir)
	if len(entries) != 0 {
		return fmt.Errorf("撤销后仍有残留：%v", entries)
	}
	if rc.Pending() {
		return fmt.Errorf("撤销后状态文件应被删除")
	}
	return rc.Restore()
}

func caseResolverRestoreBackup() error {
	rc, dir, err := tempResolver("fg-mac-bak-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	if err := os.MkdirAll(rc.Dir, 0o755); err != nil {
		return err
	}
	userFile := filepath.Join(rc.Dir, "github.com")
	userBody := "nameserver 10.0.0.53\n# 内网自建 DNS\n"
	if err := os.WriteFile(userFile, []byte(userBody), 0o644); err != nil {
		return err
	}
	if err := rc.Install(); err != nil {
		return err
	}
	if b, _ := os.ReadFile(userFile); !strings.Contains(string(b), "127.0.0.1") {
		return fmt.Errorf("接管失败：%q", string(b))
	}
	if err := rc.Restore(); err != nil {
		return err
	}
	back, err := os.ReadFile(userFile)
	if err != nil {
		return fmt.Errorf("用户自己的解析器文件被删了：%w", err)
	}
	if string(back) != userBody {
		return fmt.Errorf("用户文件未原样还原：\n got=%q\nwant=%q", back, userBody)
	}
	return nil
}

func caseResolverUpstream() error {
	rc, dir, err := tempResolver("fg-mac-up-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)

	// 把自己也混进去，验证自环保护
	rc.UpstreamFunc = func() []string {
		return []string{"127.0.0.1:53", "8.8.8.8:53", "8.8.8.8:53", "1.1.1.1:53"}
	}
	got := rc.UpstreamCandidates()
	if len(got) != 2 || got[0] != "8.8.8.8:53" || got[1] != "1.1.1.1:53" {
		return fmt.Errorf("上游候选 = %v，期望 [8.8.8.8:53 1.1.1.1:53]", got)
	}
	// 接管后现场读到的上游可能已被污染，快照必须仍可用
	if err := rc.Install(); err != nil {
		return err
	}
	rc.UpstreamFunc = func() []string { return []string{"127.0.0.1:53"} }
	if got2 := rc.UpstreamCandidates(); len(got2) == 0 {
		return fmt.Errorf("接管后上游候选不应为空（应从快照恢复）")
	}
	// 连 scutil 都读不到时，只靠快照也要有候选
	rc.UpstreamFunc = func() []string { return nil }
	if got3 := rc.UpstreamCandidates(); len(got3) != 2 {
		return fmt.Errorf("仅靠快照的上游候选 = %v，期望 2 个", got3)
	}
	return rc.Restore()
}
