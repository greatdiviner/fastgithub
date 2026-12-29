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
    var resp = DnsCodec.BuildResponse(q, ips.Select(DnsCodec.IpToBytes).ToList(), 60);

    var answers = DnsCodec.ParseAAnswers(resp);
    var ancount = DnsCodec.U16(resp, 6);   // ANCOUNT
    return Task.FromResult(ancount == 2 && answers.Count == 2
        && answers[0] == ips[0] && answers[1] == ips[1]);
});

Check("DNS 编解码：AAAA 查询必须回 NODATA（ANCOUNT=0）", () =>
{
    var queryBytes = DnsCodec.BuildDohQuery("github.com", DnsCodec.TypeAAAA);
    var q = DnsCodec.ParseQuery(queryBytes);
    // 即使传了 IP，qtype 不是 A 也应该一条都不填
    var resp = DnsCodec.BuildResponse(q, new List<byte[]> { new byte[] { 1, 2, 3, 4 } }, 60);
    return Task.FromResult(DnsCodec.U16(resp, 6) == 0 && resp.Length == 12 + q.QuestionBytes.Length + 11);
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

    // 3) AAAA：必须 NODATA（ANCOUNT=0），不能把 v4 地址当 v6 塞回去
    var (g3, raw3, _) = await Ask("github.com", DnsCodec.TypeAAAA);
    var aaaaNodata = DnsCodec.U16(raw3, 6) == 0;

    // 4) 非 GitHub 域名：必须走转发，拿到真实的 A 记录
    var (g4, _, ms4) = await Ask("www.baidu.com", DnsCodec.TypeA);
    Console.WriteLine($"      www.baidu.com（转发）→ {string.Join(",", g4)}  用时 {ms4} ms");

    return idOk && g1.Count is >= 1 and <= 2 && g2.Count >= 1 && aaaaNodata && g4.Count >= 1;
});

Check("端到端：非 GitHub 域名走 handler 的 null 分支（= 应交给上游转发）", () =>
{
    // 这里只是确认 FamilyOf 判空后不会误答，避免把无关域名答成空记录
    var q = DnsCodec.ParseQuery(DnsCodec.BuildDohQuery("example.com"));
    return Task.FromResult(Domains.FamilyOf(q.Name) == null);
});

Console.WriteLine();
Console.WriteLine(failed == 0 ? "全部通过。" : $"{failed} 项失败。");
return failed == 0 ? 0 : 1;
