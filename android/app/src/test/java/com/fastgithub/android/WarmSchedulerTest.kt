package com.fastgithub.android

import com.fastgithub.android.core.WarmScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WarmSchedulerTest {

    /** 断言落在 ±15% 抖动带内：抖动只改"什么时候探"，不该改"基准间隔"。 */
    private fun assertInJitterBand(expected: Long, actual: Long, label: String) {
        assertTrue(
            "$label 应落在 ${expected}×[0.85,1.15] 内，实际 $actual",
            actual >= expected * 85 / 100 && actual <= expected * 115 / 100,
        )
    }

    @Test
    fun activeUsersKeepActiveInterval() {
        // 1.0.25 起标准档活跃间隔 60→90 秒（省流量档仍是 5 分钟）
        assertInJitterBand(WarmScheduler.ACTIVE_INTERVAL_MS, WarmScheduler.intervalMs(0), "活跃档")
        assertInJitterBand(WarmScheduler.ACTIVE_INTERVAL_MS, WarmScheduler.intervalMs(2 * 60_000), "活跃档")
    }

    @Test
    fun backoffGrowsWithIdleTime() {
        val a = WarmScheduler.intervalMs(5 * 60_000)
        val b = WarmScheduler.intervalMs(20 * 60_000)
        val c = WarmScheduler.intervalMs(90 * 60_000)
        assertTrue("空闲越久间隔应越长", a < b && b < c)
        assertInJitterBand(WarmScheduler.SHORT_IDLE_INTERVAL_MS, a, "短空闲档")
        assertInJitterBand(WarmScheduler.LONG_IDLE_INTERVAL_MS, b, "长空闲档")
        assertInJitterBand(WarmScheduler.DEEP_IDLE_INTERVAL_MS, c, "深空闲档")
    }
}
