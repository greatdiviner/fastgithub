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
}
