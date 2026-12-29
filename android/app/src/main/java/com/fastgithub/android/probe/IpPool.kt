package com.fastgithub.android.probe

import com.fastgithub.android.core.Family
import java.util.concurrent.ConcurrentHashMap

/**
 * 按族隔离的候选 IP 池。
 *
 * 三个来源，按可信度从高到低参与探测（都要测速，测不过就淘汰）：
 *  1. 内置种子：GitHub 公开的常用边缘地址，冷启动时避免"一个候选都没有"
 *  2. /meta 官方网段抽样：每 6 小时同步一次
 *  3. DoH 临时结果：每次真实查询顺带收集
 *
 * 关键约束：**池子按族隔离**。把主站 IP 混进 codeload 族会选到假边缘。
 */
class IpPool {

    private val learned = ConcurrentHashMap<Family, MutableSet<String>>()

    init {
        for ((f, ips) in SEEDS) {
            val set = ConcurrentHashMap.newKeySet<String>()
            set.addAll(ips)
            learned[f] = set
        }
    }

    fun add(family: Family, ips: Collection<String>) {
        if (ips.isEmpty()) return
        val set = learned.getOrPut(family) { ConcurrentHashMap.newKeySet() }
        for (ip in ips) {
            if (isUsable(ip)) {
                set.add(ip)
                // 每族上限，防止长期运行无限膨胀
                if (set.size > MAX_PER_FAMILY) {
                    val it = set.iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
            }
        }
    }

    fun snapshot(family: Family): List<String> =
        learned[family]?.toList() ?: emptyList()

    private fun isUsable(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        var first = -1
        for ((i, s) in parts.withIndex()) {
            val v = s.toIntOrNull() ?: return false
            if (v !in 0..255) return false
            if (i == 0) first = v
        }
        if (first == 10 || first == 127 || first == 0 || first >= 224) return false
        if (first == 192 && parts[1] == "168") return false
        if (first == 172 && (parts[1].toIntOrNull() ?: 0) in 16..31) return false
        return true
    }

    companion object {
        private const val MAX_PER_FAMILY = 64

        /**
         * 内置种子。
         *
         * 说明：这些是 GitHub 长期使用的边缘地址段（140.82.x 主站/API、185.199.108-111
         * 用户内容与 Pages）。它们只是"待测候选"，不可用会被探测淘汰并拉黑 15 分钟，
         * 因此个别地址失效不影响整体。
         */
        private val SEEDS: Map<Family, List<String>> = mapOf(
            Family.WEB to listOf(
                "140.82.112.3", "140.82.113.3", "140.82.114.3", "140.82.121.3",
                "20.205.243.166", "20.27.177.113",
            ),
            Family.API to listOf(
                "140.82.112.5", "140.82.113.5", "20.205.243.168",
            ),
            Family.CODELOAD to listOf(
                "140.82.112.9", "140.82.113.9", "20.205.243.165",
            ),
            Family.UPLOADS to listOf(
                "140.82.112.9", "140.82.113.9", "20.205.243.165",
            ),
            Family.RAW to listOf(
                "185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133",
            ),
            Family.ASSETS to listOf(
                "185.199.108.154", "185.199.109.154", "185.199.110.154", "185.199.111.154",
            ),
            Family.PAGES to listOf(
                "185.199.108.153", "185.199.109.153", "185.199.110.153", "185.199.111.153",
            ),
        )
    }
}
