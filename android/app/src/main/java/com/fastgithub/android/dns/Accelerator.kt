package com.fastgithub.android.dns

import com.fastgithub.android.core.AnswerBatch
import com.fastgithub.android.core.AnswerPlan
import com.fastgithub.android.core.Domains
import com.fastgithub.android.core.Family
import com.fastgithub.android.core.HealthStats
import com.fastgithub.android.core.IpQueue
import com.fastgithub.android.core.LogLevel
import com.fastgithub.android.core.Profiles
import com.fastgithub.android.core.WarmScheduler
import com.fastgithub.android.probe.GithubMeta
import com.fastgithub.android.probe.IpPool
import com.fastgithub.android.probe.Prober
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong

/**
 * 加速决策中枢：候选收集 → 并发探测 → 按族排名 → 缓存。
 *
 * 缓存策略：命中即返回；未命中时先做一次完整探测。TTL 内不重复探测。
 *
 * 1.0.27 起的行为（这是用户最关心的那一条，也是"开着加速反而打不开"的根因修复）：
 * **主域名一旦测出可用 IP 就锁定**。锁定期间不周期探测、不轮换复验、不补刷，
 * DNS 一直回同一批 IP（连 TTL 都不再看）。解锁只有两个入口：换网（被动）、手动刷新（主动）。
 * 旧逻辑每轮到点就复验并可能换首选，实测会把本来可用的 IP 换走、换到一条"握手能过、
 * 下载半死"的地址——用户看到的就是网络明明是好的却打不开 GitHub。
 */
class Accelerator(
    private val log: (String) -> Unit,
    private val logColored: (String, LogLevel) -> Unit = { msg, _ -> log(msg) },
) {

    private val doh = DohClient()
    private val prober = Prober()
    private val meta = GithubMeta()
    val pool = IpPool()

    private val cache = ConcurrentHashMap<String, Entry>()

    /**
     * 每个域名的历史可用 IP（队头最新、访问不改序、每域名最多 [IPS_PER_HOST_MAX] 条）。
     *
     * 它不会被任何"换网 / 手动刷新 / 探测失败"清空：淘汰只由插入驱动（见 [IpQueue]）。
     */
    private val ipQueue = IpQueue(IPS_PER_HOST_MAX)
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val blacklist = ConcurrentHashMap<String, Long>()

    // ---- 锁定（1.0.27）----
    /** 主域名已锁定：网络没变就不再探测、不再切换，DNS 一直回同一批 IP。 */
    @Volatile
    private var locked: Boolean = false

    @Volatile
    private var lockedAt: Long = 0L

    @Volatile
    private var lockedIps: List<String> = emptyList()

    private val lockGuard = Any()

    /** 全量刷新串行化：换网、手动刷新、预热循环可能同时触发，并发跑两轮就是两倍流量。 */
    private val refreshLock = Mutex()

    /**
     * 每「客户端 + 域名」的应答批次状态（1.0.31）。
     *
     * 只接管 DNS 意味着我们看不到 TCP 握手成不成功——唯一的失败信号是「同一个客户端在很短时间内
     * 又来问同一个域名」（用户刷新网页、客户端重试）。第一次重复仍给同一批（防多进程/多标签页的误报），
     * 第二次重复起把指针挪到队列的下一段，给上次没给过的地址。
     * 换对了客户端就不再问，指针停住；换错了它继续问、指针继续往后走——信号是闭环自纠正的。
     */
    private val batches = AnswerBatch()

    /**
     * 负缓存：这个域名刚刚探测过、确实一个能用的都没有。10 秒内不再重探。
     * 没有它的话，探测全灭的域名（比如内容指纹一条都不中的）会被上层每问一次就重探 24 个候选，
     * 一秒能烧掉几百 KB，而结果一样是"回退上游"。
     */
    private val negatives = ConcurrentHashMap<String, Long>()

    /** 缓存刚过期、等后台补刷一轮的域名（stale-while-revalidate）。 */
    private val staleHosts = ConcurrentHashMap.newKeySet<String>()
    private val sem = Semaphore(PROBE_PARALLEL)

    /** 已坐实结论的轮换复验账本（host → 按上轮排名排好的结果）。 */
    private val confirmed = ConcurrentHashMap<String, List<Prober.Result>>()

    /** 每个域名跑了几轮（给"健康时隔轮探索"用，奇偶轮交替）。 */
    private val roundSeq = ConcurrentHashMap<String, Int>()

    /** 成功探测的握手时延 EWMA（毫秒），给自适应 DNS 预算用。 */
    @Volatile
    private var latEwmaMs: Double = 0.0

    /**
     * 探测压力闸（1.0.25）：对端在对我们说"太频繁了"（429/403/503/风控页）时的全局退避。
     *
     * 为什么需要：同一个出口 IP 上，一轮探测会对同一族连打十几个 TLS 握手；
     * 在共享出口（公司/校园/大 NAT 的 WiFi）上很容易撞到 GitHub 的匿名配额，
     * 一撞就是整族 403。旧逻辑把 403 当"IP 坏了"拉黑 15 分钟、还会升级成整池补探，
     * 于是越探越封，最后只剩被污染的上游答案——表现就是"WiFi 打不开、手机流量正常"。
     */
    @Volatile
    private var throttleUntil: Long = 0L

    @Volatile
    private var throttleHits: Int = 0

    /** 这次退避窗口已经打过日志了没（避免每轮刷屏）。 */
    @Volatile
    private var throttleLoggedFor: Long = 0L

    /**
     * IP → (kbps, at)：实测吞吐是**这个 IP + 这条出口链路**的属性，不是域名属性。
     * github.com / api.github.com / codeload 常常落在同一批边缘 IP 上，
     * 每个域名各下一遍 32KB 完全重复。这里跨域名复用，直接省掉一半以上的测速流量。
     */
    private val rateMemo = ConcurrentHashMap<String, LongArray>()

    /** 可用池落盘路径（由 VPN 服务注入 filesDir/pool-cache.json）。 */
    @Volatile
    private var poolCachePath: String? = null

    private val poolCacheLock = Any()

    /**
     * 最近一次"上层真的来问 GitHub 域名"的时刻。预热节奏只看它：
     * 活跃（3 分钟内有人问）按 60 秒一轮；空闲则逐级退避到 5 分钟 / 30 分钟 / 2 小时。
     * 空闲期间来了新请求，会把 [warmRequested] 置位，预热循环立刻补一轮。
     */
    @Volatile
    private var lastDemandAt: Long = System.currentTimeMillis()

    @Volatile
    private var warmRequested: Boolean = true

    /** 上层来查加速域名时调用（每次 DNS 查询，不是预热自己）。 */
    fun noteDemand(now: Long = System.currentTimeMillis()) {
        val prev = lastDemandAt
        lastDemandAt = now
        // 从空闲状态被唤醒：说明用户又开始用了，立刻补一轮，别等退避间隔到点
        if (now - prev >= WarmScheduler.ACTIVE_WINDOW_MS) warmRequested = true
    }

    fun idleMs(now: Long = System.currentTimeMillis()): Long = now - lastDemandAt

    /** 是否正处在"被限流"的退避窗口里（预热节奏与探测计划都据此降压力）。 */
    fun isThrottled(now: Long = System.currentTimeMillis()): Boolean = now < throttleUntil

    /** 取出并清除"需要立刻预热"的标志。 */
    fun consumeWarmRequest(): Boolean {
        if (!warmRequested) return false
        warmRequested = false
        return true
    }

    // ------------------------------------------------------------------ 锁定

    /** 当前是否"已锁定、不再探测/切换"。预热循环据此决定跳不跳周期探测。 */
    fun isLocked(): Boolean = locked

    /** 锁定的时刻与钉住的 IP（日志与界面展示用）。 */
    fun lockSnapshot(): Pair<Long, List<String>> = lockedAt to lockedIps

    fun say(msg: String, level: LogLevel = LogLevel.NONE) {
        if (level == LogLevel.NONE) log(msg) else logColored(msg, level)
    }

    /**
     * 主域名拿到可用答案后调用：钉住这一轮结论，并打一条绿字。
     *
     * 只在"从未锁定 → 已锁定"这一刻打日志；之后每次查询都打就成了刷屏。
     */
    private fun noteMainChosen(ips: List<String>, trusted: Boolean) {
        if (!trusted || ips.isEmpty()) return
        val first = synchronized(lockGuard) {
            val already = locked
            locked = true
            lockedAt = System.currentTimeMillis()
            lockedIps = ips
            !already
        }
        if (!first) return
        say(
            "已锁定主域名 ${Domains.MAIN_HOST} → ${ips.take(3).joinToString("/")}" +
                "：网络不变不再探测/切换（换网或手动刷新才重新选路）",
            LogLevel.GREEN,
        )
    }

    /**
     * 解锁并说明原因。清缓存与解锁必须一起做：只解锁不清缓存，
     * 下一轮判断会沿用旧结论、等于没解锁。
     */
    private fun clearLock(reason: String) {
        val was = synchronized(lockGuard) {
            val w = locked
            locked = false
            lockedAt = 0L
            lockedIps = emptyList()
            w
        }
        if (was) log("解除锁定（$reason）：本网络重新选路")
    }

    /** 底层网络真实的系统解析器。由 VPN 服务注入（见 GithubVpnService）。 */
    @Volatile
    var systemResolver: (suspend (String) -> List<String>)? = null

    /** dig 式的公共解析器（明文 53），作为候选补充来源。 */
    @Volatile
    var publicResolver: (suspend (String) -> List<String>)? = null

    /** 系统解析器（AAAA）；与 v4 同一条真实上游，只换 qtype。 */
    @Volatile
    var systemResolver6: (suspend (String) -> List<String>)? = null

    /** dig 式公共解析器（AAAA）。 */
    @Volatile
    var publicResolver6: (suspend (String) -> List<String>)? = null

    // ---- IPv6 通道（Happy Eyeballs 的服务端一侧，1.0.20 起）----
    // RFC 8305 的竞速在客户端：我们只需同时给出"探测坐实过"的 AAAA。
    // ① 只回实测坐实的 v6（半段 v6 路由的网络里乱填 AAAA 反而更慢）；
    // ② 按需探测，不进预热循环（没有 AAAA 查询就零流量）；一次最多 6 候选、每源配额 3；
    // ③ 连续两轮全灭即全局熔断 30 分钟；换网立刻解除并清缓存。v6 不做 32KB 定量测速。
    private data class V6Entry(val ips: List<String>, val at: Long, val ttl: Long)
    private val v6Cache = ConcurrentHashMap<String, V6Entry>()
    private val v6Locks = ConcurrentHashMap<String, Mutex>()
    private val v6FuseLock = Any()
    private var v6FuseUntil: Long = 0L
    private var v6Fails: Int = 0

    @Volatile
    private var v6LastOk: Long = 0L

    private fun v6Fused(now: Long = System.currentTimeMillis()): Boolean =
        synchronized(v6FuseLock) { now < v6FuseUntil }

    private fun noteV6OK() {
        synchronized(v6FuseLock) {
            v6Fails = 0
            v6LastOk = System.currentTimeMillis()
        }
    }

    private fun noteV6Miss() {
        synchronized(v6FuseLock) {
            v6Fails++
            if (v6Fails >= V6_FUSE_FAILS && v6FuseUntil == 0L) {
                v6FuseUntil = System.currentTimeMillis() + V6_FUSE_MS
            }
        }
    }

    private fun storeV6(host: String, ips: List<String>, ttl: Long) {
        v6Cache[host] = V6Entry(ips, System.currentTimeMillis(), ttl)
    }

    /**
     * 返回某域名实测可用的 v6 地址（按 v6 口径切片：默认 2 条，覆盖不足 2 个 /64 时放宽到 3；
     * 排序与 v4 一致：内容坐实 > 实测吞吐 > 握手时延，再由 streak 与切片决定最终顺序）。
     * 没有可用 v6、熔断中、非加速域名 → 空列表（上层回 NODATA，客户端自然退回 IPv4）。
     */
    suspend fun resolveAAAA(host: String, clientIp: String = ""): List<String> {
        val family = Domains.familyOf(host) ?: return emptyList()
        if (v6Fused()) return emptyList()
        val now = System.currentTimeMillis()
        val e = v6Cache[host]
        if (e != null && now - e.at < e.ttl) return answerFor(host, clientIp, e.ips, v6 = true)
        // 锁定期间 v6 也一样：已经坐实的地址原样给，不再重探（否则每 2 分钟就换一批 v6 地址）。
        // 与 v4 一致：钉住的是「这一池地址」，同客户端短时间重问仍可换到池里下一段。
        if (locked && e != null && e.ips.isNotEmpty()) return answerFor(host, clientIp, e.ips, v6 = true)

        val lock = v6Locks.getOrPut(host) { Mutex() }
        if (!lock.tryLock()) {
            // 另一路 AAAA 正在探测：把手上已有的结论按同一套应答管线给出去，不空等也不再探。
            val have = e?.ips ?: return emptyList()
            return answerFor(host, clientIp, have, v6 = true)
        }
        try {
            return computeV6(host, family, clientIp)
        } finally {
            lock.unlock()
        }
    }

    /** 带预算版本：超时退回已有缓存（与 v4 的 resolveWithin 同语义）。 */
    suspend fun resolveAAAAWithin(host: String, budgetMs: Long, clientIp: String = ""): List<String> {
        val direct = withTimeoutOrNull(budgetMs) { resolveAAAA(host, clientIp) }
        if (!direct.isNullOrEmpty()) return direct
        val stale = v6Cache[host]?.ips ?: return emptyList()
        return answerFor(host, clientIp, stale, v6 = true)
    }

    private suspend fun computeV6(host: String, family: Family, clientIp: String = ""): List<String> {
        val (fromDoh, fromSys, fromPub) = coroutineScope {
            val d = async { runCatching { doh.query(host, DnsCodec.TYPE_AAAA) }.getOrElse { emptyList() } }
            val sy = async {
                runCatching { systemResolver6?.invoke(host) ?: emptyList() }.getOrElse { emptyList() }
            }
            val pu = async {
                runCatching { publicResolver6?.invoke(host) ?: emptyList() }.getOrElse { emptyList() }
            }
            Triple(d.await(), sy.await(), pu.await())
        }

        val cand = LinkedHashSet<String>()
        fun push(list: List<String>, quota: Int) {
            var n = 0
            for (ip in list) {
                if (n >= quota) break
                if (!isGlobalV6(ip) || ip in cand) continue
                cand.add(ip)
                n++
            }
        }
        push(fromDoh, V6_SOURCE_QUOTA)
        push(fromSys, V6_SOURCE_QUOTA)
        push(fromPub, V6_SOURCE_QUOTA)

        val usable = cand.filter { !isBlacklisted(host, it) }.take(V6_MAX_CANDIDATES)
        if (usable.isEmpty()) {
            // 没有 AAAA 候选 ≠ 没有 v6 出口：不计熔断。
            // 历史 v6 地址排在"回 NODATA"之前——它们都真探通过，比让客户端退回 v4 更有价值（1.0.33）。
            val hist = ipQueue.answerOrder(host, v6 = true)
            if (hist.isNotEmpty()) {
                val ips = answerFor(host, clientIp, hist, v6 = true)
                storeV6(host, ips, V6_FALLBACK_TTL_MS)
                log("AAAA $host 本轮没有 v6 候选，用历史 v6 地址兜底（${ips.size} 条，可能来自上一个网络） mode=${Profiles.modeKey}")
                return ips
            }
            // 负缓存 2 分钟（浏览器每连接都问 AAAA）
            storeV6(host, emptyList(), V6_NEGATIVE_MS)
            return emptyList()
        }

        // 与 v4 对齐：前几个候选除了握手还要定量测速——只回 2–3 条，这 2–3 条必须是真快的。
        // 最多测 V6_RATE_PROBES 个，比 v4 的 3 个持平：v6 候选本来就只有 6 个上限。
        val rateEligible = usable.take(V6_RATE_PROBES).toHashSet()
        val results = probeAllRated(host, usable, family, rateEligible)
        val canConfirm = family.rule?.needles?.isNotEmpty() == true
        fun ok(r: Prober.Result): Boolean =
            if (canConfirm) r.verified else (r.httpCode != null || family.rule == null)
        val alive = results.filter { ok(it) && it.scoreMs > 0 }
        if (alive.isEmpty()) {
            val hist = ipQueue.answerOrder(host, v6 = true)
            if (hist.isNotEmpty()) {
                // 有历史 v6 可给时不熔断、也不记负缓存：否则下次连历史都给不出去。
                val ips = answerFor(host, clientIp, hist, v6 = true)
                storeV6(host, ips, V6_FALLBACK_TTL_MS)
                log("AAAA $host 本轮 v6 全部不可达（候选 ${usable.size} 条），用历史 v6 地址兜底（${ips.size} 条，可能来自上一个网络） mode=${Profiles.modeKey}")
                return ips
            }
            log("IPv6 全部不可达 $host（候选 ${usable.size} 条），本轮按无 v6 处理 mode=${Profiles.modeKey}")
            noteV6Miss()
            storeV6(host, emptyList(), RETRY_TTL_MS)
            return emptyList()
        }
        noteV6OK()
        // 排序优先级与 v4 完全一致：内容坐实 > 实测吞吐 > 握手时延；
        // 再按 /64 分组轮转错开（同段地址不挤进前几条）。这一步零流量。
        val sorted = alive.sortedWith(
            compareByDescending<Prober.Result> { it.verified }
                .thenByDescending { it.rateKbps }
                .thenBy { it.scoreMs },
        ).map { it.ip }.distinct()
        val diversified = diversifyAnswers(sorted)
        // 队头优先 + streak 排序 + 按 v6 口径切片（默认 2 条，覆盖不足 2 个 /64 时放宽到 3），
        // 同一客户端 10 秒内重问仍可换到池里下一段——与 v4 同一条管线。
        val queued = remember(host, diversified, v6 = true).ifEmpty { diversified }
        val ips = answerFor(host, clientIp, queued, v6 = true)
        storeV6(host, ips, Profiles.ttlMs)
        val q = ipQueue.size(host, v6 = true)
        val msg6 = "AAAA $host → ${ips.joinToString("/")}（${usable.size} 候选，${alive.count { it.verified }} 条坐实，队列 $q） mode=${Profiles.modeKey}"
        if (host == Domains.MAIN_HOST) say(msg6, LogLevel.GREEN) else log(msg6)
        return ips
    }

    data class Entry(val ips: List<String>, val at: Long, val ttlMs: Long, val verified: Boolean = false)

    suspend fun resolve(host: String, clientIp: String = ""): List<String> {
        val family = Domains.familyOf(host) ?: return emptyList()
        val now = System.currentTimeMillis()
        // 锁定期间：钉住的答案原样给出，无视 TTL，也不再探测。
        // 这是"网络没变就不许换 IP"的执行点——TTL 到期只该影响"要不要重测"，而锁定期间的回答是"不重测"。
        // 注意：钉住的是「这一池候选」，不是「池里这几条的顺序」——同客户端短时间重问仍可换下一段。
        if (locked) {
            val pinned = cache[host]
            if (pinned != null && pinned.ips.isNotEmpty()) return answerFor(host, clientIp, pinned.ips)
        }
        val hit = cache[host]
        if (hit != null) {
            val age = now - hit.at
            if (age < hit.ttlMs) return answerFor(host, clientIp, hit.ips)
            // stale-while-revalidate：刚过期但还在宽限内，先把旧答案给出去（客户端立刻能连），
            // 同时把域名记进待补刷集合，由后台只补刷这几个域名。
            // 这样"过期那一刻"不用走满 900ms 预算，也不会为了一个域名重探一整套预热域名。
            if (age < hit.ttlMs + GRACE_MS) {
                staleHosts.add(host)
                return answerFor(host, clientIp, hit.ips)
            }
        }
        // 刚判过死刑的域名：直接给空（上层会原样转发上游 DNS），不再重探。
        if (isNegative(host, now)) return emptyList()

        val lock = locks.getOrPut(host) { Mutex() }
        return lock.withLock {
            val again = cache[host]
            val againNow = System.currentTimeMillis()
            if (again != null && againNow - again.at < again.ttlMs) return@withLock answerFor(host, clientIp, again.ips)
            if (again != null && againNow - again.at < again.ttlMs + GRACE_MS) {
                staleHosts.add(host)
                return@withLock answerFor(host, clientIp, again.ips)
            }
            if (isNegative(host, againNow)) return@withLock emptyList()
            answerFor(host, clientIp, compute(host, family))
        }
    }

    /**
     * 把「队列 / 缓存里的候选」变成「这一次真正发出去的应答」（1.0.31）。
     *
     * 三道加工，全是零流量的重排：
     *  1. 顺序：队列视图 [IpQueue.answerOrder]——连续坐实轮数高的提前（只认第一条的客户端靠这个）；
     *  2. 条数：默认 6 条，覆盖不足 3 个 /24 才放宽到 8（[AnswerPlan.slice]）；
     *  3. 批次：同一客户端 10 秒内重复来问 → 第 2 次起换下一段（把上次没给过的地址先给出去）。
     */
    private fun answerFor(host: String, clientIp: String, raw: List<String>, v6: Boolean = false): List<String> {
        if (raw.isEmpty()) return raw
        val ordered = ipQueue.answerOrder(host, v6)
        // 队列视图可能比 raw 少（例如兜底来的系统解析结果还没进队列）：补在后面，不丢地址。
        val full = if (ordered.isEmpty()) raw else (ordered + raw.filterNot { it in ordered }).distinct()
        val d = batches.decide(clientIp, host, full, System.currentTimeMillis(), v6)
        if (d.rotated && host == Domains.MAIN_HOST) {
            say("$host${if (v6) " (AAAA)" else ""} 客户端 ${clientIp} 在 ${AnswerBatch.REPEAT_WINDOW_MS / 1000}s 内重问第 ${d.repeats} 次 → 换一段候选（从第 ${d.cursor + 1} 条起，共 ${d.ips.size} 条）", LogLevel.DIM)
        } else if (d.wrapped) {
            say("$host 整池候选都被同一客户端试过（${d.repeats} 次重问），回到首选；换网或手动刷新才会重新探测", LogLevel.DIM)
        }
        return d.ips
    }

    /**
     * 在预算内尝试解析；超时则退回已有缓存（哪怕过期），再退空。
     * DNS 工作线程调用，预算必须显著小于客户端重试间隔（一般 5 秒）。
     */
    suspend fun resolveWithin(host: String, budgetMs: Long, clientIp: String = ""): List<String> {
        val direct = withTimeoutOrNull(budgetMs) { resolve(host, clientIp) }
        if (!direct.isNullOrEmpty()) return direct
        val stale = cache[host]?.ips ?: return emptyList()
        return answerFor(host, clientIp, stale)
    }

    /**
     * 按实测握手时延放宽 DNS 应答预算：弱网不再把真可用的 IP 误判成不可用。
     * 只花时间不花字节；快网保持基准值。
     */
    fun budgetFor(baseMs: Long): Long {
        val e = latEwmaMs
        if (e <= 0.0) return baseMs
        return Profiles.adaptiveBudget(baseMs, e.roundToLong())
    }

    /** 注入 /meta 的 ETag 落盘文件（重装或重启后仍能带 If-None-Match）。 */
    fun setMetaEtagFile(f: File) {
        meta.etagFile = f
    }

    /** 注入历史可用 IP 队列的落盘路径，并立刻加载上次的队列。 */
    fun setPoolCachePath(path: String) {
        poolCachePath = path
        loadPoolCache()
    }

    /** 立刻把历史可用 IP 队列落盘（关加速、进程退出前调用）。 */
    fun persistPool() = savePoolCache()

    private fun loadPoolCache() {
        val path = poolCachePath ?: return
        val now = System.currentTimeMillis()
        runCatching {
            val f = File(path)
            if (!f.isFile) return
            val root = JSONObject(f.readText())
            var n = 0
            val v4Obj = root.optJSONObject(SECTION_V4)
            val v6Obj = root.optJSONObject(SECTION_V6)
            if (v4Obj != null || v6Obj != null) {
                // 1.0.33 起的格式：两族各一个分区，同一个域名在两边各有一条独立队列
                if (v4Obj != null) n += loadSection(v4Obj, now, v6 = false)
                if (v6Obj != null) n += loadSection(v6Obj, now, v6 = true)
            } else {
                // 兼容 1.0.32 及更早的格式：一份 entries，靠地址里有没有 ':' 判族
                val entries = root.optJSONObject("entries") ?: return
                for (host in entries.keys()) {
                    if (Domains.familyOf(host) == null) continue
                    val arr = entries.optJSONObject(host)?.optJSONArray("ips") ?: continue
                    val ips = (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf { x -> x.isNotEmpty() } }
                    if (ips.isEmpty()) continue
                    val (v4Ips, v6Ips) = AnswerPlan.splitByFamily(ips)
                    if (v4Ips.isNotEmpty()) {
                        installV4(host, v4Ips, now)
                        n++
                    }
                    if (v6Ips.isNotEmpty()) {
                        installV6(host, v6Ips, now)
                        n++
                    }
                    ipQueue.note(host, ips)
                }
            }
            if (n > 0) log("已加载上次坐实的可用池：$n 条记录（秒开，同时后台补验）")
        }
    }

    private fun loadSection(obj: JSONObject, now: Long, v6: Boolean): Int {
        var n = 0
        for (host in obj.keys()) {
            if (Domains.familyOf(host) == null) continue
            val arr = obj.optJSONObject(host)?.optJSONArray("ips") ?: continue
            val ips = (0 until arr.length()).mapNotNull { arr.optString(it, "").takeIf { x -> x.isNotEmpty() } }
            if (ips.isEmpty()) continue
            if (v6) installV6(host, ips, now) else installV4(host, ips, now)
            ipQueue.note(host, ips)
            n++
        }
        return n
    }

    /** at=now、ttl=1s：启动瞬间可用（宽限期），随即便标为 stale 走后台补验，不假装"刚测过"。 */
    private fun installV4(host: String, ips: List<String>, now: Long) {
        if (cache.putIfAbsent(host, Entry(ips, now, 1_000L, verified = true)) == null) {
            // 同时灌进轮换账本：当作"上一进程刚坐实"，恢复后第一轮只花 1 条复验的流量。
            confirmed[host] = ips.map {
                Prober.Result(it, 0, 0, null, verified = true, verifiedAt = now)
            }
        }
    }

    private fun installV6(host: String, ips: List<String>, now: Long) {
        v6Cache.putIfAbsent(host, V6Entry(ips, now, 1_000L))
    }

    /**
     * 把每个域名的历史可用 IP 队列落盘（原子写：临时文件 + rename）。
     *
     * 以队列为准而不是"当前缓存条目"：缓存条目只代表这一轮，队列里才是历史。
     * `at` 记写入时刻，加载时用它判断"这份历史是不是太旧了"。
     */
    private fun savePoolCache() {
        val path = poolCachePath ?: return
        synchronized(poolCacheLock) {
            runCatching {
                val nowSec = System.currentTimeMillis() / 1000L
                fun section(v6: Boolean): JSONObject {
                    val o = JSONObject()
                    for ((host, ips) in ipQueue.snapshot(v6)) {
                        if (ips.isEmpty()) continue
                        o.put(host, JSONObject().put("ips", JSONArray(ips)).put("at", nowSec))
                    }
                    return o
                }

                // 两族分开存：同一个域名在 v4 / v6 各有一条独立队列，落盘也不混。
                val root = JSONObject().put("version", 2).put(SECTION_V4, section(false)).put(SECTION_V6, section(true))
                if (root.optJSONObject(SECTION_V4)?.length() == 0 && root.optJSONObject(SECTION_V6)?.length() == 0) return
                val f = File(path)
                f.parentFile?.mkdirs()
                val tmp = File(path + ".tmp")
                tmp.writeText(root.toString())
                if (!tmp.renameTo(f)) {
                    f.writeText(tmp.readText())
                    tmp.delete()
                }
            }
        }
    }

    private suspend fun compute(host: String, family: Family): List<String> {
        // 压力闸：上一次探测被对端限流/封禁时，这一轮只做最小复验，绝不再加压。
        val throttling = System.currentTimeMillis() < throttleUntil
        // 三路候选来源必须并发：DNS 应答预算只有 900ms，串行问完（DoH 4s + 系统 1.2s + 公共 0.9s）
        // 冷启动必然超预算、直接回空；并发后总耗时约等于最慢的那一路。
        val (fromDoh, fromSystem, fromPublic) = coroutineScope {
            val d = async { runCatching { doh.query(host) }.getOrElse { emptyList() } }
            // 系统上游解析器：DoH 在国内对部分域名返回空（污染成 NXDOMAIN / 被拦）时，
            // 这里给出的往往就是"关掉加速时能用的那个答案"。
            val sy = async {
                runCatching { systemResolver?.invoke(host) ?: emptyList() }.getOrElse { emptyList() }
            }
            // dig 式公共解析器（明文 53）：同一域名在不同解析器上看到的边缘不同，只信一路会漏地址；
            // 被污染的地址会在后面的 TLS/内容校验里被剔掉。
            val pu = async {
                runCatching { publicResolver?.invoke(host) ?: emptyList() }.getOrElse { emptyList() }
            }
            Triple(d.await(), sy.await(), pu.await())
        }
        if (fromDoh.isNotEmpty()) pool.add(family, fromDoh)

        // 每个来源单独设配额：否则一个给出 10 条地址的解析器会挤满候选位，
        // 探测名额（MAX_CANDIDATES / 并发 12）被它独占，其它来源的地址根本排不上队。
        val candidates = LinkedHashSet<String>()
        val join = { list: List<String>, quota: Int -> list.take(quota).forEach { candidates.add(it) }; Unit }
        join(fromDoh, SOURCE_QUOTA)
        join(fromSystem, SOURCE_QUOTA)
        join(fromPublic, SOURCE_QUOTA)
        join(pool.snapshot(family), SOURCE_QUOTA)
        cache[host]?.ips?.let { join(it, 4) }

        val usable = candidates.filter { !isBlacklisted(host, it) }.take(Profiles.maxCandidates)

        // 只对本族"有内容指纹、能坐实"的族按未坐实触发借用；
        // RAW / ASSETS / PAGES 只验 TLS + 证书 SAN，永远不会有 verified，对它们借用等于白花流量。
        val canConfirm = family.rule?.needles?.isNotEmpty() == true
        // 可信 = 有指纹族看内容坐实；无指纹族（CODELOAD/UPLOADS 只看状态行，RAW/ASSETS/PAGES 只看 TLS+SAN）。
        fun trusted(r: Prober.Result?): Boolean = when {
            r == null -> false
            !canConfirm -> r.httpCode != null || family.rule == null
            else -> r.verified
        }

        // ---- 轮换复验计划（1.0.19）----
        val now = System.currentTimeMillis()
        val prev = confirmed[host] ?: emptyList()
        // 只验 TLS+SAN 的族（RAW / ASSETS / PAGES）没有内容指纹可比，结论衰减慢，复验周期按 2 倍算。
        val confirmTtl = Profiles.confirmTtlFor(family.rule != null)
        val probeIPs = ArrayList<String>()
        val probed = HashSet<String>()
        val rateEligible = HashSet<String>()
        val carried = ArrayList<Prober.Result>()

        fun addProbe(ip: String, rate: Boolean) {
            if (isBlacklisted(host, ip)) return
            if (ip in probed) {
                if (rate) rateEligible.add(ip)
                return
            }
            if (probeIPs.size >= Profiles.maxCandidates) return
            probed.add(ip)
            probeIPs.add(ip)
            if (rate) rateEligible.add(ip)
        }

        if (prev.isEmpty()) {
            // 冷启动：先只探第一批（标准 12 / 省流量 6）。DNS 一次只回 6 条，
            // 探到 6 条坐实就够用；不够再补第二批，剩下的交给后续轮次的探索。
            // 被限流期间只探 2 条、不测速：只为确认"现在还是不是全被封着"。
            val batch = if (throttling) COLD_THROTTLE_BATCH else Profiles.coldStartBatch
            for (ip in usable.take(batch)) addProbe(ip, !throttling)
        } else {
            // ① 首选 IP：每轮当场复验；仅当测速结论为空或过期才重新测速
            val p0 = prev[0]
            val needRate = !throttling &&
                (p0.rateKbps == 0 || p0.rateAt == 0L || now - p0.rateAt > Profiles.rateTtlMs)
            addProbe(p0.ip, needRate)

            if (throttling) {
                // 被限流：其余已坐实结论全部沿用（不再握手），也不探索新候选、不借用、不整池补探。
                carried.addAll(prev.filter { it !== p0 })
            } else {
                // ② 其余已坐实：按 VerifiedAt 最老的先排；过期的必验，超过半衰期且预算内轮换复验，新鲜的直接沿用
                val others = prev.filter { it !== p0 }.sortedBy { it.verifiedAt }
                val reverifyBudget = (Profiles.reverifyPerRound - probeIPs.size).coerceAtLeast(0)
                var reverified = 0
                var freshCount = 0
                for (r in others) {
                    if (isBlacklisted(host, r.ip)) continue
                    val age = now - r.verifiedAt
                    val expired = age > confirmTtl
                    val oldEnough = age > confirmTtl / 2
                    if (expired || (oldEnough && reverified < reverifyBudget)) {
                        val before = probeIPs.size
                        addProbe(r.ip, false)   // 复验不重新测速：RateKbps 沿用，够用
                        if (probeIPs.size > before) reverified++
                        continue
                    }
                    carried.add(r)
                    freshCount++
                }

                // ③ 探索没坐实过的新候选：池子不健康时每轮 2 个（省流量档 1 个），健康（≥6 条坐实）时隔轮 1 个
                val seq = nextRound(host)
                var budget = Profiles.discoverPerRound
                if (freshCount + reverified >= Profiles.DISCOVER_HEALTHY) {
                    budget = 1
                    if (seq % 2 == 1) budget = 0
                }
                var explored = 0
                for (ip in usable) {
                    if (explored >= budget || probeIPs.size >= Profiles.maxCandidates) break
                    if (ip in probed || isBlacklisted(host, ip)) continue
                    if (prev.any { it.ip == ip }) continue
                    addProbe(ip, true)
                    explored++
                }
            }
        }

        val results = probeAllRated(host, probeIPs, family, rateEligible).toMutableList()
        results.addAll(carried)

        // 本轮探测是否撞上限流（可能是刚刚才撞上的，所以这里重新取一次状态）
        val throttledNow = System.currentTimeMillis() < throttleUntil
        val throttledRound = results.any { it.throttled }

        // 冷启动缺额补齐：第一批坐实不足 6 条时再补探第二批（最多补两波），
        // 而不是一开始就把 24 个候选全探一遍。撞上限流时绝不补探——补探只会让封禁更久。
        if (prev.isEmpty() && !throttledNow) {
            var wave = 0
            while (wave < 2 && results.count { trusted(it) } < Profiles.DISCOVER_HEALTHY) {
                val next = usable.filter { it !in probed && !isBlacklisted(host, it) }
                    .take(Profiles.coldStartBatch)
                if (next.isEmpty()) break
                probed.addAll(next)
                results.addAll(probeAllRated(host, next, family, next.toSet()))
                wave++
            }
        }

        // 本轮一条可信结论都没有（首选挂了 / 轮换全灭 / 冷启动全灭）→ 立即整池补探，
        // 与原行为一致，失败路径上的流量该花就花。**被限流时除外**：这时候"补探"就是往枪口上撞。
        if (results.none { trusted(it) } && !throttledNow) {
            val rest = usable.filter { it !in probed && !isBlacklisted(host, it) }
            if (rest.isNotEmpty()) {
                probed.addAll(rest)
                results.addAll(probeAllRated(host, rest, family, rest.toSet()))
            }
        }

        // 跨族借用：某一族候选为空、或一个有指纹的族一个都没坐实时，从别的族的地址池里借几个来按本族规则探。
        // 只走失败路径、只借 2–4 个、不测速，成功域名一分钱不多花。被限流时不借（同样是在加压）。
        var borrowed = 0
        if (!throttledNow && (usable.isEmpty() || (canConfirm && results.none { it.verified }))) {
            val extra = borrowIPs(family).filter { !isBlacklisted(host, it) }.take(Profiles.borrowMax)
            if (extra.isNotEmpty()) {
                borrowed = extra.size
                results.addAll(probeAllRated(host, extra, family, null))
            }
        }

        // 测速平滑：同一 IP 的新测速结果与上一轮加权（2 新 1 旧），单次抖动不该让排名乱跳。
        val priorByIp = prev.associateBy { it.ip }
        for (i in results.indices) {
            val r = results[i]
            if (r.rateAt == 0L) continue // 沿用（carried）的结果没有新测速，不动
            val p = priorByIp[r.ip]
            if (p != null && p.rateKbps > 0) results[i] = r.copy(rateKbps = (p.rateKbps + 2 * r.rateKbps) / 3)
        }

        // 排序优先级：内容坐实 > 实测吞吐 > 握手时延。
        results.sortWith(
            compareByDescending<Prober.Result> { it.verified }
                .thenByDescending { it.rateKbps }
                .thenBy { it.scoreMs },
        )

        // 首选迟滞：上一轮首选这轮仍坐实、且吞吐没跌到最佳的 60% 以下，就继续让它排第一。
        if (prev.isNotEmpty()) {
            val bestRate = results.filter { trusted(it) }.maxOfOrNull { it.rateKbps } ?: 0
            val pk = prev[0].ip
            for (i in 1 until results.size) {
                val r = results[i]
                if (r.ip == pk && trusted(r) && (bestRate == 0 || r.rateKbps * 10 >= bestRate * 6)) {
                    results.removeAt(i)
                    results.add(0, r)
                    break
                }
            }
        }

        val hasVerified = results.any { it.verified }
        val hasTrusted = results.any { trusted(it) }
        // 应答顺序：全部按 /24 分组轮转错开（同段地址不挤进前几条）。重排零流量。
        var chosen = diversifyAnswers(results.map { it.ip })

        // 回退顺序：探测坐实的结果 > 系统上游答案 > 公共答案 > 未测速的 DoH 结果。
        // 被限流时改成：上一轮已坐实的结论 > 探测结果 > 各解析器原始答案。
        // 理由：被限流不代表网络坏，只代表"别再探了"；而上游解析器在污染网络里给的答案本就是错的，
        // 把它排到已坐实结论前面，正是"WiFi 下打不开 GitHub"的直接原因。
        // 本轮一条都没坐实：历史可用 IP 队列排在所有解析器答案之前——队列里每条都真探通过，
        // 而被污染的系统解析器正是"连不上的那个地址"的来源。队列可能来自上一个网络（换网不清队列），
        // 最坏也只是多给几条可能不通的地址，客户端会按序回退。
        val historyOnly = !hasVerified && ipQueue.size(host) > 0
        if (!hasVerified) {
            val history = ipQueue.answerOrder(host)
            chosen = if (throttledNow && prev.isNotEmpty()) {
                AnswerPlan.fallback(prev.map { it.ip }, history + chosen, fromSystem, fromPublic, fromDoh)
            } else {
                AnswerPlan.fallback(history, chosen, fromSystem, fromPublic, fromDoh)
            }
        }

        // 历史可用 IP 不因一次新探测被丢掉：
        // 本轮坐实的地址按排名整段提到队头，上一轮乃至几轮前探到的可用地址留在后面继续当后备，
        // 应答顺序一律"队头优先"。只有命中 LRU 之外的兜底地址才排在最后。
        if (hasTrusted) {
            val ranked = results.filter { trusted(it) }.map { it.ip }.distinct()
            val remembered = remember(host, ranked)
            if (remembered.isNotEmpty()) chosen = (remembered + chosen.filter { it !in remembered }).distinct()
        }

        // 压力闸日志：一个退避窗口只打一条，不在每轮每域名上刷屏。
        if (throttledRound && throttleLoggedFor != throttleUntil) {
            throttleLoggedFor = throttleUntil
            val sec = ((throttleUntil - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            log("探测被限流（429/403/503）：对端在掐探测频率，已降到最低压力 ${sec}s，期间沿用已坐实结论 mode=${Profiles.modeKey}")
        } else if (!throttledNow && throttleLoggedFor != 0L) {
            throttleLoggedFor = 0L
            log("限流解除：恢复常规探测压力 mode=${Profiles.modeKey}")
        }
        if (hasTrusted && !throttledRound) notePressureOk()

        if (chosen.isNotEmpty()) {
            store(
                host, chosen,
                ttlMs = if (results.isEmpty()) RETRY_TTL_MS else Profiles.ttlMs,
                verified = hasTrusted,
            )
            negatives.remove(host)
            // 刷新轮换账本：只留可信结果，按本轮最终顺序
            if (hasTrusted) {
                val byIp = results.filter { trusted(it) }.associateBy { it.ip }
                confirmed[host] = chosen.mapNotNull { byIp[it] }
            } else {
                confirmed.remove(host)
            }
            val confirmedCount = results.count { it.verified }
            val best = results.maxOfOrNull { it.rateKbps } ?: 0
            val rateText = if (best > 0) "最快 $best kbps" else "未测速"
            val confirmText = if (canConfirm) "内容确认 $confirmedCount" else "仅验 TLS+证书"
            val src = when {
                historyOnly -> "，历史兜底（可能来自上一个网络）"
                !hasVerified -> "，多源兜底"
                else -> ""
            }
            val borrowText = if (borrowed > 0) "，借用 $borrowed" else ""
            // 连通率账本：这一轮给出的首选 IP 有没有被坐实（无内容指纹的族=TLS+SAN 通过）
            val first = chosen.first()
            val r0 = results.firstOrNull { it.ip == first }
            val preferredOk = r0 != null && (r0.verified || !canConfirm)
            HealthStats.recordRound(true, preferredOk)
            // 主域名的最终选路结果用绿色：这是用户唯一真正关心的一行结论。
            val kept = ipQueue.size(host)
            // 这次真正会发出去的那一段（条数 / 段数）——「10 条全挤在 2 个段里」这种假分散一眼能看出来
            val answer = AnswerPlan.slice(chosen)
            val spread = "覆盖 ${AnswerPlan.subnets(answer)} 段/${answer.size} 条"
            val result = "$host → ${chosen.take(3).joinToString("/")}  [${results.size} 可用，本轮测 ${probeIPs.size}，队列 $kept，$spread，$confirmText，$rateText$src$borrowText] mode=${Profiles.modeKey}"
            if (host == Domains.MAIN_HOST) say(result, LogLevel.GREEN) else say(result)
            log("  $host 来源：DoH ${fromDoh.size} / 系统 ${fromSystem.size} / 公共 ${fromPublic.size} / 池 ${pool.snapshot(family).size}")
            // 主域名可用了 → 锁定：网络不变就不再重探、不再换 IP。
            if (host == Domains.MAIN_HOST) noteMainChosen(chosen, hasTrusted)
        } else {
            // 记负缓存：10 秒内同类查询直接走"回退上游"，不再重探这一轮。
            negatives[host] = System.currentTimeMillis()
            HealthStats.recordRound(false, false)
            log("$host 无可用候选（DoH ${fromDoh.size} / 上游 ${fromSystem.size} / 池 ${pool.snapshot(family).size}），${Profiles.negativeMs / 1000} 秒内不重探，直接走上游 mode=${Profiles.modeKey}")
        }
        return chosen
    }

    /**
     * 两阶段探测：
     *  ① 并发 TCP 建连（零应用层字节，失败即拉黑）；
     *  ② 按建连耗时挑出 [Profiles.rateCandidates] 个测速对象，把**已建好的连接**交给
     *     [Prober.probeConn] 做 TLS + HTTP（测速对象读满 32KB/16KB，其余只读 1KB 指纹）。
     * 旧版测速要重新 dial + TLS，现在一次握手到底。
     */
    private suspend fun probeAllRated(
        host: String,
        ips: List<String>,
        family: Family,
        rateEligible: Set<String>?,
    ): List<Prober.Result> = coroutineScope {
        if (ips.isEmpty()) return@coroutineScope emptyList()
        val dialed = ips.map { ip ->
            async(Dispatchers.IO) {
                sem.withPermit { prober.dial(ip) }
            }
        }.awaitAll().filterNotNull()

        val nowMs = System.currentTimeMillis()
        val rateSet = HashSet<String>()
        if (rateEligible != null && dialed.size >= 2) {
            for (d in dialed.sortedBy { it.tcpMs }) {
                if (rateSet.size >= Profiles.rateCandidates) break
                if (d.ip in rateEligible) {
                    // 这个 IP 刚在别的域名上测过速（吞吐是 IP+出口的属性，不是域名的属性）→ 直接沿用，
                    // 不再重复下一遍 24/16KB。github.com / api.github.com / codeload 常落同一批边缘。
                    val m = rateMemo[d.ip]
                    if (m != null && nowMs - m[1] < Profiles.rateTtlMs) continue
                    rateSet.add(d.ip)
                }
            }
        }

        val out = dialed.map { d ->
            async(Dispatchers.IO) {
                var r: Prober.Result? = null
                try {
                    r = sem.withPermit {
                        val rateBytes = if (d.ip in rateSet) Profiles.rateProbeBytes else 0
                        prober.probeConn(host, d.ip, family, d.socket, d.tcpMs, rateBytes)
                    }
                } catch (t: Throwable) {
                    runCatching { d.socket.close() }
                    throw t
                }
                if (r == null) {
                    blacklist[key(host, d.ip)] = System.currentTimeMillis() + BLACKLIST_MS
                } else {
                    noteLatency(r.scoreMs)
                }
                r
            }
        }.awaitAll().filterNotNull()

        // 被限流的结果一律不拉黑（上面只在 r == null 时拉黑）：这里只记"对端在掐我们"。
        if (out.count { it.throttled } > 0) noteThrottle()
        for (r in out) {
            if (r.rateKbps > 0 && r.rateAt > 0L) rateMemo[r.ip] = longArrayOf(r.rateKbps.toLong(), r.rateAt)
        }
        out.map { r ->
            if (r.rateKbps > 0) r else {
                val m = rateMemo[r.ip]
                if (m != null && System.currentTimeMillis() - m[1] < Profiles.rateTtlMs) {
                    r.copy(rateKbps = m[0].toInt(), rateAt = m[1])
                } else r
            }
        }
    }

    /** 对端在限流/封禁：指数退避（5 → 10 → 20 → 30 分钟封顶），期间把探测压力降到最低。 */
    private fun noteThrottle() {
        throttleHits += 1
        val level = (throttleHits - 1).coerceIn(0, 3)
        throttleUntil = System.currentTimeMillis() +
            minOf(THROTTLE_BASE_MS shl level, THROTTLE_MAX_MS)
    }

    /** 一轮探测既没被限流、又坐实了结论：压力正常，逐步恢复全量探测。 */
    private fun notePressureOk() {
        if (throttleHits > 0) throttleHits -= 1
        if (throttleHits == 0) throttleUntil = 0L
    }

    /**
     * 跑一轮全量刷新：同步 meta（内部 6 小时节流）+ 强制探测预热域名（主域名在第一位）。
     *
     * [reason] 是这次刷新的由头（"启动" / "网络切换" / "手动刷新" / "预热"），只影响日志。
     * 前后各画一条暗色分割线：日志流里一眼能看出"这一次刷新从哪开始、到哪结束、结果是什么"，
     * 否则几条探测行混在别的日志里，根本分不清哪几条属于同一轮。
     */
    suspend fun refreshWarm(reason: String = "预热") = refreshLock.withLock { refreshLocked(reason) }

    /**
     * 换网 / 手动刷新专用：**在刷新锁内**先作废旧结论再探。
     *
     * 为什么不能在外面先 `invalidate` 再 `refreshWarm`：如果此刻刚好有一轮刷新在跑，
     * 外面那次清缓存会把它的中间结论抹掉，而它又能把刚清掉的结论写回来，两边互相拆台。
     * 放进同一把锁，语义就变成"这一轮从头开始"。
     */
    suspend fun refreshFromScratch(reason: String) = refreshLock.withLock {
        invalidate(reason)
        refreshLocked(reason)
    }

    private suspend fun refreshLocked(reason: String) {
        val start = System.currentTimeMillis()
        say("———————— 刷新开始（$reason）————————", LogLevel.DIM)
        meta.sync(pool)
        for (h in Profiles.warmHosts) {
            cache.remove(h)
            runCatching { resolve(h) }
        }
        // v6 与 v4 对齐：换网 / 手动刷新时也已经 v6 结论作废（见 invalidate），
        // 这里必须同样重探，否则 AAAA 只能等下一次被问到才更新。
        // 只探主域名和"历史上有 v6 可用地址"的域名：AAA 记录本来就不是每个域名都有，
        // 给没有 v6 的域名每轮发一次 AAAA 查询是纯浪费（还多一条负缓存）。
        for (h in Profiles.warmHosts) {
            if (h != Domains.MAIN_HOST && ipQueue.size(h, v6 = true) == 0) continue
            v6Cache.remove(h)
            runCatching { resolveAAAA(h) }
        }
        val elapsed = (System.currentTimeMillis() - start) / 1000.0
        say(String.format("———————— 刷新结束（耗时 %.1fs）：%s ————————", elapsed, refreshSummary()), LogLevel.DIM)
    }

    /** 这一轮结束后主域名的状态（只进分割线，不另打彩色行）。 */
    private fun refreshSummary(): String {
        val ips = cache[Domains.MAIN_HOST]?.ips ?: emptyList()
        if (ips.isEmpty()) return "主域名 ${Domains.MAIN_HOST} 暂无可用 IP，下一轮继续尝试"
        val v6 = v6Cache[Domains.MAIN_HOST]?.ips ?: emptyList()
        val v6Text = if (v6.isEmpty()) " / v6 暂无" else " / v6 ${v6.take(2).joinToString("/")}"
        val text = "主域名 ${Domains.MAIN_HOST} → ${ips.take(3).joinToString("/")}$v6Text"
        return if (locked) "$text 已锁定（换网或手动刷新才重新选路）" else "$text（未锁定，下一轮继续验证）"
    }

    /**
     * 只补刷指定域名（stale-while-revalidate 的后台那半）。
     * 不跑 [refreshWarm] 那一整套：过期的是这一个域名，没必要为它重探六个域名。
     * 锁定期间直接跳过——补刷也是探测，锁定就不许探。
     */
    suspend fun refreshHosts(hosts: List<String>) {
        if (hosts.isEmpty() || locked) return
        for (h in hosts) {
            cache.remove(h)
            runCatching { resolve(h) }
        }
    }

    /**
     * 作废"这一轮"的选路结论，并解除锁定。[reason] 只用于日志。
     *
     * 换网与手动刷新要做的事完全一样，只是由头不同，所以共用这一个入口：
     * 清缓存 + 清拉黑表 + 清轮换账本 + 清限流压力闸与测速账本 + 清 v6 熔断。
     *
     * **不动历史可用 IP 队列**（[IpQueue]）：这里作废的是"当前这批答案"，
     * 不是为了把历史抹掉。历史只靠"新一轮探测插入"自然淘汰队尾，换网也不清——
     * 换网后新结论照样排到队头，旧地址退成后备，能不能用交给下一轮探测去验证。
     */
    fun invalidate(reason: String) {
        clearLock(reason)
        cache.clear()
        blacklist.clear()
        negatives.clear()
        staleHosts.clear()
        confirmed.clear()
        roundSeq.clear()
        latEwmaMs = 0.0
        // 换了出口 IP，压力和限流账本一并重来：新出口可能根本不被限流。
        throttleHits = 0
        throttleUntil = 0L
        throttleLoggedFor = 0L
        rateMemo.clear()
        // 新网络可能有 v6 出口：熔断与 v6 结论一并作废
        v6Cache.clear()
        synchronized(v6FuseLock) {
            v6FuseUntil = 0L
            v6Fails = 0
        }
        // 客户端重问计数属于「这一轮」的观测状态，换网后毫无意义，一并清掉（历史队列不动）
        batches.clear()
        // 历史可用 IP 队列不动：换网只让"这一轮的结论"作废，不抹掉历史。
        log("$reason，清空本轮 IP 缓存与假边缘拉黑表（历史可用 IP 保留）")
    }

    /** 网络切换（WiFi ↔ 4G / 换热点）后调用：旧选路全部作废（真正的重探见 [refreshFromScratch]）。 */
    fun onNetworkChanged() = invalidate("网络变更")

    suspend fun syncMeta(force: Boolean = false) {
        meta.sync(pool, force)
    }

    fun cacheSize(): Int = cache.size

    /** 记录一次成功探测的握手时延（EWMA），供自适应预算使用。 */
    private fun noteLatency(ms: Int) {
        if (ms <= 0 || ms > 3000) return
        val prev = latEwmaMs
        latEwmaMs = if (prev == 0.0) ms.toDouble() else 0.7 * prev + 0.3 * ms
    }

    private fun nextRound(host: String): Int =
        roundSeq.merge(host, 1) { old, _ -> old + 1 }?.minus(1) ?: 0

    private fun store(host: String, ips: List<String>, ttlMs: Long, verified: Boolean) {
        // 落盘以历史队列为准（见 [remember]），这里只写内存缓存。
        cache[host] = Entry(ips = ips, at = System.currentTimeMillis(), ttlMs = ttlMs, verified = verified)
    }

    /**
     * 把一轮探测到的可用 IP 记进 LRU，并返回队头优先的完整队列。
     *
     * 这就是"新探测只补充、不丢弃"的执行点：`ips` 只代表本轮的结果，
     * 返回值才是"本轮 + 历史"的合并视图，缓存与应答都用后者。
     */
    private fun remember(host: String, ips: List<String>, v6: Boolean = false): List<String> {
        // 每轮探测结束：只要队列真的变了就落一次盘。
        // 探测是"一轮接一轮"的，稳态下队头往往一模一样，那时 note 返回 false、不写文件。
        if (ipQueue.note(host, ips)) {
            savePoolCache()
            // 队列变了 → 这个域名的「换段指针」回队头：新结论优先，别继续给旧地址的下一段
            batches.resetHost(host)
        }
        return ipQueue.peek(host, v6)
    }

    /**
     * 从"其它族"的地址池里借候选：本族没有可用地址时，同一个边缘往往还能服务别的族。
     * 只借已进池的地址（都是别的族探通过的），且不借本族的，避免借出重复。
     */
    private fun borrowIPs(family: Family): List<String> {
        val out = LinkedHashSet<String>()
        for (f in Family.entries) {
            if (f == family) continue
            out.addAll(pool.snapshot(f))
            if (out.size >= Profiles.borrowMax) break
        }
        return out.take(Profiles.borrowMax)
    }

    /** 后台补刷集合：服务循环取走后只刷这些域名，不跑一整套预热域名。 */
    fun consumeStaleHosts(): List<String> {
        if (staleHosts.isEmpty()) return emptyList()
        val out = staleHosts.toList()
        staleHosts.clear()
        return out
    }

    private fun isNegative(host: String, now: Long): Boolean {
        val at = negatives[host] ?: return false
        if (now - at >= Profiles.negativeMs) {
            negatives.remove(host)
            return false
        }
        return true
    }

    private fun isBlacklisted(host: String, ip: String): Boolean {
        val until = blacklist[key(host, ip)] ?: return false
        if (until < System.currentTimeMillis()) {
            blacklist.remove(key(host, ip))
            return false
        }
        return true
    }

    private fun key(host: String, ip: String) = "$host|$ip"

    companion object {
        private const val PROBE_PARALLEL = 12
        /** 单个候选来源最多贡献几条地址，保证多源都有机会进入探测。 */
        private const val SOURCE_QUOTA = 8

        /** 每个域名「每族」最多保留几条历史可用 IP（队列容量，v4 / v6 各一条队列）。 */
        private const val IPS_PER_HOST_MAX = IpQueue.DEFAULT_CAPACITY
        /** 过期宽限：过期后这么久内仍用旧答案应答，同时后台补刷。 */
        private const val GRACE_MS = 60_000L


        private const val RETRY_TTL_MS = 10_000L

        private const val BLACKLIST_MS = 15L * 60 * 1000

        /** 被限流后的第一次退避 5 分钟，之后翻倍，30 分钟封顶。 */
        const val THROTTLE_BASE_MS = 5L * 60 * 1000
        const val THROTTLE_MAX_MS = 30L * 60 * 1000

        /** 被限流期间冷启动只探 2 个（够验证"是不是真的全封了"，又不继续加压）。 */
        const val COLD_THROTTLE_BATCH = 2

        // ---- IPv6 通道参数（与 Go 两端逐项一致）----
        private const val V6_SOURCE_QUOTA = 3
        private const val V6_MAX_CANDIDATES = 6

        /** v6 一轮给几个候选做定量测速（只回 2–3 条，测的就是会发出去的那几条）。 */
        private const val V6_RATE_PROBES = 3
        private const val V6_FUSE_FAILS = 2
        private const val V6_FUSE_MS = 30L * 60 * 1000
        private const val V6_NEGATIVE_MS = 2L * 60 * 1000

        /** v6 用历史地址兜底时的有效期：比一次成功探测短，下一问就会重新找可用地址。 */
        private const val V6_FALLBACK_TTL_MS = 60_000L

        /** 落盘文件里两族的分区名。 */
        private const val SECTION_V4 = "v4"
        private const val SECTION_V6 = "v6"
    }
}

/**
 * 应答重排：按 /24 分组轮转——先每组各取一条，再回头取第二、第三条。
 * 客户端会按顺序/并行重试，前几条落在不同 /24 才真正分散"同一段地址一起挂"的风险。
 * 零流量：只重排已有结果。
 */
internal fun diversifyAnswers(ips: List<String>): List<String> {
    if (ips.size < 2) return ips
    val idx = HashMap<String, Int>()
    val groups = ArrayList<MutableList<String>>()
    for (ip in ips) {
        val k = subnet24(ip)
        val i = idx[k]
        if (i != null) groups[i].add(ip) else {
            idx[k] = groups.size
            groups.add(mutableListOf(ip))
        }
    }
    val out = ArrayList<String>(ips.size)
    var round = 0
    while (true) {
        var added = false
        for (g in groups) {
            if (round < g.size) {
                out.add(g[round])
                added = true
            }
        }
        if (!added) break
        round++
    }
    return out
}

internal fun subnet24(ip: String): String {
    val i = ip.lastIndexOf('.')
    return if (i > 0) ip.substring(0, i) else ip
}


/** 过滤掉不该出现在公网应答里的 v6 地址：只接受全球可路由的单播（剔掉链路本地 / ULA / 环回 / 组播）。 */
internal fun isGlobalV6(ip: String): Boolean {
    if (!ip.contains(':')) return false
    val a = runCatching { java.net.InetAddress.getByName(ip) }.getOrNull() ?: return false
    if (a !is java.net.Inet6Address) return false
    if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress ||
        a.isMulticastAddress || a.isAnyLocalAddress
    ) return false
    val b = a.address
    if (b.size != 16) return false
    if ((b[0].toInt() and 0xFE) == 0xFC) return false // fc00::/7 唯一本地地址
    return true
}
