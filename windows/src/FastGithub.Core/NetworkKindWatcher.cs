using System.Net.NetworkInformation;

namespace FastGithub.Core;

/// <summary>
/// 判定"接下来的探测流量该记进哪个桶"，结果写进 <see cref="TrafficMeter"/>。
///
/// Windows 上没有"蜂窝"这个可查询的属性（.NET 的 ConnectionCost 需要 WinRT 投影），
/// 所以用网卡类型近似：WWAN 类型才算移动数据；Wireless80211 / Ethernet 都算 WiFi。
/// 手机热点在 Windows 眼里就是一张 WiFi 网卡，因此会被记进 WiFi 桶——这是口径的上限，文档里已写明。
/// </summary>
public static class NetworkKindWatcher
{
    private static long _lastCheckAt;

    /// <summary>上一次决定（网络标签|自动判档|是否强制省流量）。只在变化时打日志：
    /// 界面每秒刷新都会调 Refresh()，不去重就会每 5 秒刷一行"保持省流量档"。</summary>
    private static string _lastDecision;

    /// <summary>每 5 秒最多真扫一次网卡：界面每秒刷新，但不能每秒枚举一遍。</summary>
    private const long CheckIntervalMs = 5_000;

    /// <param name="quiet">true 表示只同步档位、不打日志（由用户切换开关时自己输出那一条日志）。</param>
    public static void Refresh(bool force = false, bool quiet = false)
    {
        var now = Environment.TickCount64;
        if (!force && now - _lastCheckAt < CheckIntervalMs) return;
        _lastCheckAt = now;

        var mobile = false;
        var wired = false;
        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;
                if (ni.NetworkInterfaceType is NetworkInterfaceType.Wwanpp or NetworkInterfaceType.Wwanpp2)
                {
                    mobile = true;
                    continue;
                }
                if (ni.NetworkInterfaceType is NetworkInterfaceType.Wireless80211 or NetworkInterfaceType.Ethernet)
                {
                    wired = true;
                }
            }
        }
        catch
        {
            return;
        }

        var kind = mobile && !wired ? TrafficMeter.NetKind.Mobile : TrafficMeter.NetKind.Wifi;
        var label = kind == TrafficMeter.NetKind.Mobile ? "移动数据" : "WiFi/有线";
        TrafficMeter.SetNetwork(kind, label);

        // 同一套判据同时决定"探测档位"：蜂窝（WWAN 网卡）走省流量档。
        // 流量记账仍然只分 移动数据 / WiFi 两桶，档位是另一回事。
        var profile = kind == TrafficMeter.NetKind.Mobile ? Profile.Lean : Profile.Standard;
        var switched = Profiles.Set(profile);
        // 不把 ForceLean 编进判定键：开关本身已经各打一条日志，这里只管"网络种类/判档"变化。
        var decision = $"{label}|{profile}";
        if (decision == _lastDecision) return;
        _lastDecision = decision;
        if (quiet) return;
        if (switched)
        {
            Profiles.Log($"网络变为{(profile == Profile.Lean ? "计费" : "不限量")}（{label}），探测切到{Profiles.LabelOf(profile)}档");
        }
        else if (Profiles.ForceLean && profile == Profile.Standard)
        {
            // 用户钉了"强制省流量"：网络判成不限量也不切回去，但要让他知道为什么没切（每个网络状态只说一次）。
            Profiles.Log($"网络变为不限量（{label}），但已强制省流量档，保持省流量档");
        }
    }
}
