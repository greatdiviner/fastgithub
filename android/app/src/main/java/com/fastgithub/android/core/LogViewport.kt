package com.fastgithub.android.core

/**
 * 日志区的滚动换算（纯函数，方便守测试）。
 *
 * 为什么要把这几行算法单独拎出来：它们决定了"重绘之后阅读位置是不是还在原地"，
 * 而真正的重绘依赖 Choreographer 帧与真实视口尺寸，在单元测试里很难稳定复现。
 * 换算本身跟 Android 无关，单独测比在 Robolectric 里跟布局时序抢时间可靠得多。
 */
object LogViewport {

    /**
     * 同一条日志在新列表里的行号相对旧列表平移了多少行。
     *
     * 正文只会在末尾追加，所以平移只有两个来源：头部被环形缓冲裁掉（负数）、
     * 或者整体换了一份日志（**返回 null**，这时没有锚点可依，调用方退回顶部）。
     *
     * 找法：从旧列表头部往下找第一条"在新列表里仍然存在"的日志，用两条列表里的下标差作为平移量。
     * 不能只看旧列表首行——头部被裁时首行已经不在新列表里了，正好是最需要平移的那种情况。
     */
    fun headShift(old: List<String>, now: List<String>): Int? {
        if (old.isEmpty()) return 0
        if (now.isEmpty()) return null
        // 日志行带时间戳，正常不会重复；万一重复，用首次出现的位置做锚点即可。
        val pos = HashMap<String, Int>(now.size * 2)
        now.forEachIndexed { i, t -> if (!pos.containsKey(t)) pos[t] = i }
        old.forEachIndexed { i, t ->
            val j = pos[t] ?: return@forEachIndexed
            return j - i
        }
        return null
    }

    /**
     * 能滚到的最底位置。
     *
     * ScrollView 自己夹值时用的就是 `内容高度 + paddingTop + paddingBottom - 视口高度`；
     * 算少了会停在底部上方一点（表现为"明明到底了却还能再往下拖"）。
     */
    fun maxScrollY(contentHeight: Int, padTop: Int, padBottom: Int, viewportHeight: Int): Int =
        (contentHeight + padTop + padBottom - viewportHeight).coerceAtLeast(0)

    /**
     * `scrollY` → (第几行, 行内偏移)。
     *
     * 扣掉 [originY]（ScrollView 的 paddingTop）才是内容自己的坐标：
     * 内容从 paddingTop 才开始，不扣就会整体错一行。
     */
    fun anchorOf(scrollY: Int, lineHeight: Int, originY: Int): Pair<Int, Int> {
        val lh = lineHeight.coerceAtLeast(1)
        val inContent = (scrollY - originY).coerceAtLeast(0)
        return inContent / lh to inContent % lh
    }

    /** (行, 行内偏移) → `scrollY`，并夹在 `[0, maxY]` 内。 */
    fun scrollYOf(line: Int, offsetInLine: Int, lineHeight: Int, originY: Int, maxY: Int): Int =
        (originY + line * lineHeight.coerceAtLeast(1) + offsetInLine).coerceIn(0, maxY)
}
