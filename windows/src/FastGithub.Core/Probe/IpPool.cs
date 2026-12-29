using System.Collections.Concurrent;
using System.Net;

namespace FastGithub.Core.Probe;

/// <summary>
/// 按族隔离的候选 IP 池。三个来源：内置种子、/meta 官方网段抽样、DoH 临时结果。
/// 关键约束：池子按族隔离——把主站 IP 混进 codeload 族会选到假边缘。
/// </summary>
public sealed class IpPool
{
    private const int MaxPerFamily = 64;

    private readonly ConcurrentDictionary<Family, ConcurrentDictionary<string, byte>> _pool = new();

    public IpPool()
    {
        foreach (var (family, ips) in Seeds)
        {
            var set = new ConcurrentDictionary<string, byte>(StringComparer.Ordinal);
            foreach (var ip in ips) set.TryAdd(ip, 0);
            _pool[family] = set;
        }
    }

    public void Add(Family family, IEnumerable<string> ips)
    {
        if (ips == null) return;
        var set = _pool.GetOrAdd(family, _ => new ConcurrentDictionary<string, byte>(StringComparer.Ordinal));
        foreach (var ip in ips)
        {
            if (!IsUsable(ip)) continue;
            set.TryAdd(ip, 0);
            while (set.Count > MaxPerFamily)
            {
                // 简单裁剪：随机踢掉一个（足够用，无需 LRU）
                foreach (var key in set.Keys)
                {
                    set.TryRemove(key, out _);
                    break;
                }
            }
        }
    }

    public List<string> Snapshot(Family family)
        => _pool.TryGetValue(family, out var set) ? set.Keys.ToList() : new List<string>();

    /// <summary>过滤私有 / 保留 / 组播地址，避免把内网地址当候选。</summary>
    public static bool IsUsable(string ip)
    {
        if (!IPAddress.TryParse(ip, out var addr)) return false;
        if (addr.AddressFamily != System.Net.Sockets.AddressFamily.InterNetwork) return false;
        var b = addr.GetAddressBytes();
        var first = b[0];
        if (first == 10 || first == 127 || first == 0 || first >= 224) return false;
        if (first == 192 && b[1] == 168) return false;
        if (first == 172 && b[1] >= 16 && b[1] <= 31) return false;
        if (first == 169 && b[1] == 254) return false;
        if (first == 100 && b[1] >= 64 && b[1] <= 127) return false; // CGNAT
        return true;
    }

    /// <summary>内置种子：仅作为"待测候选"，不可用的会被探测淘汰并拉黑 15 分钟。</summary>
    public static readonly IReadOnlyDictionary<Family, string[]> Seeds = new Dictionary<Family, string[]>
    {
        [Family.Web] = new[] { "140.82.112.3", "140.82.113.3", "140.82.114.3", "140.82.121.3", "20.205.243.166", "20.27.177.113" },
        [Family.Api] = new[] { "140.82.112.5", "140.82.113.5", "20.205.243.168" },
        [Family.Codeload] = new[] { "140.82.112.9", "140.82.113.9", "20.205.243.165" },
        [Family.Uploads] = new[] { "140.82.112.9", "140.82.113.9", "20.205.243.165" },
        [Family.Raw] = new[] { "185.199.108.133", "185.199.109.133", "185.199.110.133", "185.199.111.133" },
        [Family.Assets] = new[] { "185.199.108.154", "185.199.109.154", "185.199.110.154", "185.199.111.154" },
        [Family.Pages] = new[] { "185.199.108.153", "185.199.109.153", "185.199.110.153", "185.199.111.153" },
    };
}
