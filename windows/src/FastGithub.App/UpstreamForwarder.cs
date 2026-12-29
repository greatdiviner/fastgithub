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
    private readonly string[] _servers;
    private readonly Action<string> _log;
    private int _cursor = -1;

    public IReadOnlyList<string> Servers => _servers;

    public UpstreamForwarder(IEnumerable<string> servers, Action<string> log)
    {
        _servers = servers?.Where(s => !string.IsNullOrWhiteSpace(s)).Distinct().ToArray() ?? Array.Empty<string>();
        _log = log ?? (_ => { });
    }

    public byte[] Forward(byte[] query, int timeoutMs = 1600)
    {
        if (query == null || query.Length < 12 || _servers.Length == 0) return null;

        var start = Interlocked.Increment(ref _cursor);
        for (var i = 0; i < _servers.Length; i++)
        {
            var server = _servers[((start + i) % _servers.Length + _servers.Length) % _servers.Length];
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
