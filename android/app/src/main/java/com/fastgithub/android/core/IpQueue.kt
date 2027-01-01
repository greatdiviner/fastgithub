package com.fastgithub.android.core

/**
 * 每个域名的"历史可用 IP"队列。
 *
 * 目的：一次新探测只应该**补充**结论，而不该把历史上已经坐实的地址丢掉——
 * 上次能用、这次没探到的地址，往往只是"这轮没轮到它"，不是"它坏了"。
 *
 * **它不是 LRU**：读取/命中都不会把元素往前挪。顺序只由**插入**决定，
 * 所以队头永远是"最后一批被探到的可用地址里最优的那几个"，不会因为被访问过就变成"最热"。
 * 语义上更接近"按最后一次被探到的时间排序的去重队列"（insertion-recency queue）：
 *
 *  - 插入：本轮探测到的可用 IP 按"从好到差"整段提到队头，已存在的先摘掉再插（天然去重），
 *    段内保持先后顺序；
 *  - 读取：**不改变顺序**；
 *  - 容量：每个域名最多 [capacity] 条，**只有插入才会淘汰**——超出时从队尾（最久没被探到的）丢掉；
 *  - 清空：没有任何"因为换网 / 刷新 / 失败"而整体清空的入口，历史只靠插入自然沉降。
 *    进程被系统杀掉时内存队列当然会没，落盘的那份会在下次启动时重新灌回来。
 *
 * 另外每条地址带一个**连续坐实轮数**（[streakOf]）：本轮探到 +1、本轮缺席 −1，封顶 [MAX_STREAK]。
 * 队列顺序回答"最近一批里谁快"，streak 回答"谁一直活着"——前者适合会换地址重试的客户端，
 * 后者适合只认第一条的客户端（curl / git / 部分 Java 实现）。
 * streak 只放内存、不落盘：重启后靠新一轮探测重新长起来，不会把几小时前的信任带进来。
 *
 * 线程安全：内部一把锁。调用点在 DNS 工作线程与后台探测协程之间来回切，不能裸奔。
 */
class IpQueue(private val capacity: Int = DEFAULT_CAPACITY) {

    private val byHost = HashMap<String, ArrayDeque<String>>()

    /** host → ip → 连续坐实轮数。缺失视为 0。 */
    private val streaks = HashMap<String, HashMap<String, Int>>()

    init {
        require(capacity > 0) { "capacity 必须为正数" }
    }

    /**
     * 记下一轮探测到的可用 IP（按从好到差排好序）。
     *
     * 整段提到队头而不是逐条 `addFirst`：逐条会把段内顺序反过来，
     * 队头变成"本轮最差的那个"，选路立刻就偏了。
     *
     * @return 队列是否**真的变了**（顺序或内容）。调用方据此决定要不要落盘——
     *         探测一轮接一轮，绝大多数轮次的结果跟队头一模一样，那种情况没必要写文件。
     */
    fun note(host: String, ips: List<String>): Boolean {
        if (ips.isEmpty()) return false
        synchronized(byHost) {
            val incoming = ips.distinct()
            // streak 先更新：即使队列顺序没变，"又坐实了一轮"也是事实，不能被下面的提前 return 漏记。
            val st = streaks.getOrPut(host) { HashMap() }
            for (ip in incoming) st[ip] = minOf(MAX_STREAK, (st[ip] ?: 0) + 1)
            for (k in st.keys.toList()) if (k !in incoming) {
                val v = (st[k] ?: 1) - 1
                if (v <= 0) st.remove(k) else st[k] = v
            }

            val q = byHost[host]
            // 队头已经是这批地址、顺序也一样 → 队列本身没变，不必落盘
            if (q != null && q.size >= incoming.size &&
                incoming.indices.all { q[it] == incoming[it] }
            ) {
                trimStreaks(host, q)
                return false
            }
            val queue = q ?: ArrayDeque<String>().also { byHost[host] = it }
            for (ip in incoming) queue.remove(ip)
            for (ip in incoming.asReversed()) queue.addFirst(ip)
            while (queue.size > capacity) queue.removeLast()
            trimStreaks(host, queue)
            return true
        }
    }

    /** 队头优先的完整队列；读取不改变顺序。 */
    fun peek(host: String): List<String> = synchronized(byHost) {
        byHost[host]?.toList() ?: emptyList()
    }

    /**
     * 应答视图：在"队头优先"的前提下，把**连续坐实轮数高**的地址提前，同 streak 保持队列内原顺序。
     *
     * 只影响"这次按什么顺序发给客户端"，不改队列本身——队列回答的是"最近一批里谁快"，
     * 这里回答的是"谁一直活着"。只认第一条 IP 的客户端（curl / git）靠的就是这一层。
     */
    fun answerOrder(host: String): List<String> = synchronized(byHost) {
        val q = byHost[host]?.toList() ?: return emptyList()
        if (q.size < 2) return q
        val st = streaks[host] ?: return q
        // sortedWith 是稳定排序：streak 相同就保持队头优先的原顺序
        q.sortedWith(compareByDescending { st[it] ?: 0 })
    }

    fun streakOf(host: String, ip: String): Int = synchronized(byHost) {
        streaks[host]?.get(ip) ?: 0
    }

    fun size(host: String): Int = synchronized(byHost) { byHost[host]?.size ?: 0 }

    /** 全部域名 → 队头优先的队列快照，用于落盘。 */
    fun snapshot(): Map<String, List<String>> = synchronized(byHost) {
        byHost.mapValues { it.value.toList() }
    }

    /** 队列里已淘汰的地址不该继续占用 streak 表。 */
    private fun trimStreaks(host: String, queue: ArrayDeque<String>) {
        val st = streaks[host] ?: return
        if (st.isEmpty()) return
        val keep = queue.toHashSet()
        st.keys.retainAll(keep)
    }

    companion object {
        /** 每个域名最多留几条历史可用 IP。 */
        const val DEFAULT_CAPACITY = 10

        /** streak 封顶：到顶后不再加分，让"新探到的更快地址"有机会靠队头顺序顶上去。 */
        const val MAX_STREAK = 4
    }
}
