package com.fastgithub.android.core

/**
 * 应答形状的纯换算：**这一次按什么顺序、把队列里的哪些地址发给客户端**。
 *
 * 1.0.35 起的口径只有两条：
 *
 *  - **条数 = 队列里有的全给**（每族最多 [MAX_ANSWERS] 条，与 [IpQueue.DEFAULT_CAPACITY] 一致）。
 *    不再切片、不再为了"省条数"砍掉后半段：队列里每一条都真探通过，多给一条就是多一条活路。
 *  - **顺序 = streak 优先 → 队头优先**。条数给满之后顺序反而更重要：curl / git 只认第一条，
 *    浏览器 Happy Eyeballs 只用前两条，谁排在最前面决定了绝大多数连接的成败。
 *
 * v4 与 v6 各按各的队列给（同一个域名两队、互不占位），条数与顺序规则完全相同。
 * 512 字节的 UDP 上限仍然够：10 条 AAAA 也才 12 + 问题段 + 10×28 ≈ 320 字节。
 */
object AnswerPlan {

    /** 每族一次应答最多给几条：与队列容量对齐——队列里有几条就给几条。 */
    const val MAX_ANSWERS = IpQueue.DEFAULT_CAPACITY

    /** 队列全给：去重（保持首次出现的位置），最多 [MAX_ANSWERS] 条。 */
    fun order(ips: List<String>): List<String> =
        if (ips.size <= MAX_ANSWERS) ips.distinct() else ips.distinct().take(MAX_ANSWERS)

    /**
     * 本轮一条都没坐实时（探测全灭 / 被限流 / 只有没过校验的候选）的兜底顺序。
     * 只用于"队列里一条都没有"的域名——队列非空时直接把整条队列发出去，不再拼接解析器答案。
     *
     * 历史可用 IP 队列排在**所有解析器答案之前**：队列里的每一条都真的探通过，
     * 而被污染的系统解析器正是"连不上的那个地址"的来源。最坏情况只是多给几条可能不通的地址，
     * 客户端会按序回退；现状则是把一个大概率同样不通的污染答案排在最前。
     *
     * @param history 历史队列（streak 优先，可来自上一个网络）
     * @param unmatched 本轮探到但没坐实的结果
     */
    fun fallback(
        history: List<String>,
        unmatched: List<String>,
        system: List<String>,
        public: List<String>,
        doh: List<String>,
    ): List<String> = (history + unmatched + system + public + doh).distinct()

    /** 覆盖了几个不同的 /24。 */
    fun subnets(ips: List<String>): Int = ips.map { subnet24(it) }.toHashSet().size

    /**
     * 族内"同一个机房段"的键：IPv4 取 /24（前三段），IPv6 取 /64（前四组）。
     *
     * 为什么 v6 是 /64：一台 /64 里的地址由同一个边缘节点服务，抗"整段一起挂"看的是 /64 数，
     * 不是地址条数——和 v4 用 /24 的道理完全一样。
     */
    fun subnet24(ip: String): String {
        if (ip.contains(':')) {
            val g = expandV6(ip) ?: return ip
            // 必须按数值规整成 4 位十六进制：`::1` 与 `0:0:0:1` 是同一个地址，
            // 直接比字符串会把同一个 /64 当成两段，段数统计就虚高了。
            return g.take(4).map { String.format("%04x", it) }.joinToString(":")
        }
        val i = ip.lastIndexOf('.')
        return if (i > 0) ip.substring(0, i) else ip
    }

    /** 把一份混合地址列表按族拆开：返回 (IPv4, IPv6)。 */
    fun splitByFamily(ips: List<String>): Pair<List<String>, List<String>> {
        val v4 = ArrayList<String>(ips.size)
        val v6 = ArrayList<String>(ips.size)
        for (ip in ips) if (ip.contains(':')) v6.add(ip) else v4.add(ip)
        return v4 to v6
    }

    /** 把 `::` 压缩写法展开成 8 组；解析不了就返回 null（调用方原样当一段）。 */
    private fun expandV6(ip: String): List<Int>? {
        val core = ip.substringBefore('%')
        val dbl = core.indexOf("::")
        val head: List<String>
        val tail: List<String>
        if (dbl >= 0) {
            head = core.substring(0, dbl).split(':').filter { it.isNotEmpty() }
            tail = core.substring(dbl + 2).split(':').filter { it.isNotEmpty() }
        } else {
            head = core.split(':').filter { it.isNotEmpty() }
            tail = emptyList()
        }
        val total = head.size + tail.size
        if (total > 8 || (dbl < 0 && total != 8)) return null
        val fill = 8 - total
        val groups = head + List(fill) { "0" } + tail
        // 只接受纯十六进制组；IPv4 内嵌写法（::ffff:1.2.3.4）直接放弃，由调用方原样当一段
        return groups.map { it.toIntOrNull(16) ?: return null }
    }
}
