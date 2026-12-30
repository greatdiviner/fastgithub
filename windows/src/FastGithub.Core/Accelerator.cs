using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using FastGithub.Core.Dns;
using FastGithub.Core.Probe;

namespace FastGithub.Core;

/// <summary>
/// 加速决策中枢：候选收集 → 并发探测 → 按族排名 → 缓存。
///
/// 1.0.13 起与 Linux 1.0.12 / macOS 1.0.13 / Android 1.0.20 同一套算法：
/// 轮换复验（首选每轮复验、其余按 VerifiedAt 最老先排、健康时隔轮探索 1 个）、
/// 两阶段探测（测速复用校验连接）、测速平滑（新 2 旧 1）+ 首选迟滞（≥最佳 60% 保持第一）、
/// 可用池落盘（pool-cache.json）、自适应 DNS 预算、/meta 条件请求、指纹 1KB、应答 6 条 /24 轮转；
/// 以及 IPv6 通道（Happy Eyeballs 服务端一侧：按需探测、只回坐实过的 AAAA、连续两轮全灭熔断 30 分钟）。
/// </summary>
public sealed class Accelerator : IDisposable
{
    private const int ProbeParallel = 12;
    private const int GraceMs = 60_000;
    private const int RetryTtlMs = 10_000;
    private const int SourceQuota = 8;
    private const long BlacklistMs = 15L * 60 * 1000;
    private const long PoolCacheMaxAgeMs = 24L * 60 * 60 * 1000;

    // ---- IPv6 通道参数（与 Go 两端逐项一致）----
    private const int V6SourceQuota = 3;
    private const int V6MaxCandidates = 6;
    public const int V6MaxAnswers = 2;
    private const int V6FuseFails = 2;
    private const long V6FuseMs = 30L * 60 * 1000;
    private const long V6NegativeMs = 2L * 60 * 1000;

    private sealed record Entry(List<string> Ips, long At, int TtlMs, bool Verified);
    private sealed record V6Entry(List<string> Ips, long At, long TtlMs);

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

    /// <summary>已坐实结论的轮换复验账本（host → 按上轮排名排好的结果）。</summary>
    private readonly ConcurrentDictionary<string, List<ProbeResult>> _confirmed = new(StringComparer.OrdinalIgnoreCase);

    /// <summary>每个域名跑了几轮（给"健康时隔轮探索"用）。</summary>
    private readonly ConcurrentDictionary<string, int> _roundSeq = new(StringComparer.OrdinalIgnoreCase);

    private readonly object _latLock = new();
    private double _latEwmaMs;

    private volatile string _poolCachePath;
    private readonly object _poolCacheLock = new();

    // ---- IPv6 通道状态 ----
    private readonly ConcurrentDictionary<string, V6Entry> _v6Cache = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<string, SemaphoreSlim> _v6Locks = new(StringComparer.OrdinalIgnoreCase);
    private readonly object _v6FuseLock = new();
    private long _v6FuseUntil;
    private int _v6Fails;

    public IpPool Pool { get; } = new();

    /// <summary>系统解析器（当前网卡配置的 DNS）：给出"关掉加速时能用的那份答案"。</summary>
    public Func<string, CancellationToken, Task<List<string>>> SystemResolver { get; set; }

    /// <summary>dig 式公共解析器（明文 53）：补充不同解析器看到的边缘。</summary>
    public Func<string, CancellationToken, Task<List<string>>> PublicResolver { get; set; }

    /// <summary>系统解析器（AAAA）；与 v4 同一条真实上游，只换 qtype。</summary>
    public Func<string, CancellationToken, Task<List<string>>> SystemResolver6 { get; set; }

    /// <summary>dig 式公共解析器（AAAA）。</summary>
    public Func<string, CancellationToken, Task<List<string>>> PublicResolver6 { get; set; }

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

    // ------------------------------------------------------------------ 可用池落盘

    /// <summary>注入可用池落盘路径，并立刻加载上次坐实的结论。</summary>
    public void SetPoolCachePath(string path)
    {
        _poolCachePath = path;
        LoadPoolCache();
    }

    /// <summary>注入 /meta 的 ETag 落盘文件。</summary>
    public void SetMetaEtagFile(string path) => _meta.EtagFile = path;

    private void LoadPoolCache()
    {
        var path = _poolCachePath;
        if (string.IsNullOrEmpty(path)) return;
        try
        {
            if (!File.Exists(path)) return;
            using var doc = JsonDocument.Parse(File.ReadAllText(path));
            if (!doc.RootElement.TryGetProperty("entries", out var entries) || entries.ValueKind != JsonValueKind.Object) return;
            var now = Now;
            var n = 0;
            foreach (var prop in entries.EnumerateObject())
            {
                var host = prop.Name;
                if (Domains.FamilyOf(host) == null) continue;
                if (!prop.Value.TryGetProperty("at", out var atEl) || !prop.Value.TryGetProperty("ips", out var ipsEl)) continue;
                long atSec = atEl.ValueKind == JsonValueKind.Number ? atEl.GetInt64() : 0;
                if (now - atSec * 1000L > PoolCacheMaxAgeMs) continue;
                if (ipsEl.ValueKind != JsonValueKind.Array) continue;
                var ips = new List<string>();
                foreach (var ip in ipsEl.EnumerateArray())
                {
                    var s = ip.GetString();
                    if (!string.IsNullOrEmpty(s) && IpPool.IsUsable(s)) ips.Add(s);
                }
                if (ips.Count == 0) continue;
                // at=now、ttl=1s：启动瞬间可用（宽限期），随即标为 stale 走后台补验
                if (_cache.TryAdd(host, new Entry(ips, now, 1000, true)))
                {
                    _confirmed[host] = ips.Select(ip => new ProbeResult(ip, 0, 0, null)
                    {
                        Verified = true,
                        VerifiedAt = now,
                    }).ToList();
                    n++;
                }
            }
            if (n > 0) _log($"已加载上次坐实的可用池：{n} 个域名（秒开，同时后台补验）");
        }
        catch (Exception e)
        {
            _log($"加载可用池失败（忽略）：{e.Message}");
        }
    }

    private void SavePoolCache()
    {
        var path = _poolCachePath;
        if (string.IsNullOrEmpty(path)) return;
        lock (_poolCacheLock)
        {
            try
            {
                var entries = new Dictionary<string, object>(StringComparer.Ordinal);
                foreach (var (host, e) in _cache)
                {
                    if (!e.Verified || e.Ips.Count == 0) continue;
                    entries[host] = new { ips = e.Ips, at = e.At / 1000L };
                }
                if (entries.Count == 0) return;
                var json = JsonSerializer.Serialize(new { entries });
                var dir = Path.GetDirectoryName(path);
                if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                var tmp = path + ".tmp";
                File.WriteAllText(tmp, json);
                File.Move(tmp, path, overwrite: true);
            }
            catch
            {
                // 落盘失败不影响选路
            }
        }
    }

    private void ClearPoolCacheFile()
    {
        var path = _poolCachePath;
        if (string.IsNullOrEmpty(path)) return;
        try { File.Delete(path); } catch { }
    }

    // ------------------------------------------------------------------ v4 解析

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
            if (TryGetStale(host, out var old2))
            {
                _stale[host] = 0;
                return old2;
            }
            if (IsNegative(host)) return new List<string>();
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

    /// <summary>按实测握手时延放宽 DNS 应答预算（仅花时间不花字节）。</summary>
    public int BudgetFor(int baseMs)
    {
        double e;
        lock (_latLock) e = _latEwmaMs;
        if (e <= 0.0) return baseMs;
        return (int)Profiles.AdaptiveBudget(baseMs, (long)Math.Round(e));
    }

    private void NoteLatency(int ms)
    {
        if (ms <= 0 || ms > 3000) return;
        lock (_latLock)
        {
            _latEwmaMs = _latEwmaMs == 0.0 ? ms : 0.7 * _latEwmaMs + 0.3 * ms;
        }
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
        // 探测名额被它独占，其它来源的地址根本排不上队。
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
        if (_cache.TryGetValue(host, out var oldEntry)) AddQuota(oldEntry.Ips, 4);

        var usable = new List<string>();
        foreach (var ip in candidates)
        {
            if (usable.Count >= Profiles.MaxCandidates) break;
            if (!IsBlacklisted(host, ip)) usable.Add(ip);
        }

        var canConfirm = Prober.CanConfirm(family);
        var hasHttpRule = Prober.HasHttpRule(family);
        bool Trusted(ProbeResult r) => r != null && (canConfirm
            ? r.Verified
            : (r.HttpCode.HasValue || !hasHttpRule));

        // ---- 轮换复验计划（1.0.13）----
        var now = Now;
        var prev = _confirmed.TryGetValue(host, out var pv) ? pv : new List<ProbeResult>();
        // 只验 TLS+SAN 的族（RAW / ASSETS / PAGES）没有内容指纹可比，结论衰减慢，复验周期按 2 倍算。
        var confirmTtl = Profiles.ConfirmTtlFor(hasHttpRule);
        var probeIPs = new List<string>();
        var probed = new HashSet<string>(StringComparer.Ordinal);
        var rateEligible = new HashSet<string>(StringComparer.Ordinal);
        var carried = new List<ProbeResult>();

        void AddProbe(string ip, bool rate)
        {
            if (IsBlacklisted(host, ip)) return;
            if (probed.Contains(ip))
            {
                if (rate) rateEligible.Add(ip);
                return;
            }
            if (probeIPs.Count >= Profiles.MaxCandidates) return;
            probed.Add(ip);
            probeIPs.Add(ip);
            if (rate) rateEligible.Add(ip);
        }

        if (prev.Count == 0)
        {
            // 冷启动：先只探第一批（标准 12 / 省流量 6）。DNS 一次只回 6 条，
            // 探到 6 条坐实就够用；不够再补第二批，剩下的交给后续轮次的探索。
            foreach (var ip in usable.Take(Profiles.ColdStartBatch)) AddProbe(ip, true);
        }
        else
        {
            // ① 首选 IP：每轮当场复验；仅当测速结论为空或过期才重新测速
            var p0 = prev[0];
            var needRate = p0.RateKbps == 0 || p0.RateAt == 0 || now - p0.RateAt > Profiles.RateTtlMs;
            AddProbe(p0.Ip, needRate);

            // ② 其余已坐实：按 VerifiedAt 最老的先排；过期的必验，超过半衰期且预算内轮换复验，新鲜的直接沿用
            var others = prev.Skip(1).OrderBy(r => r.VerifiedAt).ToList();
            var reverifyBudget = Math.Max(0, Profiles.ReverifyPerRound - probeIPs.Count);
            var reverified = 0;
            var freshCount = 0;
            foreach (var r in others)
            {
                if (IsBlacklisted(host, r.Ip)) continue;
                var age = now - r.VerifiedAt;
                var expired = age > confirmTtl;
                var oldEnough = age > confirmTtl / 2;
                if (expired || (oldEnough && reverified < reverifyBudget))
                {
                    var before = probeIPs.Count;
                    AddProbe(r.Ip, false); // 复验不重新测速：RateKbps 沿用
                    if (probeIPs.Count > before) reverified++;
                    continue;
                }
                carried.Add(r);
                freshCount++;
            }

            // ③ 探索没坐实过的新候选：池子不健康时每轮 2 个（省流量档 1 个），健康（≥6 条坐实）时隔轮 1 个
            var seq = NextRound(host);
            var budget = Profiles.DiscoverPerRound;
            if (freshCount + reverified >= Profiles.DiscoverHealthy)
            {
                budget = 1;
                if (seq % 2 == 1) budget = 0;
            }
            var explored = 0;
            foreach (var ip in usable)
            {
                if (explored >= budget || probeIPs.Count >= Profiles.MaxCandidates) break;
                if (probed.Contains(ip) || IsBlacklisted(host, ip)) continue;
                if (prev.Any(r => r.Ip == ip)) continue;
                AddProbe(ip, true);
                explored++;
            }
        }

        var results = await ProbeAllRatedAsync(host, probeIPs, family, rateEligible, ct);
        results.AddRange(carried);

        // 冷启动缺额补齐：第一批坐实不足 6 条时再补探第二批（最多补两波），
        // 而不是一开始就把 24 个候选全探一遍。
        if (prev.Count == 0)
        {
            for (var wave = 0; wave < 2 && results.Count(Trusted) < Profiles.DiscoverHealthy; wave++)
            {
                var next = usable.Where(ip => !probed.Contains(ip) && !IsBlacklisted(host, ip))
                                 .Take(Profiles.ColdStartBatch).ToList();
                if (next.Count == 0) break;
                probed.UnionWith(next);
                results.AddRange(await ProbeAllRatedAsync(host, next, family, new HashSet<string>(next), ct));
            }
        }

        // 本轮一条可信结论都没有 → 立即整池补探，失败路径上的流量该花就花。
        if (!results.Any(Trusted))
        {
            var rest = usable.Where(ip => !probed.Contains(ip) && !IsBlacklisted(host, ip)).ToList();
            if (rest.Count > 0)
            {
                probed.UnionWith(rest);
                results.AddRange(await ProbeAllRatedAsync(host, rest, family, new HashSet<string>(rest), ct));
            }
        }

        // 跨族借用：本族候选为空、或一个都没坐实时，从别的族借几个按本族规则探（只走失败路径）。
        var borrowed = 0;
        if (usable.Count == 0 || (canConfirm && !results.Any(r => r.Verified)))
        {
            var extra = BorrowIPs(family).Where(ip => !IsBlacklisted(host, ip)).Take(Profiles.BorrowMax).ToList();
            if (extra.Count > 0)
            {
                borrowed = extra.Count;
                results.AddRange(await ProbeAllRatedAsync(host, extra, family, null, ct));
            }
        }

        // 测速平滑：同一 IP 的新测速结果与上一轮加权（2 新 1 旧）。
        var priorByIp = new Dictionary<string, ProbeResult>(StringComparer.Ordinal);
        foreach (var r in prev) priorByIp[r.Ip] = r;
        for (var i = 0; i < results.Count; i++)
        {
            var r = results[i];
            if (r.RateAt == 0) continue; // 沿用（carried）的结果没有新测速，不动
            if (priorByIp.TryGetValue(r.Ip, out var p) && p.RateKbps > 0)
            {
                results[i] = r with { RateKbps = (p.RateKbps + 2 * r.RateKbps) / 3 };
            }
        }

        // 排序优先级：内容坐实 > 实测吞吐 > 握手时延。
        results.Sort((a, b) =>
        {
            if (a.Verified != b.Verified) return a.Verified ? -1 : 1;
            if (a.RateKbps != b.RateKbps) return b.RateKbps.CompareTo(a.RateKbps);
            return a.ScoreMs.CompareTo(b.ScoreMs);
        });

        // 首选迟滞：上一轮首选这轮仍坐实、且吞吐没跌到最佳的 60% 以下，就继续排第一。
        if (prev.Count > 0)
        {
            var bestRate = results.Where(Trusted).Select(r => r.RateKbps).DefaultIfEmpty(0).Max();
            var pk = prev[0].Ip;
            for (var i = 1; i < results.Count; i++)
            {
                var r = results[i];
                if (r.Ip == pk && Trusted(r) && (bestRate == 0 || r.RateKbps * 10 >= bestRate * 6))
                {
                    results.RemoveAt(i);
                    results.Insert(0, r);
                    break;
                }
            }
        }

        var hasVerified = results.Any(r => r.Verified);
        var hasTrusted = results.Any(Trusted);
        // 应答顺序：全部按 /24 分组轮转错开。重排零流量。
        var chosen = DiversifyAnswers(results.Select(r => r.Ip).ToList());

        // 回退顺序：探测坐实的结果 > 系统答案 > 公共答案 > 未测速的 DoH 结果。
        if (!hasVerified)
        {
            chosen = fromSystem.Concat(fromPublic).Concat(fromDoh).Concat(chosen).Distinct().ToList();
        }

        if (chosen.Count > 0)
        {
            Store(host, chosen, results.Count == 0 ? RetryTtlMs : Profiles.TtlMs, hasTrusted);
            _negatives.TryRemove(host, out _);
            // 刷新轮换账本：只留可信结果，按本轮最终顺序
            if (hasTrusted)
            {
                var byIp = new Dictionary<string, ProbeResult>(StringComparer.Ordinal);
                foreach (var r in results)
                {
                    if (Trusted(r)) byIp[r.Ip] = r;
                }
                _confirmed[host] = chosen.Where(byIp.ContainsKey).Select(ip => byIp[ip]).ToList();
            }
            else
            {
                _confirmed.TryRemove(host, out _);
            }
            var confirmed = results.Count(r => r.Verified);
            var best = results.Select(r => r.RateKbps).DefaultIfEmpty(0).Max();
            var rateText = best > 0 ? $"最快 {best} kbps" : "未测速";
            var confirmText = canConfirm ? $"内容确认 {confirmed}" : "仅验 TLS+证书";
            var borrowText = borrowed > 0 ? $"，借用 {borrowed}" : "";
            var firstIp = chosen[0];
            var r0 = results.FirstOrDefault(r => r.Ip == firstIp);
            HealthStats.RecordRound(true, r0 != null && (r0.Verified || !canConfirm));
            _log($"{host} → {string.Join("/", chosen.Take(3))}  [{results.Count} 可用，本轮测 {probeIPs.Count}，{confirmText}，{rateText}{borrowText}] mode={Profiles.ModeKey}");
            _log($"  {host} 来源：DoH {fromDoh.Count} / 系统 {fromSystem.Count} / 公共 {fromPublic.Count} / 池 {Pool.Snapshot(family).Count}");
        }
        else
        {
            // 记负缓存：10 秒内同类查询直接走上游转发，不再重探这一轮。
            _negatives[host] = Now;
            HealthStats.RecordRound(false, false);
            _log($"{host} 无可用候选（DoH 与种子池均失败），{Profiles.NegativeMs / 1000} 秒内不重探，直接走上游 mode={Profiles.ModeKey}");
        }
        return chosen;
    }

    /// <summary>
    /// 两阶段探测：① 并发 TCP 建连（零应用层字节，失败即拉黑）；
    /// ② 按建连耗时挑出测速对象，把已建好的连接交给 ProbeConnAsync 做 TLS + HTTP
    /// （测速对象读满 32KB/16KB，其余只读 1KB 指纹）。
    /// </summary>
    private async Task<List<ProbeResult>> ProbeAllRatedAsync(
        string host, List<string> ips, Family family, HashSet<string> rateEligible, CancellationToken ct)
    {
        if (ips.Count == 0) return new List<ProbeResult>();
        var dialTasks = ips.Select(async ip =>
        {
            await _probeGate.WaitAsync(ct);
            try
            {
                var d = await _prober.DialAsync(ip, ct: ct);
                if (d == null) _blacklist[Key(host, ip)] = Now + BlacklistMs;
                return d;
            }
            finally
            {
                _probeGate.Release();
            }
        }).ToArray();
        var dialed = (await Task.WhenAll(dialTasks)).Where(d => d != null).ToList();

        var rateSet = new HashSet<string>(StringComparer.Ordinal);
        if (rateEligible != null && dialed.Count >= 2)
        {
            foreach (var d in dialed.OrderBy(d => d.TcpMs))
            {
                if (rateSet.Count >= Profiles.RateCandidates) break;
                if (rateEligible.Contains(d.Ip)) rateSet.Add(d.Ip);
            }
        }

        var probeTasks = dialed.Select(async d =>
        {
            await _probeGate.WaitAsync(ct);
            try
            {
                var rateBytes = rateSet.Contains(d.Ip) ? Profiles.RateProbeBytes : 0;
                var r = await _prober.ProbeConnAsync(host, d.Ip, family, d.Tcp, d.TcpMs, rateBytes, ct: ct);
                if (r == null) _blacklist[Key(host, d.Ip)] = Now + BlacklistMs;
                else NoteLatency(r.ScoreMs);
                return r;
            }
            finally
            {
                _probeGate.Release();
            }
        }).ToArray();
        var all = await Task.WhenAll(probeTasks);
        return all.Where(r => r != null).ToList();
    }

    // ------------------------------------------------------------------ IPv6 通道

    private bool V6Fused(long now)
    {
        lock (_v6FuseLock) return now < _v6FuseUntil;
    }

    private void NoteV6OK()
    {
        lock (_v6FuseLock) _v6Fails = 0;
    }

    private void NoteV6Miss()
    {
        lock (_v6FuseLock)
        {
            _v6Fails++;
            if (_v6Fails >= V6FuseFails && _v6FuseUntil == 0) _v6FuseUntil = Now + V6FuseMs;
        }
    }

    private void StoreV6(string host, List<string> ips, long ttlMs)
        => _v6Cache[host] = new V6Entry(ips, Now, ttlMs);

    /// <summary>带预算版本：超时退回已有缓存（与 v4 的 ResolveWithinAsync 同语义）。</summary>
    public async Task<List<string>> ResolveAAAAWithinAsync(string host, int budgetMs)
    {
        using var cts = new CancellationTokenSource(budgetMs);
        try
        {
            var r = await ResolveAAAAAsync(host, cts.Token);
            if (r.Count > 0) return r;
            return _v6Cache.TryGetValue(host, out var e) ? e.Ips : new List<string>();
        }
        catch (OperationCanceledException)
        {
            return _v6Cache.TryGetValue(host, out var e) ? e.Ips : new List<string>();
        }
    }

    public async Task<List<string>> ResolveAAAAAsync(string host, CancellationToken ct = default)
    {
        var family = Domains.FamilyOf(host);
        if (family == null) return new List<string>();
        if (V6Fused(Now)) return new List<string>();

        if (_v6Cache.TryGetValue(host, out var e) && Now - e.At < e.TtlMs) return e.Ips;

        var gate = _v6Locks.GetOrAdd(host, _ => new SemaphoreSlim(1, 1));
        if (!gate.Wait(0)) return e?.Ips ?? new List<string>();
        try
        {
            return await ComputeV6Async(host, family.Value, ct);
        }
        finally
        {
            gate.Release();
        }
    }

    private async Task<List<string>> ComputeV6Async(string host, Family family, CancellationToken ct)
    {
        async Task<List<string>> Safe(Func<Task<List<string>>> f)
        {
            try { return await f() ?? new List<string>(); }
            catch { return new List<string>(); }
        }

        var dohTask = Safe(() => _doh.QueryAsync(host, DnsCodec.TypeAAAA, ct));
        var sysTask = SystemResolver6 != null ? Safe(() => SystemResolver6(host, ct)) : Task.FromResult(new List<string>());
        var pubTask = PublicResolver6 != null ? Safe(() => PublicResolver6(host, ct)) : Task.FromResult(new List<string>());
        await Task.WhenAll(dohTask, sysTask, pubTask);

        var cand = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        void Push(List<string> list, int quota)
        {
            var n = 0;
            foreach (var ip in list)
            {
                if (n >= quota) break;
                if (!IsGlobalV6(ip) || !seen.Add(ip)) continue;
                cand.Add(ip);
                n++;
            }
        }
        Push(dohTask.Result, V6SourceQuota);
        Push(sysTask.Result, V6SourceQuota);
        Push(pubTask.Result, V6SourceQuota);

        var usable = cand.Where(ip => !IsBlacklisted(host, ip)).Take(V6MaxCandidates).ToList();
        if (usable.Count == 0)
        {
            // 没有 AAAA 候选 ≠ 没有 v6 出口：不计熔断；负缓存 2 分钟
            StoreV6(host, new List<string>(), V6NegativeMs);
            return new List<string>();
        }

        var results = await ProbeAllRatedAsync(host, usable, family, null, ct);
        var canConfirm = Prober.CanConfirm(family);
        var hasHttpRule = Prober.HasHttpRule(family);
        bool Ok(ProbeResult r) => r != null && (canConfirm ? r.Verified : (r.HttpCode.HasValue || !hasHttpRule));
        var alive = results.Where(r => Ok(r) && r.ScoreMs > 0).ToList();
        if (alive.Count == 0)
        {
            _log($"IPv6 全部不可达 {host}（候选 {usable.Count} 条），本轮按无 v6 处理");
            NoteV6Miss();
            StoreV6(host, new List<string>(), RetryTtlMs);
            return new List<string>();
        }

        NoteV6OK();
        var ips = alive
            .OrderByDescending(r => r.Verified)
            .ThenBy(r => r.ScoreMs)
            .Select(r => r.Ip)
            .Distinct(StringComparer.Ordinal)
            .Take(V6MaxAnswers)
            .ToList();
        StoreV6(host, ips, Profiles.TtlMs);
        _log($"AAAA {host} → {string.Join("/", ips)}（{usable.Count} 候选，{alive.Count(r => r.Verified)} 条坐实内容） mode={Profiles.ModeKey}");
        return ips;
    }

    /// <summary>只接受全球可路由的 v6 单播：剔掉链路本地 / ULA(fc00::/7) / 环回 / 组播 / 未指定。</summary>
    public static bool IsGlobalV6(string ip)
    {
        if (string.IsNullOrEmpty(ip) || !ip.Contains(':')) return false;
        if (!IPAddress.TryParse(ip, out var addr)) return false;
        if (addr.AddressFamily != AddressFamily.InterNetworkV6) return false;
        if (IPAddress.IsLoopback(addr) || addr.IsIPv6LinkLocal || addr.IsIPv6SiteLocal ||
            addr.IsIPv6Multicast || addr.Equals(IPAddress.IPv6Any)) return false;
        var b = addr.GetAddressBytes();
        if (b.Length != 16) return false;
        if ((b[0] & 0xFE) == 0xFC) return false; // fc00::/7 唯一本地地址
        return true;
    }

    // ------------------------------------------------------------------ 预热 / 缓存维护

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

    /// <summary>网络切换后所有测速结论作废（含落盘可用池与 IPv6 熔断/缓存）。</summary>
    public void InvalidateCache()
    {
        _cache.Clear();
        _negatives.Clear();
        _stale.Clear();
        _blacklist.Clear();
        _confirmed.Clear();
        _roundSeq.Clear();
        lock (_latLock) _latEwmaMs = 0;
        lock (_v6FuseLock)
        {
            _v6FuseUntil = 0;
            _v6Fails = 0;
        }
        _v6Cache.Clear();
        ClearPoolCacheFile();
        _log("已清空 IP 缓存与假边缘拉黑表");
    }

    /// <summary>网络变化后的完整动作：作废旧结论 + 立刻在新网络上重测热点域名。</summary>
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

    private int NextRound(string host)
    {
        var seq = _roundSeq.AddOrUpdate(host, 1, (_, old) => old + 1);
        return seq - 1;
    }

    private void Store(string host, List<string> ips, int ttlMs, bool verified)
    {
        _cache[host] = new Entry(ips, Now, ttlMs, verified);
        if (verified) SavePoolCache();
    }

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

    /// <summary>按 /24 分组轮转：先每组各取一条，再回头取第二、第三条。零流量。</summary>
    public static List<string> DiversifyAnswers(List<string> ips)
    {
        if (ips.Count < 2) return ips;
        var idx = new Dictionary<string, int>(StringComparer.Ordinal);
        var groups = new List<List<string>>();
        foreach (var ip in ips)
        {
            var k = Subnet24(ip);
            if (idx.TryGetValue(k, out var i)) groups[i].Add(ip);
            else
            {
                idx[k] = groups.Count;
                groups.Add(new List<string> { ip });
            }
        }
        var outList = new List<string>(ips.Count);
        for (var round = 0; ; round++)
        {
            var added = false;
            foreach (var g in groups)
            {
                if (round < g.Count)
                {
                    outList.Add(g[round]);
                    added = true;
                }
            }
            if (!added) break;
        }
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