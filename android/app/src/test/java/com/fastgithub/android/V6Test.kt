package com.fastgithub.android

import com.fastgithub.android.dns.DnsCodec
import com.fastgithub.android.dns.isGlobalV6
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** IPv6 / Happy Eyeballs 服务端一侧（1.0.20）的纯函数契约。 */
class V6Test {

    @Test
    fun aaaaResponseCarries16ByteRdata() {
        val qb = DnsCodec.buildDohQuery("github.com", DnsCodec.TYPE_AAAA)
        val q2 = DnsCodec.parseQuery(qb, 0, qb.size)
        val b16 = DnsCodec.ipToBytes("2606:4700:4700::1111", DnsCodec.TYPE_AAAA)
        assertNotNull(b16)
        assertEquals(16, b16!!.size)
        val resp = DnsCodec.buildResponse(q2, listOf(b16), ttl = 60)
        assertEquals(1, DnsCodec.u16(resp, 6)) // ANCOUNT
        assertEquals(28, DnsCodec.u16(resp, 12 + q2.questionBytes.size + 2)) // TYPE=AAAA
        assertEquals(16, DnsCodec.u16(resp, 12 + q2.questionBytes.size + 10)) // RDLENGTH
        val parsed = DnsCodec.parseAnswers(resp, DnsCodec.TYPE_AAAA)
        assertEquals(1, parsed.size)
        assertTrue(parsed[0].contains(':'))
    }

    @Test
    fun aResponseRejectsV6AndAaaaRejectsV4() {
        val qab = DnsCodec.buildDohQuery("github.com", DnsCodec.TYPE_A)
        val qa = DnsCodec.parseQuery(qab, 0, qab.size)
        val b16 = DnsCodec.ipToBytes("2606:4700:4700::1111", DnsCodec.TYPE_AAAA)!!
        assertEquals(0, DnsCodec.u16(DnsCodec.buildResponse(qa, listOf(b16), 60), 6))

        val q6b = DnsCodec.buildDohQuery("github.com", DnsCodec.TYPE_AAAA)
        val q6 = DnsCodec.parseQuery(q6b, 0, q6b.size)
        val b4 = DnsCodec.ipToBytes("140.82.112.3")!!
        assertEquals(0, DnsCodec.u16(DnsCodec.buildResponse(q6, listOf(b4), 60), 6))
        assertNull(DnsCodec.ipToBytes("140.82.112.3", DnsCodec.TYPE_AAAA))
        assertNull(DnsCodec.ipToBytes("2606:4700:4700::1111", DnsCodec.TYPE_A))
    }

    @Test
    fun globalV6FilterRejectsNonRoutable() {
        assertTrue(isGlobalV6("2606:4700:4700::1111"))
        assertTrue(isGlobalV6("2a03:2880:f10c:83:face:b00c:0:25de"))
        assertFalse(isGlobalV6("140.82.112.3"))
        assertFalse(isGlobalV6("::1"))
        assertFalse(isGlobalV6("fe80::1"))
        assertFalse(isGlobalV6("fc00::1"))
        assertFalse(isGlobalV6("fd12:3456::1"))
        assertFalse(isGlobalV6("ff02::1"))
    }
}
