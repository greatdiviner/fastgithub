package com.fastgithub.android.net

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.fastgithub.android.core.AppState
import com.fastgithub.android.core.Profile
import com.fastgithub.android.core.Profiles
import com.fastgithub.android.core.TrafficMeter
import com.fastgithub.android.core.TrafficMeter.Kind

/**
 * 判定"接下来的探测流量该记进哪个桶"，结果直接写进 [TrafficMeter]。
 *
 * 为什么不只看 activeNetwork：本应用自己建了 VPN，activeNetwork 会变成那条 VPN 网络；
 * 而探测流量被 disallow 在 VPN 之外，实际走底层物理网络。所以两条判据并用：
 * 1. 系统的计量标记 [ConnectivityManager.isActiveNetworkMetered]（VPN 网络一般继承底层）；
 * 2. 在线网络里只有蜂窝、没有 WiFi/有线 —— 双卡待机 + WiFi 在线时必须算 WiFi，
 *    因为流量确实走 WiFi，所以"蜂窝单独在线"才算移动数据。
 */
object NetworkKind {

    /** 上一次决定（网络标签|自动判档|是否强制省流量）。只在变化时打日志：
     *  界面每秒刷新都会调 refresh()，不去重就会每秒刷一行"保持省流量档"。 */
    @Volatile
    private var lastDecision: String? = null

    /** @param quiet true 表示只同步档位、不打日志（由用户切换开关时自己输出那一条日志）。 */
    fun refresh(cm: ConnectivityManager?, quiet: Boolean = false) {
        if (cm == null) return

        var cellular = false
        var wired = false
        for (n in cm.allNetworks) {
            val c = cm.getNetworkCapabilities(n) ?: continue
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) cellular = true
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) {
                wired = true
            }
        }

        val cellularOnly = cellular && !wired
        val metered = runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)

        val kind = if (cellularOnly || (metered && cellular && !wired)) Kind.MOBILE else Kind.WIFI
        val label = when {
            kind == Kind.MOBILE -> "移动数据"
            metered -> "计费 WiFi"
            else -> "WiFi/有线"
        }
        TrafficMeter.setNetwork(kind, label)

        // 同一套判据同时决定"探测档位"：计费网络（蜂窝，或计费 WiFi 热点）走省流量档。
        // 流量记账仍然只分 移动数据 / WiFi 两桶，档位是另一回事，别把两个概念混在一起。
        val profile = if (kind == Kind.MOBILE || metered) Profile.LEAN else Profile.STANDARD
        val switched = Profiles.set(profile)
        // 不把 forceLean 编进判定键：开关本身已经各打一条日志，这里只管"网络种类/判档"变化。
        val decision = "$label|${profile.name}"
        if (decision == lastDecision) return
        lastDecision = decision
        if (quiet) return
        if (switched) {
            AppState.log("网络变为${if (profile == Profile.LEAN) "计费" else "不限量"}（$label），探测切到${profile.label}档")
        } else if (Profiles.forceLean && profile == Profile.STANDARD) {
            // 用户钉了"强制省流量"：判成不限量也不切回去，但要让他知道为什么没切（每个网络状态只说一次）
            AppState.log("网络变为不限量（$label），但已强制省流量档，保持省流量档")
        }
    }
}
