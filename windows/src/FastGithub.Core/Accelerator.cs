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

    /// <summary>
    /// 缓存有效期。60s 太短：预热一退避（空闲 5 分钟起）就必然过期，每次查询都要重探一整轮。
    /// 120s 配合 <see cref="GraceMs"/> 的过期宽限，命中率明显变高、重探次数变少。
    /// </summary>
    // 实际上限/有效期等已迁到 Profiles 的两档参数表：LEAN（计费网络）/ STANDARD。
    // 这里只留两档都不变的常量。

    /// <summary>过期宽限：过期后这段时间内仍用旧答案应答，同时后台补刷。</summary>
    private const int GraceMs = 60_000;

    private const int RetryTtlMs = 10_000;

    /// <summary>单个候选来源最多贡献几条地址，保证多源都有机会进入探测。</summary>
    private const int SourceQuota = 8;

    private const long BlacklistMs = 15L * 60 * 1000;

    private sealed record Entry(List<string> Ips, long At, int TtlMs);

    private readonly DohClient _doh = new();
    private readonly Prober _prober = new();
    private readonly GithubMeta _meta = new();
    private readonly SemaphoreSlim _probeGate = new(ProbeParallel);
    private readonly ConcurrentDictionary<string, Entry> _cache = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>负缓存：这个域名刚探过、一个能用的都没有。</summary>
    private readonly ConcurrentDictionary<string, long> _negatives = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>缓存刚过期、等后台补刷的域名（stale-while-revalidate）。</summary>
    private readonly ConcurrentDictionary<string, byte> _stale = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, SemaphoreSlim> _hostLocks = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, long> _blacklist = new(StringComparer.OrdinalIgnoreCase);
    private readonly Action<string> _log;

    public IpPool Pool { get; } = new();

    /// <summary>系统解析器（当前网卡配置的 DNS）：给出"关掉加速时能用的那份答案"。</summary>
    public Func<string, CancellationToken, Task<List<string>>>? SystemResolver { get; set; }

    /// <summary>dig 式公共解析器（明文 53）：补充不同解析器看到的边缘。</summary>
    public Func<string, CancellationToken, Task<List<string>>>? PublicResolver { get; set; }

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

        // 刚过期但还在宽限内：先给旧答案，把域名记进补刷集合
        if (TryGetStale(host, out var old))
        {
            _stale[host] = 0;
            return old;
        }
        if (IsNegative(host)) return new List<string>();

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
        // 三路候选来源必须并发：DNS 应答预算只有 ~1 秒，串行问完（DoH + 系统 + 公共）
        // 冷启动必然超预算、直接回空；并发后总耗时约等于最慢的那一路。
        async Task<List<string>> Safe(Func<Task<List<string>>> f)
        {
            try { return await f() ?? new List<string>(); }
            catch { return new List<string>(); }
        }

        var dohTask = Safe(async () =>
        {
            try { return await _doh.QueryAsync(host, DnsCodec.TypeA, ct); }
            catch (Exception e) { _log($"{host} 的 DoH 查询失败：{e.Message}"); return new List<string>(); }
        });
        var sysTask = SystemResolver != null ? Safe(() => SystemResolver(host, ct)) : Task.FromResult(new List<string>());
        var pubTask = PublicResolver != null ? Safe(() => PublicResolver(host, ct)) : Task.FromResult(new List<string>());
        await Task.WhenAll(dohTask, sysTask, pubTask);

        var fromDoh = dohTask.Result;
        var fromSystem = sysTask.Result;
        var fromPublic = pubTask.Result;
        if (fromDoh.Count > 0) Pool.Add(family, fromDoh);

        // 每个来源单独设配额：否则一个给出 10 条地址的解析器会挤满候选位，
        // 探测名额（MaxCandidates）被它独占，其它来源的地址根本排不上队。
        var candidates = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        void AddQuota(IEnumerable<string> src, int quota)
        {
            var n = 0;
            foreach (var ip in src)
            {
                if (n >= quota) break;
                if (seen.Add(ip)) candidates.Add(ip);
                n++;
            }
        }
        AddQuota(fromDoh, SourceQuota);
        AddQuota(fromSystem, SourceQuota);
        AddQuota(fromPublic, SourceQuota);
        AddQuota(Pool.Snapshot(family), SourceQuota);
        if (_cache.TryGetValue(host, out var prev)) AddQuota(prev.Ips, 4);

        var usable = new List<string>();
        foreach (var ip in candidates)
        {
            if (usable.Count >= Profiles.MaxCandidates) break;
            if (!IsBlacklisted(host, ip)) usable.Add(ip);
        }

        var results = await ProbeAllAsync(host, usable, family, ct);

        // 跨族借用：本族候选为空、或一个都没坐实时，从别的族的地址池借几个按本族规则探。
        // Fastly / Cloudflare 边缘是 anycast + SNI 路由，同一边缘 IP 常同时服务多个族；
        // 只走失败路径、只借 4 个、每条只做 2KB 指纹，成功域名一分钱不多花。
        var borrowed = 0;
        // 只对本族"有内容指纹、能坐实"的族按未坐实触发；
        // RAW / ASSETS / PAGES 只验 TLS + 证书 SAN，永远不会有 Verified，对它们借用等于白花流量。
        var canConfirm = Prober.CanConfirm(family);
        if (usable.Count == 0 || (canConfirm && !results.Any(r => r.Verified)))
        {
            var extra = BorrowIPs(family).Where(ip => !IsBlacklisted(host, ip)).Take(Profiles.BorrowMax).ToList();
            if (extra.Count > 0)
            {
                borrowed = extra.Count;
                results.AddRange(await ProbeAllAsync(host, extra, family, ct));
            }
        }

        // 握手快 ≠ 下载快：跨洲低 RTT 的边缘可能是拥挤的小水管，反过来也成立。
        // 所以对握手最快的几个候选再跑一轮定量下载，用实测吞吐重排。
        await MeasureRateAsync(host, results, family);

        // 排序优先级：内容坐实 > 实测吞吐 > 握手时延。
        // 之前“不把 verified 前置”的结论在这里被推翻是有条件的：那时手里只有握手数据，
        // 前置会让慢 300ms 的边缘压过明显更快的；现在有实测吞吐，真能下载且真快的就该排第一。
        var ranked = ReorderDiverse(results
            .OrderByDescending(r => r.Verified)
            .ThenByDescending(r => r.RateKbps)
            .ThenBy(r => r.ScoreMs)
            .Select(r => r.Ip)
            .ToList());

        // 全部探测失败时退回未测速的 DoH 结果：宁可慢，也不要让用户完全打不开。
        var chosen = ranked.Count > 0 ? ranked : fromDoh;
        if (chosen.Count > 0)
        {
            _cache[host] = new Entry(chosen, Now, results.Count == 0 ? RetryTtlMs : Profiles.TtlMs);
            var confirmed = results.Count(r => r.Verified);
            var best = results.Where(r => r.RateKbps > 0).OrderByDescending(r => r.RateKbps).FirstOrDefault();
            var rateText = best == null ? "未测速" : $"最快 {best.RateKbps} kbps";
            var confirmText = canConfirm ? $"内容确认 {confirmed}" : "仅验 TLS+证书";
            var borrowText = borrowed > 0 ? $"，借用 {borrowed}" : "";
            _negatives.TryRemove(host, out _);
            // 连通率账本：这一轮给出的首选 IP 有没有被坐实（无内容指纹的族=TLS+SAN 通过）
            var firstIp = chosen[0];
            var r0 = results.FirstOrDefault(r => r.Ip == firstIp);
            HealthStats.RecordRound(true, r0 != null && (r0.Verified || !canConfirm));
            _log($"{host} → {string.Join("/", chosen.Take(3))}  [{results.Count}/{usable.Count} 可用，{confirmText}，{rateText}{borrowText}]");
        }
        else
        {
            // 记负缓存：10 秒内同类查询直接走上游转发，不再重探这一轮。
            _negatives[host] = Now;
            HealthStats.RecordRound(false, false);
            _log($"{host} 无可用候选（DoH 与种子池均失败），{Profiles.NegativeMs / 1000} 秒内不重探，直接走上游");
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

        var top = results.OrderBy(r => r.ScoreMs).Take(Profiles.RateCandidates).ToList();
        var measured = await Task.WhenAll(top.Select(async old =>
        {
            await _probeGate.WaitAsync(ct);
            try
            {
                var again = await _prober.ProbeAsync(host, old.Ip, family, rateBytes: RateBytesFor(old), ct: ct);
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
        foreach (var h in Profiles.WarmHosts)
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
        _negatives.Clear();
        _stale.Clear();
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

    private bool TryGetStale(string host, out List<string> ips)
    {
        ips = null;
        if (_cache.TryGetValue(host, out var e) && Now - e.At < e.TtlMs + GraceMs)
        {
            ips = e.Ips;
            return true;
        }
        return false;
    }

    private bool IsNegative(string host)
    {
        if (!_negatives.TryGetValue(host, out var at)) return false;
        if (Now - at >= Profiles.NegativeMs)
        {
            _negatives.TryRemove(host, out _);
            return false;
        }
        return true;
    }

    /// <summary>
    /// 测速该读多少字节：按探测阶段（2KB 指纹）实测速率分档。
    /// 慢链路上读 32KB 要好几秒、大概率超时，测出来的是"超时"不是"慢"，等于白花 32KB；
    /// 这类链路 8KB 足够排先后。净省：慢网省 3/4，中速省一半。
    /// </summary>
    private static int RateBytesFor(ProbeResult r) => r.RateKbps <= 0 ? 16 * 1024
        : r.RateKbps < 150 ? 8 * 1024
        : r.RateKbps < 800 ? 16 * 1024
        : Profiles.RateProbeBytes;

    /// <summary>按 /24 把前两条错开；后面顺序原样保留。零流量。</summary>
    private static List<string> ReorderDiverse(List<string> ips)
    {
        if (ips.Count < 2) return ips;
        var outList = new List<string>(ips.Count) { ips[0] };
        var first24 = Subnet24(ips[0]);
        var second = ips.FirstOrDefault(ip => Subnet24(ip) != first24);
        if (second != null) outList.Add(second);
        foreach (var ip in ips) if (!outList.Contains(ip)) outList.Add(ip);
        return outList;
    }

    private static string Subnet24(string ip)
    {
        var i = ip.LastIndexOf('.');
        return i > 0 ? ip.Substring(0, i) : ip;
    }

    /// <summary>从"其它族"的地址池借候选：本族没可用地址时，同一边缘往往还能服务别的族。</summary>
    private List<string> BorrowIPs(Family family)
    {
        var set = new List<string>();
        foreach (var f in Enum.GetValues<Family>())
        {
            if (f == family) continue;
            foreach (var ip in Pool.Snapshot(f)) if (!set.Contains(ip)) set.Add(ip);
            if (set.Count >= Profiles.BorrowMax) break;
        }
        return set.Take(Profiles.BorrowMax).ToList();
    }

    /// <summary>过期补刷：只刷这几个域名，不跑一整套预热域名。</summary>
    public async Task RefreshHostsAsync(IEnumerable<string> hosts, CancellationToken ct = default)
    {
        foreach (var h in hosts)
        {
            _cache.TryRemove(h, out _);
            try { await ResolveAsync(h, ct); } catch (OperationCanceledException) { return; }
        }
    }

    /// <summary>取走并清空"等补刷"的域名。</summary>
    public List<string> ConsumeStaleHosts()
    {
        if (_stale.IsEmpty) return new List<string>();
        var outList = new List<string>();
        foreach (var k in _stale.Keys)
        {
            if (_stale.TryRemove(k, out _)) outList.Add(k);
        }
        return outList;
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
