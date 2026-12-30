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
/// 两档参数表。与 Android / Linux / macOS 逐项一致，改任何一项都要四端同步。
/// 所有参数只在这里定义，Accelerator / WarmScheduler 只读不写。
/// </summary>
public static class Profiles
{
    private static volatile Profile _current = Profile.Standard;

    public static Profile Current => _current;

    public static bool IsLean => _current == Profile.Lean;

    /// <summary>
    /// 用户在 WiFi / 有线下的"省流量模式"选择：打开则钉死在省流量档。
    /// 移动网络（WWAN 蜂窝）无论此开关如何都只能是省流量档；
    /// 这个开关只影响 WiFi / 有线（手机热点 / 5G CPE 会被当成 WiFi，需要手动钉住）。
    /// </summary>
    public static bool ForceLean { get; private set; }

    public static void SetForceLean(bool on)
    {
        ForceLean = on;
        if (on) Set(Profile.Lean);
    }

    public static string LabelOf(Profile p) => p == Profile.Lean ? "省流量" : "标准";

    /// <summary>当前档位的 k=v 键值：日志里统一写 mode=lean / mode=standard。</summary>
    public static string ModeKey => Current == Profile.Lean ? "lean" : "standard";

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

    // ---- 轮换复验（Windows 1.0.13 / Linux 1.0.12 / macOS 1.0.13 / Android 1.0.20）----
    // 旧做法：每轮到点就把整池候选全量重探一遍、再给最快的几个各下一遍 32KB 测速。
    // 已经坐实的结论在几分钟内是稳定的：每轮只需复验首选 + 轮换几条最老的 + 少量探索。

    /// <summary>一条"已坐实"结论可以信多久（超过就安排轮换复验）。</summary>
    public static int ConfirmTtlMs => IsLean ? 8 * 60_000 : 5 * 60_000;

    /// <summary>每轮最多复验几条已坐实结论（含首选那一条）。</summary>
    public static int ReverifyPerRound => IsLean ? 3 : 6;

    /// <summary>每轮最多探索几个"还没坐实过"的新候选。</summary>
    public static int DiscoverPerRound => IsLean ? 1 : 2;

    /// <summary>定量测速结论的有效期：期内不再重复下载 32KB。</summary>
    public static int RateTtlMs => IsLean ? 15 * 60_000 : 10 * 60_000;

    /// <summary>已坐实数量达到这个数就认为池子够用：探索降到隔轮 1 个，把流量省下来。</summary>
    public const int DiscoverHealthy = 6;

    /// <summary>
    /// 冷启动第一批探几个：整池 24 个全探一遍是纯浪费——DNS 一次只回 6 条，
    /// 探到 6 条坐实就够用了，剩下的等后续几轮探索慢慢补。标准 8 / 省流量 4。
    /// </summary>
    public static int ColdStartBatch => IsLean ? 4 : 8;

    /// <summary>
    /// 只做 TLS+SAN 校验的族（RAW / ASSETS / PAGES / HEAD 类）没有内容指纹可比，
    /// 结论衰减更慢，复验周期按 2 倍算——省下来的是每轮几条 TLS 握手。
    /// </summary>
    public static int ConfirmTtlFor(bool hasHttpRule) => hasHttpRule ? ConfirmTtlMs : ConfirmTtlMs * 2;

    /// <summary>连续这么多轮"首选坐实"之后，活跃期节奏放宽一倍；任何一次失败立刻回到原节奏。</summary>
    public const int HealthyRoundsBeforeSlowdown = 3;

    /// <summary>切换档位；返回是否真的变了。强制省流量期间忽略标准档请求。</summary>
    public static bool Set(Profile p)
    {
        if (ForceLean && p == Profile.Standard) return false;
        if (_current == p) return false;
        _current = p;
        return true;
    }

    /// <summary>
    /// 按实测握手时延给出 DNS 应答预算：慢网（RTT 200ms+）里 900ms 连 TCP+TLS+HTTP 都不够，
    /// 会把真可用的 IP 误判为不可用。慢网放宽（最多 2.5s，仍远小于客户端 5s 重试），快网保持 900ms。
    /// 只花时间不花字节。
    /// </summary>
    public static long AdaptiveBudget(long baseMs, long ewmaMs)
    {
        if (ewmaMs <= 0L) return baseMs;
        var b = 3 * ewmaMs + 400L;
        return Math.Clamp(b, baseMs, 2500L);
    }
}