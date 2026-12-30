namespace FastGithub.Core;

/// <summary>
/// 预热节奏：只在"真的有人在用 GitHub"时才按 60 秒一轮重测。
///
/// 为什么必须按需：一轮全量预热要对 6 个域名各跑一遍候选探测 + 定量测速，
/// 量级在数百 KB 到 1MB。后台常驻、每 60 秒一轮，一天就是上 GB 的流量——
/// 而其中绝大多数探测发生在根本没有 GitHub 请求的时段，纯浪费。
///
/// 判定只用一个信号：上层最近一次查询 GitHub 域名是什么时候（Accelerator.NoteDemand）。
/// </summary>
public static class WarmScheduler
{
    /// <summary>视为"正在使用"的窗口：最近 3 分钟内有真实查询，就维持活跃档间隔。</summary>
    public const long ActiveWindowMs = 3 * 60_000L;

    /// <summary>活跃期间隔：标准档 60 秒，省流量档 5 分钟（见 Profiles.ActiveIntervalMs）。</summary>
    public static long ActiveIntervalMs => Profiles.ActiveIntervalMs;
    public const long ShortIdleIntervalMs = 5 * 60_000L;
    public const long LongIdleIntervalMs = 30 * 60_000L;
    public const long DeepIdleIntervalMs = 2 * 60 * 60_000L;

    /// <summary>
    /// 活跃期的实际间隔：连续多轮"首选坐实"之后放宽一倍（60→120 秒 / 300→600 秒），
    /// 任何一次失败立刻回到原节奏。链路稳定时少探一半，出问题时灵敏度不受影响。
    /// </summary>
    public static long ActiveIntervalNowMs =>
        HealthStats.HealthyStreak >= Profiles.HealthyRoundsBeforeSlowdown
            ? ActiveIntervalMs * 2
            : ActiveIntervalMs;

    /// <summary>
    /// 按空闲时长给出下一轮预热的间隔：越久没人用，间隔越长。
    /// throttled 为真（对端在限流我们）时间隔拉到 3 倍、封顶 2 小时：
    /// 这时候"少探一轮"比"探得准"重要，已坐实结论还能继续用，用户无感。
    /// </summary>
    public static long IntervalMs(long idleMs, bool throttled = false)
    {
        var @base = idleMs < ActiveWindowMs ? ActiveIntervalNowMs
            : idleMs < 15 * 60_000L ? ShortIdleIntervalMs
            : idleMs < 60 * 60_000L ? LongIdleIntervalMs
            : DeepIdleIntervalMs;
        if (throttled) @base = Math.Min(@base * 3, DeepIdleIntervalMs);
        return Jitter(@base);
    }

    /// <summary>
    /// 节奏抖动 ±15%：探测请求不要永远踩在同一秒上。
    /// 多设备共享同一个出口（办公室/校园 WiFi）时，锁步探测会叠成一道突发流量，
    /// 这类突发最容易被 CDN 判成爬虫。抖动只改"什么时候探"，不改"探多少"。
    /// </summary>
    public static long Jitter(long ms) => (long)(ms * (0.85 + Random.Shared.NextDouble() * 0.30));

    /// <summary>间隔的人话说明，日志用（放宽后的 120 秒 / 600 秒也要说得出来）。</summary>
    public static string Describe(long intervalMs)
    {
        if (intervalMs < 60_000L) return $"{intervalMs / 1000} 秒";
        var minutes = intervalMs / 60_000L;
        return minutes < 60 ? $"{minutes} 分钟" : $"{minutes / 60} 小时";
    }
}
