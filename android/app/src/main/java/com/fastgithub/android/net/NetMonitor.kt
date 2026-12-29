package com.fastgithub.android.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper

/**
 * 默认网络变化监听。网络切换时所有测速结论都作废（最优 IP 依附于当前出口），
 * 因此必须清缓存并重新快照上游 DNS。
 */
class NetMonitor(context: Context, private val onChange: () -> Unit) {

    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** 上一次已处理的事件指纹，用来压掉同一次切换里重复派发的回调。 */
    private var lastKey: String? = null
    private var pending: Runnable? = null

    fun start() {
        if (callback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = schedule(network, "available")

            override fun onLost(network: Network) = schedule(network, "lost")

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                schedule(network, "caps")
        }
        callback = cb
        runCatching { cm?.registerDefaultNetworkCallback(cb) }
    }

    /**
     * 一次换网会连发 available / caps / links 多个回调，直接处理等于把同一批 IP 重测好几遍。
     * 两级收敛：先按 (事件类型, 网络) 指纹去重，再留一个短防抖窗口合并成一次。
     */
    private fun schedule(network: Network, why: String) {
        val key = why + "@" + network
        if (key == lastKey) return
        lastKey = key
        pending?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            pending = null
            onChange()
        }
        pending = r
        handler.postDelayed(r, DEBOUNCE_MS)
    }

    fun stop() {
        pending?.let { handler.removeCallbacks(it) }
        pending = null
        lastKey = null
        val cb = callback ?: return
        callback = null
        runCatching { cm?.unregisterNetworkCallback(cb) }
    }

    private companion object {
        const val DEBOUNCE_MS = 800L
    }
}
