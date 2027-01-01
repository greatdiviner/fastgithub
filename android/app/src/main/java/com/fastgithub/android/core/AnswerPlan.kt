package com.fastgithub.android.core

/**
 * 应答切片的纯换算：**这一次到底把队列里的哪几条、按什么顺序发给客户端**。
 *
 * 两条约束同时成立才有意义：
 *
 *  - **条数**：默认 [BASE_ANSWERS] 条。给得再多也不涨连通率——多数客户端只用前 1–2 条
 *    （curl / git 取第一条，浏览器 Happy Eyeballs 用前两条），而给满整个队列反而会让
 *    "客户端手里有一堆地址、试完才回来重问"，把"重复查询 = 失败"这个唯一的反馈信号拖没了。
 *  - **独立 /24 数**：抗"同一机房整段挂掉"的能力取决于覆盖几个不同 /24，不取决于条数。
 *    所以切片先取 [BASE_ANSWERS] 条，若覆盖不足 [MIN_SUBNETS] 个段，才继续往后扩到 [HARD_MAX]。
 *
 * [rotate] 用于"同一客户端短时间内重复查询"：从队列的下一段起头，把上次没给过的地址先给出去。
 */
object AnswerPlan {

    /** 一次应答默认给几条 A 记录。 */
    const val BASE_ANSWERS = 6

    /** 为了凑够独立 /24 数，最多放宽到几条。 */
    const val HARD_MAX = 8

    /** 至少要覆盖几个不同 /24。 */
    const val MIN_SUBNETS = 3

    /**
     * 按"先保 /24 覆盖面、再省条数"的规则切片。
     *
     * @param order 已按优先级排好的候选（队头/streak 优先）
     */
    fun slice(
        order: List<String>,
        base: Int = BASE_ANSWERS,
        hard: Int = HARD_MAX,
        minSubnets: Int = MIN_SUBNETS,
    ): List<String> {
        if (order.size <= base) return order
        val head = order.take(base)
        if (subnets(head) >= minSubnets) return head
        // 前 6 条挤在 1–2 个段里：继续往后取，直到够段或到硬上限
        for (n in base + 1..minOf(hard, order.size)) {
            val cand = order.take(n)
            if (subnets(cand) >= minSubnets) return cand
        }
        return order.take(minOf(hard, order.size))
    }

    /** 从 [cursor] 起头环形展开（越界自动回卷）。 */
    fun rotate(order: List<String>, cursor: Int): List<String> {
        if (order.isEmpty()) return order
        val c = ((cursor % order.size) + order.size) % order.size
        if (c == 0) return order
        return order.drop(c) + order.take(c)
    }

    /**
     * 本轮一条都没坐实时（探测全灭 / 被限流 / 只有没过校验的候选）的兜底顺序。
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

    /** 与 dns/Accelerator 里的实现保持同一口径：IPv4 取前三段；非 IPv4 原样当一段。 */
    fun subnet24(ip: String): String {
        val i = ip.lastIndexOf('.')
        return if (i > 0) ip.substring(0, i) else ip
    }
}
