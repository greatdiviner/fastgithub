namespace FastGithub.Core;

/// <summary>探测档位：按"当前网络是否计费"自动切，用户不用手动开关。</summary>
public enum Profile
{
    /// <summary>蜂窝（以及计费热点）：目标是一轮预热字节数砍半以上，代价是排序精度略降。</summary>
    Lean,
    /// <summary>不限量的 WiFi / 有线：保持原有强度。</summary>
    Standard,
}

/// <summary>
/// 两档参数表。与 Android / Linux 逐项一致，改任何一项都要三端同步。
/// 所有参数只在这里定义，Accelerator / WarmScheduler 只读不写。
/// </summary>
public static class Profiles
{
    private static volatile Profile _current = Profile.Standard;

    public static Profile Current => _current;

    public static bool IsLean => _current == Profile.Lean;

    public static string LabelOf(Profile p) => p == Profile.Lean ? "省流量" : "标准";

    /// <summary>切档位时的日志出口（MainForm 启动时接上 AppLog）。</summary>
    public static Action<string> Log { get; set; } = _ => { };

    /// <summary>一轮探测最多取几个候选。</summary>
    public static int MaxCandidates => IsLean ? 12 : 24;

    /// <summary>定量测速挑几个候选。</summary>
    public static int RateCandidates => IsLean ? 2 : 4;

    /// <summary>测速字节上限；实际字节还要再按探测阶段实测带宽分档。</summary>
    public static int RateProbeBytes => IsLean ? 16 * 1024 : 32 * 1024;

    /// <summary>跨族借用上限（仅在失败路径触发）。</summary>
    public static int BorrowMax => IsLean ? 2 : 4;

    /// <summary>活跃期预热间隔。</summary>
    public static long ActiveIntervalMs => IsLean ? 5 * 60_000L : 60_000L;

    /// <summary>IP 缓存有效期。</summary>
    public static int TtlMs => IsLean ? 180_000 : 120_000;

    /// <summary>负缓存（探测全灭后多久不再重探）。</summary>
    public static int NegativeMs => IsLean ? 30_000 : 10_000;

    /// <summary>预热哪些域名：省流量档只预热最核心的 3 个。</summary>
    public static IReadOnlyList<string> WarmHosts => IsLean
        ? new[] { "github.com", "api.github.com", "raw.githubusercontent.com" }
        : Domains.WarmHosts;

    /// <summary>切换档位；返回是否真的变了。</summary>
    public static bool Set(Profile p)
    {
        if (_current == p) return false;
        _current = p;
        return true;
    }
}
