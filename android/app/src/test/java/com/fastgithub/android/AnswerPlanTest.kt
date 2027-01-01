package com.fastgithub.android

import com.fastgithub.android.core.AnswerPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 应答切片：默认 6 条；前 6 条覆盖不足 3 个 /24 才放宽到 8 条。
 *
 * 这条规则的存在理由：抗"同一机房整段挂掉"靠的是覆盖几个独立 /24，不是条数堆得多。
 */
class AnswerPlanTest {

    private fun ips(vararg s: String) = s.toList()

    @Test
    fun defaultSixWhenSpreadIsEnough() {
        // 6 条落在 6 个不同 /24：直接取 6 条，不扩
        val order = ips(
            "140.82.112.3", "140.82.113.4", "140.82.114.5",
            "140.82.116.6", "140.82.121.7", "20.205.243.166",
            "140.82.112.9", "140.82.113.10",
        )
        val out = AnswerPlan.slice(order)
        assertEquals(6, out.size)
        assertEquals(6, AnswerPlan.subnets(out))
    }

    @Test
    fun widenToEightWhenSubnetsTooFew() {
        // 前 6 条只在 2 个段里 → 继续往后取
        val order = ips(
            "140.82.112.3", "140.82.112.4", "140.82.112.5",
            "140.82.113.6", "140.82.113.7", "140.82.113.8",
            "140.82.114.9", "140.82.115.10", "140.82.112.11", "140.82.113.12",
        )
        val out = AnswerPlan.slice(order)
        assertTrue("凑够 3 个段至少要有 7 条", out.size >= 7)
        assertEquals(3, AnswerPlan.subnets(out))
    }

    @Test
    fun neverExceedHardMax() {
        // 整池都在一个段里：最多 8 条，不会把 10 条全发出去
        val order = (1..10).map { "140.82.112.$it" }
        val out = AnswerPlan.slice(order)
        assertEquals(AnswerPlan.HARD_MAX, out.size)
        assertEquals(1, AnswerPlan.subnets(out))
    }

    @Test
    fun shortQueueIsReturnedAsIs() {
        val order = ips("140.82.112.3", "140.82.113.4")
        assertEquals(order, AnswerPlan.slice(order))
    }

    @Test
    fun rotateWrapsAround() {
        val order = ips("a", "b", "c", "d")
        assertEquals(ips("c", "d", "a", "b"), AnswerPlan.rotate(order, 2))
        assertEquals(ips("a", "b", "c", "d"), AnswerPlan.rotate(order, 0))
        assertEquals(ips("b", "c", "d", "a"), AnswerPlan.rotate(order, 5)) // 5 % 4 = 1
    }

    @Test
    fun fallbackPutsHistoryBeforeResolverAnswers() {
        val history = ips("140.82.112.3", "140.82.113.4")   // 历史上真探通过的
        val unmatched = ips("140.82.114.5")                  // 本轮探到但没坐实
        val system = ips("20.205.243.166")                   // 被污染的系统解析器答案
        val out = AnswerPlan.fallback(history, unmatched, system, ips(), ips())
        assertEquals(
            ips("140.82.112.3", "140.82.113.4", "140.82.114.5", "20.205.243.166"),
            out,
        )
    }

    @Test
    fun fallbackWithoutHistoryBehavesLikeBefore() {
        val out = AnswerPlan.fallback(ips(), ips("140.82.114.5"), ips("20.1.1.1"), ips("20.2.2.2"), ips("20.3.3.3"))
        assertEquals(ips("140.82.114.5", "20.1.1.1", "20.2.2.2", "20.3.3.3"), out)
    }

    @Test
    fun fallbackDedupesAcrossBranches() {
        // 系统解析器给出的恰好是历史里那条：不能重复发两遍
        val out = AnswerPlan.fallback(ips("140.82.112.3"), ips(), ips("140.82.112.3"), ips(), ips())
        assertEquals(ips("140.82.112.3"), out)
    }
}
