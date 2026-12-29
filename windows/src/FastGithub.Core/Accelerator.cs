using System.Collections.Concurrent;
using FastGithub.Core.Dns;
using FastGithub.Core.Probe;

namespace FastGithub.Core;

/// <summary>
/// 加速决策中枢：候选收集 → 并发探测 → 按族排名 → 缓存。
/// 缓存命中即返回；未命中时先做一次完整探测，之后由 60 秒预热循环维持新鲜度。
/// </summary>
public sealed class Accelerator : IDisposable
{
    private const int ProbeParallel = 12;
    private const int MaxCandidates = 24;
    private const int TtlMs = 60_000;
    private const int RetryTtlMs = 30_000;
    private const long BlacklistMs = 15L * 60 * 1000;

    /// <summary>定量测速只对握手最快的这几个做：并发测速会互相抢带宽，12 个一起测等于测出“分配后的份额”。</summary>
    private const int RateCandidates = 4;

    /// <summary>测速字节数：32KB 足够跨过 TCP 慢启动，再大就变成替用户预下载了。</summary>
    private const int RateProbeBytes = 32 * 1024;

    private sealed record Entry(List<string> Ips, long At, int TtlMs);

    private readonly DohClient _doh = new();
    private readonly Prober _prober = new();
    private readonly GithubMeta _meta = new();
    private readonly SemaphoreSlim _probeGate = new(ProbeParallel);
    private readonly ConcurrentDictionary<string, Entry> _cache = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, SemaphoreSlim> _hostLocks = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, long> _blacklist = new(StringComparer.OrdinalIgnoreCase);
    private readonly Action<string> _log;

    public IpPool Pool { get; } = new();

    /// <summary>
    /// 最近一次"上层真的来问 GitHub 域名"的时刻。预热节奏只看它：
    /// 活跃（3 分钟内有人问）按 60 秒一轮；空闲逐级退避到 5 分钟 / 30 分钟 / 2 小时。
    /// </summary>
    private long _lastDemandAt = Environment.TickCount64;
    private volatile bool _warmRequested = true;

    /// <summary>上层来查加速域名时调用（每次 DNS 查询，不是预热自己）。</summary>
    public void NoteDemand()
    {
        var now = Environment.TickCount64;
        var prev = Interlocked.Read(ref _lastDemandAt);
        Interlocked.Exchange(ref _lastDemandAt, now);
        // 从空闲被唤醒：用户又开始用了，立刻补一轮，别等退避间隔到点
        if (now - prev >= WarmScheduler.ActiveWindowMs) _warmRequested = true;
    }

    public long IdleMs => Environment.TickCount64 - Interlocked.Read(ref _lastDemandAt);

    /// <summary>取出并清除"需要立刻预热"的标志。</summary>
    public bool ConsumeWarmRequest()
    {
        if (!_warmRequested) return false;
        _warmRequested = false;
        return true;
    }

    public Accelerator(Action<string> log) => _log = log ?? (_ => { });

    public async Task<List<string>> ResolveAsync(string host, CancellationToken ct = default)
    {
        var family = Domains.FamilyOf(host);
        if (family == null) return new List<string>();

        if (TryGetFresh(host, out var hit)) return hit;

        var gate = _hostLocks.GetOrAdd(host, _ => new SemaphoreSlim(1, 1));
        await gate.WaitAsync(ct);
        try
        {
            if (TryGetFresh(host, out var again)) return again;
            return await ComputeAsync(host, family.Value, ct);
        }
        finally
        {
            gate.Release();
        }
    }

    /// <summary>在预算内尝试解析；超时则退回已有缓存（哪怕过期），再退空。</summary>
    public async Task<List<string>> ResolveWithinAsync(string host, int budgetMs)
    {
        using var cts = new CancellationTokenSource(budgetMs);
        try
        {
            var r = await ResolveAsync(host, cts.Token);
            if (r.Count > 0) return r;
        }
        catch (OperationCanceledException)
        {
            // 预算用完，往下走回退
        }
        return _cache.TryGetValue(host, out var e) ? e.Ips : new List<string>();
    }

    private async Task<List<string>> ComputeAsync(string host, Family family, CancellationToken ct)
    {
        List<string> fromDoh;
        try
        {
            fromDoh = await _doh.QueryAsync(host, DnsCodec.TypeA, ct);
        }
        catch (Exception e)
        {
            _log($"{host} 的 DoH 查询失败：{e.Message}");
            fromDoh = new List<string>();
        }
        if (fromDoh.Count > 0) Pool.Add(family, fromDoh);

        var candidates = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        void AddRange(IEnumerable<string> src)
        {
            foreach (var ip in src) if (seen.Add(ip)) candidates.Add(ip);
        }
        AddRange(fromDoh);
        AddRange(Pool.Snapshot(family));
        if (_cache.TryGetValue(host, out var prev)) AddRange(prev.Ips);

        var usable = new List<string>();
        foreach (var ip in candidates)
        {
            if (usable.Count >= MaxCandidates) break;
            if (!IsBlacklisted(host, ip)) usable.Add(ip);
        }

        var results = await ProbeAllAsync(host, usable, family, ct);

        // 握手快 ≠ 下载快：跨洲低 RTT 的边缘可能是拥挤的小水管，反过来也成立。
        // 所以对握手最快的几个候选再跑一轮定量下载，用实测吞吐重排。
        await MeasureRateAsync(host, results, family);

        // 排序优先级：内容坐实 > 实测吞吐 > 握手时延。
        // 之前“不把 verified 前置”的结论在这里被推翻是有条件的：那时手里只有握手数据，
        // 前置会让慢 300ms 的边缘压过明显更快的；现在有实测吞吐，真能下载且真快的就该排第一。
        var ranked = results
            .OrderByDescending(r => r.Verified)
            .ThenByDescending(r => r.RateKbps)
            .ThenBy(r => r.ScoreMs)
            .Select(r => r.Ip)
            .ToList();

        // 全部探测失败时退回未测速的 DoH 结果：宁可慢，也不要让用户完全打不开。
        var chosen = ranked.Count > 0 ? ranked : fromDoh;
        if (chosen.Count > 0)
        {
            _cache[host] = new Entry(chosen, Now, results.Count == 0 ? RetryTtlMs : TtlMs);
            var confirmed = results.Count(r => r.Verified);
            var best = results.Where(r => r.RateKbps > 0).OrderByDescending(r => r.RateKbps).FirstOrDefault();
            var rateText = best == null ? "未测速" : $"最快 {best.RateKbps} kbps";
            _log($"{host} → {string.Join("/", chosen.Take(3))}  [{results.Count}/{usable.Count} 可用，内容确认 {confirmed}，{rateText}]");
        }
        else
        {
            _log($"{host} 无可用候选（DoH 与种子池均失败）");
        }
        return chosen;
    }

    private async Task<List<ProbeResult>> ProbeAllAsync(string host, List<string> ips, Family family, CancellationToken ct)
    {
        var tasks = ips.Select(async ip =>
        {
            await _probeGate.WaitAsync(ct);
            try
            {
                var r = await _prober.ProbeAsync(host, ip, family, ct: ct);
                if (r == null) _blacklist[Key(host, ip)] = Now + BlacklistMs;
                return r;
            }
            finally
            {
                _probeGate.Release();
            }
        }).ToArray();

        var all = await Task.WhenAll(tasks);
        return all.Where(r => r != null).Select(r => r!).ToList();
    }

    /// <summary>
    /// 对握手最快的几个候选做一次定量下载测速，把实测吞吐写回结果。
    /// 只挑 RateCandidates 个、小并发跑：并发测速会互相抢带宽，全体一起测毫无意义。
    /// 测速失败（null）不淘汰该 IP——它的握手是通的，只是这一轮没测出速率。
    /// </summary>
    private async Task MeasureRateAsync(string host, List<ProbeResult> results, Family family)
    {
        if (results.Count < 2) return; // 只有一个候选时排序没有意义，省掉这一轮流量

        // 测速用独立预算，不跟着 DNS 应答预算（900ms）一起被取消：
        // 那点时间连 TCP+TLS 都紧张，再加 4 个 32KB 下载必然超时。
        // 超预算时 DNS 先按握手顺序应答，60 秒预热循环会在后台把顺序修正过来。
        using var cts = new CancellationTokenSource(2500);
        var ct = cts.Token;

        var top = results.OrderBy(r => r.ScoreMs).Take(RateCandidates).ToList();
        var measured = await Task.WhenAll(top.Select(async old =>
        {
            await _probeGate.WaitAsync(ct);
            try
            {
                var again = await _prober.ProbeAsync(host, old.Ip, family, rateBytes: RateProbeBytes, ct: ct);
                return (Old: old, Again: again);
            }
            finally
            {
                _probeGate.Release();
            }
        }));

        foreach (var (old, again) in measured)
        {
            if (again == null) continue;
            // 别把已经坐实的降级成没坐实（测速轮可能因为读得快、没读够而没拿到指纹）
            if (!again.Verified && old.Verified) continue;
            var idx = results.IndexOf(old);
            if (idx >= 0) results[idx] = again;
        }
    }

    /// <summary>预热循环：同步官方网段（内部 6h 节流）+ 强制刷新热点域名。</summary>
    public async Task RefreshWarmAsync(CancellationToken ct = default)
    {
        await _meta.SyncAsync(Pool, false, _log, ct);
        foreach (var h in Domains.WarmHosts)
        {
            if (ct.IsCancellationRequested) return;
            _cache.TryRemove(h, out _);
            try
            {
                await ResolveAsync(h, ct);
            }
            catch (OperationCanceledException)
            {
                return;
            }
            catch (Exception e)
            {
                _log($"{h} 预热失败：{e.Message}");
            }
        }
    }

    public Task SyncMetaAsync(bool force = false, CancellationToken ct = default)
        => _meta.SyncAsync(Pool, force, _log, ct);

    /// <summary>网络切换后所有测速结论作废。</summary>
    public void InvalidateCache()
    {
        _cache.Clear();
        _blacklist.Clear();
        _log("已清空 IP 缓存与假边缘拉黑表");
    }

    /// <summary>
    /// 网络变化后的完整动作：作废旧结论 + 立刻在新网络上重测热点域名。
    ///
    /// 只清缓存是不够的——那只是把重算推迟到下一次用户查询；而换网后的第一分钟正是
    /// 用户最容易感知"慢"的时刻，必须主动把新出口下的最快 IP 测出来。
    /// </summary>
    public async Task OnNetworkChangedAsync(CancellationToken ct = default)
    {
        InvalidateCache();
        try
        {
            await RefreshWarmAsync(ct);
        }
        catch (OperationCanceledException)
        {
        }
    }

    public int CachedHostCount => _cache.Count;

    private bool TryGetFresh(string host, out List<string> ips)
    {
        ips = null;
        if (_cache.TryGetValue(host, out var e) && Now - e.At < e.TtlMs)
        {
            ips = e.Ips;
            return true;
        }
        return false;
    }

    private bool IsBlacklisted(string host, string ip)
    {
        if (!_blacklist.TryGetValue(Key(host, ip), out var until)) return false;
        if (until < Now)
        {
            _blacklist.TryRemove(Key(host, ip), out _);
            return false;
        }
        return true;
    }

    private static string Key(string host, string ip) => host + "|" + ip;

    private static long Now => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

    public void Dispose()
    {
        _doh.Dispose();
        _probeGate.Dispose();
    }
}
