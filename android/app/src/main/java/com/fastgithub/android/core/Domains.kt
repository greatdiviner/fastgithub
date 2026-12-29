package com.fastgithub.android.core

/**
 * GitHub 域名族。
 *
 * 分族的理由：同一个 IP 在不同族里可能表现为"能连但返回错误站点"的假边缘，
 * 因此候选池、探测缓存、假边缘拉黑都必须按族隔离，不能跨族复用。
 */
enum class Family(val label: String, val rule: HttpRule?) {
    /** 主站与网页族：GET / 期望 2xx/3xx/429 */
    WEB("web", HttpRule("GET", "/") { it in 200..399 || it == 429 }),

    /** API：GET /meta 期望 2xx/429（避免错误边缘把 /meta 301 到主站） */
    API("api", HttpRule("GET", "/meta") { it == 200 || it == 429 }),

    /** 源码归档：用真实归档路径 HEAD，仅 200/429 视为正常，301/302/404 都是假边缘 */
    CODELOAD(
        "codeload",
        HttpRule("HEAD", "/octocat/Hello-World/zip/refs/heads/master") { it == 200 || it == 429 }
    ),

    /** 上传：POST / 返回 301 或 5xx 视为假边缘 */
    UPLOADS("uploads", HttpRule("POST", "/") { !(it == 301 || it >= 500) }),

    /** 用户内容 / 头像 / camo：只做 TLS 校验，不因根路径状态码误杀 */
    RAW("raw", null),

    /** 静态资源 CDN */
    ASSETS("assets", null),

    /** Pages */
    PAGES("pages", null),
}

/** 族级 HTTP 响应层校验规则。 */
class HttpRule(
    val method: String,
    val path: String,
    val accept: (Int) -> Boolean,
)

object Domains {

    private val exact: Map<String, Family> = mapOf(
        "github.com" to Family.WEB,
        "www.github.com" to Family.WEB,
        "gist.github.com" to Family.WEB,
        "githubstatus.com" to Family.WEB,
        "api.github.com" to Family.API,
        "codeload.github.com" to Family.CODELOAD,
        "uploads.github.com" to Family.UPLOADS,
        "objects.githubusercontent.com" to Family.RAW,
        "github.githubassets.com" to Family.ASSETS,
    )

    /** 后缀规则，按长度降序匹配，长后缀优先。 */
    private val suffixes: List<Pair<String, Family>> = listOf(
        ".githubusercontent.com" to Family.RAW,
        ".githubassets.com" to Family.ASSETS,
        ".github.io" to Family.PAGES,
    ).sortedByDescending { it.first.length }

    fun familyOf(rawHost: String): Family? {
        val host = rawHost.trim().trimEnd('.').lowercase()
        if (host.isEmpty()) return null
        exact[host]?.let { return it }
        for ((suffix, family) in suffixes) {
            if (host.endsWith(suffix)) return family
        }
        return null
    }

    /** 服务启动后主动预热的域名。 */
    val warmHosts: List<String> = listOf(
        "github.com",
        "api.github.com",
        "codeload.github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "github.githubassets.com",
    )
}
