using System.Net.Http.Headers;
using System.Text.Json;

namespace FastGithub.Core.Probe;

/// <summary>
/// 同步 https://api.github.com/meta 的官方网段，抽样后注入候选池。
/// 只取 IPv4，只注入 web/api/pages 三类可信族；失败保留旧数据。
///
/// 1.0.13 起带 If-None-Match 做条件请求：网段没变时服务端回 304（零正文），
/// ETag 落盘（meta-etag.txt），重启后仍能省掉每 6 小时一次的整包 JSON。
/// </summary>
public sealed class GithubMeta
{
    private const long SyncIntervalMs = 6L * 60 * 60 * 1000;
    private const int PerCidr = 5;
    private const int MaxInject = 24;

    /// <summary>/meta 的请求行与头部（Accept / UA / Host）估算值。</summary>
    private const int MetaReqOverhead = 260;

    private readonly HttpClient _http;
    private long _lastSyncAt;
    private string _etag;

    /// <summary>ETag 落盘文件（由 MainForm 注入 %LOCALAPPDATA%\FastGithubWin\meta-etag.txt）。</summary>
    public string EtagFile { get; set; }

    public GithubMeta()
    {
        _http = new HttpClient { Timeout = TimeSpan.FromSeconds(8) };
        _http.DefaultRequestHeaders.UserAgent.ParseAdd("FastGithubWin/1.0");
        _http.DefaultRequestHeaders.Accept.ParseAdd("application/vnd.github+json");
    }

    /// <summary>内部节流：真实同步间隔 ≥ 6 小时。</summary>
    public async Task<bool> SyncAsync(IpPool pool, bool force = false, Action<string> log = null, CancellationToken ct = default)
    {
        if (!force && DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - _lastSyncAt < SyncIntervalMs) return false;
        if (_etag == null)
        {
            try
            {
                if (!string.IsNullOrEmpty(EtagFile) && File.Exists(EtagFile))
                {
                    var saved = File.ReadAllText(EtagFile).Trim();
                    if (saved.Length > 0) _etag = saved;
                }
            }
            catch { }
        }

        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, "https://api.github.com/meta");
            if (!string.IsNullOrEmpty(_etag)) req.Headers.TryAddWithoutValidation("If-None-Match", _etag);
            using var resp = await _http.SendAsync(req, ct);
            if ((int)resp.StatusCode == 304)
            {
                // 网段没变：没有正文，只记一次请求头开销，也算同步过了
                TrafficMeter.Add(MetaReqOverhead + 200);
                _lastSyncAt = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                return true;
            }
            if (!resp.IsSuccessStatusCode) return false;

            var json = await resp.Content.ReadAsStringAsync(ct);
            // /meta 的响应体就是几 KB 的网段表，同步一次记一次
            TrafficMeter.Add(MetaReqOverhead + json.Length);
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;

            Inject(root, "web", Family.Web, pool);
            Inject(root, "api", Family.Api, pool);
            Inject(root, "pages", Family.Pages, pool);

            var tag = resp.Headers.ETag?.ToString();
            if (!string.IsNullOrEmpty(tag))
            {
                _etag = tag;
                try
                {
                    if (!string.IsNullOrEmpty(EtagFile))
                    {
                        var dir = Path.GetDirectoryName(EtagFile);
                        if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
                        File.WriteAllText(EtagFile, tag);
                    }
                }
                catch { }
            }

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
