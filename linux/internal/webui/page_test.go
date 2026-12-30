package webui

import (
	"strings"
	"testing"
)

// TestPanelStickyRules 守面板的滚动规则。
//
// 为什么放在 webui 包的测试里而不是 selftest：这些是"页面源码里有没有这条规则"的
// 开发者断言，属于构建期检查，不该进用户机器上跑的离线自检。
// 但必须有人守着——三端日志行为一致是硬要求，删掉一段 JS 很难被肉眼发现。
func TestPanelStickyRules(t *testing.T) {
	page := Page()
	needles := []struct {
		snippet string
		why     string
	}{
		{"visibilitychange", "切回标签页时没有复位钩子"},
		{"pageshow", "bfcache 复活时没有复位钩子"},
		{"following = true", "回到可见状态没有复位跟随"},
		{"requestAnimationFrame(function () { scrollToBottom(); })", "首屏没有等一帧再贴底"},
		{"before=", "滚顶懒加载消失了"},
		{"scrollTop = prevTop + grew", "懒加载后没有补偿滚动位置（会瞬移）"},
		{"scrollHeight - logEl.scrollTop - logEl.clientHeight < 24", "粘底判定阈值变了"},
		{"var IDLE_BACK_MS = 10000", "静止自动回底的阈值变了"},
		{"Date.now() - lastInteract < IDLE_BACK_MS", "上翻后静止 10 秒自动回底的判定丢了"},
	}
	for _, n := range needles {
		if !strings.Contains(page, n.snippet) {
			t.Errorf("面板脚本缺少 %q：%s", n.snippet, n.why)
		}
	}
}

// TestPanelShowsVersion 面板头部必须显著展示版本号：用户靠它判断要不要升级。
func TestPanelShowsVersion(t *testing.T) {
	page := Page()
	if !strings.Contains(page, `id="ver"`) {
		t.Error("面板缺少版本号元素 id=\"ver\"")
	}
	if !strings.Contains(page, "document.getElementById('ver').textContent = 'v' + (s.version") {
		t.Error("版本号没有从 /api/state 的 version 填进面板")
	}
}
