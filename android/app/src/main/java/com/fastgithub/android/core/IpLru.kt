package com.fastgithub.android.core

/**
 * 每个域名的"可用 IP"队列（LRU，队头最新）。
 *
 * 目的：一次新探测只应该**补充**结论，而不该把历史上已经坐实的地址丢掉——
 * 上次能用、这次没探到的地址，往往只是"这轮没轮到它"，不是"它坏了"。
 *
 * 规则（刻意保持简单，好推理）：
 *  - 插入：本轮探测到的可用 IP 按"从好到差"整段提到队头，段内保持先后；已存在的先摘掉再插，天然去重。
 *  - 读取：**不改变顺序**。访问一个地址不代表它变新，顺序只由插入决定（真 LRU 会用读改写顺序，
 *    这里故意不这么做：队头必须稳定是"最近一轮探到的最优地址"，翻历史不能把它挤下去）。
 *  - 容量：每个域名最多 [capacity] 条，超出从队尾淘汰（最久没被探到的先走）。
 *
 * 线程安全：内部一把锁。调用点在 DNS 工作线程与后台探测协程之间来回切，不能裸奔。
 */
class IpLru(private val capacity: Int = 10) {

    private val byHost = HashMap<String, ArrayDeque<String>>()

    init {
        require(capacity > 0) { "capacity 必须为正数" }
    }

    /**
     * 记下一轮探测到的可用 IP（按从好到差排好序）。
     *
     * 整段提到队头而不是逐条 `addFirst`：逐条会把段内顺序反过来，
     * 队头变成"本轮最差的那个"，选路立刻就偏了。
     */
    fun note(host: String, ips: List<String>) {
        if (ips.isEmpty()) return
        synchronized(byHost) {
            val q = byHost.getOrPut(host) { ArrayDeque() }
            // 先去重再整段前插：重复项若留在原位置，顺序会被"先摘后插"搅乱。
            val incoming = ips.distinct()
            for (ip in incoming) q.remove(ip)
            for (ip in incoming.asReversed()) q.addFirst(ip)
            while (q.size > capacity) q.removeLast()
        }
    }

    /** 队头优先的完整队列；读取不改变顺序。 */
    fun peek(host: String): List<String> = synchronized(byHost) {
        byHost[host]?.toList() ?: emptyList()
    }

    fun size(host: String): Int = synchronized(byHost) { byHost[host]?.size ?: 0 }

    /** 网络切换 / 用户手动重置时清空：换了网，旧地址的结论不再成立。 */
    fun clear() = synchronized(byHost) { byHost.clear() }

    companion object {
        /** 每个域名最多留几条历史可用 IP。 */
        const val DEFAULT_CAPACITY = 10
    }
}
