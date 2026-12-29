package system

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
)

// systemd unit 的安装 / 卸载。
//
// Linux 版的常驻形态应该是一个 systemd 服务：开机自启、崩溃重启、
// 日志进 journal、停止时自动还原 DNS。手动 `nohup` 跑后台是不推荐的做法
// （终端关闭、SSH 断开、kill -9 都会留下指向 127.0.0.1 的 resolv.conf）。
const unitPath = "/etc/systemd/system/fastgithub.service"

const unitTemplate = `[Unit]
Description=FastGithub — GitHub DNS 加速（只改域名解析，不碰 TLS）
Documentation=https://github.com/greatdiviner/fastgithub
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
# 以前台模式运行；日志走 journald（journalctl -u fastgithub -f）
ExecStart=%s run
# 无论正常退出、崩溃还是被 systemctl stop，都把 resolv.conf 还原
ExecStopPost=%s restore --quiet
Restart=on-failure
RestartSec=3
TimeoutStopSec=10
# 需要 root：绑定 53 端口 + 写 /etc/resolv.conf
User=root

[Install]
WantedBy=multi-user.target
`

// InstallService 生成 unit 并 enable。返回可展示的步骤日志。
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

	body := fmt.Sprintf(unitTemplate, selfPath, selfPath)
	if err := os.WriteFile(unitPath, []byte(body), 0o644); err != nil {
		return err
	}
	log("已写入 " + unitPath)

	if err := runSystemctl("daemon-reload"); err != nil {
		return err
	}
	log("systemd 已重新加载")
	if err := runSystemctl("enable", "--now", "fastgithub.service"); err != nil {
		return err
	}
	log("已启用并启动 fastgithub.service")
	return nil
}

// UninstallService 停止并删除 unit，同时保证 resolv.conf 被还原。
func UninstallService(restore func() error, log func(string)) error {
	if os.Geteuid() != 0 {
		return fmt.Errorf("需要 root 权限（请用 sudo）")
	}
	if _, err := os.Stat(unitPath); err == nil {
		_ = runSystemctl("disable", "--now", "fastgithub.service")
		_ = os.Remove(unitPath)
		_ = runSystemctl("daemon-reload")
		log("已停止并移除 fastgithub.service")
	}
	if err := restore(); err != nil {
		return err
	}
	log("resolv.conf 已还原")
	return nil
}

// ServiceStatus 返回 systemd 视图下的状态文本。
func ServiceStatus() string {
	if _, err := os.Stat(unitPath); err != nil {
		return "未安装 systemd 服务"
	}
	out, err := exec.Command("systemctl", "is-active", "fastgithub.service").Output()
	if err != nil {
		return "已安装，但未在运行"
	}
	return "systemd 状态：" + string(out)
}

func runSystemctl(args ...string) error {
	cmd := exec.Command("systemctl", args...)
	cmd.Stdout = os.Stdout
	cmd.Stderr = os.Stderr
	return cmd.Run()
}
