package com.fastgithub.android.dns

import com.fastgithub.android.core.Domains
import com.fastgithub.android.core.Family
import com.fastgithub.android.core.HealthStats
import com.fastgithub.android.core.Profile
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
import java.util.concurrent.ConcurrentHashMap

/**
 * 加速决策中枢：候选收集 → 并发探测 → 按族排名 → 缓存。
 *
 * 缓存策略：命中即返回；未命中时先做一次完整探测。TTL 内不重复探测，
 * 由服务侧 60 秒预热循环负责"快到期"的域名，因此真实查询几乎总是命中缓存。
 */
class Accelerator(private val log: (String) -> Unit) {

    private val doh = DohClient()
    private val prober = Prober()
    private val meta = GithubMeta()
    val pool = IpPool()

    private val cache = ConcurrentHashMap<String, Entry>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val blacklist = ConcurrentHashMap<String, Long>()

    /**
     * 负缓存：这个域名刚刚探测过、确实一个能用的都没有。10 秒内不再重探。
     * 没有它的话，探测全灭的域名（比如内容指纹一条都不中的）会被上层每问一次就重探 24 个候选，
     * 一秒能烧掉几百 KB，而结果一样是"回退上游"。
     */
    private val negatives = ConcurrentHashMap<String, Long>()

    /** 缓存刚过期、等后台补刷一轮的域名（stale-while-revalidate）。 */
    private val staleHosts = ConcurrentHashMap.newKeySet<String>()
    private val sem = Semaphore(PROBE_PARALLEL)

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

    /** 取出并清除"需要立刻预热"的标志。 */
    fun consumeWarmRequest(): Boolean {
        if (!warmRequested) return false
        warmRequested = false
        return true
    }

    /** 底层网络真实的系统解析器。由 VPN 服务注入（见 GithubVpnService）。 */
    @Volatile
    var systemResolver: (suspend (String) -> List<String>)? = null

    /** dig 式的公共解析器（明文 53），作为候选补充来源。 */
    @Volatile
    var publicResolver: (suspend (String) -> List<String>)? = null

    data class Entry(val ips: List<String>, val at: Long, val ttlMs: Long)

    suspend fun resolve(host: String): List<String> {
        val family = Domains.familyOf(host) ?: return emptyList()
        val now = System.currentTimeMillis()
        val hit = cache[host]
        if (hit != null) {
            val age = now - hit.at
            if (age < hit.ttlMs) return hit.ips
            // stale-while-revalidate：刚过期但还在宽限内，先把旧答案给出去（客户端立刻能连），
            // 同时把域名记进待补刷集合，由后台只补刷这几个域名。
            // 这样"过期那一刻"不用走满 900ms 预算，也不会为了一个域名重探一整套预热域名。
            if (age < hit.ttlMs + GRACE_MS) {
                staleHosts.add(host)
                return hit.ips
            }
        }
        // 刚判过死刑的域名：直接给空（上层会原样转发上游 DNS），不再重探。
        if (isNegative(host, now)) return emptyList()

        val lock = locks.getOrPut(host) { Mutex() }
        return lock.withLock {
            val again = cache[host]
            val againNow = System.currentTimeMillis()
            if (again != null && againNow - again.at < again.ttlMs) return@withLock again.ips
            if (again != null && againNow - again.at < again.ttlMs + GRACE_MS) {
                staleHosts.add(host)
                return@withLock again.ips
            }
            if (isNegative(host, againNow)) return@withLock emptyList()
            compute(host, family)
        }
    }

    /**
     * 在预算内尝试解析；超时则退回已有缓存（哪怕过期），再退空。
     * DNS 工作线程调用，预算必须显著小于客户端重试间隔（一般 5 秒）。
     */
    suspend fun resolveWithin(host: String, budgetMs: Long): List<String> {
        val direct = withTimeoutOrNull(budgetMs) { resolve(host) }
        if (!direct.isNullOrEmpty()) return direct
        return cache[host]?.ips ?: emptyList()
    }

    private suspend fun compute(host: String, family: Family): List<String> {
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
        val results = probeAll(host, usable, family)

        // 跨族借用：某一族候选为空、或一个都没坐实时，从别的族的地址池里借几个来按本族规则探。
        // Fastly / Cloudflare 这些边缘是 anycast + SNI 路由，同一个边缘 IP 往往同时服务多个族；
        // 截图里 raw [0/0]、objects [1/4 确认 0] 就是"这一族没有可用候选"造成的。
        // 只走失败路径、只借 4 个、每条只做 2KB 指纹（不测速），成功域名一分钱不多花。
        var borrowed = 0
        // 只对本族"有内容指纹、能坐实"的族按未坐实触发；
        // RAW / ASSETS / PAGES 只验 TLS + 证书 SAN，永远不会有 verified，对它们借用等于白花流量。
        val canConfirm = family.rule?.needles?.isNotEmpty() == true
        if (usable.isEmpty() || (canConfirm && results.none { it.verified })) {
            val extra = borrowIPs(family).filter { !isBlacklisted(host, it) }.take(Profiles.borrowMax)
            if (extra.isNotEmpty()) {
                borrowed = extra.size
                results.addAll(probeAll(host, extra, family))
            }
        }

        // 握手快 ≠ 下载快：跨洲低 RTT 的边缘可能是拥挤的小水管，反过来也成立。
        // 所以对握手最快的几个候选再跑一轮定量下载，用实测吞吐重排。
        // 用独立预算（2.5s），不跟着 DNS 应答预算一起被取消：900ms 连握手都紧张，
        // 再加 4 个 32KB 下载必然超时。超预算时先按握手顺序应答，预热循环随后修正。
        withTimeoutOrNull(RATE_BUDGET_MS) { measureRate(host, results, family) }

        // 排序优先级：内容坐实 > 实测吞吐 > 握手时延。
        // 之前"只按握手排"的结论在这里被推翻是有条件的：那时手里没有吞吐数据，
        // 现在有——真能下载且真快的，就该排第一。
        val ranked = results.sortedWith(
            compareByDescending<Prober.Result> { it.verified }
                .thenByDescending { it.rateKbps }
                .thenBy { it.scoreMs },
        ).map { it.ip }
            // 前两条不能落在同一个 /24：同机房的同一段地址会一起挂（同一条链路、同一个机架出口），
            // 客户端把两条都拿去试也只是把失败重复一遍。重排是零流量的。
            .let { reorderDiverse(it) }

        // 回退顺序：探测坐实的结果 > 系统上游答案 > 未测速的 DoH 结果。
        // 一个候选都没坐实（比如 Fastly 域名内容指纹全不中）时，系统上游给的地址比
        // 我们瞎猜的 DoH 结果可信——那本来就是"关掉加速时能用"的那一份。
        val hasVerified = results.any { it.verified }
        val chosen = when {
            hasVerified -> ranked
            // 一个都没坐实：按"离你最近的真实解析器"排序兜底——系统的 > 公共的 > 加密 DoH 的
            else -> (fromSystem + fromPublic + fromDoh + ranked).distinct()
        }
        if (chosen.isNotEmpty()) {
            cache[host] = Entry(
                ips = chosen,
                at = System.currentTimeMillis(),
                ttlMs = if (results.isEmpty()) RETRY_TTL_MS else Profiles.ttlMs,
            )
            val confirmed = results.count { it.verified }
            val best = results.maxOfOrNull { it.rateKbps } ?: 0
            val rateText = if (best > 0) "最快 $best kbps" else "未测速"
            val confirmText = if (canConfirm) "内容确认 $confirmed" else "仅验 TLS+证书"
            val src = if (!hasVerified) "，多源兜底" else ""
            val borrowText = if (borrowed > 0) "，借用 $borrowed" else ""
            negatives.remove(host)
            // 连通率账本：这一轮给出的首选 IP 有没有被坐实（无内容指纹的族=TLS+SAN 通过）
            val first = chosen.first()
            val r0 = results.firstOrNull { it.ip == first }
            val preferredOk = r0 != null && (r0.verified || !canConfirm)
            HealthStats.recordRound(true, preferredOk)
            log("$host → ${chosen.take(3).joinToString("/")}  [${results.size}/${usable.size} 可用，$confirmText，$rateText$src$borrowText]")
            log("  $host 来源：DoH ${fromDoh.size} / 系统 ${fromSystem.size} / 公共 ${fromPublic.size} / 池 ${pool.snapshot(family).size}")
        } else {
            // 记负缓存：10 秒内同类查询直接走"回退上游"，不再重探这一轮。
            negatives[host] = System.currentTimeMillis()
            HealthStats.recordRound(false, false)
            log("$host 无可用候选（DoH ${fromDoh.size} / 上游 ${fromSystem.size} / 池 ${pool.snapshot(family).size}），${Profiles.negativeMs / 1000} 秒内不重探，直接走上游")
        }
        return chosen
    }

    /**
     * 对握手最快的几个候选做一次定量下载测速，把实测吞吐写回结果。
     * 测速失败（null）不淘汰该 IP——它握手是通的，只是这一轮没测出速率。
     */
    private suspend fun measureRate(host: String, results: MutableList<Prober.Result>, family: Family) =
        coroutineScope {
            if (results.size < 2) return@coroutineScope  // 只有一个候选时排序没有意义，省掉这一轮流量
            val top = results.sortedBy { it.scoreMs }.take(Profiles.rateCandidates)
            top.map { old ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val again = prober.probeRate(host, old.ip, family, rateBytesFor(old))
                        if (again != null && (again.verified || !old.verified)) {
                            val idx = results.indexOfFirst { it === old }
                            if (idx >= 0) results[idx] = again
                        }
                    }
                }
            }.awaitAll()
        }

    private suspend fun probeAll(host: String, ips: List<String>, family: Family): MutableList<Prober.Result> =
        coroutineScope {
            ips.map { ip ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        prober.probe(host, ip, family).also { r ->
                            if (r == null) {
                                blacklist[key(host, ip)] = System.currentTimeMillis() + BLACKLIST_MS
                            }
                        }
                    }
                }
            }.awaitAll().filterNotNull().toMutableList()
        }

    /** 服务侧循环调用：同步 meta（内部 6 小时节流）+ 强制刷新预热域名。 */
    suspend fun refreshWarm() {
        meta.sync(pool)
        for (h in Profiles.warmHosts) {
            cache.remove(h)
            runCatching { resolve(h) }
        }
    }

    /**
     * 只补刷指定域名（stale-while-revalidate 的后台那半）。
     * 不跑 [refreshWarm] 那一整套：过期的是这一个域名，没必要为它重探六个域名。
     */
    suspend fun refreshHosts(hosts: List<String>) {
        if (hosts.isEmpty()) return
        for (h in hosts) {
            cache.remove(h)
            runCatching { resolve(h) }
        }
    }

    /** 网络切换（WiFi ↔ 4G）后调用：所有旧测速结论都作废。 */
    fun onNetworkChanged() {
        cache.clear()
        blacklist.clear()
        negatives.clear()
        staleHosts.clear()
        log("网络变更，清空 IP 缓存与假边缘拉黑表")
    }

    suspend fun syncMeta(force: Boolean = false) {
        meta.sync(pool, force)
    }

    fun cacheSize(): Int = cache.size

    /**
     * 测速该读多少字节：按探测阶段（2KB 指纹）实测出来的速率分档。
     *
     * 32KB 是给"值得区分快慢"的链路用的。慢链路上 32KB 要读好几秒、还大概率超时，
     * 测出来的是"超时"而不是"慢"，等于白花 32KB；这类链路给 8KB 就足够排出先后。
     * 这一档是净省流量：慢网省 3/4，中速省一半，只有真快的链路才照旧读 32KB。
     */
    private fun rateBytesFor(r: Prober.Result): Int = when {
        r.rateKbps <= 0 -> 16 * 1024
        r.rateKbps < 150 -> 8 * 1024
        r.rateKbps < 800 -> 16 * 1024
        else -> Profiles.rateProbeBytes
    }

    /** 按 /24 把前两条错开；后面的顺序原样保留。 */
    private fun reorderDiverse(ips: List<String>): List<String> {
        if (ips.size < 2) return ips
        val out = ArrayList<String>(ips.size)
        out.add(ips[0])
        val first24 = subnet24(ips[0])
        val second = ips.firstOrNull { subnet24(it) != first24 }
        if (second != null) out.add(second)
        for (ip in ips) if (!out.contains(ip)) out.add(ip)
        return out
    }

    private fun subnet24(ip: String): String {
        val i = ip.lastIndexOf('.')
        return if (i > 0) ip.substring(0, i) else ip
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
        /** 过期宽限：过期后这么久内仍用旧答案应答，同时后台补刷。 */
        private const val GRACE_MS = 60_000L

        private const val RETRY_TTL_MS = 10_000L

        private const val BLACKLIST_MS = 15L * 60 * 1000

        /** 测速轮的独立预算，不受 DNS 应答预算约束。 */
        private const val RATE_BUDGET_MS = 2500L
    }
}
