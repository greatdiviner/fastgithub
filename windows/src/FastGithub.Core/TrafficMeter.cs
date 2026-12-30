using System.Text;

namespace FastGithub.Core;

/// <summary>
/// 探测流量计量：把探测真正收发的字节按"当时走的哪条网络"分两桶记（移动数据 / WiFi）。
///
/// 为什么分桶：用户真正想知道的是两件事——"又偷吃了我多少手机流量"，以及"加起来一共花了多少"。
/// 只统计移动数据会丢掉后一问，只统计总量又答不出前一问，所以分开记、再给合计。
///
/// 计什么：TLS 握手（实测约 2KB/次）、TLS 上的 HTTP 请求与响应（状态行 / 响应头 / 1KB 指纹或 32KB 测速体）、
/// DoH 查询与应答、/meta 同步的响应体。
/// 不计什么：DNS 应答给系统客户端、非 GitHub 域名的上游转发（那是用户自己的上网流量，不是探测开销）。
/// 1.0.14 起把过去漏计的 TLS 握手补上了（原来少算约 20%，用户会误以为"探测变便宜了"）；
/// 现在只剩 TCP/IP 头没算，链路真实值比这里大 2–3%。
/// </summary>
public static class TrafficMeter
{
    /// <summary>探测流量归属的网络。Windows 桌面上手机热点表现为 WiFi，所以"判不出蜂窝"一律算 WiFi。</summary>
    public enum NetKind { Mobile, Wifi }

    private static readonly object Gate = new();

    /// <summary>落盘文件；为空表示只在内存里记（例如单元测试）。</summary>
    private static string _path = "";

    private static long _mobile;
    private static long _wifi;
    private static long _since;
    private static long _lastSaved;
    private static long _lastSaveAt;

    private static volatile NetKind _kind = NetKind.Wifi;
    private static volatile string _label = "未知";

    private const long SaveBytes = 256 * 1024;
    private const long SaveIntervalMs = 30_000;

    /// <summary>启动时调一次：把上次的累计读回来，程序重启也能接着算。</summary>
    public static void Init(string path)
    {
        _path = path ?? "";
        if (_path.Length == 0) return;
        try
        {
            if (!File.Exists(_path)) return;
            var map = new Dictionary<string, string>();
            foreach (var line in File.ReadAllLines(_path, Encoding.UTF8))
            {
                var i = line.IndexOf('=');
                if (i <= 0) continue;
                map[line[..i].Trim()] = line[(i + 1)..].Trim();
            }
            long Get(string k) =>
                map.TryGetValue(k, out var v) && long.TryParse(v, out var n) && n > 0 ? n : 0;

            lock (Gate)
            {
                _mobile = Get("mobile");
                _wifi = Get("wifi");
                _since = _mobile + _wifi > 0 ? Get("since") : 0;
                _lastSaved = _mobile + _wifi;
                _lastSaveAt = Environment.TickCount64;
            }
        }
        catch
        {
            // 读不回来就当从 0 开始，绝不能因为统计文件坏了影响加速主流程
        }
    }

    /// <summary>由网络监听刷新：接下来的探测该记进哪个桶。</summary>
    public static void SetNetwork(NetKind kind, string label)
    {
        _kind = kind;
        _label = label ?? "未知";
    }

    public static NetKind Kind => _kind;

    public static string NetworkName => _label;

    /// <summary>记一笔探测流量，记进"当前网络"对应的桶。</summary>
    public static void Add(long bytes)
    {
        if (bytes <= 0) return;
        bool save;
        lock (Gate)
        {
            if (_kind == NetKind.Mobile) _mobile += bytes; else _wifi += bytes;
            if (_since == 0) _since = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            var total = _mobile + _wifi;
            var now = Environment.TickCount64;
            save = total - _lastSaved >= SaveBytes || now - _lastSaveAt >= SaveIntervalMs;
            if (save)
            {
                _lastSaved = total;
                _lastSaveAt = now;
            }
        }
        if (save) Persist();
    }

    public static long MobileBytes { get { lock (Gate) return _mobile; } }

    public static long WifiBytes { get { lock (Gate) return _wifi; } }

    public static long TotalBytes { get { lock (Gate) return _mobile + _wifi; } }

    /// <summary>首次计入的时刻（Unix 毫秒），0 表示还没开始计过。</summary>
    public static long SinceMs { get { lock (Gate) return _since; } }

    public static void Reset()
    {
        lock (Gate)
        {
            _mobile = 0;
            _wifi = 0;
            _since = 0;
            _lastSaved = 0;
            _lastSaveAt = Environment.TickCount64;
        }
        Persist();
    }

    private static void Persist()
    {
        if (_path.Length == 0) return;
        long m, w, since;
        lock (Gate)
        {
            m = _mobile;
            w = _wifi;
            since = _since;
            _lastSaved = m + w;
            _lastSaveAt = Environment.TickCount64;
        }
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_path)!);
            File.WriteAllText(
                _path,
                $"mobile={m}{Environment.NewLine}wifi={w}{Environment.NewLine}since={since}{Environment.NewLine}",
                Encoding.UTF8);
        }
        catch
        {
            // 写不进去只丢统计，不影响功能
        }
    }

    /// <summary>给人看的大小：B / KB / MB / GB，保留一位小数。</summary>
    public static string FormatBytes(long bytes)
    {
        if (bytes < 1024) return $"{bytes} B";
        if (bytes < 1024L * 1024) return (bytes / 1024.0).ToString("0.0") + " KB";
        if (bytes < 1024L * 1024 * 1024) return (bytes / (1024.0 * 1024)).ToString("0.0") + " MB";
        return (bytes / (1024.0 * 1024 * 1024)).ToString("0.00") + " GB";
    }

    /// <summary>统计已持续多久：不足 1 小时按分钟，超过按小时。</summary>
    public static string FormatDuration(long ms)
    {
        if (ms <= 0) return "0 分钟";
        var minutes = ms / 60_000;
        if (minutes < 1) return "不足 1 分钟";
        if (minutes < 60) return $"{minutes} 分钟";
        return $"{minutes / 60} 小时 {minutes % 60} 分";
    }

    /// <summary>一行给人看的汇总，界面直接贴。</summary>
    public static string Summary() =>
        $"探测流量 移动数据 {FormatBytes(MobileBytes)} · WiFi {FormatBytes(WifiBytes)} · 合计 {FormatBytes(TotalBytes)}";

    /// <summary>第二行补充：当前走哪条网络、累计了多久。</summary>
    public static string Detail()
    {
        var total = TotalBytes;
        if (total <= 0) return $"当前 {NetworkName}，等待首次探测";
        var ms = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() - SinceMs;
        return $"当前 {NetworkName} · 已累计 {FormatDuration(ms)}";
    }
}