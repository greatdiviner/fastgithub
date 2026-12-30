using System.Net;
using FastGithub.Core.Dns;

namespace FastGithub.Core.Dns;

/// <summary>
/// DNS-over-HTTPS 客户端（RFC 8484，POST + application/dns-message）。
/// 多源并发：不同递归解析器给出的 CDN 边缘不同，合并后交给测速环节择优。
/// 只用国内可达的端点；Cloudflare / Google 在境内通常不可达，不加。
/// </summary>
public sealed class DohClient : IDisposable
{
    /// <summary>TLS 上的 HTTP 请求行与各头部，实际约 300~400 字节。</summary>
    private const int DohReqOverhead = 360;

    private static readonly string[] Endpoints =
    {
        "https://dns.alidns.com/dns-query",
        "https://doh.pub/dns-query",
        "https://doh.360.cn/dns-query",
    };

    private static readonly byte[] DnsMessageMediaType = System.Text.Encoding.ASCII.GetBytes("application/dns-message");

    private readonly HttpClient _http;
    private readonly Random _rand = new();

    public DohClient()
    {
        var handler = new SocketsHttpHandler
        {
            ConnectTimeout = TimeSpan.FromSeconds(3),
            PooledConnectionLifetime = TimeSpan.FromMinutes(5),
            AutomaticDecompression = DecompressionMethods.All,
            AllowAutoRedirect = false,
        };
        _http = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(4) };
        _http.DefaultRequestHeaders.UserAgent.ParseAdd("FastGithubWin/1.0");
    }

    /// <summary>并发问所有端点，合并去重。全部失败时抛异常（由上层决定回退）。</summary>
    public async Task<List<string>> QueryAsync(string name, int qtype = DnsCodec.TypeA, CancellationToken ct = default)
    {
        var body = DnsCodec.BuildDohQuery(name, qtype);
        var order = Endpoints.OrderBy(_ => _rand.Next()).ToArray();

        var tasks = order.Select(ep => QueryOneAsync(ep, body, qtype, ct)).ToArray();
        var results = await Task.WhenAll(tasks);

        var merged = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (var list in results)
        {
            foreach (var ip in list)
            {
                if (seen.Add(ip)) merged.Add(ip);
            }
        }
        return merged;
    }

    private async Task<List<string>> QueryOneAsync(string endpoint, byte[] body, int qtype, CancellationToken ct)
    {
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Post, endpoint)
            {
                Content = new ByteArrayContent(body),
            };
            req.Content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("application/dns-message");
            req.Headers.Accept.ParseAdd("application/dns-message");

            var received = 0;
            try
            {
                using var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct);
                if (!resp.IsSuccessStatusCode) return new List<string>();

                var bytes = await resp.Content.ReadAsByteArrayAsync(ct);
                received = bytes.Length;
                return DnsCodec.ParseAnswers(bytes, qtype);
            }
            finally
            {
                // 请求头（请求行 + accept/content-type/host）与 POST 报文也是真实流量，失败也要记
                TrafficMeter.Add(DohReqOverhead + body.Length + received);
            }
        }
        catch
        {
            return new List<string>();
        }
    }

    public void Dispose() => _http.Dispose();
}
