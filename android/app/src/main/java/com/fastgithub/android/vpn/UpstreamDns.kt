package com.fastgithub.android.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * 上游 DNS 直通。
 *
 * 非 GitHub 域名必须原样转发给"真实的"上游 DNS，否则整个设备的域名解析都会坏。
 * 由于本应用自己被 addDisallowedApplication 排除在 VPN 之外，普通 DatagramSocket
 * 的流量会走底层网络，因此直接发即可，无需 bindSocket。
 *
 * 上游地址来自"底层网络"的 LinkProperties（必须过滤 VPN 网络，否则会拿到我们自己）。
 */
class UpstreamDns(private val ctx: Context) {

    @Volatile
    private var servers: List<InetAddress> = emptyList()

    fun refresh() {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
        val underlying = pickUnderlying(cm) ?: return
        val lp = cm.getLinkProperties(underlying) ?: return
        val list = lp.dnsServers.filter { it.address.size == 4 }
        if (list.isNotEmpty()) servers = list
    }

    fun forward(query: ByteArray, timeoutMs: Int = 2000): ByteArray? {
        val targets = servers
        if (targets.isEmpty()) return null
        for (s in targets) {
            try {
                DatagramSocket().use { sock ->
                    sock.soTimeout = timeoutMs
                    sock.send(DatagramPacket(query, query.size, s, 53))
                    val buf = ByteArray(4096)
                    val resp = DatagramPacket(buf, buf.size)
                    sock.receive(resp)
                    if (resp.length >= query.size.coerceAtMost(2)) {
                        return buf.copyOf(resp.length)
                    }
                }
            } catch (_: Exception) {
                // 换下一个上游
            }
        }
        return null
    }

    fun current(): List<String> = servers.map { it.hostAddress ?: "?" }

    private fun pickUnderlying(cm: ConnectivityManager): Network? =
        cm.allNetworks.firstOrNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@firstOrNull false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                (
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    )
        }
}
