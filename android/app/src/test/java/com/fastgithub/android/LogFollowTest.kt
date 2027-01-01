package com.fastgithub.android

import com.fastgithub.android.core.LogFollow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日志跟随状态机的语义测试。
 *
 * 与 LogAutoScrollTest 的分工：那个用例测"界面能不能滚"（依赖真实布局，
 * 在 Robolectric 里不可靠），这里测"该不该滚"这条纯逻辑，稳定且直指规则。
 */
class LogFollowTest {

    @Test
    fun followsByDefault() {
        assertTrue("默认应跟随最新", LogFollow().following)
    }

    @Test
    fun stopsWhenUserScrollsAway() {
        val f = LogFollow()
        f.onUserScrolled(hasNewerBelow = true)
        assertTrue("用户滑走后应暂停跟随", !f.following)
    }

    @Test
    fun resumesWhenUserReachesBottom() {
        val f = LogFollow()
        f.onUserScrolled(hasNewerBelow = true)
        f.onUserScrolled(hasNewerBelow = false)
        assertTrue("滚回底部后应恢复跟随", f.following)
    }

    @Test
    fun programmaticScrollDoesNotStopFollowing() {
        val f = LogFollow()
        // 自动滚动会触发 onScrollChange，如果不区分来源，跟随会自己把自己关掉
        repeat(5) { f.onProgrammaticScroll() }
        assertTrue("程序滚动不应改变跟随状态", f.following)
    }

    @Test
    fun resetRestoresFollowing() {
        val f = LogFollow()
        f.onUserScrolled(hasNewerBelow = true)
        f.reset()
        assertTrue("reset 应恢复跟随", f.following)
    }

    @Test
    fun staysPausedAcrossManyNewLines() {
        val f = LogFollow()
        f.onUserScrolled(hasNewerBelow = true)
        // 用户读历史期间会持续有新日志进来，不能因为"内容变化"就恢复跟随
        assertFalse("持续有新日志也不应自动恢复", f.following)
    }

    @Test
    fun autoRestickAfterIdleTenSeconds() {
        val f = LogFollow()
        f.onUserScrolled(hasNewerBelow = true, nowMs = 1_000)
        assertFalse("刚滑走不应立刻回底", f.shouldAutoRestick(10_999))
        assertTrue("静止满 10 秒应回底", f.shouldAutoRestick(11_000))
    }

    @Test
    fun idleTimerResetsOnFurtherInput() {
        val f = LogFollow()
        f.onUserScrolled(hasNewerBelow = true, nowMs = 1_000)
        f.onUserInput(nowMs = 8_000)          // 手指又按了一下
        assertFalse("有人动过，静止计时应从此刻重算", f.shouldAutoRestick(15_000))
        assertTrue("再满 10 秒仍应回底", f.shouldAutoRestick(18_000))
    }

    @Test
    fun autoRestickOnlyOnce() {
        val f = LogFollow()
        f.onUserScrolled(hasNewerBelow = true, nowMs = 1_000)
        assertTrue(f.autoRestick(11_000))
        assertFalse("回底后已是跟随状态，不应再触发", f.autoRestick(12_000))
        assertTrue(f.following)
    }

    @Test
    fun resetClearsRecentInput() {
        val f = LogFollow()
        f.onUserInput(nowMs = 1_000)
        assertTrue("刚按过屏幕算有输入", f.hasRecentInput(1_200))
        f.reset(nowMs = 1_300)
        // 回前台时手指没碰过任何东西：这时候的滚动一律是系统自己动的
        assertFalse("reset 之后不应再有「近期输入」", f.hasRecentInput(1_400))
    }

    @Test
    fun recentInputWindowExpires() {
        val f = LogFollow()
        f.onUserInput(nowMs = 1_000)
        assertTrue("输入窗口内：算用户", f.hasRecentInput(2_000))
        assertFalse("超过窗口：抬手后的惯性早该结束，不再算用户", f.hasRecentInput(3_000))
    }

    @Test
    fun followingPanelNeverTriggersRestick() {
        val f = LogFollow()
        assertFalse("本来就在底部，没有可回的地方", f.shouldAutoRestick(999_999))
    }
}
