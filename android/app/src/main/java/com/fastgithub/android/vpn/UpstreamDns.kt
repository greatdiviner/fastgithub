package com.fastgithub.android.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.fastgithub.android.dns.DnsCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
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

    /**
     * 用底层网络真实的系统 DNS 查一次 A。
     *
     * 为什么必须有这条路：DoH 在国内对部分域名会返回空（污染成 NXDOMAIN，或被运营商拦掉），
     * 而"关掉加速时你能正常打开"用的正是这个系统解析器的答案。拿不到 DoH 结果时，
     * 这里给出的就是那个可用的答案——否则候选项为 0 会直接变成 NODATA，
     * 表现就是"关掉加速能上、开了反而上不了"。
     */
    suspend fun queryA(host: String, timeoutMs: Int = 1200): List<String> = queryType(host, DnsCodec.TYPE_A, timeoutMs)

    /** 同 [queryA]，但问 AAAA（IPv6 候选）。系统 DNS 同样能答 AAAA。 */
    suspend fun queryAAAA(host: String, timeoutMs: Int = 1200): List<String> = queryType(host, DnsCodec.TYPE_AAAA, timeoutMs)

    private suspend fun queryType(host: String, qtype: Int, timeoutMs: Int): List<String> = withContext(Dispatchers.IO) {
        val q = DnsCodec.buildDohQuery(host, qtype)
        val resp = forward(q, timeoutMs) ?: return@withContext emptyList()
        runCatching { DnsCodec.parseAnswers(resp, qtype) }.getOrDefault(emptyList())
    }

    /**
     * dig 式查询：直接向公共 DNS 发普通 UDP 53（不加密），并行问多家取并集。
     *
     * 为什么要它：同一域名在不同解析器上的答案不一样——系统的、阿里的、腾讯的各自看到的
     * 边缘可能不同，加密的 DoH 又可能是另一份。单看任何一路都会漏掉能用的地址；
     * 并集交给后面的"内容坐实 + 实测速率"去筛，才是稳的。
     *
     * 注意：明文 53 在国内会被污染，所以这一路只当"补充候选"，绝不当"最终答案"——
     * 污染的地址会在 TLS/内容校验那一步被剔掉。
     */
    suspend fun queryPublicA(host: String, timeoutMs: Int = 900): List<String> = queryPublicType(host, DnsCodec.TYPE_A, timeoutMs)

    suspend fun queryPublicAAAA(host: String, timeoutMs: Int = 900): List<String> = queryPublicType(host, DnsCodec.TYPE_AAAA, timeoutMs)

    private suspend fun queryPublicType(host: String, qtype: Int, timeoutMs: Int): List<String> = withContext(Dispatchers.IO) {
        val q = DnsCodec.buildDohQuery(host, qtype)
        PUBLIC_SERVERS.map { name ->
            async {
                runCatching {
                    val addr = InetAddress.getByName(name)
                    val resp = forwardTo(q, addr, timeoutMs) ?: return@runCatching emptyList<String>()
                    DnsCodec.parseAnswers(resp, qtype)
                }.getOrDefault(emptyList())
            }
        }.awaitAll().flatten().distinct()
    }

    fun forward(query: ByteArray, timeoutMs: Int = 2000): ByteArray? {
        val targets = servers
        if (targets.isEmpty()) return null
        val q = runCatching { DnsCodec.parseQuery(query, 0, query.size) }.getOrNull()
        val deadline = System.currentTimeMillis() + timeoutMs
        for (s in targets) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            try {
                DatagramSocket().use { sock ->
                    sock.soTimeout = left.toInt().coerceAtLeast(1)
                    sock.send(DatagramPacket(query, query.size, s, 53))
                    val buf = ByteArray(4096)
                    // 同一个 socket 上可能先到伪造包、后到真包：一直读到超时，挑第一条自洽的。
                    // 伪造包（尤其是"给 HTTPS 查询塞 A 记录"这种）会在 validateResponse 里被拒。
                    while (System.currentTimeMillis() < deadline) {
                        val resp = DatagramPacket(buf, buf.size)
                        try {
                            sock.receive(resp)
                        } catch (_: Exception) {
                            break
                        }
                        val got = buf.copyOf(resp.length)
                        if (q != null && DnsCodec.validateResponse(q, got)) return got
                        if (q == null && got.size >= 12) return got
                    }
                }
            } catch (_: Exception) {
                // 换下一个上游
            }
        }
        return null
    }

    private fun forwardTo(query: ByteArray, target: InetAddress, timeoutMs: Int): ByteArray? {
        return try {
            DatagramSocket().use { sock ->
                sock.soTimeout = timeoutMs
                sock.send(DatagramPacket(query, query.size, target, 53))
                val buf = ByteArray(4096)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                buf.copyOf(resp.length)
            }
        } catch (_: Exception) {
            null
        }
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

    private companion object {
        /** 国内可直连的公共解析器；明文 53，只作候选补充。 */
        val PUBLIC_SERVERS = listOf("223.5.5.5", "119.29.29.29", "180.76.76.76")
    }
}
