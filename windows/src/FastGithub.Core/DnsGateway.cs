using FastGithub.Core.Dns;

namespace FastGithub.Core;

/// <summary>
/// 查询分发逻辑的唯一实现：GitHub 域名走加速，其它域名原样转发。
///
/// 放在 Core 而不是 WinForms 层，是为了让这段"最容易出错、也最影响用户"的判据
/// 能在构建机上被真实报文端到端验证，而不是只能靠肉眼看代码。
/// </summary>
public sealed class DnsGateway
{
    /// <summary>DNS 线程基准预算：必须显著小于客户端常见的 5 秒重试间隔。</summary>
    public const int DnsBudgetMs = 900;

    private readonly Accelerator _accelerator;
    private readonly Func<byte[], byte[]> _forward;
    private readonly Action<string> _log;

    /// <param name="accelerator">选路器</param>
    /// <param name="forward">上游转发（传入原始查询，返回应答；不可用传 null）</param>
    /// <param name="log">日志</param>
    public DnsGateway(Accelerator accelerator, Func<byte[], byte[]> forward, Action<string> log)
    {
        _accelerator = accelerator;
        _forward = forward;
        _log = log ?? (_ => { });
    }

    public async Task<byte[]> HandleAsync(byte[] packet, CancellationToken ct = default)
    {
        DnsCodec.Query query;
        try
        {
            query = DnsCodec.ParseQuery(packet);
        }
        catch
        {
            return null;   // 畸形报文丢弃，不回复
        }

        var host = query.Name.TrimEnd('.').ToLowerInvariant();
        var family = Domains.FamilyOf(host);

        // 非加速域名，或加速域名但问的不是 A/AAAA（如 TXT、HTTPS RR）：原样透传。
        if (family == null || (query.QType != DnsCodec.TypeA && query.QType != DnsCodec.TypeAAAA))
        {
            var forward = _forward;
            if (forward == null) return null;
            return await Task.Run(() => forward(packet), ct);
        }

        // 上层真的在问 GitHub：这就是预热该不该跑的判据（A 与 AAAA 都算）
        _accelerator?.NoteDemand();

        var budget = _accelerator == null ? DnsBudgetMs : _accelerator.BudgetFor(DnsBudgetMs);

        if (query.QType == DnsCodec.TypeAAAA)
        {
            // Happy Eyeballs（RFC 8305）的服务端一侧：客户端拿到 A 与 AAAA 会自己并行竞速，
            // 我们只保证每条 AAAA 都是实测坐实过的（最多 2 条）；拿不到就回 NODATA，客户端自然退回 A。
            var v6 = _accelerator == null
                ? new List<string>()
                : await _accelerator.ResolveAAAAWithinAsync(host, budget);
            var bytes6 = v6.Take(Accelerator.V6MaxAnswers)
                .Select(ip => DnsCodec.IpToBytes(ip, DnsCodec.TypeAAAA))
                .Where(b => b != null)
                .ToList();
            if (bytes6.Count > 0) _log($"AAAA {host} → {string.Join("/", v6.Take(Accelerator.V6MaxAnswers))}");
            return DnsCodec.BuildResponse(query, bytes6, 60);
        }

        var ips = _accelerator == null
            ? new List<string>()
            : await _accelerator.ResolveWithinAsync(host, budget);

        if (ips.Count == 0)
        {
            // 探测全灭：原样把这个问题交给上游 DNS，而不是回空应答。
            // 回空（NODATA）会让"本来能打开"的域名打不开——成功率就低于"关掉加速"了；
            // 转发出去得到的正是"不开加速时会拿到的那份答案"，最差也不过是原样水平。
            var upstream = _forward(packet);
            if (upstream != null && upstream.Length > 0)
            {
                _log($"{host} 无可用 IP，原样转发上游");
                return upstream;
            }
            _log($"{host} 无可用 IP 且上游不可用，返回空应答");
            return DnsCodec.BuildResponse(query, Array.Empty<byte[]>(), 30);
        }

        // 一次给 6 条 A 记录（已按 /24 分组轮转错开）：客户端可自行重试，多给几条备胎是零流量的成功率
        var bytes = ips.Take(6).Select(ip => DnsCodec.IpToBytes(ip)).Where(b => b != null).ToList();
        return DnsCodec.BuildResponse(query, bytes, 60);
    }
}
