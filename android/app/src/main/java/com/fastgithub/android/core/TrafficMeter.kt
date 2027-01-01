package com.fastgithub.android.core

import android.content.Context
import java.util.Locale

/**
 * 探测流量计量：把探测真正收发的字节按"当时走的哪条网络"分两桶记。
 *
 * 为什么分桶：用户真正想知道的是两件事——"又偷吃了我多少手机流量"，以及"加起来一共花了多少"。
 * 只统计移动数据会丢掉后一问，只统计总量又答不出前一问，所以按移动数据 / WiFi 分别记、再给合计。
 *
 * 计什么：TLS 握手（实测约 2KB/次）、TLS 上的 HTTP 请求与响应（状态行 / 响应头 / 前 1KB 指纹或 32KB 测速体）、
 * DoH 查询与应答、/meta 同步的响应体。
 * 不计什么：DNS 应答给系统客户端、非 GitHub 域名的上游转发（那是用户自己的上网流量，不是探测开销）。
 * 1.0.21 起把过去漏计的 TLS 握手补上了（原来少算约 20%，用户会误以为"探测变便宜了"）；
 * 现在只剩 TCP/IP 头没算，链路真实值比这里大 2–3%。
 */
object TrafficMeter {

    /** 探测流量归属的网络。判不出来的一律算 [WIFI]（宁可少算移动数据，也不虚报）。 */
    enum class Kind { MOBILE, WIFI }

    private const val PREF = "fastgithub_traffic"
    private const val KEY_MOBILE = "mobile_bytes"
    private const val KEY_WIFI = "wifi_bytes"
    private const val KEY_SINCE = "since_ms"

    /** 落盘节流：累计每涨这么多字节、或每这么久，才写一次盘，避免高频 IO。 */
    private const val SAVE_BYTES = 256L * 1024
    private const val SAVE_INTERVAL_MS = 30_000L

    private val lock = Any()

    private var mobile = 0L
    private var wifi = 0L
    private var since = 0L
    private var lastSaved = 0L
    private var lastSaveAt = 0L
    private var app: Context? = null

    @Volatile
    private var kind = Kind.WIFI

    @Volatile
    private var networkLabel = "未知"

    /** 进程启动时调一次：把上次的累计值读回来，服务被杀掉重启也能接着算。 */
    fun init(ctx: Context) {
        synchronized(lock) {
            if (app != null) return
            app = ctx.applicationContext
            val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            mobile = sp.getLong(KEY_MOBILE, 0L).coerceAtLeast(0L)
            wifi = sp.getLong(KEY_WIFI, 0L).coerceAtLeast(0L)
            since = if (mobile + wifi > 0) sp.getLong(KEY_SINCE, 0L) else 0L
            lastSaved = mobile + wifi
            lastSaveAt = System.currentTimeMillis()
        }
    }

    /** 由网络监听在每次网络变化时刷新：接下来的探测该记进哪个桶。 */
    fun setNetwork(kind: Kind, label: String) {
        this.kind = kind
        networkLabel = label
    }

    fun kind(): Kind = kind

    fun networkName(): String = networkLabel

    /** 记一笔探测流量，记进"当前网络"对应的桶。 */
    fun add(bytes: Long) {
        if (bytes <= 0L) return
        val save = synchronized(lock) {
            if (kind == Kind.MOBILE) mobile += bytes else wifi += bytes
            if (since == 0L) since = System.currentTimeMillis()
            maybeSaveLocked()
        }
        if (save) persist()
    }

    fun mobileBytes(): Long = synchronized(lock) { mobile }

    fun wifiBytes(): Long = synchronized(lock) { wifi }

    fun totalBytes(): Long = synchronized(lock) { mobile + wifi }

    /** 首次计入的时刻（毫秒），0 表示还没开始计过。 */
    fun sinceMillis(): Long = synchronized(lock) { since }

    fun reset() {
        synchronized(lock) {
            mobile = 0L
            wifi = 0L
            since = 0L
            lastSaved = 0L
            lastSaveAt = System.currentTimeMillis()
        }
        persist()
    }

    private fun maybeSaveLocked(): Boolean {
        val now = System.currentTimeMillis()
        val total = mobile + wifi
        val enoughBytes = total - lastSaved >= SAVE_BYTES
        val enoughTime = now - lastSaveAt >= SAVE_INTERVAL_MS
        if (!enoughBytes && !enoughTime) return false
        lastSaved = total
        lastSaveAt = now
        return true
    }

    private fun persist() {
        val ctx = app ?: return
        val m: Long
        val w: Long
        val startedAt: Long
        synchronized(lock) {
            m = mobile
            w = wifi
            startedAt = since
            lastSaved = mobile + wifi
            lastSaveAt = System.currentTimeMillis()
        }
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putLong(KEY_MOBILE, m)
                .putLong(KEY_WIFI, w)
                .putLong(KEY_SINCE, startedAt)
                .apply()
        }
    }

    /** 给人看的大小：B / KB / MB / GB，保留一位小数。 */
    fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    /** 统计已持续多久：不足 1 小时按分钟，超过按小时。 */
    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return "0 分钟"
        val minutes = ms / 60_000L
        return when {
            minutes < 1L -> "不足 1 分钟"
            minutes < 60L -> "$minutes 分钟"
            else -> "${minutes / 60} 小时 ${minutes % 60} 分"
        }
    }
}
