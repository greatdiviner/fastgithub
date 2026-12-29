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
 * 单 IP 可用性与速度探测：TCP 连接 → TLS 握手（带正确 SNI）→ 族级 HTTP 校验。
 *
 * 为什么必须做 HTTP 校验：部分边缘 TCP 能通、TLS 也能握手（证书对得上），
 * 但请求会被 301 到主站或直接 404——这种"假边缘"选为最快 IP 后，用户下到的
 * 是坏文件。FastGithub 也踩过这个坑，所以按域名族分别定校验规则。
 */
class Prober {

    data class Result(
        val ip: String,
        val tcpMs: Int,
        val tlsMs: Int,
        val httpCode: Int?,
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
            val rule: HttpRule? = family.rule
            if (rule != null) {
                code = httpCheck(ssl, host, rule)
                if (code != null && !rule.accept(code)) {
                    return null      // 拿到明确错误状态 → 判定假边缘
                }
                // code == null 表示没读到状态行（超时/对端不支持 HTTP）→ 降级为 TLS 可用
            }
            return Result(ip, tcpMs, tlsMs, code)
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

    /** 返回 HTTP 状态码；读不到状态行返回 null（降级而不是否决）。 */
    private fun httpCheck(ssl: SSLSocket, host: String, rule: HttpRule): Int? {
        val extra = if (rule.method == "POST") "Content-Length: 0\r\n" else ""
        val req = buildString {
            append(rule.method).append(' ').append(rule.path).append(" HTTP/1.1\r\n")
            append("Host: ").append(host).append("\r\n")
            append("User-Agent: FastGithubAndroid/1.0\r\n")
            append("Accept: */*\r\n")
            append("Connection: close\r\n")
            append(extra)
            append("\r\n")
        }
        ssl.getOutputStream().apply {
            write(req.toByteArray(Charsets.ISO_8859_1))
            flush()
        }
        val line = readLine(ssl.getInputStream(), 1024) ?: return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        return parts[1].toIntOrNull()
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
}
