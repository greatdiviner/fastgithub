package com.fastgithub.android

import com.fastgithub.android.core.WarmScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WarmSchedulerTest {

    @Test
    fun activeUsersKeepSixtySeconds() {
        assertEquals(WarmScheduler.ACTIVE_INTERVAL_MS, WarmScheduler.intervalMs(0))
        assertEquals(WarmScheduler.ACTIVE_INTERVAL_MS, WarmScheduler.intervalMs(2 * 60_000))
    }

    @Test
    fun backoffGrowsWithIdleTime() {
        val a = WarmScheduler.intervalMs(5 * 60_000)
        val b = WarmScheduler.intervalMs(20 * 60_000)
        val c = WarmScheduler.intervalMs(90 * 60_000)
        assertTrue("空闲越久间隔应越长", a < b && b < c)
        assertEquals(WarmScheduler.SHORT_IDLE_INTERVAL_MS, a)
        assertEquals(WarmScheduler.LONG_IDLE_INTERVAL_MS, b)
        assertEquals(WarmScheduler.DEEP_IDLE_INTERVAL_MS, c)
    }
}
