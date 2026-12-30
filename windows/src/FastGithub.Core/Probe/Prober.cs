using System.Diagnostics;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography.X509Certificates;
using System.Text;

namespace FastGithub.Core.Probe;

public sealed record ProbeResult(string Ip, int TcpMs, int TlsMs, int? HttpCode)
{
    /// <summary>排序依据：连接 + 握手耗时。内容校验只用于否决/坐实，不参与排序。</summary>
    public int ScoreMs => TcpMs + TlsMs;

    /// <summary>
    /// 内容校验是否真的坐实了：读到状态行，并且读到了预期内容。
    /// 只读到状态行、或 body 没读全为 false —— 仍然可用，只是没坐实。
    /// </summary>
    public bool Verified { get; init; }

    /// <summary>
    /// 实测下载速率（kbps），0 表示这一轮没测（只做了握手 + 2KB 校验）。
    /// 注意单位：bytes*8 / ms 就是 kbps（1 bit/ms = 1 kbps）。
    /// </summary>
    public int RateKbps { get; init; }
}

/// <summary>一个族的探测规格：请求形状 + 响应体内容指纹。Needles 为 null 表示该族没有可比对的内容。</summary>
internal sealed record ProbeSpec(HttpRule Rule, string RangeHeader, string[] Needles);

/// <summary>
/// 单 IP 四段式探测：TCP 连接 → TLS 握手（带正确 SNI）→ HTTP 状态行 → 响应体内容校验。
///
/// 为什么状态行还不够：200 只说明“对面愿意按 HTTP 应答”，不代表真能拿到内容。
/// 假边缘、半死的 CDN 节点、被中间设备劫持的连接都能先给一个漂亮的状态行再断流。
/// 所以最后一段会真的把首页前 2KB（或 API 的一小段 JSON）读下来核对内容指纹，
/// 只有指纹命中才算“这个 IP 现在确实能替我下载东西”。
///
/// 反封锁措施（每台机器每天要跑上百次，必须像个正常浏览器）：
///   1. 请求头是完整的桌面 Chrome 头（UA / Accept / Accept-Language），不是自定义客户端标识；
///      自定义 UA 和空 UA 一样容易被 CDN 归入“非浏览器流量”。
///   2. 显式 Accept-Encoding: identity —— 不要压缩体，否则读到的字节没法做文本核对。
///   3. 首页带 Range: bytes=0-2047，只取前 2KB：既不下载几百 KB 的全量 HTML，
///      又能拿到首字节内容；服务端忽略 Range 时读满 2KB 就主动断开。
///   4. API 族打 /rate_limit：GitHub 明确该端点不计入速率限制配额。原先把探测打在
///      /meta 上，未认证配额只有 60 次/小时，几分钟就会被 403 干净。
///   5. 不发送 Cookie / Referer，一个 IP 一次探测只发一个请求，不做多路径抓取；
///      同一 IP 结论缓存 60 秒、失败拉黑 15 分钟，实际频率远低于任何阈值。
/// </summary>
public sealed class Prober
{
    /// <summary>桌面 Chrome UA：与用户自己浏览器的第一跳完全同形。</summary>
    private const string BrowserUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/131.0.0.0 Safari/537.36";

    private const string AcceptHeader =
        "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8";

    private const string AcceptLanguage = "zh-CN,zh;q=0.9,en;q=0.8";

    /// <summary>首页只取前 2KB：够核对 DOCTYPE，又不会变成“下载整个首页”。</summary>
    private const int BodyCap = 2048;

    /// <summary>读 body 的独立小预算：读不到就降级，不让它拖垮整次探测。</summary>
    private const int BodyReadMs = 400;

    /// <summary>定量测速时给 body 的预算：32KB 在 1Mbps 上也要 260ms，400ms 会误判。</summary>
    private const int RateReadMs = 1200;

    public async Task<ProbeResult> ProbeAsync(
        string host,
        string ip,
        Family family,
        int connectTimeoutMs = 2000,
        int readTimeoutMs = 2500,
        int rateBytes = 0,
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
            var verified = false;
            var rateKbps = 0;
            var spec = SpecOf(family);
            if (spec != null)
            {
                // rateBytes > 0 表示这一轮是“定量测速”：多读一些字节，用实测吞吐排序。
                // 2KB 太少，跨不过 TCP 慢启动，读出来的只能算 RTT 的代理，不能当带宽。
                var cap = rateBytes > 0 ? rateBytes : BodyCap;
                var readMs = rateBytes > 0 ? RateReadMs : BodyReadMs;
                var result = await HttpCheckAsync(ssl, host, spec, readTimeoutMs, cap, readMs, ct);
                code = result.Code;
                if (result.Bytes > 0 && result.Ms > 0) rateKbps = (int)(result.Bytes * 8L / result.Ms);

                // 拿到明确错误状态 → 假边缘，直接淘汰
                if (code.HasValue && !spec.Rule.Accept(code.Value)) return null;

                if (code.HasValue)
                {
                    // HEAD / POST 这类没有可比对内容的族：状态行通过即视为坐实
                    verified = spec.Needles == null || ContainsAny(result.Body, spec.Needles);
                }

                // 证书必须"是给这个域名的"：只验链会被装根证书的企业/运营商代理骗过去，
                // 内容指纹能拦网页，却拦不住 API 的 JSON。核 SAN 不花流量。
                if (verified && !SanMatchesHost(ssl, host)) verified = false;
                // code == null 表示连状态行都没读到（超时/对端不按 HTTP 应答）→ 降级为 TLS 可用
            }

            return new ProbeResult(ip, tcpMs, tlsMs, code) { Verified = verified, RateKbps = rateKbps };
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
    /// 证书链必须验通，但不校验“证书里的域名是否等于连接的地址”。
    /// 因为我们连的是 IP、用 host 做 SNI，域名不匹配是预期行为；
    /// 真正的域名校验由用户的浏览器/客户端完成，本程序从不参与 TLS。
    /// </summary>
    /// <summary>
    /// 证书的 SAN 是否包含目标域名（支持 *. 一级通配）。
    /// 拿不到证书时返回 true：没有证据说它不对，就不该因此降级——这条只用来"发现"可疑连接。
    /// </summary>
    /// <summary>这一族有没有内容指纹（有才可能"坐实"；RAW/ASSETS/PAGES 只验 TLS）。</summary>
    public static bool CanConfirm(Family family)
    {
        var spec = SpecOf(family);
        return spec?.Needles != null && spec.Needles.Length > 0;
    }

    private static bool SanMatchesHost(SslStream ssl, string host)
    {
        X509Certificate2 cert;
        try
        {
            cert = ssl.RemoteCertificate as X509Certificate2
                   ?? new X509Certificate2(ssl.RemoteCertificate);
        }
        catch
        {
            return true;
        }

        var target = host.ToLowerInvariant();
        // 完整枚举 SAN；退化成 GetNameInfo 只能拿到一个名字，会误判多域名证书
        var names = new List<string>();
        try
        {
            foreach (var ext in cert.Extensions)
            {
                if (ext is X509SubjectAlternativeNameExtension sanExt)
                {
                    foreach (var n in sanExt.EnumerateDnsNames()) names.Add(n);
                }
            }
        }
        catch
        {
            names.Clear();
        }
        if (names.Count == 0)
        {
            try { names.Add(cert.GetNameInfo(X509NameType.DnsName, false)); } catch { return true; }
        }

        try
        {
            foreach (var san in names)
            {
                var v = san.Trim().ToLowerInvariant();
                if (v.Length == 0) continue;
                if (v == target) return true;
                if (v.StartsWith("*."))
                {
                    var suffix = v.Substring(1);
                    if (target.EndsWith(suffix) && target.IndexOf('.') == target.Length - suffix.Length) return true;
                }
            }
        }
        catch
        {
            return true;
        }
        return false;
    }

    private static bool ValidateCertificate(object sender, X509Certificate certificate, X509Chain chain, SslPolicyErrors errors)
    {
        if (errors == SslPolicyErrors.None) return true;
        if (errors == SslPolicyErrors.RemoteCertificateNameMismatch) return true;
        return false;
    }

    /// <summary>
    /// 族的探测规格。与 Linux / Android 版逐条对齐（同一套路径、同一套指纹、同一套请求头），
    /// 否则会出现“Windows 认为可用、Android 认为不可用”的分裂结论。
    /// </summary>
    private static ProbeSpec SpecOf(Family family)
    {
        switch (family)
        {
            case Family.Web:
                // 首页前 2KB：GitHub 首页一定以 DOCTYPE 开头，由 CDN 直出，没有 JS 外壳兜底
                return new ProbeSpec(Domains.RuleOf(Family.Web), "bytes=0-2047", new[] { "<!DOCTYPE", "<html" });

            case Family.Api:
                // /rate_limit 不计入速率配额（官方文档明示），是唯一能反复打的免费端点
                return new ProbeSpec(Domains.RuleOf(Family.Api), null, new[] { "\"resources\"" });

            case Family.Codeload:
            case Family.Uploads:
                // HEAD 拿不到 body；uploads 的 POST 本来就会被 4xx 顶回。两者只认状态行。
                return new ProbeSpec(Domains.RuleOf(family), null, null);

            default:
                // RAW / ASSETS / PAGES：任意路径都可能 404，做内容校验会成片误杀，只验 TLS
                return null;
        }
    }

    private static bool ContainsAny(string body, string[] needles)
    {
        if (string.IsNullOrEmpty(body) || needles == null) return false;
        foreach (var n in needles)
        {
            if (body.IndexOf(n, StringComparison.OrdinalIgnoreCase) >= 0) return true;
        }
        return false;
    }

    /// <summary>Code=状态码；Head=前 2KB 文本（做指纹）；Bytes/Ms=这一轮实际读到的字节数与耗时。</summary>
    private readonly record struct HttpProbe(int? Code, string Body, int Bytes, int Ms);

    /// <summary>
    /// 发一次最小请求：读状态行 → 状态可接受时跳过响应头 → 最多读 BodyCap 字节。
    /// 任何一步读不到都返回空状态码（调用方按“降级”处理，不否决）。
    /// </summary>
    private static async Task<HttpProbe> HttpCheckAsync(
        SslStream ssl, string host, ProbeSpec spec, int timeoutMs, int bodyCap, int bodyReadMs, CancellationToken ct)
    {
        var sb = new StringBuilder();
        sb.Append(spec.Rule.Method).Append(' ').Append(spec.Rule.Path).Append(" HTTP/1.1\r\n");
        sb.Append("Host: ").Append(host).Append("\r\n");
        sb.Append("User-Agent: ").Append(BrowserUa).Append("\r\n");
        sb.Append("Accept: ").Append(AcceptHeader).Append("\r\n");
        sb.Append("Accept-Language: ").Append(AcceptLanguage).Append("\r\n");
        // 不压缩：读到的必须是可核对的明文
        sb.Append("Accept-Encoding: identity\r\n");
        if (spec.RangeHeader != null) sb.Append("Range: ").Append(spec.RangeHeader).Append("\r\n");
        sb.Append("Connection: close\r\n");
        if (spec.Rule.NeedsEmptyBody) sb.Append("Content-Length: 0\r\n");
        sb.Append("\r\n");

        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(timeoutMs);

        // 这一轮真实收发的字节数：任何早退都要计入，请求发出去流量就已经花掉了
        var sent = 0;
        var received = 0;
        try
        {
            var reqBytes = Encoding.ASCII.GetBytes(sb.ToString());
            await ssl.WriteAsync(reqBytes, cts.Token);
            await ssl.FlushAsync(cts.Token);
            sent += reqBytes.Length;

            var line = await ReadLineAsync(ssl, 1024, cts.Token);
            if (line == null) return new HttpProbe(null, null, 0, 0);
            received += line.Length + 2;

            // 形如 "HTTP/1.1 200 OK"
            var parts = line.Split(' ');
            if (parts.Length < 2 || !int.TryParse(parts[1], out var code)) return new HttpProbe(null, null, 0, 0);

            if (spec.Needles == null) return new HttpProbe(code, null, 0, 0);
            if (!spec.Rule.Accept(code)) return new HttpProbe(code, null, 0, 0);

            // 跳过响应头，找到空行
            var headerBytes = 0;
            while (headerBytes < 8192)
            {
                var l = await ReadLineAsync(ssl, 2048, cts.Token);
                if (l == null) return new HttpProbe(code, null, 0, 0);
                headerBytes += l.Length + 2;
                if (l.Length == 0) break;
            }
            received += headerBytes;

            // 读到 bodyCap 字节或 bodyReadMs 用完就放手（服务端忽略 Range 时也不会拖全量）。
            // 同时统计“字节数 / 耗时”，这就是这一轮的实测吞吐。
            using var bodyCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            bodyCts.CancelAfter(bodyReadMs);
            var swRate = Stopwatch.StartNew();
            var buf = new byte[512];
            var head = new List<byte>(Math.Min(bodyCap, BodyCap));
            var total = 0;
            while (total < bodyCap)
            {
                var want = Math.Min(buf.Length, bodyCap - total);
                int n;
                try
                {
                    n = await ssl.ReadAsync(buf.AsMemory(0, want), bodyCts.Token);
                }
                catch
                {
                    break;
                }
                if (n <= 0) break;
                for (var i = 0; i < n; i++)
                {
                    total++;
                    if (head.Count < BodyCap) head.Add(buf[i]);
                }
            }
            swRate.Stop();
            received += total;

            return new HttpProbe(code, Encoding.UTF8.GetString(head.ToArray()), total, (int)Math.Max(swRate.ElapsedMilliseconds, 1));
        }
        catch
        {
            return new HttpProbe(null, null, 0, 0);
        }
        finally
        {
            TrafficMeter.Add(sent + received);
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
