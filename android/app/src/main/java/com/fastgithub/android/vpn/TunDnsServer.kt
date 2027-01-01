package com.fastgithub.android.vpn

import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 在 TUN 设备上实现的极简 UDP DNS 服务器。
 *
 * 只处理"目标是 10.111.111.1:53 的 IPv4/UDP"这一类报文：
 *  - 请求解析交给 [handler]（在 4 线程池上执行，避免慢探测阻塞后续查询）
 *  - 回包自行构造 IP/UDP 头并重算校验和
 *
 * 不做 TCP DNS：本工程的应答恒定在几百字节以内（最多 8 条 A 记录 ≈ 128 字节 + 报文头），
 * 远小于 512，客户端不会因 TC 位退到 TCP。若将来要放大到十几条以上，必须补 TCP 承载。
 */
class TunDnsServer(
    private val pfd: ParcelFileDescriptor,
    private val dnsAddr: InetAddress,
    private val handler: (ByteArray, String) -> ByteArray?,
    private val log: (String) -> Unit,
) {

    private val dnsBytes: ByteArray = dnsAddr.address
    private val workers: ExecutorService = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "dns-worker").apply { isDaemon = true }
    }
    private val writeLock = Any()

    @Volatile
    private var running = true

    private val reader = Thread({ readLoop() }, "tun-reader").apply { isDaemon = true }

    fun start() {
        reader.start()
    }

    fun stop() {
        running = false
        try {
            pfd.close()
        } catch (_: Exception) {
        }
        workers.shutdownNow()
    }

    private fun readLoop() {
        val input = FileInputStream(pfd.fileDescriptor)
        val output = FileOutputStream(pfd.fileDescriptor)
        val buf = ByteArray(65535)
        while (running) {
            val n = try {
                input.read(buf)
            } catch (e: Exception) {
                if (running) log("tun 读取失败：${e.message}")
                break
            }
            if (n <= 0) continue
            val pkt = buf.copyOf(n)
            workers.execute {
                val resp = handlePacket(pkt) ?: return@execute
                synchronized(writeLock) {
                    try {
                        output.write(resp)
                    } catch (e: Exception) {
                        if (running) log("tun 写入失败：${e.message}")
                    }
                }
            }
        }
    }

    private fun handlePacket(p: ByteArray): ByteArray? {
        val n = p.size
        if (n < 28) return null
        if ((p[0].toInt() and 0xF0) != 0x40) return null          // 只要 IPv4
        val ihl = (p[0].toInt() and 0x0F) * 4
        if (ihl < 20 || n < ihl + 8) return null
        if ((p[9].toInt() and 0xFF) != 17) return null            // 只要 UDP
        val totalLen = Ip4.u16(p, 2)
        if (totalLen > n || totalLen < ihl + 8) return null

        for (i in 0 until 4) {
            if (p[16 + i] != dnsBytes[i]) return null             // 目标必须是我们自己
        }

        // 源 IP 决定「这是哪个客户端在问」：同一客户端短时间重问同一域名 = 上一次大概没连上。
        val srcIp = buildString(15) {
            for (i in 12..15) {
                if (isNotEmpty()) append('.')
                append(p[i].toInt() and 0xFF)
            }
        }

        val udpOff = ihl
        val srcPort = Ip4.u16(p, udpOff)
        val dstPort = Ip4.u16(p, udpOff + 2)
        if (dstPort != 53) return null
        val udpLen = Ip4.u16(p, udpOff + 4)
        if (udpLen < 8 || udpOff + udpLen > totalLen) return null

        val queryLen = udpLen - 8
        val query = p.copyOfRange(udpOff + 8, udpOff + 8 + queryLen)
        val answer = try {
            handler(query, srcIp)
        } catch (e: Exception) {
            log("DNS 处理异常：${e.message}")
            null
        } ?: return null

        return buildResponse(p, srcPort, answer)
    }

    private fun buildResponse(req: ByteArray, dstPort: Int, payload: ByteArray): ByteArray {
        val udpLen = 8 + payload.size
        val total = 20 + udpLen
        val out = ByteArray(total)

        // IPv4 头
        out[0] = 0x45
        Ip4.w16(out, 2, total)
        Ip4.w16(out, 4, 0)          // ID
        Ip4.w16(out, 6, 0x4000)     // DF
        out[8] = 64                 // TTL
        out[9] = 17                 // UDP
        dnsBytes.copyInto(out, 12)              // src = 我们的 DNS 地址
        req.copyInto(out, 16, 12, 16)           // dst = 原请求源地址
        Ip4.w16(out, 10, Ip4.checksum(out, 0, 20))

        // UDP 头（校验和先置 0）
        Ip4.w16(out, 20, 53)
        Ip4.w16(out, 22, dstPort)
        Ip4.w16(out, 24, udpLen)
        Ip4.w16(out, 26, 0)
        payload.copyInto(out, 28)

        // 伪首部：src(4) dst(4) zero(1) proto(1) udpLen(2)
        val seg = ByteArray(12 + udpLen)
        dnsBytes.copyInto(seg, 0)
        out.copyInto(seg, 4, 16, 20)
        seg[8] = 0
        seg[9] = 17
        Ip4.w16(seg, 10, udpLen)
        out.copyInto(seg, 12, 20, 20 + udpLen)

        var ck = Ip4.checksum(seg, 0, seg.size)
        if (ck == 0) ck = 0xFFFF    // UDP 校验和为 0 表示"未计算"，需替换
        Ip4.w16(out, 26, ck)
        return out
    }
}
