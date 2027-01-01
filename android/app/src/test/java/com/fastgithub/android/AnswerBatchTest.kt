package com.fastgithub.android

import com.fastgithub.android.core.AnswerBatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「同一客户端短时间重问同一个域名 → 换一段候选」。
 *
 * 这是本应用唯一的失败反馈通道：只接管 DNS，看不到 TCP 握手，只能靠"重问"推断上一次没连上。
 * 断言覆盖：第一次重复不动、第二次重复换段、不同客户端互不影响、走一圈回队头、新探测复位、窗口过期重置。
 */
class AnswerBatchTest {

    private fun pool(n: Int) = (1..n).map { "140.82.11$it.3" }

    private fun AnswerBatch.first(client: String, host: String, ips: List<String>, now: Long) =
        decide(client, host, ips, now).ips

    @Test
    fun firstQueryGetsHeadOfQueue() {
        val b = AnswerBatch()
        val ips = pool(10)
        val d = b.decide("10.0.0.1", "github.com", ips, 1_000L)
        assertEquals(ips.take(AnswerPlanSize), d.ips)
        assertFalse(d.rotated)
        assertEquals(1, d.repeats)
    }

    @Test
    fun firstRepeatStillGetsSameBatch() {
        val b = AnswerBatch()
        val ips = pool(10)
        val a = b.decide("10.0.0.1", "github.com", ips, 1_000L)
        // 2 秒后又问一次：多进程 / 多标签页各问一次是常态，不能当成失败
        val c = b.decide("10.0.0.1", "github.com", ips, 3_000L)
        assertEquals(a.ips, c.ips)
        assertFalse(c.rotated)
        assertEquals(2, c.repeats)
    }

    @Test
    fun secondRepeatRotatesToNextSlice() {
        val b = AnswerBatch()
        val ips = pool(10)
        b.decide("10.0.0.1", "github.com", ips, 1_000L)
        b.decide("10.0.0.1", "github.com", ips, 3_000L)
        val d = b.decide("10.0.0.1", "github.com", ips, 5_000L)
        assertTrue("第 3 次必须换一批", d.rotated)
        assertEquals(3, d.repeats)
        // 换段后第一条不再是原来的首选
        assertFalse(d.ips.first() == ips.first())
        assertTrue(d.ips.isNotEmpty())
    }

    @Test
    fun otherClientIsNotAffected() {
        val b = AnswerBatch()
        val ips = pool(10)
        val a = b.decide("10.0.0.1", "github.com", ips, 1_000L).ips
        b.decide("10.0.0.1", "github.com", ips, 2_000L)
        b.decide("10.0.0.1", "github.com", ips, 3_000L)   // A 已经在换段
        val other = b.decide("10.0.0.2", "github.com", ips, 3_100L)
        assertEquals(a, other.ips)                        // B 还是队头
        assertEquals(1, other.repeats)
    }

    @Test
    fun windowExpiryStartsOver() {
        val b = AnswerBatch(windowMs = 10_000L)
        val ips = pool(10)
        val a = b.decide("10.0.0.1", "github.com", ips, 1_000L).ips
        b.decide("10.0.0.1", "github.com", ips, 2_000L)
        b.decide("10.0.0.1", "github.com", ips, 3_000L)
        // 隔了 20 秒再来：新的窗口，回到队头、重新计数
        val later = b.decide("10.0.0.1", "github.com", ips, 23_000L)
        assertEquals(a, later.ips)
        assertEquals(1, later.repeats)
    }

    @Test
    fun wholePoolTriedFallsBackToHeadAndReportsWrapOnce() {
        val b = AnswerBatch()
        val ips = pool(6)          // 6 条、每批 6 条 → 第二次换段立刻回卷
        b.decide("10.0.0.1", "h", ips, 1_000L)
        b.decide("10.0.0.1", "h", ips, 2_000L)
        val wrapped = b.decide("10.0.0.1", "h", ips, 3_000L)
        assertTrue("整池都发过了要上报回卷", wrapped.wrapped)
        assertEquals(ips, wrapped.ips)
        // 再问下去不重复刷这条日志
        val again = b.decide("10.0.0.1", "h", ips, 4_000L)
        assertFalse(again.wrapped)
    }

    @Test
    fun resetHostGoesBackToHead() {
        val b = AnswerBatch()
        val ips = pool(10)
        b.decide("10.0.0.1", "github.com", ips, 1_000L)
        b.decide("10.0.0.1", "github.com", ips, 2_000L)
        assertTrue(b.decide("10.0.0.1", "github.com", ips, 3_000L).rotated)
        // 新探测把队列顶变了 → 指针回队头
        b.resetHost("github.com")
        val d = b.decide("10.0.0.1", "github.com", ips, 4_000L)
        assertEquals(ips.take(AnswerPlanSize), d.ips)
        assertFalse(d.rotated)
    }

    @Test
    fun clearDropsAllClients() {
        val b = AnswerBatch()
        b.decide("10.0.0.1", "a", pool(3), 1_000L)
        b.decide("10.0.0.2", "b", pool(3), 1_000L)
        assertEquals(2, b.size())
        b.clear()
        assertEquals(0, b.size())
    }

    @Test
    fun emptyClientIpNeverRotates() {
        val b = AnswerBatch()
        val ips = pool(10)
        val a = b.decide("", "github.com", ips, 1_000L)
        val c = b.decide("", "github.com", ips, 2_000L)
        assertEquals(a.ips, c.ips)
        assertFalse(c.rotated)
    }

    private companion object {
        const val AnswerPlanSize = 6
    }
}
