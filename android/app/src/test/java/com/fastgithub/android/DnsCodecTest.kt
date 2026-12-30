package com.fastgithub.android

import com.fastgithub.android.dns.DnsCodec
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DNS 加固契约（四端同一口径：Android / Windows / Linux / macOS）。
 *
 * 背景：明文 53 上会被塞进"给 HTTPS(65) 查询回一条 A 记录"的伪造应答。
 * 浏览器按 SVCB 解析这 4 字节 rdata 后 ALPN 变垃圾，整条解析直接以
 * ERR_DNS_NO_MATCHING_SUPPORTED_ALPN 失败——A 记录明明可用也打不开。
 * 所以：① 加速域名的 64/65 一律本地 NODATA、绝不转发；② 转发回来的应答必须区段自洽。
 */
class DnsCodecTest {

    private fun query(qtype: Int) = DnsCodec.parseQuery(
        DnsCodec.buildDohQuery("github.com", qtype), 0, DnsCodec.buildDohQuery("github.com", qtype).size
    )

    @Test
    fun `HTTPS 查询被塞 A 记录判为伪造`() {
        val httpsQuery = query(DnsCodec.TYPE_HTTPS)
        val aQuery = query(DnsCodec.TYPE_A)
        // 拿一条 A 应答，把 question 与 ID 换成 HTTPS 查询的样子（模拟在线路上的注入者）
        val forged = DnsCodec.buildResponse(aQuery, listOf(byteArrayOf(20, 205.toByte(), 243.toByte(), 166.toByte())), 60)
        System.arraycopy(httpsQuery.questionBytes, 0, forged, 12, httpsQuery.questionBytes.size)
        forged[0] = (httpsQuery.id shr 8).toByte()
        forged[1] = (httpsQuery.id and 0xFF).toByte()
        assertFalse("HTTPS 查询收到 A 记录应答必须判为伪造", DnsCodec.validateResponse(httpsQuery, forged))
    }

    @Test
    fun `合法 A 应答必须放过`() {
        val aQuery = query(DnsCodec.TYPE_A)
        val good = DnsCodec.buildResponse(aQuery, listOf(byteArrayOf(20, 205.toByte(), 243.toByte(), 166.toByte())), 60)
        assertTrue("真应答不能被当成伪造丢掉", DnsCodec.validateResponse(aQuery, good))
    }

    @Test
    fun `事务 ID 不符必须拒绝`() {
        val aQuery = query(DnsCodec.TYPE_A)
        val good = DnsCodec.buildResponse(aQuery, listOf(byteArrayOf(1, 2, 3, 4)), 60)
        good[0] = (good[0].toInt() xor 0xFF).toByte()
        assertFalse(DnsCodec.validateResponse(aQuery, good))
    }

    @Test
    fun `NODATA 形态：rcode 0 且 ANCOUNT 0`() {
        val q = query(DnsCodec.TYPE_HTTPS)
        val nodata = DnsCodec.buildEmpty(q)
        assertTrue("ANCOUNT 必须为 0", DnsCodec.u16(nodata, 6) == 0)
        assertTrue("rcode 必须为 0", (DnsCodec.u16(nodata, 2) and 0x0F) == 0)
        assertTrue("事务 ID 必须回显", DnsCodec.u16(nodata, 0) == q.id)
    }

    @Test
    fun `SERVFAIL 兜底：rcode 为 2`() {
        val q = query(DnsCodec.TYPE_A)
        val servfail = DnsCodec.buildEmpty(q, 2)
        assertTrue((DnsCodec.u16(servfail, 2) and 0x0F) == 2)
    }
}
