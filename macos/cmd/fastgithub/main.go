package main

import (
	"flag"
	"fmt"
	"os"
	"strings"
	"time"

	"github.com/greatdiviner/fastgithub/macos/internal/core"
	"github.com/greatdiviner/fastgithub/macos/internal/selftest"
	"github.com/greatdiviner/fastgithub/macos/internal/system"
)

const version = "1.0.19"

const usage = `FastGithub for macOS %s —— 只接管 DNS 的 GitHub 加速器

用法：
  sudo fastgithub run [选项]      前台运行并接管 GitHub 系域名（launchd 也调它）
  sudo fastgithub install         安装为 launchd 服务（开机自启、崩溃重启）
  sudo fastgithub uninstall       停止并移除服务，同时清理 /etc/resolver
  sudo fastgithub restore         仅删除 /etc/resolver 下的接管文件（异常退出后的急救）
       fastgithub status          查看运行状态
       fastgithub logs [-f] [n]   打印日志（-f 持续跟随，类似 tail -f）
       fastgithub selftest        离线自检（不联网、不改系统配置）
       fastgithub version         版本

run 的选项：
  --listen 127.0.0.1:53   监听地址；端口被占用时可换 5353
  --no-resolv             不写 /etc/resolver，只起服务（自己配上游转发）
  --doh <url,url>         覆盖默认 DoH 端点列表
  --log-file <path>       日志文件（默认 /var/log/fastgithub.log）
  --web <addr>            本地面板地址（默认 127.0.0.1:8787；传空串关闭）
  --resolver-dir <path>   自定义 /etc/resolver 目录（测试用）
  --force-lean            WiFi/有线也走省流量档（移动网络始终省流，不受此开关影响）
  --verbose               打印选路细节
`

func main() {
	args := os.Args[1:]
	cmd := "run"
	if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
		cmd = args[0]
		args = args[1:]
	}

	switch cmd {
	case "run":
		os.Exit(cmdRun(args))
	case "selftest":
		os.Exit(cmdSelftest(args))
	case "restore":
		os.Exit(cmdRestore(args))
	case "install":
		os.Exit(cmdInstall())
	case "uninstall":
		os.Exit(cmdUninstall())
	case "status":
		os.Exit(cmdStatus())
	case "logs":
		os.Exit(cmdLogs(args))
	case "version", "-v", "--version":
		fmt.Printf("FastGithub for macOS %s\n", version)
	case "help", "-h", "--help":
		fmt.Printf(usage, version)
	default:
		fmt.Fprintf(os.Stderr, "未知子命令 %q\n\n", cmd)
		fmt.Printf(usage, version)
		os.Exit(2)
	}
}

func cmdRun(args []string) int {
	fs := flag.NewFlagSet("run", flag.ContinueOnError)
	listen := fs.String("listen", defaultListen, "监听地址")
	noResolv := fs.Bool("no-resolv", false, "不写 /etc/resolver")
	verbose := fs.Bool("verbose", false, "详细日志")
	logFile := fs.String("log-file", "/var/log/fastgithub.log", "日志文件")
	dohList := fs.String("doh", "", "DoH 端点，逗号分隔")
	webAddr := fs.String("web", "127.0.0.1:8787", "本地面板地址，空串关闭")
	resolverDir := fs.String("resolver-dir", "", "自定义 /etc/resolver 目录")
	// 强制省流量：热点 / 5G CPE / 某些运营商 APN 会被判成不限量，自动判档在这种场景下是错的
	forceLean := fs.Bool("force-lean", false, "WiFi/有线也走省流量档（移动网络始终省流，不受此开关影响）")
	if err := fs.Parse(args); err != nil {
		return 2
	}

	o := runOptions{
		listen:      *listen,
		noResolv:    *noResolv,
		verbose:     *verbose,
		logFile:     *logFile,
		resolverDir: *resolverDir,
		web:         *webAddr,
	}
	if *forceLean {
		core.SetForceLean(true)
	}
	if *dohList != "" {
		for _, s := range strings.Split(*dohList, ",") {
			if s = strings.TrimSpace(s); s != "" {
				o.doh = append(o.doh, s)
			}
		}
	}

	// 需要 root 的两个理由：绑定 <1024 端口、写 /etc/resolver。
	// 用 --no-resolv + 高位端口时可以非 root 跑，方便调试。
	needRoot := !o.noResolv || strings.HasSuffix(o.listen, ":53")
	if needRoot && os.Geteuid() != 0 {
		fmt.Fprintln(os.Stderr, "此操作需要 root 权限（绑定 53 端口 / 写 /etc/resolver）。")
		fmt.Fprintln(os.Stderr, "请用 sudo 运行，或加 --no-resolv --listen 127.0.0.1:5353 做免 root 调试。")
		return 1
	}
	return runForeground(o)
}

func cmdSelftest(_ []string) int {
	fmt.Printf("FastGithub for macOS %s 自检\n\n", version)
	pass, fail := selftest.Run(true)
	fmt.Printf("\n%d 项通过，%d 项失败\n", pass, fail)
	if fail > 0 {
		return 1
	}
	return 0
}

func cmdRestore(args []string) int {
	fs := flag.NewFlagSet("restore", flag.ContinueOnError)
	quiet := fs.Bool("quiet", false, "静默")
	resolverDir := fs.String("resolver-dir", "", "自定义 /etc/resolver 目录")
	if err := fs.Parse(args); err != nil {
		return 2
	}

	rc := system.DefaultResolver()
	if *resolverDir != "" {
		rc.Dir = *resolverDir
	}
	if os.Geteuid() != 0 {
		fmt.Fprintln(os.Stderr, "清理 /etc/resolver 需要 root 权限。")
		return 1
	}
	if !rc.Pending() {
		if !*quiet {
			fmt.Println("没有待清理的配置（/etc/resolver 未被本程序接管，或已清理）。")
		}
		return 0
	}
	if err := rc.Restore(); err != nil {
		fmt.Fprintf(os.Stderr, "清理失败：%v\n", err)
		return 1
	}
	if !*quiet {
		fmt.Printf("已清理 %s\n", rc.Dir)
	}
	return 0
}

func cmdInstall() int {
	fmt.Println("安装 launchd 服务…")
	if err := system.InstallService("", func(s string) { fmt.Println("  " + s) }); err != nil {
		fmt.Fprintf(os.Stderr, "安装失败：%v\n", err)
		return 1
	}
	fmt.Println("\n完成。常用命令：")
	fmt.Println("  sudo fastgithub status           查看状态")
	fmt.Println("  sudo fastgithub logs -f          跟踪日志（/var/log/fastgithub.log）")
	fmt.Println("  sudo fastgithub uninstall        卸载并清理 /etc/resolver")
	return 0
}

func cmdUninstall() int {
	rc := system.DefaultResolver()
	if err := system.UninstallService(rc.Restore, func(s string) { fmt.Println("  " + s) }); err != nil {
		fmt.Fprintf(os.Stderr, "卸载失败：%v\n", err)
		return 1
	}
	return 0
}

func cmdStatus() int {
	rc := system.DefaultResolver()
	fmt.Printf("版本：%s\n", version)
	fmt.Println(system.ServiceStatus())
	if pid, ok := pidRunning(); ok {
		fmt.Printf("前台进程：运行中（pid %d）\n", pid)
	} else {
		fmt.Println("前台进程：未运行")
	}
	if rc.Pending() {
		fmt.Println("DNS 接管：接管中（/etc/resolver/<域名> 指向本程序）")
	} else {
		fmt.Println("DNS 接管：未接管（/etc/resolver 下无本程序文件）")
	}
	fmt.Printf("上游 DNS：%s\n", strings.Join(rc.UpstreamCandidates(), ","))
	return 0
}

func cmdLogs(args []string) int {
	follow := false
	var rest []string
	for _, a := range args {
		if a == "-f" || a == "--follow" {
			follow = true
		} else {
			rest = append(rest, a)
		}
	}
	n := 60
	if len(rest) > 0 {
		fmt.Sscanf(rest[0], "%d", &n)
		if n <= 0 {
			n = 60
		}
	}
	if follow {
		return tailFollow("/var/log/fastgithub.log", n)
	}
	data, err := os.ReadFile("/var/log/fastgithub.log")
	if err != nil {
		fmt.Fprintf(os.Stderr, "读日志失败（%v）。服务模式下请用：sudo fastgithub logs -n %d\n", err, n)
		return 1
	}
	lines := strings.Split(strings.TrimRight(string(data), "\n"), "\n")
	if len(lines) > n {
		lines = lines[len(lines)-n:]
	}
	fmt.Println(strings.Join(lines, "\n"))
	return 0
}

// tailFollow 等价于 tail -f：先打印末尾 n 行，然后持续输出新增内容。
// 这是命令行侧对"跟随最新"的对应实现——Ctrl+C 退出即等于"停止跟随"。
func tailFollow(path string, n int) int {
	f, err := os.Open(path)
	if err != nil {
		fmt.Fprintf(os.Stderr, "打开日志失败（%v）。服务模式下请用：sudo fastgithub logs -f\n", err)
		return 1
	}
	defer f.Close()

	// 先定位到末尾 n 行
	if st, err := f.Stat(); err == nil {
		size := st.Size()
		const chunk = 64 * 1024
		var buf []byte
		offset := size
		lines := 0
		for offset > 0 && lines <= n {
			readSize := int64(chunk)
			if offset < readSize {
				readSize = offset
			}
			offset -= readSize
			buf = make([]byte, readSize)
			if _, err := f.ReadAt(buf, offset); err != nil {
				break
			}
			for _, b := range buf {
				if b == '\n' {
					lines++
				}
			}
		}
		if _, err := f.Seek(offset, 0); err == nil {
			all := make([]byte, size-offset)
			_, _ = f.Read(all)
			parts := strings.Split(strings.TrimRight(string(all), "\n"), "\n")
			if len(parts) > n {
				parts = parts[len(parts)-n:]
			}
			fmt.Println(strings.Join(parts, "\n"))
		}
	}

	fmt.Fprintln(os.Stderr, "（跟随中，Ctrl+C 退出）")
	buf := make([]byte, 8192)
	for {
		nr, err := f.Read(buf)
		if nr > 0 {
			os.Stdout.Write(buf[:nr])
		}
		if err != nil {
			time.Sleep(300 * time.Millisecond)
		}
	}
}
