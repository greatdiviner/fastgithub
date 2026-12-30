package com.fastgithub.android

import com.fastgithub.android.core.Profiles
import com.fastgithub.android.dns.diversifyAnswers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 轮换复验（1.0.19）的纯函数契约：与 Linux 1.0.12 / macOS 1.0.13 的 rotation_test.go 对齐。 */
class RotationTest {

    @Test
    fun diversifyRoundRobinsAcrossSubnets() {
        val got = diversifyAnswers(listOf("1.1.1.1", "1.1.1.2", "2.2.2.1", "3.3.3.1"))
        assertEquals(listOf("1.1.1.1", "2.2.2.1", "3.3.3.1", "1.1.1.2"), got)
    }

    @Test
    fun diversifyKeepsShortList() {
        assertEquals(listOf("1.1.1.1"), diversifyAnswers(listOf("1.1.1.1")))
        assertEquals(listOf("1.1.1.1", "1.1.1.2"), diversifyAnswers(listOf("1.1.1.1", "1.1.1.2")))
    }

    @Test
    fun adaptiveBudgetOnlyWidensOnSlowLinks() {
        // 快网（30ms）：3×30+400=490 < 900 → 保持基准 900ms
        assertEquals(900L, Profiles.adaptiveBudget(900L, 30L))
        // 慢网（250ms）：3×250+400=1150 → 放宽到 1150ms
        assertEquals(1150L, Profiles.adaptiveBudget(900L, 250L))
        // 极慢（2000ms）：上限 2500ms
        assertEquals(2500L, Profiles.adaptiveBudget(900L, 2000L))
        assertTrue(Profiles.adaptiveBudget(900L, 100L) >= 900L)
    }

    @Test
    fun rotationParamsMatchDesktop() {
        val std = Profiles.current
        try {
            Profiles.current = com.fastgithub.android.core.Profile.STANDARD
            assertEquals(5 * 60_000L, Profiles.confirmTtlMs)
            assertEquals(4, Profiles.reverifyPerRound)
            assertEquals(1, Profiles.discoverPerRound)
            assertEquals(10 * 60_000L, Profiles.rateTtlMs)
            Profiles.current = com.fastgithub.android.core.Profile.LEAN
            assertEquals(8 * 60_000L, Profiles.confirmTtlMs)
            assertEquals(3, Profiles.reverifyPerRound)
            assertEquals(1, Profiles.discoverPerRound)
            assertEquals(15 * 60_000L, Profiles.rateTtlMs)
            assertEquals(6, Profiles.DISCOVER_HEALTHY)
        } finally {
            Profiles.current = std
        }
    }
}