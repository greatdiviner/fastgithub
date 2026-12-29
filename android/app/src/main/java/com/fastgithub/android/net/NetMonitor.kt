package com.fastgithub.android.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network

/**
 * 默认网络变化监听。网络切换时所有测速结论都作废（最优 IP 依附于当前出口），
 * 因此必须清缓存并重新快照上游 DNS。
 */
class NetMonitor(context: Context, private val onChange: () -> Unit) {

    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        if (callback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onChange()
            }

            override fun onLost(network: Network) {
                onChange()
            }
        }
        callback = cb
        runCatching { cm?.registerDefaultNetworkCallback(cb) }
    }

    fun stop() {
        val cb = callback ?: return
        callback = null
        runCatching { cm?.unregisterNetworkCallback(cb) }
    }
}
