package com.fastgithub.android.dns

/**
 * 极简 DNS 报文编解码。
 *
 * 只覆盖本工程需要的子集：
 *  - 解析客户端查询（1 个 question，允许携带 EDNS0 OPT 以读取 UDP 载荷上限）
 *  - 构造 A 记录应答（含 OPT 回显）
 *  - 从 DoH 应答中提取 A 记录（需正确处理名字压缩指针）
 *
 * 明确不支持：TCP 承载、DNSSEC、CNAME 链式展开（DoH 侧通常已展开）。
 */
object DnsCodec {

    const val TYPE_A = 1
    const val TYPE_AAAA = 28
    const val TYPE_CNAME = 5
    const val TYPE_OPT = 41
    const val TYPE_DNAME = 39
    const val TYPE_RRSIG = 46
    /** SVCB / HTTPS（ALPN、ipv4hint、ECH 都挂在这两条记录里，见 [validateResponse] 与 Accelerator 的说明）。 */
    const val TYPE_SVCB = 64
    const val TYPE_HTTPS = 65
    const val CLASS_IN = 1

    class Malformed(msg: String) : Exception(msg)

    class Query(
        val id: Int,
        val rd: Boolean,
        val name: String,
        val qtype: Int,
        /** 原始 question 区段字节（name + qtype + qclass），回包时原样复制。 */
        val questionBytes: ByteArray,
        val udpPayloadSize: Int,
        val ednsPresent: Boolean,
    )

    // ---------------------------------------------------------------- 解析查询

    fun parseQuery(msg: ByteArray, off: Int, len: Int): Query {
        if (len < 12) throw Malformed("len<12")
        val end = off + len
        val id = u16(msg, off)
        val flags = u16(msg, off + 2)
        if (flags and 0x8000 != 0) throw Malformed("not a query")
        if (u16(msg, off + 4) != 1) throw Malformed("qdcount!=1")

        var p = off + 12
        val name = StringBuilder()
        var labels = 0
        while (true) {
            if (p >= end) throw Malformed("qname overrun")
            val l = msg[p].toInt() and 0xFF
            if (l == 0) {
                p++
                break
            }
            if (l and 0xC0 != 0) throw Malformed("compressed qname")
            p++
            if (p + l > end) throw Malformed("label overrun")
            if (name.isNotEmpty()) name.append('.')
            name.append(String(msg, p, l, Charsets.US_ASCII))
            p += l
            if (++labels > 128) throw Malformed("too many labels")
        }
        if (p + 4 > end) throw Malformed("missing qtype")

        val qtype = u16(msg, p)
        p += 4
        val questionBytes = msg.copyOfRange(off + 12, p)

        // 跳过 an/ns（查询里通常为 0），再扫描 additional 找 OPT。
        var r = p
        var skip = u16(msg, off + 6) + u16(msg, off + 8)
        while (skip > 0 && r < end) {
            r = skipName(msg, r, end)
            if (r + 10 > end) break
            r += 10 + u16(msg, r + 8)
            skip--
        }

        var udpSize = 512
        var edns = false
        var additional = u16(msg, off + 10)
        while (additional > 0 && r < end) {
            r = skipName(msg, r, end)
            if (r + 10 > end) break
            val type = u16(msg, r)
            val klass = u16(msg, r + 2)
            val rdlen = u16(msg, r + 8)
            if (type == TYPE_OPT) {
                edns = true
                if (klass > udpSize) udpSize = klass
            }
            r += 10 + rdlen
            additional--
        }

        return Query(
            id = id,
            rd = (flags and 0x0100) != 0,
            name = name.toString(),
            qtype = qtype,
            questionBytes = questionBytes,
            udpPayloadSize = udpSize,
            ednsPresent = edns,
        )
    }

    // ---------------------------------------------------------------- 构造应答

    fun buildResponse(
        q: Query,
        ips: List<ByteArray>,
        ttl: Int = 60,
        rcode: Int = 0,
    ): ByteArray {
        // 按查询类型挑地址：A 只回 4 字节 v4，AAAA 只回 16 字节 v6（1.0.20 起支持 Happy Eyeballs）
        val answers = when (q.qtype) {
            TYPE_A -> ips.filter { it.size == 4 }
            TYPE_AAAA -> ips.filter { it.size == 16 }
            else -> emptyList()
        }
        val optBytes = if (q.ednsPresent) 11 else 0
        var size = 12 + q.questionBytes.size + optBytes
        for (ip in answers) size += 12 + ip.size
        val out = ByteArray(size)
        var p = 0

        w16(out, p, q.id); p += 2
        var flags = 0x8000                 // QR
        if (q.rd) flags = flags or 0x0100  // RD 回显
        flags = flags or 0x0080            // RA
        flags = flags or (rcode and 0x0F)
        w16(out, p, flags); p += 2
        w16(out, p, 1); p += 2                 // QDCOUNT
        w16(out, p, answers.size); p += 2      // ANCOUNT
        w16(out, p, 0); p += 2                 // NSCOUNT
        w16(out, p, if (q.ednsPresent) 1 else 0); p += 2 // ARCOUNT

        q.questionBytes.copyInto(out, p); p += q.questionBytes.size

        for (ip in answers) {
            out[p++] = 0xC0.toByte()   // 名字压缩指针 → 指向 offset 12
            out[p++] = 0x0C.toByte()
            w16(out, p, q.qtype); p += 2
            w16(out, p, CLASS_IN); p += 2
            w32(out, p, ttl.toLong()); p += 4
            w16(out, p, ip.size); p += 2
            ip.copyInto(out, p); p += ip.size
        }

        if (q.ednsPresent) {
            out[p++] = 0                                  // root name
            w16(out, p, TYPE_OPT); p += 2
            w16(out, p, 1232); p += 2                     // 声明我们的 UDP 载荷上限
            w32(out, p, 0); p += 4
            w16(out, p, 0); p += 2
        }
        return out
    }

    /**
     * 本地"这个类型没有记录"应答（NODATA）：question 原样回显、ANCOUNT=0、rcode=0。
     *
     * 用于 SVCB/HTTPS 查询的抑制：客户端收到 NODATA 会按"该域名没有 HTTPS 记录"处理，
     * 继续用我们给的 A/AAAA；而一旦把它转发出去，明文 53 上被伪造的应答（常见形态是把
     * 一条 A 记录塞进 HTTPS 查询的应答里）会被 Chrome 当成 SVCB 解析，ALPN 参数随即变成
     * 垃圾字节，整条解析以 net::ERR_DNS_NO_MATCHING_SUPPORTED_ALPN 失败——A 记录明明可用，
     * 页面却打不开。rcode=2 则是 SERVFAIL，用于"上游全军覆没"时让客户端立刻失败而不是干等。
     */
    fun buildEmpty(q: Query, rcode: Int = 0): ByteArray = buildResponse(q, emptyList(), ttl = 0, rcode = rcode)

    /**
     * 校验上游应答是否真的是"对这条查询的应答"，而不是路上塞进来的伪造包。
     *
     * 明文 53 的注入有两个层次：离路线注入靠猜事务 ID（ID + question 比对就能挡掉），
     * 在路线注入能镜像 ID，只能靠**区段自洽**挡：应答的每条 RR 必须是查询类型本身，
     * 或 CNAME/DNAME/RRSIG 这类合法中继。把 A 记录塞进 HTTPS 查询的应答，就是靠这一条拦下的。
     */
    fun validateResponse(q: Query, resp: ByteArray): Boolean {
        if (resp.size < 12) return false
        if (u16(resp, 0) != q.id) return false
        val flags = u16(resp, 2)
        if (flags and 0x8000 == 0) return false           // 不是应答
        if (flags and 0x7800 != 0) return false           // opcode 不是 QUERY
        if (u16(resp, 4) < 1) return false                // 没有 question
        val rcode = flags and 0x000F
        if (rcode != 0 && rcode != 3) return false        // FORMERR/REFUSED/NOTIMP 视作上游不可用
        // question 必须逐字段一致（名字按大小写无关比较）
        var p = 12
        val name = StringBuilder()
        try {
            while (true) {
                val l = resp[p].toInt() and 0xFF
                p++
                if (l == 0) break
                if (l and 0xC0 != 0 || p + l > resp.size) return false
                if (name.isNotEmpty()) name.append('.')
                name.append(String(resp, p, l, Charsets.US_ASCII))
                p += l
            }
            if (p + 4 > resp.size) return false
        } catch (_: Exception) {
            return false
        }
        if (!name.toString().equals(q.name, ignoreCase = true)) return false
        if (u16(resp, p) != q.qtype || u16(resp, p + 2) != CLASS_IN) return false
        p += 4
        var an = u16(resp, 6)
        val end = resp.size
        try {
            while (an > 0 && p < end) {
                p = skipName(resp, p, end)
                if (p + 10 > end) return false
                val type = u16(resp, p)
                val rdlen = u16(resp, p + 8)
                p += 10 + rdlen
                if (p > end) return false
                if (type != q.qtype && type != TYPE_CNAME && type != TYPE_DNAME && type != TYPE_RRSIG) {
                    return false
                }
                an--
            }
        } catch (_: Exception) {
            return false
        }
        return true
    }

    /** 构造一条 DoH 查询报文（含 EDNS0，UDP 载荷 1232）。 */
    fun buildDohQuery(name: String, qtype: Int = TYPE_A, udpSize: Int = 1232): ByteArray {
        val labels = name.trimEnd('.').split('.').filter { it.isNotEmpty() }
        var nameLen = 1
        for (lb in labels) {
            require(lb.length in 1..63) { "label too long" }
            nameLen += 1 + lb.length
        }
        val out = ByteArray(12 + nameLen + 4 + 11)
        var p = 0
        w16(out, p, 0); p += 2          // ID=0（DoH 推荐）
        w16(out, p, 0x0100); p += 2     // RD
        w16(out, p, 1); p += 2          // QDCOUNT
        w16(out, p, 0); p += 2
        w16(out, p, 0); p += 2
        w16(out, p, 1); p += 2          // ARCOUNT (OPT)

        for (lb in labels) {
            out[p++] = lb.length.toByte()
            lb.toByteArray(Charsets.US_ASCII).copyInto(out, p); p += lb.length
        }
        out[p++] = 0
        w16(out, p, qtype); p += 2
        w16(out, p, CLASS_IN); p += 2

        out[p++] = 0                    // OPT root name
        w16(out, p, TYPE_OPT); p += 2
        w16(out, p, udpSize); p += 2
        w32(out, p, 0); p += 4
        w16(out, p, 0); p += 2
        return out
    }

    // -------------------------------------------------------- 从应答中取 A 记录

    fun parseAAnswers(msg: ByteArray): List<String> = parseAnswers(msg, TYPE_A)

    /** 按查询类型解析地址记录：A → 4 字节，AAAA → 16 字节（兼容名字压缩指针）。 */
    fun parseAnswers(msg: ByteArray, qtype: Int = TYPE_A): List<String> {
        if (msg.size < 12) return emptyList()
        if (u16(msg, 2) and 0x0200 != 0) return emptyList() // TC 截断，不可信
        // 头部布局：ID(0) FLAGS(2) QDCOUNT(4) ANCOUNT(6) NSCOUNT(8) ARCOUNT(10)
        val an = u16(msg, 6)
        if (an == 0) return emptyList()
        var p = 12
        var qd = u16(msg, 4)
        while (qd > 0 && p < msg.size) {
            p = skipName(msg, p, msg.size)
            p += 4
            qd--
        }
        val out = ArrayList<String>(an)
        for (i in 0 until an) {
            if (p >= msg.size) break
            p = skipName(msg, p, msg.size)
            if (p + 10 > msg.size) break
            val type = u16(msg, p)
            val rdlen = u16(msg, p + 8)
            val rdata = p + 10
            if (qtype == TYPE_A && type == TYPE_A && rdlen == 4 && rdata + 4 <= msg.size) {
                out.add(
                    "${msg[rdata].toInt() and 0xFF}." +
                        "${msg[rdata + 1].toInt() and 0xFF}." +
                        "${msg[rdata + 2].toInt() and 0xFF}." +
                        "${msg[rdata + 3].toInt() and 0xFF}"
                )
            } else if (qtype == TYPE_AAAA && type == TYPE_AAAA && rdlen == 16 && rdata + 16 <= msg.size) {
                val raw = msg.copyOfRange(rdata, rdata + 16)
                runCatching { java.net.InetAddress.getByAddress(raw).hostAddress }.getOrNull()?.let { out.add(it) }
            }
            p = rdata + rdlen
        }
        return out
    }

    /** 跳过（可能压缩的）域名，返回下一个字段的偏移。 */
    fun skipName(b: ByteArray, start: Int, end: Int): Int {
        var p = start
        var guard = 0
        while (true) {
            if (p >= end) throw Malformed("name overrun")
            val l = b[p].toInt() and 0xFF
            if (l == 0) return p + 1
            if (l and 0xC0 == 0xC0) return p + 2
            p += 1 + l
            if (++guard > 128) throw Malformed("too many labels")
        }
    }

    // ------------------------------------------------------------------ 工具

    fun u16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    fun w16(b: ByteArray, off: Int, v: Int) {
        b[off] = ((v ushr 8) and 0xFF).toByte()
        b[off + 1] = (v and 0xFF).toByte()
    }

    fun w32(b: ByteArray, off: Int, v: Long) {
        b[off] = ((v ushr 24) and 0xFF).toByte()
        b[off + 1] = ((v ushr 16) and 0xFF).toByte()
        b[off + 2] = ((v ushr 8) and 0xFF).toByte()
        b[off + 3] = (v and 0xFF).toByte()
    }

    fun ipToBytes(ip: String): ByteArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return out
    }

    /** 按查询类型把地址字符串转成 rdata 字节：A 只接受 IPv4，AAAA 只接受 IPv6。 */
    fun ipToBytes(ip: String, qtype: Int): ByteArray? {
        if (qtype == TYPE_A) return ipToBytes(ip)
        if (qtype != TYPE_AAAA) return null
        if (!ip.contains(':')) return null
        val addr = runCatching { java.net.InetAddress.getByName(ip) }.getOrNull() ?: return null
        if (addr is java.net.Inet4Address) return null
        val b = addr.address
        return if (b.size == 16) b else null
    }
}
