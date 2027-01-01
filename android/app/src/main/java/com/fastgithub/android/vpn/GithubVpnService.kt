package com.fastgithub.android.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
import com.fastgithub.android.R
import com.fastgithub.android.core.AnswerPlan
import com.fastgithub.android.core.AppState
import com.fastgithub.android.core.Domains
import com.fastgithub.android.dns.Accelerator
import com.fastgithub.android.dns.DnsCodec
import com.fastgithub.android.core.WarmScheduler
import com.fastgithub.android.core.HealthStats
import com.fastgithub.android.core.LogLevel
import com.fastgithub.android.core.Profiles
import com.fastgithub.android.core.TrafficMeter
import com.fastgithub.android.net.NetMonitor
import com.fastgithub.android.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.util.Locale

/**
 * 只接管 DNS 的 VpnService。
 *
 * 路由表里只有一条 /32：10.111.111.1。所有应用把 DNS 请求发给它，
 * 其余流量完全不经 tun —— 因此功耗、吞吐、MTU 都不受影响。
 *
 * 为什么不改 TLS：证书校验绑定的是域名，不是 IP。把域名解析到"能完成 TLS 握手的
 * 可用 IP"，浏览器自然就连通了，不需要中间人、不需要装 CA。
 */
class GithubVpnService : VpnService() {

    private lateinit var accelerator: Accelerator
    private lateinit var upstream: UpstreamDns

    private var monitor: NetMonitor? = null
    private var scope: CoroutineScope? = null
    private var tun: ParcelFileDescriptor? = null
    private var dns: TunDnsServer? = null

    override fun onCreate() {
        super.onCreate()
        // 先把累计流量读回来，再往后的一切探测才开始记账
        TrafficMeter.init(this)
        HealthStats.init(this)
        accelerator = Accelerator({ AppState.log(it) }, { msg, level -> AppState.log(msg, level) })
        // 历史可用 IP 队列落盘：重启即秒开、省掉一轮冷启动探测。
        // 这份队列**任何情况下都不清空**（换网、开关加速、刷新都不清），只靠新探测插入淘汰队尾。
        accelerator.setPoolCachePath(java.io.File(filesDir, "pool-cache.json").absolutePath)
        accelerator.setMetaEtagFile(java.io.File(filesDir, "meta-etag.txt"))
        upstream = UpstreamDns(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                teardown()
                return START_NOT_STICKY
            }

            else -> if (tun == null) startTunnel()
        }
        return START_STICKY
    }

    override fun onRevoke() {
        AppState.log("系统撤回了 VPN 授权（可能被其它 VPN 抢占）")
        teardown()
        super.onRevoke()
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 启动

    private fun startTunnel() {
        upstream.refresh()

        createChannel()
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(MTU)
            .addAddress(TUN_ADDR, 32)
            .addDnsServer(DNS_ADDR)
            .addRoute(DNS_ADDR, 32)

        // 关键：把自己排除在 VPN 之外。否则本应用的 DoH 请求会打回自己的 tun，
        // 形成"解析 DoH 端点 → 需要先解析 DoH 端点"的死循环。
        try {
            builder.addDisallowedApplication(packageName)
        } catch (e: Exception) {
            AppState.log("排除自身失败：${e.message}")
        }

        val pfd = try {
            builder.establish()
        } catch (e: Exception) {
            AppState.log("establish 异常：${e.message}")
            null
        }
        if (pfd == null) {
            AppState.log("establish() 返回 null：授权被拒或已被其它 VPN 占用")
            teardown()
            return
        }

        tun = pfd
        dns = TunDnsServer(
            pfd = pfd,
            dnsAddr = InetAddress.getByName(DNS_ADDR),
            handler = ::handleDnsQuery,
            log = { AppState.log(it) },
        ).also { it.start() }

        // 让选路在 DoH 无结果时能用底层网络真实的系统解析器兜底。
        accelerator.systemResolver = { h -> upstream.queryA(h) }
        accelerator.publicResolver = { h -> upstream.queryPublicA(h) }
        accelerator.systemResolver6 = { h -> upstream.queryAAAA(h) }
        accelerator.publicResolver6 = { h -> upstream.queryPublicAAAA(h) }

        AppState.accelerator = accelerator
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { s ->
            s.launch {
                accelerator.syncMeta(force = true)
                var nextWarmAt = 0L
                var lastPaceKey = ""
                var lockNoticeShown = false
                var firstRound = true
                while (isActive) {
                    val now = System.currentTimeMillis()
                    // 已锁定：网络没变就一律不探、不补刷、不换 IP。
                    // 这是"锁定后只能靠手动刷新改解析"的执行点——预热循环在这里直接跳过，
                    // 而不是靠 TTL 之类的间接机制（那正是旧逻辑把可用 IP 换走的原因）。
                    if (accelerator.isLocked()) {
                        accelerator.consumeWarmRequest()
                        if (!lockNoticeShown) {
                            lockNoticeShown = true
                            AppState.log(
                                "已锁定：网络不变不再探测/切换（换网或点「刷新 IP 池」才重新选路）",
                                LogLevel.DIM,
                            )
                        }
                        firstRound = false
                        delay(1000L)
                        continue
                    }
                    lockNoticeShown = false
                    val idle = accelerator.idleMs(now)
                    val throttled = accelerator.isThrottled()
                    // 只在"档位/节奏/限流状态"真的变了时打一条：抖动每次都不一样，不能拿它当键
                    val paceKey = if (throttled) "throttled" else "normal"
                    val interval = WarmScheduler.intervalMs(idle, throttled)
                    if (paceKey != lastPaceKey) {
                        lastPaceKey = paceKey
                        AppState.log(if (idle < WarmScheduler.ACTIVE_WINDOW_MS)
                            "预热节奏：${WarmScheduler.describe(interval)}一轮（检测到 GitHub 请求，mode=${com.fastgithub.android.core.Profiles.modeKey}）"
                        else if (throttled)
                            "预热节奏：${WarmScheduler.describe(interval)}一轮（被限流，压力降到最低，mode=${com.fastgithub.android.core.Profiles.modeKey}）"
                        else
                            "空闲 ${idle / 60_000} 分钟，预热间隔放宽到 ${WarmScheduler.describe(interval)}（mode=${com.fastgithub.android.core.Profiles.modeKey}）")
                    }
                    // 过期补刷优先：只刷刚过期的那几个域名，比跑一整套预热省得多。
                    val stale = accelerator.consumeStaleHosts()
                    if (stale.isNotEmpty()) {
                        runCatching { accelerator.refreshHosts(stale) }
                            .onFailure { AppState.log("补刷异常：${it.message}") }
                    }
                    val due = accelerator.consumeWarmRequest() || now >= nextWarmAt
                    if (due) {
                        runCatching { accelerator.refreshWarm(if (firstRound) "启动" else "预热") }
                            .onFailure { AppState.log("预热异常：${it.message}") }
                        firstRound = false
                        nextWarmAt = System.currentTimeMillis() + interval
                    }
                    // 1 秒粒度检查：空闲退避时几乎空转（一次时钟比较），
                    // 但任何真实请求都能在 1 秒内把预热叫醒。
                    delay(1000L)
                }
            }
        }

        // 换网（WiFi ↔ 蜂窝、换热点）后所有测速结论都作废：最优 IP 依附于当前出口。
        // 这里**无论有没有人正在用都主动探一轮**——换网后主域名还能不能打开，是用户当场就要的答案；
        // 探测出可用 IP 后主域名即锁定，之后不再周期探测（只有下一次换网或手动刷新才重新选路）。
        monitor = NetMonitor(this) {
            AppState.log("网络变更：作废旧选路，主动探测各域名（含主域名 ${Domains.MAIN_HOST}）")
            upstream.refresh()
            scope?.launch {
                runCatching { accelerator.refreshFromScratch("网络切换") }
                    .onFailure { AppState.log("换网后探测失败：${it.message}") }
            }
        }.also { it.start() }

        AppState.setRunning(true)
        AppState.log("加速：开 mode=${Profiles.modeKey} dns=$DNS_ADDR:53 upstream=${upstream.current().joinToString(",").ifEmpty { "未探测到" }}")
    }

    // ------------------------------------------------------------------ 停止

    private fun teardown() {
        scope?.cancel()
        scope = null
        monitor?.stop()
        monitor = null
        dns?.stop()
        dns = null
        runCatching { tun?.close() }
        tun = null
        // 关加速前把历史可用 IP 队列写下去：下次开加速（或进程被杀后重启）还能接着用，
        // 队列本身不在这里被清空。
        if (::accelerator.isInitialized) runCatching { accelerator.persistPool() }
        AppState.accelerator = null
        if (AppState.running.value) AppState.log("加速：关 mode=${com.fastgithub.android.core.Profiles.modeKey}")
        AppState.setRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // -------------------------------------------------------------- DNS 处理

    /**
     * 在 dns-worker 线程执行。返回 null 表示"丢弃"（客户端自己会重试）。
     */
    private fun handleDnsQuery(query: ByteArray, clientIp: String): ByteArray? {
        val q = try {
            DnsCodec.parseQuery(query, 0, query.size)
        } catch (e: Exception) {
            return null
        }
        val host = q.name.trimEnd('.').lowercase(Locale.ROOT)
        val family = Domains.familyOf(host)

        // 非加速域名，或加速域名但问的不是 A/AAAA（如 TXT、HTTPS RR）：原样透传。
        val isA = q.qtype == DnsCodec.TYPE_A
        val isAAAA = q.qtype == DnsCodec.TYPE_AAAA
        val isAlpnMeta = q.qtype == DnsCodec.TYPE_HTTPS || q.qtype == DnsCodec.TYPE_SVCB

        // 加速域名的 SVCB/HTTPS 记录：本地回 NODATA，绝不转发。
        // 两条记录里装的是 ALPN、ipv4hint、ECH——三样都和我们"DNS 层选 IP、不碰 TLS"的前提冲突：
        //   * 明文 53 上被注入的应答常常是"一条 A 记录塞进 HTTPS 查询"，Chrome 按 SVCB 解析后
        //     ALPN 变成垃圾，整条解析以 ERR_DNS_NO_MATCHING_SUPPORTED_ALPN 失败（A 可用也打不开）；
        //   * 就算拿到真记录，ipv4hint 会把客户端拽回真实（可能被封的）地址，ECH 在链路上也过不去。
        // 回 NODATA 等于告诉客户端"这个域名没有 HTTPS 记录"，它会老老实实用我们给的 A/AAAA。
        if (family != null && isAlpnMeta) {
            noteAlpnSuppressed(host)
            return DnsCodec.buildEmpty(q)
        }
        if (family == null || (!isA && !isAAAA)) {
            // 校验过的转发；上游全挂 / 只收到伪造包时回 SERVFAIL，让客户端立刻换路而不是干等。
            return upstream.forward(query) ?: DnsCodec.buildEmpty(q, rcode = SERVFAIL)
        }
        // 上层真的在问 GitHub：这就是预热该不该跑的判据
        accelerator.noteDemand()

        // Happy Eyeballs（RFC 8305）的服务端一侧：客户端拿到 A 与 AAAA 会自己并行竞速，
        // 我们只保证每条 AAAA 都是实测坐实过的（最多 2 条）；拿不到就回 NODATA，客户端自然退回 IPv4。
        if (isAAAA) {
            // 条数由 AnswerPlan 的 v6 口径决定（默认 2 条、覆盖不足 2 个 /64 时放宽到 3），
            // 这里只兜一个硬上限，和 v4 分支对称。
            val v6 = runBlocking {
                accelerator.resolveAAAAWithin(host, accelerator.budgetFor(DNS_BUDGET_MS), clientIp)
            }
            val bytes6 = v6.take(AnswerPlan.V6_HARD_MAX).mapNotNull { DnsCodec.ipToBytes(it, DnsCodec.TYPE_AAAA) }
            return DnsCodec.buildResponse(q, bytes6, ttl = TTL_SEC)
        }

        val ips = runBlocking { accelerator.resolveWithin(host, accelerator.budgetFor(DNS_BUDGET_MS), clientIp) }
        if (ips.isEmpty()) {
            AppState.log("$host 暂无可用 IP，回退上游")
            return upstream.forward(query) ?: DnsCodec.buildEmpty(q, rcode = SERVFAIL)
        }

        val bytes = ips.take(MAX_ANSWERS).mapNotNull { DnsCodec.ipToBytes(it) }
        if (bytes.isEmpty()) return upstream.forward(query) ?: DnsCodec.buildEmpty(q, rcode = SERVFAIL)
        return DnsCodec.buildResponse(q, bytes, ttl = TTL_SEC)
    }

    /** 同一个会话只打一条：抑制是常态，不必每次查询刷一行日志。 */
    private val alpnSuppressed = java.util.concurrent.atomic.AtomicLong(0)

    private fun noteAlpnSuppressed(host: String) {
        val n = alpnSuppressed.incrementAndGet()
        if (n == 1L) {
            AppState.log("SVCB/HTTPS 记录本地抑制（NODATA）$host；避免伪造 ALPN 触发 ERR_DNS_NO_MATCHING_SUPPORTED_ALPN")
        }
    }

    // ------------------------------------------------------------ 通知与渠道

    /** 通知渠道只有 API 26+ 才有；24/25 直接沿用旧式通知。 */
    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CH_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CH_ID,
                getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) }
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CH_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    companion object {
        const val DNS_ADDR = "10.111.111.1"

        /** DNS rcode：上游全部失败时回这个，客户端会立刻失败并尝试其他解析器。 */
        const val SERVFAIL = 2
        const val TUN_ADDR = "10.111.111.2"

        private const val ACTION_START = "com.fastgithub.android.START"
        private const val ACTION_STOP = "com.fastgithub.android.STOP"
        private const val CH_ID = "fg"
        private const val NOTIF_ID = 1001

        private const val MTU = 1500
        private const val TTL_SEC = 60
        /**
         * 一次应答给几条 A 记录：6 条，全部按 /24 分组轮转错开（1.0.19）。
         * 客户端（浏览器）对同族多条地址可以自行重试，多给 2 条备胎是零流量的成功率。
         */
        /** 条数由 AnswerPlan.slice 决定（默认 6、凑 /24 最多 8），这里只是最终护栏。 */
        private const val MAX_ANSWERS = AnswerPlan.HARD_MAX
        /** AAAA 只回 2 条：HE 先用排头那条，第二条留一次重试。 */
        private const val DNS_BUDGET_MS = 900L

        fun start(ctx: Context) {
            val i = Intent(ctx, GithubVpnService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, GithubVpnService::class.java).setAction(ACTION_STOP)
            ctx.startService(i)
        }
    }
}
