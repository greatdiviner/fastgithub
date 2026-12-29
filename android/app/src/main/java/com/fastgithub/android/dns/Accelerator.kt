package com.fastgithub.android.dns

import com.fastgithub.android.core.Domains
import com.fastgithub.android.core.Family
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
        val hit = cache[host]
        if (hit != null && System.currentTimeMillis() - hit.at < hit.ttlMs) return hit.ips

        val lock = locks.getOrPut(host) { Mutex() }
        return lock.withLock {
            val again = cache[host]
            if (again != null && System.currentTimeMillis() - again.at < again.ttlMs) {
                again.ips
            } else {
                compute(host, family)
            }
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

        val usable = candidates.filter { !isBlacklisted(host, it) }.take(MAX_CANDIDATES)
        val results = probeAll(host, usable, family)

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
                ttlMs = if (results.isEmpty()) RETRY_TTL_MS else TTL_MS,
            )
            val confirmed = results.count { it.verified }
            val best = results.maxOfOrNull { it.rateKbps } ?: 0
            val rateText = if (best > 0) "最快 $best kbps" else "未测速"
            val src = if (!hasVerified) "，多源兜底" else ""
            log("$host → ${chosen.take(3).joinToString("/")}  [${results.size}/${usable.size} 可用，内容确认 $confirmed，$rateText$src]")
            log("  $host 来源：DoH ${fromDoh.size} / 系统 ${fromSystem.size} / 公共 ${fromPublic.size} / 池 ${pool.snapshot(family).size}")
        } else {
            log("$host 无可用候选（DoH ${fromDoh.size} / 上游 ${fromSystem.size} / 池 ${pool.snapshot(family).size}）")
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
            val top = results.sortedBy { it.scoreMs }.take(RATE_CANDIDATES)
            top.map { old ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val again = prober.probeRate(host, old.ip, family, RATE_PROBE_BYTES)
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
        for (h in Domains.warmHosts) {
            cache.remove(h)
            runCatching { resolve(h) }
        }
    }

    /** 网络切换（WiFi ↔ 4G）后调用：所有旧测速结论都作废。 */
    fun onNetworkChanged() {
        cache.clear()
        blacklist.clear()
        log("网络变更，清空 IP 缓存与假边缘拉黑表")
    }

    suspend fun syncMeta(force: Boolean = false) {
        meta.sync(pool, force)
    }

    fun cacheSize(): Int = cache.size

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
        private const val MAX_CANDIDATES = 24
        /** 单个候选来源最多贡献几条地址，保证多源都有机会进入探测。 */
        private const val SOURCE_QUOTA = 8
        private const val TTL_MS = 60_000L
        private const val RETRY_TTL_MS = 30_000L
        private const val BLACKLIST_MS = 15L * 60 * 1000

        /** 定量测速只对握手最快的这几个做：并发测速会互相抢带宽，全体一起测等于测"分配后的份额"。 */
        private const val RATE_CANDIDATES = 4

        /** 测速字节数：32KB 足够跨过 TCP 慢启动，再大就成了替用户预下载。 */
        private const val RATE_PROBE_BYTES = 32 * 1024

        /** 测速轮的独立预算，不受 DNS 应答预算约束。 */
        private const val RATE_BUDGET_MS = 2500L
    }
}
