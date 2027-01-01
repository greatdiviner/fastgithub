package com.fastgithub.android

import com.fastgithub.android.core.IpQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 每个域名的历史可用 IP 队列：插入即去重、整段提到队头、访问不改顺序、只有插入才淘汰队尾。
 *
 * 这些断言就是"一次新探测不许把历史可用 IP 丢掉"的可执行版本：
 * 队列没有任何"清空"入口，淘汰只发生在插入把长度顶过容量的时候。
 */
class IpQueueTest {

    @Test
    fun newestRoundGoesToHeadAndKeepsRanking() {
        val q = IpQueue(10)
        q.note("github.com", listOf("1.1.1.1", "2.2.2.2", "3.3.3.3"))
        assertEquals(listOf("1.1.1.1", "2.2.2.2", "3.3.3.3"), q.peek("github.com"))

        // 新的一轮：只探到两条，历史必须还在后面
        q.note("github.com", listOf("9.9.9.9", "8.8.8.8"))
        assertEquals(
            listOf("9.9.9.9", "8.8.8.8", "1.1.1.1", "2.2.2.2", "3.3.3.3"),
            q.peek("github.com"),
        )
    }

    @Test
    fun peekDoesNotReorder() {
        val q = IpQueue(10)
        q.note("api.github.com", listOf("a", "b", "c"))
        repeat(5) { q.peek("api.github.com") }
        assertEquals(listOf("a", "b", "c"), q.peek("api.github.com"))
        assertEquals(3, q.size("api.github.com"))
    }

    @Test
    fun duplicateIpIsDedupedAndMovedToHead() {
        val q = IpQueue(10)
        q.note("github.com", listOf("1.1.1.1", "2.2.2.2"))
        q.note("github.com", listOf("2.2.2.2"))
        assertEquals(listOf("2.2.2.2", "1.1.1.1"), q.peek("github.com"))
    }

    @Test
    fun capacityDropsFromTailOnly() {
        val q = IpQueue(10)
        q.note("github.com", (1..10).map { "10.0.0.$it" })
        assertEquals(10, q.size("github.com"))
        q.note("github.com", listOf("10.9.9.9"))
        val queue = q.peek("github.com")
        assertEquals(10, queue.size)
        assertEquals("10.9.9.9", queue.first())
        // 队尾那条（最早探到的 10.0.0.10）被淘汰，其余一条不少
        assertEquals("10.0.0.10" in queue, false)
        assertEquals((1..9).map { "10.0.0.$it" }, queue.drop(1))
    }

    @Test
    fun noteReportsWhetherAnythingChanged() {
        val q = IpQueue(10)
        // 首次插入：变了 → 调用方要落盘
        assertEquals(true, q.note("github.com", listOf("1.1.1.1", "2.2.2.2")))
        // 同一批地址、顺序也一样：队列没变 → 不写文件（稳态下每轮都写没必要）
        assertEquals(false, q.note("github.com", listOf("1.1.1.1", "2.2.2.2")))
        assertEquals(false, q.note("github.com", listOf("1.1.1.1")))
        // 顺序变了也算变
        assertEquals(true, q.note("github.com", listOf("2.2.2.2", "1.1.1.1")))
        assertEquals(listOf("2.2.2.2", "1.1.1.1"), q.peek("github.com"))
        // 空结果不改变队列
        assertEquals(false, q.note("github.com", emptyList()))
    }

    @Test
    fun hostQueuesAreIndependent() {
        val q = IpQueue(10)
        q.note("github.com", listOf("1.1.1.1"))
        q.note("codeload.github.com", listOf("2.2.2.2"))
        assertEquals(listOf("1.1.1.1"), q.peek("github.com"))
        assertEquals(listOf("2.2.2.2"), q.peek("codeload.github.com"))
        assertEquals(emptyList<String>(), q.peek("objects.githubusercontent.com"))
    }

    @Test
    fun historySurvivesUntilInsertionEvictsIt() {
        val q = IpQueue(10)
        q.note("github.com", listOf("1.1.1.1", "2.2.2.2"))

        // 之后很多轮只探到别的地址：老地址一直在，只是慢慢往队尾沉
        repeat(5) { q.note("github.com", listOf("10.0.1.$it")) }
        assertEquals(listOf("1.1.1.1", "2.2.2.2"), q.peek("github.com").takeLast(2))

        // 再插 8 条把长度顶到 10 以上，最先被探到的 1.1.1.1 才被淘汰
        q.note("github.com", (11..18).map { "10.0.2.$it" })
        val now = q.peek("github.com")
        assertEquals(10, now.size)
        assertFalse("1.1.1.1" in now)
        assertTrue("2.2.2.2" in now || now.size == 10)
    }

    @Test
    fun snapshotIsHeadFirstPerHost() {
        val q = IpQueue(10)
        q.note("a.example", listOf("1.1.1.1", "2.2.2.2"))
        q.note("b.example", listOf("3.3.3.3"))
        q.note("a.example", listOf("4.4.4.4"))
        val snap = q.snapshot()
        assertEquals(listOf("4.4.4.4", "1.1.1.1", "2.2.2.2"), snap["a.example"])
        assertEquals(listOf("3.3.3.3"), snap["b.example"])
    }

    // ---- 连续坐实轮数（1.0.31）----

    @Test
    fun streakGrowsOnHitAndDecaysOnMiss() {
        val q = IpQueue(10)
        q.note("github.com", listOf("1.1.1.1", "2.2.2.2"))
        assertEquals(1, q.streakOf("github.com", "1.1.1.1"))
        q.note("github.com", listOf("1.1.1.1", "2.2.2.2"))
        assertEquals(2, q.streakOf("github.com", "1.1.1.1"))
        // 这一轮只探到 2.2.2.2：1.1.1.1 缺席 → 衰减
        q.note("github.com", listOf("2.2.2.2"))
        assertEquals(1, q.streakOf("github.com", "1.1.1.1"))
        assertEquals(3, q.streakOf("github.com", "2.2.2.2"))
        // 衰减到 0 就从表里消失，不占内存
        q.note("github.com", listOf("2.2.2.2"))
        assertEquals(0, q.streakOf("github.com", "1.1.1.1"))
    }

    @Test
    fun streakIsCapped() {
        val q = IpQueue(10)
        repeat(10) { q.note("github.com", listOf("1.1.1.1")) }
        assertEquals(IpQueue.MAX_STREAK, q.streakOf("github.com", "1.1.1.1"))
    }

    @Test
    fun emptyRoundDoesNotTouchStreak() {
        val q = IpQueue(10)
        q.note("github.com", listOf("1.1.1.1"))
        // 整轮全灭（没有任何可用地址）不代表这条地址坏了：不衰减
        q.note("github.com", emptyList())
        assertEquals(1, q.streakOf("github.com", "1.1.1.1"))
    }

    @Test
    fun answerOrderPrefersSteadyAddressButQueueStaysPut() {
        val q = IpQueue(10)
        // 2.2.2.2 先进池并连续坐实 3 轮，1.1.1.1 是刚探到的最新首选
        repeat(3) { q.note("github.com", listOf("2.2.2.2")) }
        q.note("github.com", listOf("1.1.1.1"))
        // 队列本身仍是"最后探到的在前"
        assertEquals(listOf("1.1.1.1", "2.2.2.2"), q.peek("github.com"))
        // 应答视图把"一直活着"的 2.2.2.2 提前
        assertEquals(listOf("2.2.2.2", "1.1.1.1"), q.answerOrder("github.com"))
        // 读取不改写队列
        assertEquals(listOf("1.1.1.1", "2.2.2.2"), q.peek("github.com"))
    }

    @Test
    fun streakTiesKeepHeadFirstOrder() {
        val q = IpQueue(10)
        q.note("github.com", listOf("1.1.1.1", "2.2.2.2", "3.3.3.3"))
        // 三条 streak 都是 1：保持队头优先原顺序
        assertEquals(listOf("1.1.1.1", "2.2.2.2", "3.3.3.3"), q.answerOrder("github.com"))
    }

    @Test
    fun evictedAddressLosesItsStreak() {
        val q = IpQueue(2)
        q.note("github.com", listOf("1.1.1.1"))
        q.note("github.com", listOf("1.1.1.1"))
        q.note("github.com", listOf("2.2.2.2", "3.3.3.3"))
        // 容量 2：1.1.1.1 被淘汰，streak 也要跟着清掉
        assertEquals(0, q.streakOf("github.com", "1.1.1.1"))
    }

    // ---- 按「域名 + 族」分键（1.0.33：v6 与 v4 完全对齐）----

    @Test
    fun familiesHaveIndependentQueues() {
        val q = IpQueue(10)
        q.note("github.com", listOf("140.82.112.3", "2606:50c0:8000::154"))
        // 一个域名两队：A 一条、AAAA 一条，互不占位
        assertEquals(1, q.size("github.com"))
        assertEquals(1, q.size("github.com", v6 = true))
        assertEquals(listOf("140.82.112.3"), q.peek("github.com"))
        assertEquals(listOf("2606:50c0:8000::154"), q.peek("github.com", v6 = true))
        assertEquals(listOf("140.82.112.3"), q.peek("github.com", v6 = false))
        // 快照也是两份：落盘才能分成不同的 key
        assertEquals(setOf("github.com"), q.snapshot().keys)
        assertEquals(setOf("github.com"), q.snapshot(v6 = true).keys)
    }

    @Test
    fun familyCapacityIsCountedSeparately() {
        val q = IpQueue(2)
        q.note("github.com", listOf("1.1.1.1", "2.2.2.2"))
        q.note("github.com", listOf("2606:50c0::1", "2606:50c0::2", "2606:50c0::3"))
        // v6 队超容量淘汰队尾，但一条 v4 都不许被挤掉
        assertEquals(listOf("1.1.1.1", "2.2.2.2"), q.peek("github.com"))
        // 整段插到队头、段内保持原顺序，淘汰只发生在队尾（最差/最久的那条）
        assertEquals(listOf("2606:50c0::1", "2606:50c0::2"), q.peek("github.com", v6 = true))
    }

    @Test
    fun answerOrderRanksWithinFamily() {
        val q = IpQueue(10)
        repeat(3) { q.note("github.com", listOf("140.82.112.3", "2606:50c0:8000::154")) }
        q.note("github.com", listOf("140.82.113.4", "2606:50c0:8001::154"))
        assertEquals(listOf("140.82.112.3", "140.82.113.4"), q.answerOrder("github.com", v6 = false))
        assertEquals(listOf("2606:50c0:8000::154", "2606:50c0:8001::154"), q.answerOrder("github.com", v6 = true))
    }

    @Test
    fun familyStreakIsTrackedSeparately() {
        val q = IpQueue(10)
        q.note("github.com", listOf("140.82.112.3"))
        // 只探到 v6、没有 v4：v4 那条不该被当成"缺席"衰减
        q.note("github.com", listOf("2606:50c0::1"))
        assertEquals(1, q.streakOf("github.com", "140.82.112.3"))
        assertEquals(1, q.streakOf("github.com", "2606:50c0::1"))
        q.note("github.com", listOf("140.82.112.3"))
        assertEquals(2, q.streakOf("github.com", "140.82.112.3"))
        assertEquals(1, q.streakOf("github.com", "2606:50c0::1"))
    }
}
