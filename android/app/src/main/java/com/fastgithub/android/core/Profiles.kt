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

    /** 一轮探测最多取多少个候选。 */
    val maxCandidates: Int get() = if (isLean) 12 else 24

    /** 定量测速挑几个候选（并发测速会互相抢带宽）。 */
    val rateCandidates: Int get() = if (isLean) 2 else 4

    /** 测速字节上限；实际字节还要再按探测阶段实测带宽分档。 */
    val rateProbeBytes: Int get() = if (isLean) 16 * 1024 else 32 * 1024

    /** 跨族借用的上限（仅在失败路径触发）。 */
    val borrowMax: Int get() = if (isLean) 2 else 4

    /** 活跃期预热间隔。 */
    val activeIntervalMs: Long get() = if (isLean) 5 * 60_000L else 60_000L

    /** IP 缓存有效期。 */
    val ttlMs: Long get() = if (isLean) 180_000L else 120_000L

    /** 负缓存（探测全灭后多久不再重探）。 */
    val negativeMs: Long get() = if (isLean) 30_000L else 10_000L

    /** 预热哪些域名：省流量档只预热最核心的 3 个。 */
    val warmHosts: List<String>
        get() = if (isLean) listOf("github.com", "api.github.com", "raw.githubusercontent.com") else Domains.warmHosts

    /** 切换档位；返回是否真的变了，供调用方打日志。 */
    fun set(p: Profile): Boolean {
        if (current == p) return false
        current = p
        return true
    }
}
