package com.fastgithub.android

import com.fastgithub.android.core.Profile
import com.fastgithub.android.core.Profiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 两档参数表的契约：省流量档每一项都必须不高于标准档，且预热域名收到核心 3 个。
 * 三端（Android / Windows / Linux）同一张表，这里守住 Android 侧的数字。
 */
class ProfilesTest {

    private fun <T> withProfile(p: Profile, block: () -> T): T {
        val prev = Profiles.current
        try {
            Profiles.current = p
            return block()
        } finally {
            Profiles.current = prev
        }
    }

    @Test
    fun leanUsesNoMoreThanStandard() {
        val std = withProfile(Profile.STANDARD) {
            Stats(
                Profiles.maxCandidates, Profiles.rateCandidates, Profiles.rateProbeBytes,
                Profiles.borrowMax, Profiles.activeIntervalMs, Profiles.ttlMs,
                Profiles.negativeMs, Profiles.warmHosts.size,
            )
        }
        val lean = withProfile(Profile.LEAN) {
            Stats(
                Profiles.maxCandidates, Profiles.rateCandidates, Profiles.rateProbeBytes,
                Profiles.borrowMax, Profiles.activeIntervalMs, Profiles.ttlMs,
                Profiles.negativeMs, Profiles.warmHosts.size,
            )
        }

        // 1.0.26 现值（标准档 1.0.25 起降过压力：候选 24→16、测速 3×24KB、复验 4）
        assertEquals(16, std.candidates); assertEquals(12, lean.candidates)
        assertEquals(3, std.rateCands); assertEquals(2, lean.rateCands)
        assertEquals(24 * 1024, std.rateBytes); assertEquals(16 * 1024, lean.rateBytes)
        assertEquals(3, std.borrow); assertEquals(2, lean.borrow)
        assertEquals(90_000L, std.activeMs); assertEquals(5 * 60_000L, lean.activeMs)
        assertEquals(120_000L, std.ttlMs); assertEquals(180_000L, lean.ttlMs)
        assertEquals(10_000L, std.negMs); assertEquals(30_000L, lean.negMs)
        assertEquals(6, std.warms); assertEquals(3, lean.warms)

        // 除 TTL / 负缓存（变长才省流量）外，省流量档一律不高于标准档
        assertTrue(lean.candidates <= std.candidates)
        assertTrue(lean.rateCands <= std.rateCands)
        assertTrue(lean.rateBytes <= std.rateBytes)
        assertTrue(lean.borrow <= std.borrow)
        assertTrue(lean.warms <= std.warms)

        withProfile(Profile.LEAN) {
            assertEquals(
                listOf("github.com", "api.github.com", "raw.githubusercontent.com"),
                Profiles.warmHosts,
            )
        }
    }

    private data class Stats(
        val candidates: Int, val rateCands: Int, val rateBytes: Int, val borrow: Int,
        val activeMs: Long, val ttlMs: Long, val negMs: Long, val warms: Int,
    )
}
