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
 * 线程安全：内部一把锁。调用点在 DNS 工作线程与后台探测协程之间来回切，不能裸奔。
 */
class IpQueue(private val capacity: Int = DEFAULT_CAPACITY) {

    private val byHost = HashMap<String, ArrayDeque<String>>()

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
            val q = byHost[host]
            // 先去重再整段前插：重复项若留在原位置，顺序会被"先摘后插"搅乱。
            val incoming = ips.distinct()
            // 队头已经是这批地址、顺序也一样 → 什么都没变，直接返回
            if (q != null && q.size >= incoming.size &&
                incoming.indices.all { q[it] == incoming[it] }
            ) {
                return false
            }
            val queue = q ?: ArrayDeque<String>().also { byHost[host] = it }
            for (ip in incoming) queue.remove(ip)
            for (ip in incoming.asReversed()) queue.addFirst(ip)
            while (queue.size > capacity) queue.removeLast()
            return true
        }
    }

    /** 队头优先的完整队列；读取不改变顺序。 */
    fun peek(host: String): List<String> = synchronized(byHost) {
        byHost[host]?.toList() ?: emptyList()
    }

    fun size(host: String): Int = synchronized(byHost) { byHost[host]?.size ?: 0 }

    /** 全部域名 → 队头优先的队列快照，用于落盘。 */
    fun snapshot(): Map<String, List<String>> = synchronized(byHost) {
        byHost.mapValues { it.value.toList() }
    }

    companion object {
        /** 每个域名最多留几条历史可用 IP。 */
        const val DEFAULT_CAPACITY = 10
    }
}
