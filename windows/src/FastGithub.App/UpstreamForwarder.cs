using System.Net;
using System.Net.Sockets;

namespace FastGithub.App;

/// <summary>
/// 非 GitHub 域名的上游转发：把客户端原始查询报文原样丢给上游 DNS，再把应答原样返回。
///
/// 之所以"原样透传"而不是解析后重组：这样 EDNS0、DNSSEC、各种私有 QTYPE 都不会被我们阉割；
/// 我们只关心 GitHub 那几个域名，别的域名一个字都不要动。
/// </summary>
public sealed class UpstreamForwarder
{
    private volatile string[] _servers;
    private readonly Action<string> _log;
    private int _cursor = -1;

    public IReadOnlyList<string> Servers => _servers;

    /// <summary>
    /// 换网后上游 DNS 可能整套都换了：整表替换而不是拼接/前置，
    /// 否则旧网段的 DNS 会一直排在前面，每次转发都得先超时一次才轮到新地址。
    /// </summary>
    public void Update(IEnumerable<string> servers)
    {
        var next = servers?.Where(s => !string.IsNullOrWhiteSpace(s)).Distinct().ToArray()
                   ?? Array.Empty<string>();
        if (next.Length > 0) _servers = next;
    }

    public UpstreamForwarder(IEnumerable<string> servers, Action<string> log)
    {
        _servers = servers?.Where(s => !string.IsNullOrWhiteSpace(s)).Distinct().ToArray() ?? Array.Empty<string>();
        _log = log ?? (_ => { });
    }

    public byte[] Forward(byte[] query, int timeoutMs = 1600)
    {
        if (query == null || query.Length < 12 || _servers.Length == 0) return null;

        var servers = _servers;   // 取一次快照，避免遍历途中被 Update 换掉
        if (servers.Length == 0) return null;
        var start = Interlocked.Increment(ref _cursor);
        for (var i = 0; i < servers.Length; i++)
        {
            var server = servers[((start + i) % servers.Length + servers.Length) % servers.Length];
            if (!IPAddress.TryParse(server, out var addr)) continue;

            try
            {
                using var socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp)
                {
                    ReceiveTimeout = timeoutMs,
                    SendTimeout = timeoutMs,
                };
                socket.SendTo(query, new IPEndPoint(addr, 53));

                var buffer = new byte[4096];
                EndPoint from = new IPEndPoint(IPAddress.Any, 0);
                var n = socket.ReceiveFrom(buffer, ref from);
                if (n < 12) continue;

                // 事务 ID 必须对得上，避免把别的查询的应答塞回去
                if (buffer[0] != query[0] || buffer[1] != query[1]) continue;

                var response = new byte[n];
                Buffer.BlockCopy(buffer, 0, response, 0, n);
                return response;
            }
            catch (SocketException e)
            {
                _log($"上游 {server} 转发失败：{e.SocketErrorCode}");
            }
            catch (Exception e)
            {
                _log($"上游 {server} 转发异常：{e.Message}");
            }
        }
        return null;
    }

    public void Dispose() { }
}
