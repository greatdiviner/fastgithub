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

        if (family == null)
        {
            var forward = _forward;
            if (forward == null) return null;
            return await Task.Run(() => forward(packet), ct);
        }

        if (query.QType != DnsCodec.TypeA)
        {
            // AAAA 及其它类型：明确回 NODATA，让客户端立刻走 A，别去等 IPv6 超时
            return DnsCodec.BuildResponse(query, Array.Empty<byte[]>(), 60);
        }

        // 上层真的在问 GitHub：这就是预热该不该跑的判据
        _accelerator?.NoteDemand();

        var ips = _accelerator == null
            ? new List<string>()
            : await _accelerator.ResolveWithinAsync(host, 1200);

        if (ips.Count == 0)
        {
            // 探测全灭时宁可回空应答（快速失败），也不把污染的 IP 交给客户端
            _log($"{host} 无可用 IP，返回空应答");
            return DnsCodec.BuildResponse(query, Array.Empty<byte[]>(), 30);
        }

        var bytes = ips.Take(2).Select(DnsCodec.IpToBytes).Where(b => b != null).ToList();
        return DnsCodec.BuildResponse(query, bytes, 60);
    }
}
