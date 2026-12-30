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
    const val SHORT_IDLE_INTERVAL_MS = 5 * 60_000L
    const val LONG_IDLE_INTERVAL_MS = 30 * 60_000L
    const val DEEP_IDLE_INTERVAL_MS = 2 * 60 * 60_000L

    /** 按空闲时长给出下一轮预热的间隔：越久没人用，间隔越长。 */
    fun intervalMs(idleMs: Long): Long = when {
        idleMs < ACTIVE_WINDOW_MS -> ACTIVE_INTERVAL_MS
        idleMs < 15 * 60_000L -> SHORT_IDLE_INTERVAL_MS
        idleMs < 60 * 60_000L -> LONG_IDLE_INTERVAL_MS
        else -> DEEP_IDLE_INTERVAL_MS
    }

    /** 间隔的人话说明，日志用。 */
    fun describe(intervalMs: Long): String = when (intervalMs) {
        in 0 until 60_000L -> "${intervalMs / 1000} 秒"
        ACTIVE_INTERVAL_MS -> "${intervalMs / 60_000L} 分钟"
        SHORT_IDLE_INTERVAL_MS -> "5 分钟"
        LONG_IDLE_INTERVAL_MS -> "30 分钟"
        else -> "2 小时"
    }
}
