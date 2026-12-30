package com.fastgithub.android.probe

import com.fastgithub.android.core.Family
import com.fastgithub.android.core.HttpRule
import com.fastgithub.android.core.TrafficMeter
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * 单 IP 可用性与速度探测：TCP 连接 → TLS 握手（带正确 SNI）→ 族级 HTTP 校验（含响应体内容校验）。
 *
 * 为什么只到状态行还不够：200 只说明"对面愿意按 HTTP 应答"。假边缘、半死的 CDN 节点、
 * 被中间设备劫持的连接都能先给一个漂亮的状态行再断流。所以最后一步会真的把首页前 2KB
 * （或 API 的一小段 JSON）读下来核对内容指纹，只有指纹命中才算"这个 IP 现在确实能替我下载东西"。
 */
class Prober {

    data class Result(
        val ip: String,
        val tcpMs: Int,
        val tlsMs: Int,
        val httpCode: Int?,
        /**
         * 内容指纹是否真的命中：不光状态行对，还真读到了该族应有的内容。
         * false 不代表不可用（可能只是 body 没读全），只代表"没坐实"。
         */
        val verified: Boolean = false,
        /**
         * 实测下载速率（kbps），0 表示只做了握手 + 1KB 校验、没测。
         * 单位换算：bytes * 8 / ms 就是 kbps（1 bit/ms = 1 kbps）。
         */
        val rateKbps: Int = 0,
        /** 最近一次坐实（指纹命中 / 无指纹族的 TLS+SAN 通过）的时刻（毫秒）；轮换复验靠它判断还能信多久。 */
        val verifiedAt: Long = 0L,
        /** 最近一次定量测速的时刻（毫秒）；TTL 内不再重复下载测速。 */
        val rateAt: Long = 0L,
        /**
         * 对端明确在**限流/封禁我们**（429 / 403 / 503，或 200 挂了个风控页），而不是这个 IP 坏了。
         *
         * 这两种情况必须分开处理：IP 坏了 → 拉黑 15 分钟换下一个；
         * 被限流 → 拉黑毫无用处（整族候选会一起被限流，黑完就只剩被污染的备用答案），
         * 正确动作是**把探测压力降下来**并保住上一轮已坐实的结论。
         */
        val throttled: Boolean = false,
    ) {
        val scoreMs: Int get() = tcpMs + tlsMs
    }

    /**
     * 一次 TLS 握手的链路字节（本机实测 1.87–1.97KB：客户端 hello 约 0.6KB、证书链回包约 1.4KB），取 2KB。
     * 这段以前完全没计入统计，界面数字因此比真实链路少约 20%。
     */
    private val tlsHandshakeBytes = 2048

    /** 一次已经建好的 TCP 连接（零应用层字节）+ 建连耗时。 */
    class Dialed(val ip: String, val socket: Socket, val tcpMs: Int)

    /**
     * 第一段：只做 TCP 建连，把连接与耗时交回调用方。
     * 两阶段探测先对全部候选建连、按耗时挑出测速对象，再把这条连接直接交给 [probeConn]
     * 继续 TLS —— 测速与校验共用同一条连接，不再重开一次握手。
     */
    fun dial(ip: String, connectTimeoutMs: Int = CONNECT_TIMEOUT_MS): Dialed? {
        var raw: Socket? = null
        try {
            val t0 = System.nanoTime()
            raw = Socket()
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(ip, 443), connectTimeoutMs)
            val tcpMs = ((System.nanoTime() - t0) / 1_000_000L).toInt()
            return Dialed(ip, raw, tcpMs)
        } catch (_: Exception) {
            runCatching { raw?.close() }
            return null
        }
    }

    /**
     * 第二段：在调用方已建好的 TCP 连接上继续 TLS(SNI=host) + 族级 HTTP 校验。
     * [rateBytes] > 0 时这一次读取同时充当定量测速（不再另开连接、不再重复下载）。
     * 连接由本函数负责关闭。
     */
    fun probeConn(
        host: String,
        ip: String,
        family: Family,
        raw: Socket,
        tcpMs: Int,
        rateBytes: Int,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
    ): Result? {
        var ssl: SSLSocket? = null
        try {
            raw.soTimeout = readTimeoutMs

            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, null, null)

            // 连接已经建到 ip，这里把 host 交给 TLS 层只用于 SNI 与证书获取；
            // 随后关闭主机名校验，只保留证书链校验（假边缘常在此暴露）。
            ssl = ctx.socketFactory.createSocket(raw, host, 443, true) as SSLSocket
            val params = ssl.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            params.endpointIdentificationAlgorithm = null
            ssl.sslParameters = params
            ssl.soTimeout = readTimeoutMs

            val t1 = System.nanoTime()
            ssl.startHandshake()
            val tlsMs = ((System.nanoTime() - t1) / 1_000_000L).toInt()
            // 握手本身的字节也算探测开销：只做 TLS 校验的族（RAW/ASSETS/PAGES）就靠这一笔入账。
            TrafficMeter.add(tlsHandshakeBytes.toLong())

            var code: Int? = null
            var verified = false
            var rateKbps = 0
            var rateAt = 0L
            val rule: HttpRule? = family.rule
            if (rule != null) {
                val cap = if (rateBytes > 0) rateBytes else BODY_CAP
                val readMs = if (rateBytes > 0) RATE_BODY_READ_MS else BODY_READ_MS
                val probe = httpCheck(ssl, host, rule, cap, readMs)
                code = probe.code
                // 限流/封禁先于"假边缘"判定：403/429/503 说明对端在掐我们的探测频率，
                // 不是这个 IP 不能用。当成 IP 坏了会拉黑整族候选、还会升级成整池补探，
                // 越探越封——这正是"WiFi 下打不开、流量下正常"的成因。
                if (code != null && isThrottleCode(code)) {
                    return Result(ip, tcpMs, tlsMs, code, false, 0, 0L, 0L, throttled = true)
                }
                if (code != null && !rule.accept(code)) {
                    return null      // 拿到明确错误状态 → 判定假边缘
                }
                if (code != null) {
                    // 没有内容指纹的族（HEAD/POST）状态行通过即算坐实
                    verified = rule.needles.isEmpty() || containsAny(probe.head, rule.needles)
                    // 200 但挂的是风控页（"rate limit" / "Access denied" / 验证码）：也算被限流
                    if (!verified && rule.needles.isNotEmpty() && looksBlocked(probe.head)) {
                        return Result(ip, tcpMs, tlsMs, code, false, 0, 0L, 0L, throttled = true)
                    }
                }
                // 证书必须"是给这个域名的"：只验链会被装了根证书的企业/运营商代理骗过去，
                // 内容指纹能拦网页，却拦不住 API 的 JSON（JSON 指纹天然弱）。核 SAN 零流量。
                if (verified && !sanMatchesHost(ssl, host)) verified = false
                // code == null 表示没读到状态行（超时/对端不支持 HTTP）→ 降级为 TLS 可用
                if (probe.bytes > 0 && probe.ms > 0) {
                    rateKbps = (probe.bytes.toLong() * 8 / probe.ms).toInt()
                    if (rateBytes > 0) rateAt = System.currentTimeMillis()
                }
            }
            val now = System.currentTimeMillis()
            val verifiedAt = when {
                verified -> now
                // 无 HTTP 校验的族：TLS + 证书 SAN 通过即"可信"，没有内容指纹可比。
                rule == null && code == null -> now
                else -> 0L
            }
            return Result(ip, tcpMs, tlsMs, code, verified, rateKbps, verifiedAt, rateAt)
        } catch (_: Exception) {
            return null
        } finally {
            try {
                ssl?.close()
            } catch (_: Exception) {
            }
            try {
                raw.close()
            } catch (_: Exception) {
            }
        }
    }

    fun probe(
        host: String,
        ip: String,
        family: Family,
    ): Result? {
        val d = dial(ip) ?: return null
        return probeConn(host, ip, family, d.socket, d.tcpMs, rateBytes = 0)
    }

    /**
     * 定量下载测速：读最多 [rateBytes] 字节，用实测吞吐算 [Result.rateKbps]。
     *
     * 为什么必须单独一轮：2KB 跨不过 TCP 慢启动，读出来的"速率"只是 RTT 的代理，
     * 不能当带宽用；真要分出谁下得快，必须多读一些。
     */
    fun probeRate(
        host: String,
        ip: String,
        family: Family,
        rateBytes: Int,
    ): Result? {
        val d = dial(ip) ?: return null
        return probeConn(host, ip, family, d.socket, d.tcpMs, rateBytes)
    }

    /** head 是前 [BODY_CAP] 字节（够核对指纹）；bytes/ms 是这一轮真实读到的量与耗时。 */
    private data class HttpProbe(val code: Int?, val head: ByteArray?, val bytes: Int, val ms: Long)

    /**
     * 发一次最小请求：读状态行 → 状态可接受时跳过响应头 → 最多读 [BODY_CAP] 字节。
     *
     * 反封锁：请求头是完整桌面 Chrome 头，Accept-Encoding 固定 identity（要能核对明文），
     * 首页带 Range 只取 2KB，不发送 Cookie / Referer，一个 IP 一次探测只发一个请求。
     *
     * 流量：函数内自己记"这一轮真实收发多少字节"，任何早退（读不到状态行、状态码不对、
     * 指纹不需要）都照样记账——请求已经上线了，流量就是花掉了，不能因为探测失败就不算。
     */
    private fun httpCheck(
        ssl: SSLSocket,
        host: String,
        rule: HttpRule,
        capBytes: Int,
        readMs: Int,
    ): HttpProbe {
        var sent = 0
        var received = 0
        try {
            val req = buildString {
                append(rule.method).append(' ').append(rule.path).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append("\r\n")
                append("User-Agent: ").append(BROWSER_UA).append("\r\n")
                append("Accept: ").append(ACCEPT_HEADER).append("\r\n")
                append("Accept-Language: ").append(ACCEPT_LANGUAGE).append("\r\n")
                append("Accept-Encoding: identity\r\n")
                rule.range?.let { append("Range: ").append(it).append("\r\n") }
                append("Connection: close\r\n")
                if (rule.method == "POST") append("Content-Length: 0\r\n")
                append("\r\n")
            }
            val reqBytes = req.toByteArray(Charsets.ISO_8859_1)
            ssl.outputStream.apply {
                write(reqBytes)
                flush()
            }
            sent += reqBytes.size

            val input = ssl.inputStream
            val line = readLine(input, 1024) ?: return HttpProbe(null, null, 0, 0)
            received += line.length + 2
            val code = line.split(' ').getOrNull(1)?.toIntOrNull() ?: return HttpProbe(null, null, 0, 0)

            // 不需要内容、或状态已经明确不对：到此为止，不浪费带宽
            if (rule.needles.isEmpty() || !rule.accept(code)) return HttpProbe(code, null, 0, 0)

            // 跳过响应头（找到空行）
            var headerBytes = 0
            while (headerBytes < 8192) {
                val h = readLine(input, 2048) ?: return HttpProbe(code, null, 0, 0)
                headerBytes += h.length + 2
                if (h.isEmpty()) break
            }
            received += headerBytes

            // 读满 capBytes 字节或 readMs 用完就放手（服务端忽略 Range 时也不会拖全量）。
            // 同时统计"字节数 / 耗时"，这就是这一轮的实测吞吐。
            ssl.soTimeout = readMs
            val t0 = System.nanoTime()
            val head = java.io.ByteArrayOutputStream(minOf(capBytes, BODY_CAP))
            val buf = ByteArray(512)
            var total = 0
            while (total < capBytes) {
                val want = minOf(buf.size, capBytes - total)
                val n = try {
                    input.read(buf, 0, want)
                } catch (_: Exception) {
                    break
                }
                if (n <= 0) break
                total += n
                if (head.size() < BODY_CAP) {
                    head.write(buf, 0, minOf(n, BODY_CAP - head.size()))
                }
            }
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            received += total
            return HttpProbe(code, head.toByteArray(), total, ms)
        } finally {
            // 计入探测流量（非移动数据期间 TrafficMeter 自己会丢弃）
            TrafficMeter.add((sent + received).toLong())
        }
    }

    /**
     * 证书的 SAN 是否包含目标域名（支持 *. 一级通配）。
     *
     * 拿不到证书时返回 true：我们没有证据说它不对，就不该因此降级——
     * 这条只用来"发现"（把可疑连接从坐实名单里摘出来），不用来"否决"。
     */
    private fun sanMatchesHost(ssl: SSLSocket, host: String): Boolean {
        val cert = runCatching {
            ssl.session.peerCertificates.firstOrNull() as? java.security.cert.X509Certificate
        }.getOrNull() ?: return true
        val sans = runCatching { cert.subjectAlternativeNames }.getOrNull() ?: return true
        val target = host.lowercase()
        for (entry in sans) {
            val type = entry.getOrNull(0) as? Int ?: continue
            if (type != 2) continue                      // 2 = dNSName
            val value = (entry.getOrNull(1) as? String)?.lowercase() ?: continue
            if (value == target) return true
            if (value.startsWith("*.")) {
                val suffix = value.substring(1)           // ".github.com"
                if (target.endsWith(suffix) && target.indexOf('.') == target.length - suffix.length) {
                    return true                          // 只允许一层通配
                }
            }
        }
        return false
    }

    /** 大小写不敏感的子串匹配（chunked 传输下内容前会夹 chunk 长度行，用包含判断即可）。 */
    private fun containsAny(body: ByteArray?, needles: List<String>): Boolean {
        if (body == null || body.isEmpty() || needles.isEmpty()) return false
        val text = String(body, Charsets.UTF_8).lowercase()
        return needles.any { it.isNotEmpty() && text.contains(it.lowercase()) }
    }

    /** 限流/封禁类状态码：429 太频繁、403 被拒（API 超额也是 403）、503 服务端挡人。 */
    private fun isThrottleCode(code: Int): Boolean = code == 429 || code == 403 || code == 503

    /** 200 也可能是风控页：CDN 拦截页、验证码页、限流提示页。识别出来就不当成"内容不对的假边缘"。 */
    private fun looksBlocked(body: ByteArray?): Boolean {
        if (body == null || body.isEmpty()) return false
        val text = String(body, Charsets.UTF_8).lowercase()
        return BLOCK_MARKERS.any { text.contains(it) }
    }

    private fun readLine(input: InputStream, cap: Int): String? {
        val sb = StringBuilder()
        while (sb.length < cap) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    private companion object {
        /** 桌面 Chrome UA：与用户自己浏览器的第一跳完全同形。 */
        const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val ACCEPT_HEADER =
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        const val ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9,en;q=0.8"

        /** 首页只取前 1KB：指纹都在响应体最开头（<!DOCTYPE / <html / "resources"），够核对又省一半正文。 */
        const val BODY_CAP = 1024

        const val CONNECT_TIMEOUT_MS = 2000
        const val READ_TIMEOUT_MS = 2500

        /** 读 body 的独立小预算：读不到就降级，不让它拖垮整次探测。 */
        const val BODY_READ_MS = 400

        /** 定量测速时 body 的预算：32KB 在 1Mbps 上也要 260ms，400ms 会误判成慢。 */
        const val RATE_BODY_READ_MS = 1200

        /** 风控/拦截页的特征词（小写）：命中了就说明对面在挡人，而不是内容不对。 */
        val BLOCK_MARKERS = listOf(
            "rate limit",
            "too many requests",
            "access denied",
            "request blocked",
            "you have been blocked",
            "captcha",
            "verify you are human",
        )
    }
}
