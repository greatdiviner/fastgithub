package com.fastgithub.android

import android.os.Build
import android.os.Looper
import android.view.View
import android.widget.ScrollView
import com.fastgithub.android.core.AppState
import com.fastgithub.android.ui.MainActivity
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 贴底跟随的回归用例：新日志到达时日志区必须仍停在最底部，绝不能被甩到顶部。
 *
 * 历史上就是 `fullScroll(FOCUS_DOWN)` 把焦点给到 textIsSelectable 的 `tvLog`，
 * 焦点一动 TextView 把插入点拉回第 0 个字符，整块日志被打回顶部。
 * "暂停跟随时保住阅读位置"那半边靠 [LogViewportTest] 的纯换算断言守着——
 * 这里的重绘依赖 Choreographer 帧与真实视口尺寸，只适合断言"有没有跳顶"这种方向性结论。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE], qualifiers = "w411dp-h891dp-xhdpi")
class LogScrollTest {

    @After
    fun tearDown() {
        AppState.clearLogs()
    }

    @Test
    fun followingStaysAtBottomAndNeverJumpsToTop() {
        val activity = setupActivity()
        val sv = activity.findViewById<ScrollView>(R.id.scrollLog)
        val acc = mutableListOf<AppState.Line>()

        repeat(200) { acc += AppState.Line("第 $it 行日志：默认应当贴底跟随") }
        render(activity, acc)
        assertFalse("默认跟随状态下应当停在最底部", sv.canScrollVertically(1))

        repeat(10) {
            acc += AppState.Line("第 $it 条追加日志")
            render(activity, acc)
            assertFalse(
                "跟随状态下新日志到达后应该还在底部，实际 scrollY=${sv.scrollY}",
                sv.canScrollVertically(1),
            )
            assertTrue("跟随状态下不该被甩到顶部", sv.canScrollVertically(-1))
        }
    }

    /** 起一个界面，并给日志区一个确定的视口（Robolectric 里整屏布局的 0dp 视口会算成 0）。 */
    private fun setupActivity(): MainActivity {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val sv = activity.findViewById<ScrollView>(R.id.scrollLog)
        sv.measure(
            View.MeasureSpec.makeMeasureSpec(1040, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
        )
        sv.layout(0, 0, 1040, 1200)
        return activity
    }

    /** 直接走界面的重绘路径（绕过 Choreographer 帧，尺寸已经由 [setupActivity] 钉住）。 */
    private fun render(activity: MainActivity, lines: List<AppState.Line>) {
        val m = MainActivity::class.java.getDeclaredMethod("renderLogs", List::class.java)
        m.isAccessible = true
        m.invoke(activity, lines)
        idle()
        val sv = activity.findViewById<ScrollView>(R.id.scrollLog)
        sv.measure(
            View.MeasureSpec.makeMeasureSpec(1040, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
        )
        sv.layout(0, 0, 1040, 1200)
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

}
