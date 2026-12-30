using System.Text.Json;

namespace FastGithub.Core.Probe;

/// <summary>
/// 同步 https://api.github.com/meta 的官方网段，抽样后注入候选池。
/// 只取 IPv4，只注入 web/api/pages 三类可信族；失败保留旧数据。
/// </summary>
public sealed class GithubMeta
{
    private const long SyncIntervalMs = 6L * 60 * 60 * 1000;
    private const int PerCidr = 5;
    private const int MaxInject = 24;

    private readonly HttpClient _http;
    private long _lastSyncAt;

    public GithubMeta()
    {
        _http = new HttpClient { Timeout = TimeSpan.FromSeconds(8) };
        _http.DefaultRequestHeaders.UserAgent.ParseAdd("FastGithubWin/1.0");
        _http.DefaultRequestHeaders.Accept.ParseAdd("application/vnd.github+json");
    }

    /// <summary>/meta 的请求行与头部（Accept / UA / Host）估算值。</summary>
    private const int MetaReqOverhead = 260;

    /// <summary>内部节流：真实同步间隔 ≥ 6 小时。</summary>
    public async Task<bool> SyncAsync(IpPool pool, bool force = false, Action<string> log = null, CancellationToken ct = default)
    {
        if (!force && DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - _lastSyncAt < SyncIntervalMs) return false;

        try
        {
            var json = await _http.GetStringAsync("https://api.github.com/meta", ct);
            // /meta 的响应体就是几 KB 的网段表，同步一次记一次
            TrafficMeter.Add(MetaReqOverhead + json.Length);
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;

            Inject(root, "web", Family.Web, pool);
            Inject(root, "api", Family.Api, pool);
            Inject(root, "pages", Family.Pages, pool);

            _lastSyncAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            log?.Invoke("已同步 GitHub 官方网段（api.github.com/meta）");
            return true;
        }
        catch (Exception e)
        {
            log?.Invoke($"同步官方网段失败（保留旧数据）：{e.Message}");
            return false;
        }
    }

    private static void Inject(JsonElement root, string prop, Family family, IpPool pool)
    {
        if (!root.TryGetProperty(prop, out var arr) || arr.ValueKind != JsonValueKind.Array) return;

        var ips = new List<string>();
        foreach (var item in arr.EnumerateArray())
        {
            if (ips.Count >= MaxInject) break;
            var cidr = item.GetString();
            if (string.IsNullOrEmpty(cidr) || cidr.Contains(':')) continue; // 跳过 IPv6
            ips.AddRange(SampleCidr(cidr, PerCidr));
        }
        pool.Add(family, ips);
    }

    /// <summary>在网段内按固定偏移取样（不是首尾），尽量命中真实边缘（GitHub 常用 x.x.x.3）。</summary>
    private static IEnumerable<string> SampleCidr(string cidr, int count)
    {
        var slash = cidr.LastIndexOf('/');
        if (slash <= 0) yield break;
        if (!int.TryParse(cidr[(slash + 1)..], out var prefix)) yield break;
        if (prefix is < 8 or > 32) yield break;
        if (!TryIpToUint(cidr[..slash], out var baseVal)) yield break;

        var hostBits = 32 - prefix;
        var hostCount = 1UL << hostBits;
        if (hostCount <= 2)
        {
            yield return UintToIp(baseVal + 1);
            yield break;
        }

        var offsets = new ulong[] { 3, hostCount / 4, hostCount / 2, hostCount * 3 / 4, hostCount - 2 };
        var emitted = 0;
        foreach (var o in offsets)
        {
            if (emitted >= count) yield break;
            if (o <= 0 || o >= hostCount) continue;
            yield return UintToIp(baseVal + (uint)o);
            emitted++;
        }
    }

    private static bool TryIpToUint(string ip, out uint value)
    {
        value = 0;
        if (!System.Net.IPAddress.TryParse(ip, out var addr)) return false;
        var b = addr.GetAddressBytes();
        if (b.Length != 4) return false;
        value = ((uint)b[0] << 24) | ((uint)b[1] << 16) | ((uint)b[2] << 8) | b[3];
        return true;
    }

    private static string UintToIp(uint v)
        => $"{(v >> 24) & 0xFF}.{(v >> 16) & 0xFF}.{(v >> 8) & 0xFF}.{v & 0xFF}";
}
