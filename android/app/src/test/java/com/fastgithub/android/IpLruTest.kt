package com.fastgithub.android

import com.fastgithub.android.core.IpLru
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 每个域名的可用 IP 队列：插入即去重、整段提到队头、访问不改顺序、超长才淘汰队尾。
 *
 * 这些断言就是"一次新探测不许把历史可用 IP 丢掉"的可执行版本。
 */
class IpLruTest {

    @Test
    fun newestRoundGoesToHeadAndKeepsRanking() {
        val lru = IpLru(10)
        lru.note("github.com", listOf("1.1.1.1", "2.2.2.2", "3.3.3.3"))
        assertEquals(listOf("1.1.1.1", "2.2.2.2", "3.3.3.3"), lru.peek("github.com"))

        // 新的一轮：只探到两条，历史必须还在后面
        lru.note("github.com", listOf("9.9.9.9", "8.8.8.8"))
        assertEquals(
            listOf("9.9.9.9", "8.8.8.8", "1.1.1.1", "2.2.2.2", "3.3.3.3"),
            lru.peek("github.com"),
        )
    }

    @Test
    fun peekDoesNotReorder() {
        val lru = IpLru(10)
        lru.note("api.github.com", listOf("a", "b", "c"))
        repeat(5) { lru.peek("api.github.com") }
        assertEquals(listOf("a", "b", "c"), lru.peek("api.github.com"))
        assertEquals(3, lru.size("api.github.com"))
    }

    @Test
    fun duplicateIpIsDedupedAndMovedToHead() {
        val lru = IpLru(10)
        lru.note("github.com", listOf("1.1.1.1", "2.2.2.2"))
        lru.note("github.com", listOf("2.2.2.2"))
        assertEquals(listOf("2.2.2.2", "1.1.1.1"), lru.peek("github.com"))
    }

    @Test
    fun capacityDropsFromTailOnly() {
        val lru = IpLru(10)
        lru.note("github.com", (1..10).map { "10.0.0.$it" })
        assertEquals(10, lru.size("github.com"))
        lru.note("github.com", listOf("10.9.9.9"))
        val q = lru.peek("github.com")
        assertEquals(10, q.size)
        assertEquals("10.9.9.9", q.first())
        // 队尾那条（最早探到的 10.0.0.10）被淘汰，其余一条不少
        assertEquals("10.0.0.10" in q, false)
        assertEquals((1..9).map { "10.0.0.$it" }, q.drop(1))
    }

    @Test
    fun hostQueuesAreIndependentAndClearEmptiesThem() {
        val lru = IpLru(10)
        lru.note("github.com", listOf("1.1.1.1"))
        lru.note("codeload.github.com", listOf("2.2.2.2"))
        assertEquals(listOf("1.1.1.1"), lru.peek("github.com"))
        assertEquals(listOf("2.2.2.2"), lru.peek("codeload.github.com"))
        assertEquals(emptyList<String>(), lru.peek("objects.githubusercontent.com"))

        lru.clear()
        assertEquals(0, lru.size("github.com"))
    }
}
