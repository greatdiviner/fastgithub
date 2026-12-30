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

    private int _alpnSuppressed;

    /// <summary>同一个会话只打一条：抑制是常态，逐条输出只会把日志刷满。</summary>
    private void NoteAlpnSuppressed(string host)
    {
        if (System.Threading.Interlocked.Increment(ref _alpnSuppressed) == 1)
        {
            _log($"SVCB/HTTPS 记录本地抑制（NODATA）{host}；避免伪造 ALPN 触发 ERR_DNS_NO_MATCHING_SUPPORTED_ALPN");
        }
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

        var isAlpnMeta = query.QType == DnsCodec.TypeHTTPS || query.QType == DnsCodec.TypeSVCB;

        // 加速域名的 SVCB/HTTPS 记录：本地回 NODATA，绝不转发。
        // 这两条记录里装的是 ALPN、ipv4hint、ECH——三样都和我们"DNS 层选 IP、不碰 TLS"的前提冲突：
        //   * 明文 53 上被注入的应答常常是"一条 A 记录塞进 HTTPS 查询"，浏览器按 SVCB 解析后
        //     ALPN 变成垃圾，整条解析以 ERR_DNS_NO_MATCHING_SUPPORTED_ALPN 失败（A 可用也打不开）；
        //   * 就算拿到真记录，ipv4hint 会把客户端拽回真实（可能被封的）地址，ECH 在链路上也过不去。
        // 回 NODATA 等于告诉客户端"这个域名没有 HTTPS 记录"，它会老老实实用我们给的 A/AAAA。
        if (family != null && isAlpnMeta)
        {
            NoteAlpnSuppressed(host);
            return DnsCodec.BuildEmpty(query);
        }

        // 非加速域名，或加速域名但问的不是 A/AAAA（如 TXT）：转发（应答已在转发层做过自洽校验）。
        if (family == null || (query.QType != DnsCodec.TypeA && query.QType != DnsCodec.TypeAAAA))
        {
            var forward = _forward;
            if (forward == null) return DnsCodec.BuildEmpty(query, 2);   // SERVFAIL：让客户端立刻换路
            var forwarded = await Task.Run(() => forward(packet), ct);
            return forwarded ?? DnsCodec.BuildEmpty(query, 2);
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
            _log($"{host} 无可用 IP 且上游不可用，返回 SERVFAIL");
            return DnsCodec.BuildEmpty(query, 2);
        }

        // 一次给 6 条 A 记录（已按 /24 分组轮转错开）：客户端可自行重试，多给几条备胎是零流量的成功率
        var bytes = ips.Take(6).Select(ip => DnsCodec.IpToBytes(ip)).Where(b => b != null).ToList();
        return DnsCodec.BuildResponse(query, bytes, 60);
    }
}