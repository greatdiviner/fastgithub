package com.fastgithub.android.probe

import com.fastgithub.android.core.Family
import com.fastgithub.android.core.TrafficMeter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 同步 https://api.github.com/meta 的官方网段，抽样后注入候选池。
 *
 * 只取 IPv4（含 ':' 的条目直接跳过），只注入主站/API/Pages 三类可信族；
 * 失败保留旧数据（不清理池子），避免网络抖动导致池子被清空。
 */
class GithubMeta {

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var lastSyncAt = 0L

    /** 最近一次 200 响应带的 ETag；条件请求带上它，网段没变时服务端回 304（零正文）。 */
    @Volatile
    private var etag: String? = null

    /** ETag 落盘文件（由 VPN 服务注入 filesDir/meta-etag.txt）；为空时只在内存里记。 */
    @Volatile
    var etagFile: File? = null

    /** 内部节流：真实同步间隔 ≥ 6 小时。 */
    suspend fun sync(pool: IpPool, force: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSyncAt < SYNC_INTERVAL_MS) return@withContext false
        if (etag == null) etag = runCatching { etagFile?.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

        runCatching {
            val b = Request.Builder()
                .url("https://api.github.com/meta")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "FastGithubAndroid")
            etag?.let { b.header("If-None-Match", it) }
            client.newCall(b.build()).execute().use { resp ->
                if (resp.code == 304) {
                    // 网段没变：没有正文，只记一次请求头开销，也算同步过了
                    TrafficMeter.add((META_REQ_OVERHEAD + 200).toLong())
                    lastSyncAt = System.currentTimeMillis()
                    return@use true
                }
                if (!resp.isSuccessful) return@use false
                val text = resp.body?.string() ?: return@use false
                // /meta 的响应体就是几 KB 的网段表，同步一次记一次（非移动数据期间会被丢弃）
                TrafficMeter.add((META_REQ_OVERHEAD + text.length).toLong())
                val obj = JSONObject(text)

                inject(obj.optJSONArray("web"), Family.WEB, pool)
                inject(obj.optJSONArray("api"), Family.API, pool)
                inject(obj.optJSONArray("pages"), Family.PAGES, pool)

                resp.header("ETag")?.let { tag ->
                    etag = tag
                    runCatching { etagFile?.writeText(tag) }
                }
                lastSyncAt = System.currentTimeMillis()
                true
            }
        }.getOrElse { false }
    }

    private fun inject(array: JSONArray?, family: Family, pool: IpPool) {
        if (array == null) return
        val ips = ArrayList<String>()
        for (i in 0 until array.length()) {
            val cidr = array.optString(i, "")
            if (cidr.isEmpty() || cidr.contains(':')) continue   // 跳过 IPv6
            ips += sampleCidr(cidr, PER_CIDR)
            if (ips.size >= MAX_INJECT) break
        }
        pool.add(family, ips)
    }

    /**
     * 在网段内按固定偏移取样（不是首尾），尽量命中真实边缘：
     * GitHub 的可用地址多集中在段内靠前的位置（如 x.x.x.3）。
     */
    private fun sampleCidr(cidr: String, count: Int): List<String> {
        val slash = cidr.lastIndexOf('/')
        if (slash <= 0) return emptyList()
        val ipPart = cidr.substring(0, slash)
        val prefix = cidr.substring(slash + 1).toIntOrNull() ?: return emptyList()
        if (prefix !in 8..32) return emptyList()

        val base = ipToLong(ipPart) ?: return emptyList()
        val hostBits = 32 - prefix
        val hostCount = 1L shl hostBits
        if (hostCount <= 2) return listOf(longToIp(base + 1))

        val offsets = mutableListOf<Long>()
        offsets += 3
        offsets += hostCount / 4
        offsets += hostCount / 2
        offsets += (hostCount * 3) / 4
        offsets += hostCount - 2

        val out = ArrayList<String>(count)
        for (o in offsets) {
            if (out.size >= count) break
            if (o in 1 until hostCount) out += longToIp(base + o)
        }
        return out
    }

    private fun ipToLong(ip: String): Long? {
        val p = ip.split('.')
        if (p.size != 4) return null
        var v = 0L
        for (s in p) {
            val b = s.toIntOrNull() ?: return null
            if (b !in 0..255) return null
            v = (v shl 8) or b.toLong()
        }
        return v
    }

    private fun longToIp(v: Long): String {
        val x = v and 0xFFFFFFFFL
        return "${(x shr 24) and 0xFF}.${(x shr 16) and 0xFF}.${(x shr 8) and 0xFF}.${x and 0xFF}"
    }

    companion object {
        /** /meta 的请求行与头部（Accept/UA/Host）估算值。 */
        private const val META_REQ_OVERHEAD = 260
        private const val SYNC_INTERVAL_MS = 6L * 60 * 60 * 1000
        private const val PER_CIDR = 5
        private const val MAX_INJECT = 24
    }
}