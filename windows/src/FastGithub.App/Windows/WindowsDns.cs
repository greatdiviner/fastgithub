using System.Diagnostics;
using System.Management;
using System.Net;
using System.Net.NetworkInformation;
using System.Text.Json;

namespace FastGithub.App.Windows;

public sealed class DnsAdapterInfo
{
    public int Index { get; set; }
    public string Description { get; set; } = "";
    public string SettingId { get; set; } = "";
    /// <summary>true 表示该网卡原本是「手动指定 DNS」，false 表示 DNS 来自 DHCP。</summary>
    public bool HasStatic { get; set; }
    public List<string> StaticServers { get; set; } = new();
    /// <summary>抓快照那一刻系统实际生效的 DNS（含 DHCP 下发的），用于当上游转发。</summary>
    public List<string> EffectiveServers { get; set; } = new();
}

public sealed class DnsSnapshot
{
    public string CapturedAt { get; set; } = "";
    public string MachineName { get; set; } = "";
    public List<DnsAdapterInfo> Adapters { get; set; } = new();
    public List<string> Upstreams { get; set; } = new();

    public IEnumerable<string> Describe()
        => Adapters.Select(a => $"{a.Description} (#{a.Index}) {(a.HasStatic ? "静态 " + string.Join(",", a.StaticServers) : "DHCP 下发 " + string.Join(",", a.EffectiveServers))}");
}

/// <summary>
/// Windows 侧 DNS 接管。
///
/// 手段：WMI 的 Win32_NetworkAdapterConfiguration.SetDNSServerSearchOrder 把活动网卡的主 DNS 改成
/// 127.0.0.1。这等价于 netsh / Set-DnsClientServerAddress，但不依赖外部进程、有明确返回码。
///
/// 还原策略（关键，不能用"重置为自动"一刀切）：
///  - 原本手动指定过 DNS（DNSServerSearchOrder 非空）→ 按原列表逐条写回；
///  - 原本由 DHCP 下发（DNSServerSearchOrder 为空）→ 传 null，交回 DHCP。
/// 这样才不会把用户的静态 DNS 配置改成"自动获取"。
///
/// 崩溃兜底：切换前把快照写入 ProgramData，正常停止时删除；下次启动发现残留说明上次没还原，先还原再干活。
/// </summary>
public static class WindowsDns
{
    public const string LocalDns = "127.0.0.1";

    private static readonly string StateDir =
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "FastGithubWin");

    public static string StatePath => Path.Combine(StateDir, "state.json");

    // ---------------------------------------------------------------- 快照

    public static DnsSnapshot Capture()
    {
        var snapshot = new DnsSnapshot
        {
            CapturedAt = DateTimeOffset.Now.ToString("yyyy-MM-dd HH:mm:ss"),
            MachineName = Environment.MachineName,
        };

        var effective = EffectiveDnsMap();
        var allEffective = new List<string>();

        using var searcher = new ManagementObjectSearcher(
            "SELECT Index, Description, SettingID, DNSServerSearchOrder, IPAddress FROM Win32_NetworkAdapterConfiguration WHERE IPEnabled = TRUE");

        foreach (ManagementObject obj in searcher.Get())
        {
            try
            {
                var desc = obj["Description"] as string ?? "";
                var index = Convert.ToInt32(obj["Index"] ?? 0);
                var ipv4 = (obj["IPAddress"] as string[] ?? Array.Empty<string>())
                    .Where(x => IPAddress.TryParse(x, out var a) && a.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork)
                    .ToList();
                if (ipv4.Count == 0) continue;

                var staticServers = (obj["DNSServerSearchOrder"] as string[] ?? Array.Empty<string>())
                    .Where(x => !string.IsNullOrWhiteSpace(x)).ToList();

                var eff = effective.TryGetValue(desc, out var e) ? e : new List<string>();
                allEffective.AddRange(eff);

                snapshot.Adapters.Add(new DnsAdapterInfo
                {
                    Index = index,
                    Description = desc,
                    SettingId = obj["SettingID"] as string ?? "",
                    HasStatic = staticServers.Count > 0,
                    StaticServers = staticServers,
                    EffectiveServers = eff,
                });
            }
            finally
            {
                obj.Dispose();
            }
        }

        // 上游 = 当前真实生效的 DNS（排除回环），去重；再补公共 DNS 兜底。
        var upstreams = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (var ip in allEffective.Concat(snapshot.Adapters.SelectMany(a => a.EffectiveServers)))
        {
            if (!IPAddress.TryParse(ip, out var addr)) continue;
            if (addr.AddressFamily != System.Net.Sockets.AddressFamily.InterNetwork) continue;
            if (IPAddress.IsLoopback(addr)) continue;
            if (seen.Add(ip)) upstreams.Add(ip);
        }
        foreach (var fallback in new[] { "223.5.5.5", "119.29.29.29", "180.76.76.76" })
        {
            if (seen.Add(fallback)) upstreams.Add(fallback);
        }
        snapshot.Upstreams = upstreams;

        if (snapshot.Adapters.Count == 0)
            throw new InvalidOperationException("没有找到已启用 IPv4 的网卡，请先确认已联网。");

        return snapshot;
    }

    /// <summary>
    /// 网络切换后重新采集上游 DNS。换了 WiFi / 换了热点，上游解析器往往整套都变了，
    /// 继续用启动时快照就会一直往旧网段的 DNS 上发（多半不可达）。
    /// 与抓快照时同一条规则：排除回环（那已经是本程序自己）、只留 IPv4、去重、补公共 DNS 兜底。
    /// </summary>
    public static List<string> CurrentUpstreams(IEnumerable<DnsAdapterInfo> adapters)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var list = new List<string>();
        var candidates = EffectiveDnsMap().Values.SelectMany(v => v);
        if (adapters != null) candidates = candidates.Concat(adapters.SelectMany(a => a.EffectiveServers));
        foreach (var ip in candidates)
        {
            if (!IPAddress.TryParse(ip, out var addr)) continue;
            if (addr.AddressFamily != System.Net.Sockets.AddressFamily.InterNetwork) continue;
            if (IPAddress.IsLoopback(addr)) continue;
            if (seen.Add(ip)) list.Add(ip);
        }
        foreach (var fallback in new[] { "223.5.5.5", "119.29.29.29", "180.76.76.76" })
        {
            if (seen.Add(fallback)) list.Add(fallback);
        }
        return list;
    }

    /// <summary>用 .NET 网络栈读取「此刻实际生效」的 DNS（含 DHCP 下发，这是 WMI 给不了的）。</summary>
    private static Dictionary<string, List<string>> EffectiveDnsMap()
    {
        var map = new Dictionary<string, List<string>>(StringComparer.OrdinalIgnoreCase);
        foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
        {
            try
            {
                var dns = nic.GetIPProperties().DnsAddresses
                    .Where(a => a.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork)
                    .Select(a => a.ToString())
                    .ToList();
                if (dns.Count > 0 && !map.ContainsKey(nic.Description))
                    map[nic.Description] = dns;
            }
            catch
            {
                // 某些虚拟网卡会抛异常，忽略
            }
        }
        return map;
    }

    // ---------------------------------------------------------------- 应用 / 还原

    /// <summary>把所有活动网卡的 DNS 指向 127.0.0.1。返回失败明细（成功则为空）。</summary>
    public static List<string> Apply(DnsSnapshot snapshot)
    {
        var failures = new List<string>();
        foreach (var adapter in snapshot.Adapters)
        {
            var rc = SetDns(adapter.Index, new[] { LocalDns });
            if (rc != 0 && rc != 1)
            {
                failures.Add($"{adapter.Description} (#{adapter.Index}) 设置失败，WMI 返回 {rc}（{Explain(rc)}）");
            }
        }
        return failures;
    }

    /// <summary>按快照精确还原。返回失败明细（成功则为空）。</summary>
    public static List<string> Restore(DnsSnapshot snapshot)
    {
        var failures = new List<string>();
        foreach (var adapter in snapshot.Adapters)
        {
            string[] target = adapter.HasStatic ? adapter.StaticServers.ToArray() : null;
            var rc = SetDns(adapter.Index, target);
            if (rc != 0 && rc != 1)
            {
                failures.Add($"{adapter.Description} (#{adapter.Index}) 还原失败，WMI 返回 {rc}（{Explain(rc)}）");
            }
        }
        return failures;
    }

    /// <summary>读回当前 WMI 里配置的 DNS，用于「应用/还原后自检」。</summary>
    public static Dictionary<int, string> CurrentConfigured()
    {
        var result = new Dictionary<int, string>();
        using var searcher = new ManagementObjectSearcher(
            "SELECT Index, DNSServerSearchOrder FROM Win32_NetworkAdapterConfiguration WHERE IPEnabled = TRUE");
        foreach (ManagementObject obj in searcher.Get())
        {
            try
            {
                var index = Convert.ToInt32(obj["Index"] ?? 0);
                var servers = obj["DNSServerSearchOrder"] as string[];
                result[index] = servers == null || servers.Length == 0
                    ? "(DHCP 自动)"
                    : string.Join(",", servers);
            }
            finally
            {
                obj.Dispose();
            }
        }
        return result;
    }

    private static uint SetDns(int index, string[] servers)
    {
        using var cls = new ManagementClass("Win32_NetworkAdapterConfiguration");
        foreach (ManagementObject obj in cls.GetInstances())
        {
            try
            {
                if (Convert.ToInt32(obj["Index"] ?? -1) != index) continue;
                using var inParams = obj.GetMethodParameters("SetDNSServerSearchOrder");
                inParams["DNSServerSearchOrder"] = servers;
                using var outParams = obj.InvokeMethod("SetDNSServerSearchOrder", inParams, null);
                return Convert.ToUInt32(outParams?["ReturnValue"] ?? 999u);
            }
            finally
            {
                obj.Dispose();
            }
        }
        return 999;
    }

    private static string Explain(uint rc) => rc switch
    {
        1 => "成功，需重启才完全生效",
        64 => "方法不受该适配器支持",
        65 => "未知失败",
        70 => "DNS 服务信息无效",
        71 => "DNS 服务信息无效",
        84 => "该适配器当前不支持设置 DNS",
        2147786788 => "需要管理员权限（本程序应已提权，若出现请以管理员身份重新运行）",
        2147749896 => "被组策略锁定，无法修改",
        _ => "未知错误码",
    };

    // ---------------------------------------------------------------- 持久化

    public static void SaveState(DnsSnapshot snapshot)
    {
        Directory.CreateDirectory(StateDir);
        var json = JsonSerializer.Serialize(snapshot, new JsonSerializerOptions { WriteIndented = true });
        File.WriteAllText(StatePath, json, System.Text.Encoding.UTF8);
    }

    public static DnsSnapshot TryLoadState()
    {
        try
        {
            if (!File.Exists(StatePath)) return null;
            var json = File.ReadAllText(StatePath, System.Text.Encoding.UTF8);
            var snapshot = JsonSerializer.Deserialize<DnsSnapshot>(json);
            return snapshot?.Adapters.Count > 0 ? snapshot : null;
        }
        catch
        {
            return null;
        }
    }

    public static void ClearState()
    {
        try { if (File.Exists(StatePath)) File.Delete(StatePath); } catch { }
    }

    public static void FlushDns()
    {
        try
        {
            using var proc = Process.Start(new ProcessStartInfo("ipconfig", "/flushdns")
            {
                CreateNoWindow = true,
                UseShellExecute = false,
                RedirectStandardOutput = true,
            });
            proc?.WaitForExit(4000);
        }
        catch
        {
            // 刷缓存失败不影响功能，最多是旧解析结果多存活一会儿
        }
    }
}
