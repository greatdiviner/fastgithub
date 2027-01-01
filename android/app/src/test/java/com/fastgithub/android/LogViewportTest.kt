package com.fastgithub.android

import com.fastgithub.android.core.LogViewport
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 日志滚动换算：重绘之后阅读位置必须留在原处。
 *
 * 这里守的是"日志自己跳到最上面 / 跳到最下面"的两个数据前提：
 *  ① 头部被环形缓冲裁掉几行，同一条内容在新列表里的行号要相应上移；
 *  ② 行号还原成像素时要扣掉 ScrollView 的 paddingTop，并且不能超过可滚动的最大位置。
 */
class LogViewportTest {

    private val lineHeight = 35
    private val padTop = 20
    private val padBottom = 20
    private val viewport = 1200

    @Test
    fun maxScrollMatchesScrollViewClamp() {
        // 内容 7006，两侧 padding 各 20，视口 1200 → 最底 5846（与 ScrollView 自己夹值一致）
        assertEquals(5846, LogViewport.maxScrollY(7006, padTop, padBottom, viewport))
        // 内容还没撑满视口：不能出现负数
        assertEquals(0, LogViewport.maxScrollY(100, padTop, padBottom, viewport))
    }

    @Test
    fun anchorRoundTripKeepsPosition() {
        val maxY = LogViewport.maxScrollY(7006, padTop, padBottom, viewport)
        val (line, offset) = LogViewport.anchorOf(1400, lineHeight, padTop)
        assertEquals(39, line)
        assertEquals(15, offset)
        // 原样还原回同一个像素位置——"重绘不动阅读位置"就是靠这一条
        assertEquals(1400, LogViewport.scrollYOf(line, offset, lineHeight, padTop, maxY))
    }

    @Test
    fun anchorIgnoresScrollAboveContentOrigin() {
        // scrollY 小于 paddingTop（顶部回弹 / 未测量）时按第 0 行算，不能出现负行号
        val (line, offset) = LogViewport.anchorOf(5, lineHeight, padTop)
        assertEquals(0, line)
        assertEquals(0, offset)
        assertEquals(padTop, LogViewport.scrollYOf(line, offset, lineHeight, padTop, 5000))
    }

    @Test
    fun anchorIsClampedToMaxScroll() {
        val maxY = LogViewport.maxScrollY(7006, padTop, padBottom, viewport)
        // 行号算过头了也不能把 scrollY 顶出可滚动范围（那会被 ScrollView 夹回去，界面闪一下）
        assertEquals(maxY, LogViewport.scrollYOf(9999, 0, lineHeight, padTop, maxY))
        assertEquals(0, LogViewport.scrollYOf(-3, 0, lineHeight, padTop, maxY))
    }

    @Test
    fun headDropShiftsTheSameLineUp() {
        val old = listOf("a0", "a1", "a2", "a3", "a4")
        // 只在末尾追加：平移 0，阅读位置本来就该原地不动
        assertEquals(0, LogViewport.headShift(old, old + "a5"))
        // 环形缓冲裁掉头部 2 行：同一内容上移 2 行（负数）
        assertEquals(-2, LogViewport.headShift(old, old.drop(2) + "a5"))
        // 裁得只剩一行也要能算出来
        assertEquals(-4, LogViewport.headShift(old, listOf("a4", "a5")))
        // 换了一份日志 / 清空：找不到锚点，返回 null 由调用方退回顶部
        assertEquals(null, LogViewport.headShift(old, listOf("b0", "b1")))
        assertEquals(null, LogViewport.headShift(old, emptyList()))
        assertEquals(0, LogViewport.headShift(emptyList(), old))
    }
}
