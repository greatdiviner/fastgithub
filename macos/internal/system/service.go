package system

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
)

// launchd 守护进程的安装 / 卸载。
//
// macOS 上正确的常驻形态是 LaunchDaemon（系统域，root 身份），而不是
// `nohup ... &`：终端一关就死，而且死掉时 /etc/resolver 里的文件还在，
// 会把 GitHub 部门域名钉在一个没人应答的 127.0.0.1 上。
// LaunchDaemon 提供开机自启 + 崩溃重启，配合 run 的 SIGTERM 处理完成还原。
const (
	launchdLabel = "io.github.greatdiviner.fastgithub"
	plistPath    = "/Library/LaunchDaemons/io.github.greatdiviner.fastgithub.plist"
	logPath      = "/var/log/fastgithub.log"
)

const plistTemplate = `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>Label</key>
	<string>%s</string>
	<key>ProgramArguments</key>
	<array>
		<string>%s</string>
		<string>run</string>
	</array>
	<key>RunAtLoad</key>
	<true/>
	<key>KeepAlive</key>
	<true/>
	<key>ProcessType</key>
	<string>Background</string>
	<key>StandardOutPath</key>
	<string>%s</string>
	<key>StandardErrorPath</key>
	<string>%s</string>
	<!-- 起得太早会拿不到 scutil 的上游快照，等网络就绪 -->
	<key>ThrottleInterval</key>
	<integer>3</integer>
</dict>
</plist>
`

func InstallService(selfPath string, log func(string)) error {
	if os.Geteuid() != 0 {
		return fmt.Errorf("需要 root 权限（请用 sudo）")
	}
	if selfPath == "" {
		var err error
		selfPath, err = os.Executable()
		if err != nil {
			return err
		}
	}
	selfPath, err := filepath.Abs(selfPath)
	if err != nil {
		return err
	}

	body := fmt.Sprintf(plistTemplate, launchdLabel, selfPath, logPath, logPath)
	if err := os.WriteFile(plistPath, []byte(body), 0o644); err != nil {
		return err
	}
	if err := os.Chmod(plistPath, 0o644); err != nil {
		return err
	}
	log("已写入 " + plistPath)

	// 先 bootout 掉可能存在的旧实例，否则 bootstrap 会报 "service already loaded"
	_ = runLaunchctl("bootout", "system/"+launchdLabel)
	if err := runLaunchctl("bootstrap", "system", plistPath); err != nil {
		// 老系统（10.10 之前）/ 受限环境退化到 load -w
		if err2 := runLaunchctl("load", "-w", plistPath); err2 != nil {
			return fmt.Errorf("launchctl bootstrap 失败：%v；load -w 也失败：%v", err, err2)
		}
	}
	log("已加载并启动 " + launchdLabel)
	return nil
}

func UninstallService(restore func() error, log func(string)) error {
	if os.Geteuid() != 0 {
		return fmt.Errorf("需要 root 权限（请用 sudo）")
	}
	if _, err := os.Stat(plistPath); err == nil {
		_ = runLaunchctl("bootout", "system/"+launchdLabel)
		_ = os.Remove(plistPath)
		log("已停止并移除 " + launchdLabel)
	}
	if err := restore(); err != nil {
		return err
	}
	log("/etc/resolver 下的接管文件已清理")
	return nil
}

func ServiceStatus() string {
	if _, err := os.Stat(plistPath); err != nil {
		return "未安装 launchd 服务"
	}
	out, err := exec.Command("launchctl", "print", "system/"+launchdLabel).CombinedOutput()
	if err != nil {
		return "已安装，但未在运行"
	}
	for _, line := range strings.Split(string(out), "\n") {
		l := strings.TrimSpace(line)
		if strings.HasPrefix(l, "state = ") || strings.HasPrefix(l, "pid = ") {
			return "launchd 状态：" + l
		}
	}
	return "launchd 状态：已加载"
}

func runLaunchctl(args ...string) error {
	cmd := exec.Command("launchctl", args...)
	cmd.Stdout = os.Stdout
	cmd.Stderr = os.Stderr
	return cmd.Run()
}
