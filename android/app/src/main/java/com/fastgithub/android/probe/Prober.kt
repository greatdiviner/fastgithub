package com.fastgithub.android.probe

import com.fastgithub.android.core.Family
import com.fastgithub.android.core.HttpRule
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
    ) {
        val scoreMs: Int get() = tcpMs + tlsMs
    }

    fun probe(
        host: String,
        ip: String,
        family: Family,
        connectTimeoutMs: Int = 2000,
        readTimeoutMs: Int = 2500,
    ): Result? {
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        try {
            val t0 = System.nanoTime()
            raw = Socket()
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(ip, 443), connectTimeoutMs)
            val tcpMs = ((System.nanoTime() - t0) / 1_000_000L).toInt()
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

            var code: Int? = null
            var verified = false
            val rule: HttpRule? = family.rule
            if (rule != null) {
                val probe = httpCheck(ssl, host, rule)
                code = probe.code
                if (code != null && !rule.accept(code)) {
                    return null      // 拿到明确错误状态 → 判定假边缘
                }
                if (code != null) {
                    // 没有内容指纹的族（HEAD/POST）状态行通过即算坐实
                    verified = rule.needles.isEmpty() || containsAny(probe.body, rule.needles)
                }
                // code == null 表示没读到状态行（超时/对端不支持 HTTP）→ 降级为 TLS 可用
            }
            return Result(ip, tcpMs, tlsMs, code, verified)
        } catch (_: Exception) {
            return null
        } finally {
            try {
                ssl?.close()
            } catch (_: Exception) {
            }
            try {
                raw?.close()
            } catch (_: Exception) {
            }
        }
    }

    private data class HttpProbe(val code: Int?, val body: ByteArray?)

    /**
     * 发一次最小请求：读状态行 → 状态可接受时跳过响应头 → 最多读 [BODY_CAP] 字节。
     *
     * 反封锁：请求头是完整桌面 Chrome 头，Accept-Encoding 固定 identity（要能核对明文），
     * 首页带 Range 只取 2KB，不发送 Cookie / Referer，一个 IP 一次探测只发一个请求。
     */
    private fun httpCheck(ssl: SSLSocket, host: String, rule: HttpRule): HttpProbe {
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
        ssl.outputStream.apply {
            write(req.toByteArray(Charsets.ISO_8859_1))
            flush()
        }

        val input = ssl.inputStream
        val line = readLine(input, 1024) ?: return HttpProbe(null, null)
        val code = line.split(' ').getOrNull(1)?.toIntOrNull() ?: return HttpProbe(null, null)

        // 不需要内容、或状态已经明确不对：到此为止，不浪费带宽
        if (rule.needles.isEmpty() || !rule.accept(code)) return HttpProbe(code, null)

        // 跳过响应头（找到空行）
        var headerBytes = 0
        while (headerBytes < 8192) {
            val h = readLine(input, 2048) ?: return HttpProbe(code, null)
            headerBytes += h.length + 2
            if (h.isEmpty()) break
        }

        // 只读前 BODY_CAP 字节，读满即放手（服务端忽略 Range 时也不会拖全量）
        ssl.soTimeout = BODY_READ_MS
        val acc = java.io.ByteArrayOutputStream(BODY_CAP)
        val buf = ByteArray(512)
        while (acc.size() < BODY_CAP) {
            val want = minOf(buf.size, BODY_CAP - acc.size())
            val n = try {
                input.read(buf, 0, want)
            } catch (_: Exception) {
                break
            }
            if (n <= 0) break
            acc.write(buf, 0, n)
        }
        return HttpProbe(code, acc.toByteArray())
    }

    /** 大小写不敏感的子串匹配（chunked 传输下内容前会夹 chunk 长度行，用包含判断即可）。 */
    private fun containsAny(body: ByteArray?, needles: List<String>): Boolean {
        if (body == null || body.isEmpty() || needles.isEmpty()) return false
        val text = String(body, Charsets.UTF_8).lowercase()
        return needles.any { it.isNotEmpty() && text.contains(it.lowercase()) }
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

        /** 首页只取前 2KB：够核对 DOCTYPE，又不会变成"下载整个首页"。 */
        const val BODY_CAP = 2048

        /** 读 body 的独立小预算：读不到就降级，不让它拖垮整次探测。 */
        const val BODY_READ_MS = 400
    }
}
