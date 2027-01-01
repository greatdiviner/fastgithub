package com.fastgithub.android

import com.fastgithub.android.core.AnswerPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 应答形状（1.0.35 口径）：**队列里有几条就给几条**，每族最多 10 条，顺序原样保留（streak → 队头）。
 *
 * 不再有"默认 6 条 / 凑 /24 放宽到 8"的切片，也不再有任何轮转换段。
 */
class AnswerPlanTest {

    private fun ips(vararg s: String) = s.toList()

    @Test
    fun wholeQueueIsReturned() {
        // 10 条全发，不再砍到 6/8
        val order = (1..10).map { "140.82.112.$it" }
        assertEquals(order, AnswerPlan.order(order))
    }

    @Test
    fun orderIsPreserved() {
        // streak / 队头排好的顺序必须原样出去：curl、git 只认第一条
        val order = ips("140.82.112.9", "140.82.113.4", "140.82.114.5")
        assertEquals(order, AnswerPlan.order(order))
    }

    @Test
    fun subnetsAreNotACriterionAnyMore() {
        // 整池都在同一个 /24：照样全给，不再因为"段太集中"砍条数
        val order = (1..10).map { "140.82.112.$it" }
        val out = AnswerPlan.order(order)
        assertEquals(10, out.size)
        assertEquals(1, AnswerPlan.subnets(out))
    }

    @Test
    fun shortQueueIsReturnedAsIs() {
        val order = ips("140.82.112.3", "140.82.113.4")
        assertEquals(order, AnswerPlan.order(order))
    }

    @Test
    fun duplicatesAreCollapsedKeepingFirstPosition() {
        val out = AnswerPlan.order(ips("140.82.112.3", "140.82.113.4", "140.82.112.3"))
        assertEquals(ips("140.82.112.3", "140.82.113.4"), out)
    }

    @Test
    fun capacityIsTenPerFamily() {
        // 队列容量就是 10；多出来的（理论不会出现）也只给 10 条
        val order = (1..12).map { "140.82.112.$it" }
        assertEquals(AnswerPlan.MAX_ANSWERS, AnswerPlan.order(order).size)
        assertEquals(10, AnswerPlan.MAX_ANSWERS)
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

    @Test
    fun v6SubnetKeyIsSixtyFour() {
        // 同一 /64 的两种写法必须归到同一段
        assertEquals(
            AnswerPlan.subnet24("2606:50c0:8000:0000:0000:0000:0000:0154"),
            AnswerPlan.subnet24("2606:50c0:8000::154"),
        )
        // 不同 /64 必须分开
        assertTrue(AnswerPlan.subnet24("2606:50c0:8000::1") != AnswerPlan.subnet24("2606:50c0:8001::1"))
        // v4 仍是 /24
        assertEquals("140.82.112", AnswerPlan.subnet24("140.82.112.3"))
    }

    @Test
    fun v6AnswersCountSixtyFourSpread() {
        val ips = ips("2606:50c0:8000::1", "2606:50c0:8000::2", "2606:50c0:8001::1", "2606:50c0:8002::1")
        assertEquals(3, AnswerPlan.subnets(ips))
    }

    @Test
    fun splitByFamilySeparatesAddresses() {
        val (v4, v6) = AnswerPlan.splitByFamily(
            ips("140.82.112.3", "2606:50c0:8000::154", "20.205.243.166"),
        )
        assertEquals(ips("140.82.112.3", "20.205.243.166"), v4)
        assertEquals(ips("2606:50c0:8000::154"), v6)
    }
}
