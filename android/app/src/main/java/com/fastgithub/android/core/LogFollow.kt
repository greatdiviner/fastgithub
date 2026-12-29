package com.fastgithub.android.core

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
class LogFollow {

    /** 是否在新内容到达时自动滚到最新一行。 */
    var following: Boolean = true
        private set

    /** 由用户滚动触发：hasNewerBelow = 下方是否还有没看到的内容。 */
    fun onUserScrolled(hasNewerBelow: Boolean) {
        following = !hasNewerBelow
    }

    /**
     * 由程序滚动触发。故意不改状态：
     * 一次自动滚动若被当成"用户滑走"，跟随就永久失效了——这是最容易踩的坑。
     */
    fun onProgrammaticScroll() {
        // no-op
    }

    /** 清空日志、重进界面等场景：回到默认的跟随状态。 */
    fun reset() {
        following = true
    }
}
