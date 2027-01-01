package com.fastgithub.android.core

/**
 * 「同一个客户端在很短时间里又把同一个域名问了一遍」→ 换一段候选。
 *
 * 为什么需要它：本应用只接管 DNS，看不到 TCP 握手成不成功，**没有直接的失败反馈**。
 * 唯一可用的信号就是重问——用户点刷新、客户端自己重试时，DNS 请求会再来一次。
 * 拿着同一个坏 IP 再问一遍毫无意义，所以在第二次重问时把候选换成"上次没给过的那一段"。
 *
 * 语义边界（这几点决定了它不会伤到"网络不变不换 IP"的承诺）：
 *  - **不改队列**：历史可用 IP 队列原样，这里只是"这一次从队列的哪一段起头"；
 *  - **不探测**：整段逻辑零流量，纯重排；
 *  - **按客户端隔离**：判定键是 `(客户端源 IP, 域名)`，别人的刷新不影响你的答案；
 *  - **第一次重复不动**：多进程、多标签页、Go/NDK 自带 resolver 都会各问一次，那是误报，不该被冤枉；
 *  - **自纠正**：换对了客户端就不再问，指针停住；换错了它继续问，指针继续往后走；走完一圈回队头。
 *
 * 线程安全：内部一把锁（DNS 有 4 个工作线程）。
 */
class AnswerBatch(
    private val windowMs: Long = REPEAT_WINDOW_MS,
    private val maxClients: Int = MAX_CLIENTS,
) {

    /** 一次应答的决策结果，附带可打日志的信息。 */
    data class Decision(
        /** 这次要发出去的 IP（已按 [AnswerPlan] 切片）。 */
        val ips: List<String>,
        /** 是否因为重问而换了段。 */
        val rotated: Boolean = false,
        /** 是否已经把整池都发过一遍、刚回到队头。 */
        val wrapped: Boolean = false,
        /** 这个窗口内该客户端一共问了几次。 */
        val repeats: Int = 1,
        /** 换段后的起点（0 表示队头）。 */
        val cursor: Int = 0,
    )

    private class State(
        var cursor: Int = 0,
        var repeats: Int = 0,
        var lastAt: Long = 0L,
        var wrappedLogged: Boolean = false,
    )

    private val states = object : LinkedHashMap<String, State>(64, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State>): Boolean =
            size > maxClients
    }

    /**
     * @param full 这一次的完整候选（队列视图 + 兜底地址，已按优先级排好）
     * @param now 当前毫秒时间戳（可注入，便于测试）
     */
    fun decide(
        clientIp: String,
        host: String,
        full: List<String>,
        now: Long,
        v6: Boolean = false,
    ): Decision {
        val first = AnswerPlan.slice(full, v6)
        if (clientIp.isEmpty() || full.isEmpty()) return Decision(first)
        synchronized(states) {
            // 族也进 key：同一个客户端问 A 和 AAAA 是两件事，指针不能互相带跑
            val key = clientIp + "|" + host + if (v6) "|6" else ""
            val st = states[key]
            if (st == null || now - st.lastAt > windowMs) {
                states[key] = State(cursor = 0, repeats = 1, lastAt = now)
                return Decision(first)
            }
            st.lastAt = now
            st.repeats++
            // 窗口内第 1 次重问（累计第 2 次查询）：仍给同一批——多进程 / 多标签页各问一次是常态
            if (st.repeats <= 2) return Decision(first, repeats = st.repeats)
            val size = first.size.coerceAtLeast(1)
            st.cursor += size
            if (st.cursor >= full.size) {
                st.cursor = 0
                val wrapped = !st.wrappedLogged
                st.wrappedLogged = true
                return Decision(first, wrapped = wrapped, repeats = st.repeats)
            }
            val next = AnswerPlan.slice(AnswerPlan.rotate(full, st.cursor), v6)
            return Decision(next, rotated = true, repeats = st.repeats, cursor = st.cursor)
        }
    }

    /** 队列被新探测更新后，这个域名（两族）的指针都回队头（新结论优先）。 */
    fun resetHost(host: String) = synchronized(states) {
        states.keys.removeAll { it == host || it.endsWith("|" + host) || it.contains("|" + host + "|") }
    }

    /** 换网 / 手动刷新：这批观测状态整体作废。 */
    fun clear() = synchronized(states) { states.clear() }

    fun size(): Int = synchronized(states) { states.size }

    companion object {
        /** 重问窗口：我们回的 TTL 是 60 秒，10 秒内重问基本就是"刚才没连上"。 */
        const val REPEAT_WINDOW_MS = 10_000L

        /** 状态表上限：客户端多、域名多也不能无限长。 */
        const val MAX_CLIENTS = 256
    }
}
