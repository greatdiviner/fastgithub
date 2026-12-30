package com.fastgithub.android

import com.fastgithub.android.core.TrafficMeter
import com.fastgithub.android.core.TrafficMeter.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * 探测流量计量的语义测试。
 *
 * 核心规则：每一笔流量记进"当时那条网络"的桶，移动数据与 WiFi 分开记，合计等于两者之和。
 * 所以这里钉住四件事——分桶正确、切换网络后新流量进新桶（且不搬旧账）、合计守恒、清零彻底。
 */
@RunWith(RobolectricTestRunner::class)
class TrafficMeterTest {

    @Before
    fun setUp() {
        TrafficMeter.init(RuntimeEnvironment.getApplication())
        TrafficMeter.setNetwork(Kind.WIFI, "WiFi/有线")
        TrafficMeter.reset()
    }

    @Test
    fun splitsBytesByCurrentNetwork() {
        TrafficMeter.setNetwork(Kind.WIFI, "WiFi/有线")
        TrafficMeter.add(1_000)
        assertEquals("WiFi 桶应有 1000", 1_000L, TrafficMeter.wifiBytes())
        assertEquals("移动桶应仍为 0", 0L, TrafficMeter.mobileBytes())

        TrafficMeter.setNetwork(Kind.MOBILE, "移动数据")
        TrafficMeter.add(2_500)
        assertEquals("移动桶应记 2500", 2_500L, TrafficMeter.mobileBytes())
        assertEquals("WiFi 桶不应被搬走", 1_000L, TrafficMeter.wifiBytes())
        assertEquals("合计等于两桶之和", 3_500L, TrafficMeter.totalBytes())
    }

    @Test
    fun switchingNetworkDoesNotMoveOldBytes() {
        TrafficMeter.setNetwork(Kind.MOBILE, "移动数据")
        TrafficMeter.add(4_000)
        TrafficMeter.setNetwork(Kind.WIFI, "WiFi/有线")
        TrafficMeter.add(6_000)
        assertEquals(4_000L, TrafficMeter.mobileBytes())
        assertEquals(6_000L, TrafficMeter.wifiBytes())
        assertEquals(10_000L, TrafficMeter.totalBytes())
    }

    @Test
    fun ignoresNonPositiveBytes() {
        TrafficMeter.add(0)
        TrafficMeter.add(-5)
        assertEquals(0L, TrafficMeter.totalBytes())
    }

    @Test
    fun resetClearsBothBucketsAndStart() {
        TrafficMeter.setNetwork(Kind.MOBILE, "移动数据")
        TrafficMeter.add(4_096)
        TrafficMeter.setNetwork(Kind.WIFI, "WiFi/有线")
        TrafficMeter.add(8_192)
        assertTrue(TrafficMeter.sinceMillis() > 0)

        TrafficMeter.reset()
        assertEquals(0L, TrafficMeter.mobileBytes())
        assertEquals(0L, TrafficMeter.wifiBytes())
        assertEquals(0L, TrafficMeter.totalBytes())
        assertEquals("清零后起始时刻也要归零", 0L, TrafficMeter.sinceMillis())
    }

    @Test
    fun reportsCurrentNetwork() {
        TrafficMeter.setNetwork(Kind.MOBILE, "移动数据")
        assertEquals(Kind.MOBILE, TrafficMeter.kind())
        assertEquals("移动数据", TrafficMeter.networkName())
    }

    @Test
    fun formatsHumanSizes() {
        assertEquals("512 B", TrafficMeter.formatBytes(512))
        assertEquals("1.0 KB", TrafficMeter.formatBytes(1024))
        assertEquals("1.5 KB", TrafficMeter.formatBytes(1536))
        assertEquals("2.0 MB", TrafficMeter.formatBytes(2L * 1024 * 1024))
    }
}
