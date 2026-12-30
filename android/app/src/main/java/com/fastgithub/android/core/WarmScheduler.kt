package com.fastgithub.android.core

/**
 * 预热节奏：只在"真的有人在用 GitHub"时才按 60 秒一轮重测。
 *
 * 为什么必须按需：一轮全量预热要对 6 个域名各跑一遍候选探测 + 定量测速，
 * 量级在数百 KB 到 1MB（实测一轮 ~700KB）。后台常驻、每 60 秒一轮，
 * 一天就是上 GB 的流量——对流量敏感的用户完全不可接受，而其中绝大多数探测
 * 发生在根本没有 GitHub 请求的时段，纯浪费。
 *
 * 判定只用一个信号：上层最近一次查询 GitHub 域名是什么时候（[Accelerator.noteDemand]）。
 */
object WarmScheduler {

    /** 视为"正在使用"的窗口：最近 3 分钟内有真实查询，就维持活跃档间隔。 */
    const val ACTIVE_WINDOW_MS = 3 * 60_000L

    /** 活跃期间隔：标准档 60 秒，省流量档 5 分钟（见 [Profiles.activeIntervalMs]）。 */
    val ACTIVE_INTERVAL_MS: Long get() = Profiles.activeIntervalMs

    /**
     * 活跃期的实际间隔：连续多轮"首选坐实"之后放宽一倍（60→120 秒 / 300→600 秒），
     * 任何一次失败立刻回到原节奏。链路稳定时少探一半，出问题时灵敏度不受影响。
     */
    val activeIntervalNowMs: Long
        get() = if (HealthStats.healthyStreak() >= Profiles.HEALTHY_ROUNDS_BEFORE_SLOWDOWN)
            ACTIVE_INTERVAL_MS * 2 else ACTIVE_INTERVAL_MS
    const val SHORT_IDLE_INTERVAL_MS = 5 * 60_000L
    const val LONG_IDLE_INTERVAL_MS = 30 * 60_000L
    const val DEEP_IDLE_INTERVAL_MS = 2 * 60 * 60_000L

    /** 按空闲时长给出下一轮预热的间隔：越久没人用，间隔越长。 */
    fun intervalMs(idleMs: Long, throttled: Boolean = false): Long {
        val base = when {
            idleMs < ACTIVE_WINDOW_MS -> activeIntervalNowMs
            idleMs < 15 * 60_000L -> SHORT_IDLE_INTERVAL_MS
            idleMs < 60 * 60_000L -> LONG_IDLE_INTERVAL_MS
            else -> DEEP_IDLE_INTERVAL_MS
        }
        // 被限流时把间隔拉到 3 倍（封顶 2 小时）：这时候"少探一轮"比"探得准"更重要，
        // 而且已坐实的结论还能继续用，用户无感。
        val paced = if (throttled) minOf(base * 3, DEEP_IDLE_INTERVAL_MS) else base
        return jitter(paced)
    }

    /**
     * 节奏抖动 ±15%：探测请求不要永远踩在同一秒上。
     * 多设备共享同一个出口（办公室/校园 WiFi）时，锁步探测会叠成一道突发流量，
     * 这类突发最容易被 CDN 判成爬虫。抖动只改"什么时候探"，不改"探多少"。
     */
    fun jitter(ms: Long): Long = (ms * (0.85 + Math.random() * 0.30)).toLong()

    /** 间隔的人话说明，日志用。 */
    fun describe(intervalMs: Long): String = when {
        // 放宽后的 120 秒 / 600 秒也要说得出来，所以按量级通用描述，不逐个枚举常量
        intervalMs < 60_000L -> "${intervalMs / 1000} 秒"
        intervalMs < 60 * 60_000L -> "${intervalMs / 60_000L} 分钟"
        else -> "${intervalMs / (60 * 60_000L)} 小时"
    }
}
