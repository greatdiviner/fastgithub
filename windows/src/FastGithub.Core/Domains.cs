namespace FastGithub.Core;

/// <summary>GitHub 域名族。候选池、测速结果、假边缘拉黑都按族隔离，不能跨族复用。</summary>
public enum Family
{
    /// <summary>主站与网页族</summary>
    Web,
    /// <summary>api.github.com</summary>
    Api,
    /// <summary>codeload.github.com（源码归档）</summary>
    Codeload,
    /// <summary>uploads.github.com</summary>
    Uploads,
    /// <summary>*.githubusercontent.com / objects（只验 TLS）</summary>
    Raw,
    /// <summary>*.githubassets.com（只验 TLS）</summary>
    Assets,
    /// <summary>*.github.io（只验 TLS）</summary>
    Pages,
}

/// <summary>族级 HTTP 响应层校验规则：用来识别"TCP 通、TLS 通，但返回错误站点"的假边缘。</summary>
public sealed class HttpRule
{
    public string Method { get; }
    public string Path { get; }
    public Func<int, bool> Accept { get; }

    public HttpRule(string method, string path, Func<int, bool> accept)
    {
        Method = method;
        Path = path;
        Accept = accept;
    }

    /// <summary>是否需要带 Content-Length: 0（POST 用）。</summary>
    public bool NeedsEmptyBody => Method.Equals("POST", StringComparison.OrdinalIgnoreCase);
}

public static class Domains
{
    private static readonly Dictionary<string, Family> Exact = new(StringComparer.OrdinalIgnoreCase)
    {
        ["github.com"] = Family.Web,
        ["www.github.com"] = Family.Web,
        ["gist.github.com"] = Family.Web,
        ["githubstatus.com"] = Family.Web,
        ["api.github.com"] = Family.Api,
        ["codeload.github.com"] = Family.Codeload,
        ["uploads.github.com"] = Family.Uploads,
        ["objects.githubusercontent.com"] = Family.Raw,
        ["github.githubassets.com"] = Family.Assets,
    };

    /// <summary>后缀规则，按长度降序匹配，长后缀优先。</summary>
    private static readonly (string Suffix, Family Family)[] Suffixes =
    {
        (".githubusercontent.com", Family.Raw),
        (".githubassets.com", Family.Assets),
        (".github.io", Family.Pages),
    };

    private static readonly Dictionary<Family, HttpRule> Rules = new()
    {
        [Family.Web] = new HttpRule("GET", "/", c => (c >= 200 && c <= 399) || c == 429),
        // /rate_limit 是 GitHub 官方唯一"不计入速率限制配额"的端点。
        // 未认证配额只有 60 次/小时，把探测打在 /meta 上几分钟就会被 403 干净
        // （表现就是 API 族莫名其妙 0 个可用、退回 DoH）。
        [Family.Api] = new HttpRule("GET", "/rate_limit", c => c == 200 || c == 429),
        [Family.Codeload] = new HttpRule("HEAD", "/octocat/Hello-World/zip/refs/heads/master", c => c == 200 || c == 429),
        [Family.Uploads] = new HttpRule("POST", "/", c => !(c == 301 || c >= 500)),
        // 以下三族只验 TLS
        [Family.Raw] = null,
        [Family.Assets] = null,
        [Family.Pages] = null,
    };

    public static Family? FamilyOf(string rawHost)
    {
        if (string.IsNullOrWhiteSpace(rawHost)) return null;
        var host = rawHost.Trim().TrimEnd('.').ToLowerInvariant();
        if (host.Length == 0) return null;

        if (Exact.TryGetValue(host, out var family)) return family;

        foreach (var (suffix, f) in Suffixes)
        {
            if (host.EndsWith(suffix, StringComparison.OrdinalIgnoreCase)) return f;
        }
        return null;
    }

    public static HttpRule RuleOf(Family family) => Rules.TryGetValue(family, out var r) ? r : null;

    /// <summary>服务启动后主动预热的域名。</summary>
    public static readonly IReadOnlyList<string> WarmHosts = new[]
    {
        "github.com",
        "api.github.com",
        "codeload.github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "github.githubassets.com",
    };
}
