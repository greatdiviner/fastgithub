using System.Net;
using System.Net.Sockets;

namespace FastGithub.Core.Dns;

/// <summary>
/// dig 式明文 53 查询：直接向公共 DNS 发普通 UDP 报文，并行问多家取并集。
///
/// 为什么要它：同一域名在不同解析器上的答案不一样——系统给的、阿里/腾讯的、加密 DoH 的
/// 各自看到的边缘可能不同，只信一路会漏掉能用的地址。Android 一直有这一路，桌面端之前
/// 只有 DoH 单源，这是"raw [0/0]"那类空候选的根因之一。
///
/// 明文 53 在国内会被污染，所以这一路只当"补充候选"、绝不当最终答案：
/// 污染的地址会在后面的 TLS + 内容指纹校验里被剔掉。
/// </summary>
public static class PlainDnsClient
{
    private static readonly string[] Servers = { "223.5.5.5", "119.29.29.29", "114.114.114.114" };

    private const int TimeoutMs = 900;

    /// <summary>并发问多家公共 DNS，返回 A 记录并集（失败的那一路直接忽略）。</summary>
    public static Task<List<string>> QueryAsync(string host, CancellationToken ct = default)
        => QueryAsync(host, DnsCodec.TypeA, ct);

    /// <summary>同 <see cref="QueryAsync(string,CancellationToken)"/>，可指定记录类型（AAAA 用于 IPv6 候选）。</summary>
    public static async Task<List<string>> QueryAsync(string host, int qtype, CancellationToken ct = default)
    {
        byte[] query;
        try
        {
            query = DnsCodec.BuildDohQuery(host, qtype);
        }
        catch
        {
            return new List<string>();
        }

        var tasks = Servers.Select(s => QueryOneAsync(s, query, qtype, ct)).ToArray();
        var all = await Task.WhenAll(tasks);
        return all.SelectMany(x => x).Distinct().ToList();
    }

    private static async Task<List<string>> QueryOneAsync(string server, byte[] query, int qtype, CancellationToken ct)
    {
        try
        {
            using var udp = new UdpClient(AddressFamily.InterNetwork);
            var ep = new IPEndPoint(IPAddress.Parse(server), 53);
            await udp.SendAsync(query, query.Length, ep);

            // 1 秒不到就放弃：不能让一路公共 DNS 拖垮整个候选收集预算
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeoutMs);
            var resp = await udp.ReceiveAsync(timeout.Token);
            return DnsCodec.ParseAnswers(resp.Buffer, qtype);
        }
        catch
        {
            return new List<string>();
        }
    }
}
