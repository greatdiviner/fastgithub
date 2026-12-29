package com.fastgithub.android

import android.os.Build
import android.widget.CompoundButton
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import com.fastgithub.android.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 界面冒烟测试。
 *
 * 这个用例存在的意义是拦住两类"一点开就崩 / 一点开就废"的问题：
 *  1. 布局里某个控件在 onMeasure 时抛 NPE（曾因 SwitchCompat showText 默认 true 而崩溃）
 *  2. 开关把 thumb/track 解析成 null，宽度为 0，肉眼完全看不见（曾因误用 M3 的 MaterialSwitch）
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class MainActivitySmokeTest {

    @Test
    fun launchesWithoutCrash() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        assertNotNull(controller.get() as? AppCompatActivity)
    }

    @Test
    fun switchIsVisibleAndMeasured() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val sw = activity.findViewById<CompoundButton>(R.id.switchAccel)
        assertNotNull("找不到开关控件", sw)

        val compat = sw as SwitchCompat
        assertNotNull("thumb 为 null：开关没有滑块，界面上看不见它", compat.thumbDrawable)
        assertNotNull("track 为 null：轨道为 null，开关界面上看不见它", compat.trackDrawable)
        assertTrue("开关测量宽度为 0：它没有被真正布局出来", compat.measuredWidth > 0)
        assertEquals("开关默认应为关闭", false, compat.isChecked)
    }
}
