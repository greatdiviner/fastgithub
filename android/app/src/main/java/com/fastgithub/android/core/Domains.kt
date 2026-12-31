package com.fastgithub.android.core

/**
 * GitHub 域名族。
 *
 * 分族的理由：同一个 IP 在不同族里可能表现为"能连但返回错误站点"的假边缘，
 * 因此候选池、探测缓存、假边缘拉黑都必须按族隔离，不能跨族复用。
 */
enum class Family(val label: String, val rule: HttpRule?) {
    /**
     * 主站与网页族：GET / 只取前 2KB，期望 2xx/3xx/429，并且响应体要像首页。
     */
    WEB(
        "web",
        HttpRule(
            method = "GET",
            path = "/",
            accept = { it in 200..399 || it == 429 },
            range = "bytes=0-2047",
            needles = listOf("<!DOCTYPE", "<html"),
        )
    ),

    /**
     * API：GET /rate_limit。
     *
     * 换掉原来的 /meta 不是为了换路径，而是为了不消耗速率配额：
     * /rate_limit 是 GitHub 官方唯一"不计入限制"的端点，而未认证配额只有 60 次/小时，
     * 探测打在 /meta 上几分钟就会被 403 干净（表现就是 API 族莫名 0 个可用、退回 DoH）。
     */
    API(
        "api",
        HttpRule(
            method = "GET",
            path = "/rate_limit",
            accept = { it == 200 || it == 429 },
            needles = listOf("\"resources\""),
        )
    ),

    /** 源码归档：用真实归档路径 HEAD，仅 200/429 视为正常，301/302/404 都是假边缘 */
    CODELOAD(
        "codeload",
        HttpRule(
            method = "HEAD",
            path = "/octocat/Hello-World/zip/refs/heads/master",
            accept = { it == 200 || it == 429 },
        )
    ),

    /** 上传：POST / 返回 301 或 5xx 视为假边缘 */
    UPLOADS("uploads", HttpRule(method = "POST", path = "/", accept = { !(it == 301 || it >= 500) })),

    /** 用户内容 / 头像 / camo：只做 TLS 校验，不因根路径状态码误杀 */
    RAW("raw", null),

    /** 静态资源 CDN */
    ASSETS("assets", null),

    /** Pages */
    PAGES("pages", null),
}

/**
 * 族级 HTTP 响应层校验规则。
 *
 * @param range 请求带的 Range 头，用于"只下前几 KB"；null 表示不带。
 * @param needles 响应体必须命中的内容指纹（大小写不敏感）。
 *                为空表示该族没有可比对的内容：状态行通过即视为坐实。
 */
class HttpRule(
    val method: String,
    val path: String,
    val accept: (Int) -> Boolean,
    val range: String? = null,
    val needles: List<String> = emptyList(),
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

    /**
     * 主域名：用户真正要打开的那个站点。
     *
     * 它的选路结果是"锁定"的判据——主域名一旦测出可用 IP，只要网络没变就不再重探、
     * 不再切换（见 [com.fastgithub.android.dns.Accelerator.isLocked]）。
     */
    const val MAIN_HOST = "github.com"

    /** 服务启动 / 换网 / 手动刷新时主动探测的域名。主域名排第一。 */
    val warmHosts: List<String> = listOf(
        MAIN_HOST,
        "api.github.com",
        "codeload.github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "github.githubassets.com",
    )
}
