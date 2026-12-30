package com.fastgithub.android.core

/**
 * 探测档位：按"当前网络是否计费"自动切，用户不用手动开关。
 *
 * - [LEAN]：蜂窝（以及计费 WiFi 热点）。这一档的目标是"一轮预热的字节数砍半以上"，
 *   代价是排序精度略降、IP 结论更新略慢。
 * - [STANDARD]：不限量的 WiFi / 有线。保持原有强度。
 *
 * 三端（Android / Windows / Linux）同一张参数表，改任何一项都要三端同步。
 */
enum class Profile(val label: String) {
    LEAN("省流量"),
    STANDARD("标准"),
}

/** 当前档位 + 各档参数。所有参数只在 [Accelerator] 与 [WarmScheduler] 里读，不散落。 */
object Profiles {

    @Volatile
    var current: Profile = Profile.STANDARD

    val isLean: Boolean get() = current == Profile.LEAN

    /** 当前档位的 k=v 键值：日志里统一写 mode=lean / mode=standard。 */
    val modeKey: String get() = if (current == Profile.LEAN) "lean" else "standard"

    /**
     * 用户在 WiFi / 有线下的"省流量模式"选择：打开则钉死在省流量档。
     * 移动网络（蜂窝 / 计费热点）无论此开关如何都只能是省流量档；
     * 这个开关只影响 WiFi / 有线（热点 / 5G CPE 可能被判成不限量，需要手动钉住）。
     */
    @Volatile
    var forceLean: Boolean = false
        private set

    fun setForceLean(on: Boolean) {
        forceLean = on
        if (on) set(Profile.LEAN)
    }

    /** 一轮探测最多取多少个候选。 */
    val maxCandidates: Int get() = if (isLean) 12 else 16

    /** 定量测速挑几个候选（并发测速会互相抢带宽）。 */
    val rateCandidates: Int get() = if (isLean) 2 else 3

    /** 测速字节上限；实际字节还要再按探测阶段实测带宽分档。 */
    val rateProbeBytes: Int get() = if (isLean) 16 * 1024 else 24 * 1024

    /** 跨族借用的上限（仅在失败路径触发）。 */
    val borrowMax: Int get() = if (isLean) 2 else 3

    /** 活跃期预热间隔。 */
    val activeIntervalMs: Long get() = if (isLean) 5 * 60_000L else 90_000L

    /** IP 缓存有效期。 */
    val ttlMs: Long get() = if (isLean) 180_000L else 120_000L

    /** 负缓存（探测全灭后多久不再重探）。 */
    val negativeMs: Long get() = if (isLean) 30_000L else 10_000L

    /** 预热哪些域名：省流量档只预热最核心的 3 个。 */
    val warmHosts: List<String>
        get() = if (isLean) listOf("github.com", "api.github.com", "raw.githubusercontent.com") else Domains.warmHosts

    // ---- 轮换复验（Android 1.0.19 / Linux 1.0.12 / macOS 1.0.13）----
    // 旧做法：每轮到点就把整池候选全量重探一遍、再给最快的几个各下一遍 32KB 测速。
    // 已经坐实的结论在几分钟内是稳定的：每轮只需复验首选 + 轮换几条最老的 + 少量探索。

    /** 一条"已坐实"结论可以信多久（超过就安排轮换复验）。 */
    val confirmTtlMs: Long get() = if (isLean) 8 * 60_000L else 5 * 60_000L

    /** 每轮最多复验几条已坐实结论（含首选那一条）。 */
    val reverifyPerRound: Int get() = if (isLean) 3 else 4

    /** 每轮最多探索几个"还没坐实过"的新候选。 */
    val discoverPerRound: Int get() = if (isLean) 1 else 1

    /** 定量测速结论的有效期：期内不再重复下载 32KB。 */
    val rateTtlMs: Long get() = if (isLean) 15 * 60_000L else 10 * 60_000L

    /** 已坐实数量达到这个数就认为池子够用：探索降到隔轮 1 个，把流量省下来。 */
    const val DISCOVER_HEALTHY = 6

    /**
     * 冷启动第一批探几个：整池 24 个全探一遍是纯浪费——DNS 一次只回 6 条，
     * 探到 6 条坐实就够用了，剩下的等后续几轮的探索慢慢补。标准 8 / 省流量 4。
     */
    val coldStartBatch: Int get() = if (isLean) 4 else 6

    /**
     * 只做 TLS+SAN 校验的族（RAW / ASSETS / PAGES）没有内容指纹可比，结论衰减更慢，
     * 复验周期按 2 倍算。
     */
    fun confirmTtlFor(hasHttpRule: Boolean): Long =
        if (hasHttpRule) confirmTtlMs else confirmTtlMs * 2

    /** 连续这么多轮"首选坐实"之后，活跃期节奏放宽一倍；任何一次失败立刻回到原节奏。 */
    const val HEALTHY_ROUNDS_BEFORE_SLOWDOWN = 3

    /** 切换档位；返回是否真的变了，供调用方打日志。强制省流量期间忽略标准档请求。 */
    fun set(p: Profile): Boolean {
        if (forceLean && p == Profile.STANDARD) return false
        if (current == p) return false
        current = p
        return true
    }

    /**
     * 按实测握手时延给出 DNS 应答预算：慢网（RTT 200ms+）里 900ms 连 TCP+TLS+HTTP 都不够，
     * 会把真可用的 IP 误判为不可用。慢网放宽（最多 2.5s，仍远小于客户端 5s 重试），快网保持 900ms。
     * 只花时间不花字节。
     */
    fun adaptiveBudget(baseMs: Long, ewmaMs: Long): Long {
        if (ewmaMs <= 0L) return baseMs
        val b = 3 * ewmaMs + 400L
        return b.coerceIn(baseMs, 2500L)
    }
}
