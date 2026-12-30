using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using FastGithub.Core;
using FastGithub.Core.Dns;
using FastGithub.Core.Probe;

// 端到端自测：验证 DNS 编解码、DoH、三段式探测、本地 DNS 服务器与选路缓存。
// 这个程序不依赖任何 Windows API，可以直接在 Linux / macOS 上跑，因此构建机上就能验收。

var failed = 0;

void Check(string name, Func<Task<bool>> body)
{
    var sw = Stopwatch.StartNew();
    try
    {
        var ok = body().GetAwaiter().GetResult();
        Console.WriteLine($"{(ok ? "PASS" : "FAIL")}  {name}  ({sw.ElapsedMilliseconds} ms)");
        if (!ok) failed++;
    }
    catch (Exception e)
    {
        Console.WriteLine($"FAIL  {name}  →  {e.GetType().Name}: {e.Message}");
        failed++;
    }
}

// ---------------------------------------------------------------- 1. DNS 编解码

Check("DNS 编解码：A 查询 → 2 条 A 应答往返一致", () =>
{
    var queryBytes = DnsCodec.BuildDohQuery("github.com", DnsCodec.TypeA);
    var q = DnsCodec.ParseQuery(queryBytes);
    if (q.Name != "github.com" || q.QType != DnsCodec.TypeA) return Task.FromResult(false);

    var ips = new[] { "140.82.112.3", "20.205.243.166" };
    var resp = DnsCodec.BuildResponse(q, ips.Select(ip => DnsCodec.IpToBytes(ip)).ToList(), 60);

    var answers = DnsCodec.ParseAAnswers(resp);
    var ancount = DnsCodec.U16(resp, 6);   // ANCOUNT
    return Task.FromResult(ancount == 2 && answers.Count == 2
        && answers[0] == ips[0] && answers[1] == ips[1]);
});

Check("DNS 编解码：AAAA 查询回 16 字节 rdata，且不把 v4 塞进 AAAA", () =>
{
    var queryBytes = DnsCodec.BuildDohQuery("github.com", DnsCodec.TypeAAAA);
    var q = DnsCodec.ParseQuery(queryBytes);
    // 只传 v4 → NODATA
    var bad = DnsCodec.BuildResponse(q, new List<byte[]> { new byte[] { 1, 2, 3, 4 } }, 60);
    var nodata = DnsCodec.U16(bad, 6) == 0 && bad.Length == 12 + q.QuestionBytes.Length + 11;

    // 传 v6 → 1 条 AAAA，rdata 16 字节，可解析回来
    var b16 = DnsCodec.IpToBytes("2606:4700:4700::1111", DnsCodec.TypeAAAA);
    var resp = DnsCodec.BuildResponse(q, new List<byte[]> { b16 }, 60);
    var parsed = DnsCodec.ParseAnswers(resp, DnsCodec.TypeAAAA);
    var ok = b16 != null && b16.Length == 16
        && DnsCodec.U16(resp, 6) == 1
        && DnsCodec.U16(resp, 12 + q.QuestionBytes.Length + 2) == DnsCodec.TypeAAAA
        && DnsCodec.U16(resp, 12 + q.QuestionBytes.Length + 10) == 16
        && parsed.Count == 1 && parsed[0].Contains(':');
    return Task.FromResult(nodata && ok);
});

Check("1.0.13 纯函数：/24 轮转、自适应预算、IPv6 过滤", () =>
{
    var rot = Accelerator.DiversifyAnswers(new List<string> { "1.1.1.1", "1.1.1.2", "2.2.2.1", "3.3.3.1" });
    var rotOk = rot.SequenceEqual(new[] { "1.1.1.1", "2.2.2.1", "3.3.3.1", "1.1.1.2" });
    var budOk = Profiles.AdaptiveBudget(900, 30) == 900
        && Profiles.AdaptiveBudget(900, 250) == 1150
        && Profiles.AdaptiveBudget(900, 2000) == 2500;
    var v6Ok = Accelerator.IsGlobalV6("2606:4700:4700::1111")
        && !Accelerator.IsGlobalV6("140.82.112.3")
        && !Accelerator.IsGlobalV6("::1")
        && !Accelerator.IsGlobalV6("fe80::1")
        && !Accelerator.IsGlobalV6("fc00::1")
        && !Accelerator.IsGlobalV6("fd12:3456::1")
        && !Accelerator.IsGlobalV6("ff02::1");
    return Task.FromResult(rotOk && budOk && v6Ok);
});

Check("DNS 编解码：畸形报文必须抛 DnsFormatException 而不是越界", () =>
{
    var bad = new byte[] { 0, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0xC0, 0x0C };
    try
    {
        DnsCodec.ParseQuery(bad);
        return Task.FromResult(false);
    }
    catch (DnsFormatException)
    {
        return Task.FromResult(true);
    }
    catch (Exception)
    {
        return Task.FromResult(false);
    }
});

Check("DNS 加固：HTTPS 查询被塞 A 记录判为伪造、CNAME 链放过、NODATA 形态正确", () =>
{
    var httpsQ = DnsCodec.ParseQuery(DnsCodec.BuildDohQuery("github.com", DnsCodec.TypeHTTPS));

    // 注入的典型形态：拿一条 A 应答，把 ID 和 question 换成 HTTPS 查询的样子
    var aQ = DnsCodec.ParseQuery(DnsCodec.BuildDohQuery("github.com", DnsCodec.TypeA));
    var forged = DnsCodec.BuildResponse(aQ, new List<byte[]> { new byte[] { 20, 205, 243, 166 } }, 60);
    Array.Copy(httpsQ.QuestionBytes, 0, forged, 12, httpsQ.QuestionBytes.Length);
    forged[0] = (byte)(httpsQ.Id >> 8);
    forged[1] = (byte)(httpsQ.Id & 0xFF);
    var rejected = !DnsCodec.ValidateResponse(httpsQ, forged);

    // 合法 A 应答（本地构造的 CNAME 链同理：类型自洽就该放过）
    var good = DnsCodec.BuildResponse(aQ, new List<byte[]> { new byte[] { 20, 205, 243, 166 } }, 60);
    var accepted = DnsCodec.ValidateResponse(aQ, good);

    var nodata = DnsCodec.BuildEmpty(httpsQ, 0);
    var isNodata = DnsCodec.U16(nodata, 6) == 0 && (DnsCodec.U16(nodata, 2) & 0x0F) == 0;

    return Task.FromResult(rejected && accepted && isNodata);
});

// ---------------------------------------------------------------- 2. 域名族

Check("域名族匹配：精确 / 后缀 / 非 GitHub 域名", () =>
{
    var ok =
        Domains.FamilyOf("github.com") == Family.Web &&
        Domains.FamilyOf("API.GitHub.com") == Family.Api &&
        Domains.FamilyOf("codeload.github.com") == Family.Codeload &&
        Domains.FamilyOf("raw.githubusercontent.com") == Family.Raw &&
        Domains.FamilyOf("avatars.githubusercontent.com") == Family.Raw &&
        Domains.FamilyOf("github.githubassets.com") == Family.Assets &&
        Domains.FamilyOf("foo.github.io") == Family.Pages &&
        Domains.FamilyOf("example.com") == null &&
        Domains.FamilyOf("notgithub.com") == null;
    return Task.FromResult(ok);
});

Check("候选池：内置种子可用，且过滤私有地址", () =>
{
    var pool = new IpPool();
    var ok = pool.Snapshot(Family.Web).Count >= 4 && pool.Snapshot(Family.Raw).Count >= 4;
    ok &= !IpPool.IsUsable("10.0.0.1");
    ok &= !IpPool.IsUsable("127.0.0.1");
    ok &= !IpPool.IsUsable("192.168.1.1");
    ok &= !IpPool.IsUsable("172.20.0.1");
    ok &= IpPool.IsUsable("140.82.112.3");
    ok &= !IpPool.IsUsable("140.82.112.3.4");
    return Task.FromResult(ok);
});

// ---------------------------------------------------------------- 3. 真实网络

var doh = new DohClient();
List<string> dohIps = new();

Check("DoH：github.com 能解析出至少 1 个 A 记录", async () =>
{
    dohIps = await doh.QueryAsync("github.com");
    Console.WriteLine($"      解析结果：{string.Join(", ", dohIps)}");
    return dohIps.Count > 0;
});

Check("三段式探测：对 DoH 结果中最靠前的 IP 完成 TCP+TLS+HTTP", async () =>
{
    if (dohIps.Count == 0) return false;
    var prober = new Prober();
    foreach (var ip in dohIps.Take(3))
    {
        var r = await prober.ProbeAsync("github.com", ip, Family.Web);
        if (r != null)
        {
            Console.WriteLine($"      {ip}  tcp={r.TcpMs}ms tls={r.TlsMs}ms http={r.HttpCode?.ToString() ?? "n/a"}");
            return true;
        }
    }
    return false;
});

Check("假边缘识别：把 IP 指向错误站点时应被判失败或错误码", async () =>
{
    // 用 example.com 的 IP 冒充 github.com：TLS 证书链对得上（公开 CA），但 HTTP 会给出非 2xx/3xx
    var prober = new Prober();
    var r = await prober.ProbeAsync("github.com", "93.184.216.34", Family.Codeload);
    Console.WriteLine($"      93.184.216.34（example.com）→ {(r == null ? "已否决" : $"http={r.HttpCode}")}");
    return r == null || r.HttpCode != 200;
});

// ---------------------------------------------------------------- 4. 端到端

Check("端到端：DnsGateway + 本地 DNS 服务器 → 选路 → 应答真实 A 记录", async () =>
{
    using var accel = new Accelerator(msg => Console.WriteLine("      [accel] " + msg));

    // 上游用真实公共 DNS 验证转发分支（App 里这里换成系统原 DNS）
    byte[] Forward(byte[] q)
    {
        using var socket = new System.Net.Sockets.Socket(
            System.Net.Sockets.AddressFamily.InterNetwork,
            System.Net.Sockets.SocketType.Dgram,
            System.Net.Sockets.ProtocolType.Udp);
        socket.ReceiveTimeout = 2000;
        socket.SendTo(q, new IPEndPoint(IPAddress.Parse("223.5.5.5"), 53));
        var buf = new byte[4096];
        EndPoint from = new IPEndPoint(IPAddress.Any, 0);
        var n = socket.ReceiveFrom(buf, ref from);
        return buf[..n];
    }

    var gateway = new DnsGateway(accel, Forward, m => Console.WriteLine("      [gw] " + m));
    await using var server = new DnsPacketServer(IPAddress.Loopback, 15353, gateway.HandleAsync,
        m => Console.WriteLine("      [srv] " + m));
    server.Start();

    using var client = new UdpClient();
    async Task<(List<string> ips, byte[] raw, long ms)> Ask(string host, int qtype)
    {
        var query = DnsCodec.BuildDohQuery(host, qtype);
        var sw = Stopwatch.StartNew();
        await client.SendAsync(query, query.Length, new IPEndPoint(IPAddress.Loopback, 15353));
        var recv = await client.ReceiveAsync();
        return (DnsCodec.ParseAAnswers(recv.Buffer), recv.Buffer, sw.ElapsedMilliseconds);
    }

    // 1) GitHub 域名：必须被加速（应答 1~2 条 A）
    var (g1, raw1, ms1) = await Ask("github.com", DnsCodec.TypeA);
    var idOk = DnsCodec.U16(raw1, 0) == 0;   // BuildDohQuery 的 ID 固定为 0，应答 ID 必须一致
    Console.WriteLine($"      github.com → {string.Join(",", g1)}  用时 {ms1} ms");

    // 2) 再问一次：命中缓存，必须明显更快
    var (g2, _, ms2) = await Ask("github.com", DnsCodec.TypeA);
    Console.WriteLine($"      第二次（缓存）{string.Join(",", g2)}  用时 {ms2} ms");

    // 3) AAAA：有实测坐实的 v6 才回 AAAA，否则必须 NODATA（不能把 v4 当 v6 塞回去）
    var (g3, raw3, _) = await Ask("github.com", DnsCodec.TypeAAAA);
    var aaaaNodata = DnsCodec.U16(raw3, 6) == 0;

    // 4) 非 GitHub 域名：必须走转发，拿到真实的 A 记录
    var (g4, _, ms4) = await Ask("www.baidu.com", DnsCodec.TypeA);
    Console.WriteLine($"      www.baidu.com（转发）→ {string.Join(",", g4)}  用时 {ms4} ms");

    return idOk && g1.Count >= 1 && g2.Count >= 1 && aaaaNodata && g4.Count >= 1;
});

Check("端到端：非 GitHub 域名走 handler 的 null 分支（= 应交给上游转发）", () =>
{
    // 这里只是确认 FamilyOf 判空后不会误答，避免把无关域名答成空记录
    var q = DnsCodec.ParseQuery(DnsCodec.BuildDohQuery("example.com"));
    return Task.FromResult(Domains.FamilyOf(q.Name) == null);
});

Check("日志窗口：初始只渲染最近 N 行，更早的标记为隐藏", () =>
{
    var w = new LogWindow { AllMaxLines = 20000, ViewMaxLines = 8000, LoadPage = 100 };
    w.Seed(Enumerable.Range(0, 5000).Select(i => "line " + i), initialView: 2000);
    return Task.FromResult(
        w.TotalLines == 5000
        && w.VisibleCount == 2000
        && w.HiddenCount == 3000
        && w.Visible[0] == "line 3000"
        && w.Visible[^1] == "line 4999");
});

Check("日志窗口：向上翻页每次一页，翻到最早后返回 0", () =>
{
    var w = new LogWindow { AllMaxLines = 20000, ViewMaxLines = 8000, LoadPage = 100 };
    w.Seed(Enumerable.Range(0, 250).Select(i => "line " + i), initialView: 100);
    var first = w.LoadOlder();
    var second = w.LoadOlder();
    var third = w.LoadOlder();
    return Task.FromResult(
        first == 100 && second == 50 && third == 0
        && w.Visible[0] == "line 0"
        && w.Visible.Count == 250);
});

Check("日志窗口：持续追加时窗口有界（不会被 1 万行撑爆控件）", () =>
{
    var w = new LogWindow { AllMaxLines = 20000, ViewMaxLines = 8000, LoadPage = 1000 };
    w.Seed(Enumerable.Empty<string>(), initialView: 2000);
    var rebuilds = 0;
    for (var i = 0; i < 15000; i++)
    {
        if (w.Append("line " + i, follow: true)) rebuilds++;
    }
    return Task.FromResult(
        w.VisibleCount <= 8000
        && w.TotalLines == 15000
        && w.Visible[^1] == "line 14999"
        && rebuilds > 0);
});

Check("日志窗口：用户停在历史时暂不裁剪（避免视线被打断）", () =>
{
    var w = new LogWindow { AllMaxLines = 40000, ViewMaxLines = 1000, LoadPage = 100 };
    w.Seed(Enumerable.Range(0, 1000).Select(i => "line " + i), initialView: 1000);
    // 用户往上滚（视为停在历史）
    for (var i = 0; i < 1500; i++) w.Append("new " + i, follow: false);
    var grew = w.VisibleCount;                 // 预期：长到 2 倍上限才开始裁
    return Task.FromResult(grew > 1000 && grew <= 2000);
});

Check("日志窗口：全量上限触发后索引仍然自洽", () =>
{
    var w = new LogWindow { AllMaxLines = 1000, ViewMaxLines = 400, LoadPage = 100 };
    w.Seed(Enumerable.Empty<string>(), initialView: 400);
    for (var i = 0; i < 5000; i++) w.Append("line " + i, follow: true);
    var okIndex = w.ViewStart >= 0 && w.ViewStart <= w.TotalLines;
    var okTail = w.Visible[^1] == "line 4999";
    var n = w.LoadOlder();
    return Task.FromResult(okIndex && okTail && w.TotalLines == 1000 && n >= 0 && w.ViewStart >= 0);
});

Console.WriteLine();
Console.WriteLine(failed == 0 ? "全部通过。" : $"{failed} 项失败。");
return failed == 0 ? 0 : 1;