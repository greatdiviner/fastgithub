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
        // 排序仍以 tcp+tls 的握手耗时为准：内容校验只是"坐实可用"，不是"更快"。
        // 把 verified 前置会让一个刚能读通但慢 300ms 的边缘压过明显更快的候选，得不偿失。
        var ranked = results.OrderBy(r => r.ScoreMs).Select(r => r.Ip).ToList();

        // 全部探测失败时退回未测速的 DoH 结果：宁可慢，也不要让用户完全打不开。
        var chosen = ranked.Count > 0 ? ranked : fromDoh;
        if (chosen.Count > 0)
        {
            _cache[host] = new Entry(chosen, Now, results.Count == 0 ? RetryTtlMs : TtlMs);
            var confirmed = results.Count(r => r.Verified);
            _log($"{host} → {string.Join("/", chosen.Take(3))}  [{results.Count}/{usable.Count} 可用，内容确认 {confirmed}]");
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
