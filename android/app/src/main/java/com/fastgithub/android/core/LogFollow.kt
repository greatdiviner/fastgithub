package com.fastgithub.android.core

import android.os.SystemClock

/**
 * 日志是否"粘底跟随最新"的状态机。
 *
 * 为什么单独抽出来：真实的滚动位置依赖布局时序，在单元测试里无法可靠复现；
 * 而"什么时候该跟随、什么时候该停下"本身是纯逻辑，值得独立守测试。
 *
 * 规则（与终端一致）：
 *  - 默认跟随；
 *  - 用户滚动后，若下方还有未读内容 → 停止跟随；
 *  - 用户滚回底部 → 恢复跟随；
 *  - 程序自己发起的滚动一律不计入，不能把自己判成"用户滑走了"。
 */
class LogFollow(
    /** 上翻后静止多久自动回到底部。 */
    private val idleBackMs: Long = IDLE_BACK_TO_BOTTOM_MS,
) {

    /** 是否在新内容到达时自动滚到最新一行。 */
    var following: Boolean = true
        private set

    /** 最近一次"用户动了"的时刻；静止计时从这里开始算。 */
    private var lastInteractionMs: Long = SystemClock.uptimeMillis()

    /** 由用户滚动触发：hasNewerBelow = 下方是否还有没看到的内容。 */
    fun onUserScrolled(hasNewerBelow: Boolean, nowMs: Long = SystemClock.uptimeMillis()) {
        following = !hasNewerBelow
        lastInteractionMs = nowMs
    }

    /**
     * 手指按住/滑动、鼠标滚轮、按键都算"人还在看"：只重置静止计时，不改跟随状态。
     * 没有这一路输入，手指摁在滚动条上不动也会被当成"没人看"。
     */
    fun onUserInput(nowMs: Long = SystemClock.uptimeMillis()) {
        lastInteractionMs = nowMs
    }

    /**
     * 静置超过阈值且仍停在历史里 → 该自动回到底部了。
     * 只补"人已经走了"这一种情形，不改变"手动滚动即暂停跟随"的原有语义。
     */
    fun shouldAutoRestick(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (following) return false
        return nowMs - lastInteractionMs >= idleBackMs
    }

    /** 执行一次自动回底；返回是否真的发生了状态切换（调用方据此决定要不要滚）。 */
    fun autoRestick(nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (!shouldAutoRestick(nowMs)) return false
        following = true
        lastInteractionMs = nowMs
        return true
    }

    /**
     * 由程序滚动触发。故意不改状态：
     * 一次自动滚动若被当成"用户滑走"，跟随就永久失效了——这是最容易踩的坑。
     */
    fun onProgrammaticScroll() {
        // no-op
    }

    /** 清空日志、重进界面等场景：回到默认的跟随状态。 */
    fun reset(nowMs: Long = SystemClock.uptimeMillis()) {
        following = true
        lastInteractionMs = nowMs
    }

    companion object {
        const val IDLE_BACK_TO_BOTTOM_MS = 10_000L
    }
}
