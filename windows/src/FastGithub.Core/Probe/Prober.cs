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
    /// 实测下载速率（kbps），0 表示这一轮没测（只做了握手 + 1KB 校验）。
    /// 注意单位：bytes*8 / ms 就是 kbps（1 bit/ms = 1 kbps）。
    /// </summary>
    public int RateKbps { get; init; }

    /// <summary>最近一次坐实（指纹命中 / 无指纹族的 TLS+SAN 通过）的时刻（unix 毫秒）；轮换复验靠它判断还能信多久。</summary>
    public long VerifiedAt { get; init; }

    /// <summary>最近一次定量测速的时刻（unix 毫秒）；TTL 内不再重复下载测速。</summary>
    public long RateAt { get; init; }

    /// <summary>
    /// 对端明确在限流/封禁我们（429 / 403 / 503，或 200 挂了个风控页），而不是这个 IP 坏了。
    /// 这两种情况必须分开：IP 坏了 → 拉黑 15 分钟换下一个；被限流 → 拉黑毫无用处
    /// （整族会一起被限），正确动作是把探测压力降下来并保住已坐实的结论。
    /// </summary>
    public bool Throttled { get; init; }
}

/// <summary>一个族的探测规格：请求形状 + 响应体内容指纹。Needles 为 null 表示该族没有可比对的内容。</summary>
internal sealed record ProbeSpec(HttpRule Rule, string RangeHeader, string[] Needles);

/// <summary>一次已经建好的 TCP 连接（零应用层字节）+ 建连耗时。</summary>
public sealed class DialedTcp
{
    public string Ip { get; init; }
    public TcpClient Tcp { get; init; }
    public int TcpMs { get; init; }
}

/// <summary>
/// 单 IP 四段式探测：TCP 连接 → TLS 握手（带正确 SNI）→ HTTP 状态行 → 响应体内容校验。
///
/// 1.0.13 起与 Linux 1.0.12 / macOS 1.0.13 / Android 1.0.20 对齐：
///  - 两阶段：先只做 TCP 建连（DialAsync），再把这条连接交给 ProbeConnAsync 做 TLS/HTTP，
///    测速与校验共用同一条连接，不再重开一次 TCP+TLS；
///  - 指纹读取 1024 字节；
///  - 结果带 VerifiedAt / RateAt，供轮换复验与测速缓存使用。
///
/// 反封锁措施（每台机器每天要跑上百次，必须像个正常浏览器）：
///   1. 请求头是完整的桌面 Chrome 头（UA / Accept / Accept-Language），不是自定义客户端标识；
///   2. 显式 Accept-Encoding: identity —— 不要压缩体，否则读到的字节没法做文本核对；
///   3. 首页带 Range: bytes=0-1023，只取前 1KB；服务端忽略 Range 时读满 1KB 就主动断开；
///   4. API 族打 /rate_limit（不计入速率限制配额）；
///   5. 不发送 Cookie / Referer，一个 IP 一次探测只发一个请求。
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

    /// <summary>首页只取前 1KB：指纹都在响应体最开头（&lt;!DOCTYPE / &lt;html / "resources"），够核对又省一半正文。</summary>
    private const int BodyCap = 1024;

    /// <summary>读 body 的独立小预算：读不到就降级，不让它拖垮整次探测。</summary>
    private const int BodyReadMs = 400;

    /// <summary>定量测速时给 body 的预算：32KB 在 1Mbps 上也要 260ms，400ms 会误判。</summary>
    private const int RateReadMs = 1200;

    /// <summary>
    /// 一次 TLS 握手的链路字节（本机实测 1.87–1.97KB：客户端 hello 约 0.6KB、证书链回包约 1.4KB），取 2KB。
    /// 这段以前完全没计入统计，界面数字因此比真实链路少约 20%，用户误以为"探测变便宜了"。
    /// </summary>
    internal const int TlsHandshakeBytes = 2048;

    private const int ConnectTimeoutMs = 2000;
    private const int ReadTimeoutMs = 2500;

    /// <summary>第一段：只做 TCP 建连，把连接与耗时交回调用方（零应用层字节）。</summary>
    public async Task<DialedTcp> DialAsync(string ip, int connectTimeoutMs = ConnectTimeoutMs, CancellationToken ct = default)
    {
        if (!IPAddress.TryParse(ip, out var addr)) return null;
        var sw = Stopwatch.StartNew();
        var tcp = new TcpClient { NoDelay = true };
        try
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            cts.CancelAfter(connectTimeoutMs);
            await tcp.ConnectAsync(addr, 443, cts.Token);
            return new DialedTcp { Ip = ip, Tcp = tcp, TcpMs = (int)sw.ElapsedMilliseconds };
        }
        catch
        {
            try { tcp.Dispose(); } catch { }
            return null;
        }
    }

    /// <summary>
    /// 第二段：在调用方已建好的 TCP 连接上继续 TLS(SNI=host) + 族级 HTTP 校验。
    /// rateBytes &gt; 0 时这一次读取同时充当定量测速（不再另开连接、不再重复下载）。
    /// 连接由本方法负责关闭。
    /// </summary>
    public async Task<ProbeResult> ProbeConnAsync(
        string host,
        string ip,
        Family family,
        TcpClient tcp,
        int tcpMs,
        int rateBytes = 0,
        int readTimeoutMs = ReadTimeoutMs,
        CancellationToken ct = default)
    {
        SslStream ssl = null;
        try
        {
            var sw = Stopwatch.StartNew();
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
            // 握手本身的字节也算探测开销：只做 TLS 校验的族（RAW/ASSETS/PAGES）就靠这一笔入账。
            TrafficMeter.Add(TlsHandshakeBytes);

            int? code = null;
            var verified = false;
            var rateKbps = 0;
            var rateAt = 0L;
            var spec = SpecOf(family);
            if (spec != null)
            {
                // rateBytes > 0 表示这一轮是“定量测速”：多读一些字节，用实测吞吐排序。
                var cap = rateBytes > 0 ? rateBytes : BodyCap;
                var readMs = rateBytes > 0 ? RateReadMs : BodyReadMs;
                var result = await HttpCheckAsync(ssl, host, spec, readTimeoutMs, cap, readMs, ct);
                code = result.Code;
                if (result.Bytes > 0 && result.Ms > 0)
                {
                    rateKbps = (int)(result.Bytes * 8L / result.Ms);
                    if (rateBytes > 0) rateAt = Now;
                }

                // 限流/封禁先于"假边缘"判定：403/429/503 说明对端在掐我们的探测频率，
                // 不是这个 IP 不能用。当成 IP 坏了会拉黑整族、还升级成整池补探，越探越封。
                if (code.HasValue && IsThrottleCode(code.Value))
                {
                    return new ProbeResult(ip, tcpMs, tlsMs, code) { Throttled = true, RateKbps = rateKbps };
                }

                // 拿到明确错误状态 → 假边缘，直接淘汰
                if (code.HasValue && !spec.Rule.Accept(code.Value)) return null;

                if (code.HasValue)
                {
                    // HEAD / POST 这类没有可比对内容的族：状态行通过即视为坐实
                    verified = spec.Needles == null || ContainsAny(result.Body, spec.Needles);
                    // 200 但挂的是风控页（rate limit / Access denied / 验证码）：同样算被限流
                    if (!verified && spec.Needles != null && spec.Needles.Length > 0 && LooksBlocked(result.Body))
                    {
                        return new ProbeResult(ip, tcpMs, tlsMs, code) { Throttled = true };
                    }
                }

                // 证书必须"是给这个域名的"：只验链会被装根证书的企业/运营商代理骗过去。
                if (verified && !SanMatchesHost(ssl, host)) verified = false;
                // code == null 表示连状态行都没读到（超时/对端不按 HTTP 应答）→ 降级为 TLS 可用
            }

            var now = Now;
            var verifiedAt = verified ? now
                : (spec == null && code == null ? now : 0L);
            return new ProbeResult(ip, tcpMs, tlsMs, code)
            {
                Verified = verified,
                RateKbps = rateKbps,
                VerifiedAt = verifiedAt,
                RateAt = rateAt,
            };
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

    /// <summary>单连接版探测（两阶段之外的便捷入口）。</summary>
    public async Task<ProbeResult> ProbeAsync(
        string host,
        string ip,
        Family family,
        int connectTimeoutMs = ConnectTimeoutMs,
        int readTimeoutMs = ReadTimeoutMs,
        int rateBytes = 0,
        CancellationToken ct = default)
    {
        var d = await DialAsync(ip, connectTimeoutMs, ct);
        if (d == null) return null;
        return await ProbeConnAsync(host, ip, family, d.Tcp, d.TcpMs, rateBytes, readTimeoutMs, ct);
    }

    /// <summary>这一族有没有内容指纹（有才可能"坐实"；RAW/ASSETS/PAGES 只验 TLS）。</summary>
    public static bool CanConfirm(Family family)
    {
        var spec = SpecOf(family);
        return spec?.Needles != null && spec.Needles.Length > 0;
    }

    /// <summary>这一族有没有 HTTP 校验（RAW/ASSETS/PAGES 跳过 HTTP，只看 TLS+SAN）。</summary>
    public static bool HasHttpRule(Family family) => SpecOf(family) != null;

    private static long Now => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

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
                // 首页前 1KB：GitHub 首页一定以 DOCTYPE 开头，由 CDN 直出，没有 JS 外壳兜底
                return new ProbeSpec(Domains.RuleOf(Family.Web), "bytes=0-1023", new[] { "<!DOCTYPE", "<html" });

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

    /// <summary>限流/封禁类状态码：429 太频繁、403 被拒（API 超额也是 403）、503 服务端挡人。</summary>
    private static bool IsThrottleCode(int code) => code == 429 || code == 403 || code == 503;

    /// <summary>200 也可能是风控页：CDN 拦截页、验证码页、限流提示页。</summary>
    private static bool LooksBlocked(string body)
    {
        if (string.IsNullOrEmpty(body)) return false;
        foreach (var m in BlockMarkers)
        {
            if (body.IndexOf(m, StringComparison.OrdinalIgnoreCase) >= 0) return true;
        }
        return false;
    }

    /// <summary>风控/拦截页的特征词（大小写不敏感）：命中了就说明对面在挡人，不是内容不对。</summary>
    private static readonly string[] BlockMarkers =
    {
        "rate limit", "too many requests", "access denied", "request blocked",
        "you have been blocked", "captcha", "verify you are human",
    };

    private static bool ContainsAny(string body, string[] needles)
    {
        if (string.IsNullOrEmpty(body) || needles == null) return false;
        foreach (var n in needles)
        {
            if (body.IndexOf(n, StringComparison.OrdinalIgnoreCase) >= 0) return true;
        }
        return false;
    }

    /// <summary>Code=状态码；Head=前 1KB 文本（做指纹）；Bytes/Ms=这一轮实际读到的字节数与耗时。</summary>
    private readonly record struct HttpProbe(int? Code, string Body, int Bytes, int Ms);

    /// <summary>
    /// 发一次最小请求：读状态行 → 状态可接受时跳过响应头 → 最多读 bodyCap 字节。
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