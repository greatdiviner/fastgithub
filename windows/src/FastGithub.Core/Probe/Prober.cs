using System.Diagnostics;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography.X509Certificates;
using System.Text;

namespace FastGithub.Core.Probe;

public sealed record ProbeResult(string Ip, int TcpMs, int TlsMs, int? HttpCode)
{
    /// <summary>排序依据：连接 + 握手耗时。HTTP 只用于否决假边缘，不参与排序。</summary>
    public int ScoreMs => TcpMs + TlsMs;
}

/// <summary>
/// 单 IP 三段式探测：TCP 连接 → TLS 握手（带正确 SNI）→ 族级 HTTP 校验。
///
/// 为什么必须做 HTTP 校验：部分边缘 TCP 能通、TLS 也能握手（证书对得上），
/// 但请求会被 301 到主站或直接 404——这种"假边缘"选为最快 IP 后，用户下到的是坏文件。
/// </summary>
public sealed class Prober
{
    public async Task<ProbeResult> ProbeAsync(
        string host,
        string ip,
        Family family,
        int connectTimeoutMs = 2000,
        int readTimeoutMs = 2500,
        CancellationToken ct = default)
    {
        var sw = Stopwatch.StartNew();
        TcpClient tcp = null;
        SslStream ssl = null;
        try
        {
            if (!IPAddress.TryParse(ip, out var addr)) return null;

            tcp = new TcpClient { NoDelay = true };
            using (var cts = CancellationTokenSource.CreateLinkedTokenSource(ct))
            {
                cts.CancelAfter(connectTimeoutMs);
                await tcp.ConnectAsync(addr, 443, cts.Token);
            }
            var tcpMs = (int)sw.ElapsedMilliseconds;

            sw.Restart();
            ssl = new SslStream(tcp.GetStream(), false, ValidateCertificate);
            var options = new SslClientAuthenticationOptions
            {
                // SNI 必须是域名：服务器靠它决定返回哪个站点
                TargetHost = host,
                // 探测阶段不要求 OCSP/吊销，避免额外往返拖慢测速
                CertificateRevocationCheckMode = X509RevocationMode.NoCheck,
            };
            using (var cts = CancellationTokenSource.CreateLinkedTokenSource(ct))
            {
                cts.CancelAfter(readTimeoutMs);
                await ssl.AuthenticateAsClientAsync(options, cts.Token);
            }
            var tlsMs = (int)sw.ElapsedMilliseconds;

            int? code = null;
            var rule = Domains.RuleOf(family);
            if (rule != null)
            {
                code = await HttpCheckAsync(ssl, host, rule, readTimeoutMs, ct);
                // code == null 表示读不到状态行（超时/对端不按 HTTP 应答）→ 降级为 TLS 可用
                if (code.HasValue && !rule.Accept(code.Value)) return null; // 明确错误状态 → 假边缘
            }

            return new ProbeResult(ip, tcpMs, tlsMs, code);
        }
        catch
        {
            return null;
        }
        finally
        {
            try { ssl?.Dispose(); } catch { }
            try { tcp?.Dispose(); } catch { }
        }
    }

    /// <summary>
    /// 证书链必须验通，但不校验"证书里的域名是否等于连接的地址"。
    /// 因为我们连的是 IP、用 host 做 SNI，域名不匹配是预期行为；
    /// 真正的域名校验由用户的浏览器/客户端完成，本程序从不参与 TLS。
    /// </summary>
    private static bool ValidateCertificate(object sender, X509Certificate certificate, X509Chain chain, SslPolicyErrors errors)
    {
        if (errors == SslPolicyErrors.None) return true;
        if (errors == SslPolicyErrors.RemoteCertificateNameMismatch) return true;
        return false;
    }

    private static async Task<int?> HttpCheckAsync(SslStream ssl, string host, HttpRule rule, int timeoutMs, CancellationToken ct)
    {
        var sb = new StringBuilder();
        sb.Append(rule.Method).Append(' ').Append(rule.Path).Append(" HTTP/1.1\r\n");
        sb.Append("Host: ").Append(host).Append("\r\n");
        sb.Append("User-Agent: FastGithubWin/1.0\r\n");
        sb.Append("Accept: */*\r\n");
        sb.Append("Connection: close\r\n");
        if (rule.NeedsEmptyBody) sb.Append("Content-Length: 0\r\n");
        sb.Append("\r\n");

        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(timeoutMs);
        try
        {
            var reqBytes = Encoding.ASCII.GetBytes(sb.ToString());
            await ssl.WriteAsync(reqBytes, cts.Token);
            await ssl.FlushAsync(cts.Token);

            var line = await ReadLineAsync(ssl, 1024, cts.Token);
            if (line == null) return null;

            // 形如 "HTTP/1.1 200 OK"
            var parts = line.Split(' ');
            if (parts.Length < 2) return null;
            return int.TryParse(parts[1], out var code) ? code : null;
        }
        catch
        {
            return null;
        }
    }

    private static async Task<string> ReadLineAsync(Stream stream, int cap, CancellationToken ct)
    {
        var sb = new StringBuilder();
        var one = new byte[1];
        while (sb.Length < cap)
        {
            var n = await stream.ReadAsync(one.AsMemory(0, 1), ct);
            if (n <= 0) return sb.Length == 0 ? null : sb.ToString().TrimEnd('\r');
            var ch = (char)one[0];
            if (ch == '\n') return sb.ToString().TrimEnd('\r');
            sb.Append(ch);
        }
        return sb.ToString();
    }
}
