package com.fastgithub.android.core

import android.content.Context
import java.util.Locale

/**
 * 连通率账本：把"我们这一层能控制的那部分"真正测出来。
 *
 * 为什么必须有它：说"连通率 99.99%"没有意义，除非它是个能被数出来的数。
 * 端到端的"打开 GitHub 成功率"里混着 GitHub 自身故障与环境封锁（不归我们管），
 * 所以这里只统计**可控层**：每一轮探测给出的**首选 IP 有没有被坐实**。
 *
 * 四条计数：
 * - [rounds]   探测轮次总数（每跑完一次 compute 算一轮）；
 * - [served]   其中有给出答案的轮次；
 * - [preferredOk] 其中**首选 IP 本轮被坐实**（有内容指纹的族：指纹命中 + 证书 SAN 对；
 *              无内容指纹的族：通过 TLS + SAN）的轮次；
 * - 首选可用率 = preferredOk / served。
 *
 * 零流量：全部取自本来就要做的探测结果，不额外发一个包。
 */
object HealthStats {

    private const val PREF = "fastgithub_health"
    private const val K_ROUNDS = "rounds"
    private const val K_SERVED = "served"
    private const val K_PREF_OK = "pref_ok"

    /** 落盘节流：每 60 秒或每 200 轮写一次。 */
    private const val SAVE_INTERVAL_MS = 60_000L
    private const val SAVE_ROUNDS = 200L

    private val lock = Any()
    private var app: Context? = null
    private var rounds = 0L
    private var served = 0L
    private var prefOk = 0L
    /** 连续多少轮"首选坐实"；任何一次失败清零。只为决定预热节奏要不要放宽。 */
    private var streak = 0
    private var lastSaved = 0L
    private var lastSaveAt = 0L

    fun init(ctx: Context) {
        synchronized(lock) {
            if (app != null) return
            app = ctx.applicationContext
            val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            rounds = sp.getLong(K_ROUNDS, 0L).coerceAtLeast(0L)
            served = sp.getLong(K_SERVED, 0L).coerceAtLeast(0L)
            prefOk = sp.getLong(K_PREF_OK, 0L).coerceAtLeast(0L)
            lastSaved = rounds
            lastSaveAt = System.currentTimeMillis()
        }
    }

    /** 记一轮探测结果。served=false 表示这一轮一个可用候选都没有。 */
    fun recordRound(servedNow: Boolean, preferredOk: Boolean) {
        val save = synchronized(lock) {
            rounds++
            if (servedNow && preferredOk) streak++ else streak = 0
            if (servedNow) {
                served++
                if (preferredOk) prefOk++
            }
            val now = System.currentTimeMillis()
            val due = rounds - lastSaved >= SAVE_ROUNDS || now - lastSaveAt >= SAVE_INTERVAL_MS
            if (due) {
                lastSaved = rounds
                lastSaveAt = now
            }
            due
        }
        if (save) persist()
    }

    /** 连续多少轮"首选坐实"。[WarmScheduler] 用它决定是否放宽活跃期节奏。 */
    fun healthyStreak(): Int = synchronized(lock) { streak }

    fun totalRounds(): Long = synchronized(lock) { rounds }

    fun servedRounds(): Long = synchronized(lock) { served }

    fun preferredOkRounds(): Long = synchronized(lock) { prefOk }

    /** 首选可用率（0..1）；还没有样本时返回 -1。 */
    fun preferredRate(): Double = synchronized(lock) {
        if (served <= 0L) -1.0 else prefOk.toDouble() / served.toDouble()
    }

    /** 人话："99.97%"；无样本时 "—"。 */
    fun preferredRateText(): String {
        val r = preferredRate()
        if (r < 0) return "—"
        // 99.99 这种数字用两位小数会看不出差别，保留 4 位；再高也是 100.00%
        return String.format(Locale.US, "%.4f%%", r * 100.0)
    }

    fun reset() {
        synchronized(lock) {
            rounds = 0L
            served = 0L
            prefOk = 0L
            // 连带清连续健康轮次，否则清账后第一轮就可能触发降频
            streak = 0
            lastSaved = 0L
            lastSaveAt = System.currentTimeMillis()
        }
        persist()
    }

    private fun persist() {
        val ctx = app ?: return
        val r: Long
        val s: Long
        val p: Long
        synchronized(lock) {
            r = rounds
            s = served
            p = prefOk
            lastSaved = rounds
            lastSaveAt = System.currentTimeMillis()
        }
        runCatching {
            ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putLong(K_ROUNDS, r)
                .putLong(K_SERVED, s)
                .putLong(K_PREF_OK, p)
                .apply()
        }
    }
}
