using System.Text;

namespace FastGithub.Core;

/// <summary>
/// 连通率账本：把"我们这一层能控制的那部分"真正测出来。
///
/// 为什么必须有它：说"连通率 99.99%"没有意义，除非它是个能被数出来的数。
/// 端到端的"打开 GitHub 成功率"里混着 GitHub 自身故障与环境封锁（不归我们管），
/// 所以这里只统计可控层：每一轮探测给出的**首选 IP 有没有被坐实**。
///
/// 零流量：全部取自本来就要做的探测结果，不额外发一个包。
/// 与 Android / Linux 的计数口径逐字一致。
/// </summary>
public static class HealthStats
{
    private static readonly object Gate = new();
    private static string _path = "";

    private static long _rounds;
    private static long _served;
    private static long _prefOk;
    private static int _streak;
    private static long _lastSaved;
    private static long _lastSaveAt;

    private const long SaveIntervalMs = 60_000;
    private const long SaveRounds = 200;

    /// <summary>启动时调一次：把上次的累计读回来。</summary>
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
                _rounds = Get("rounds");
                _served = Get("served");
                _prefOk = Get("pref_ok");
                _lastSaved = _rounds;
                _lastSaveAt = Environment.TickCount64;
            }
        }
        catch
        {
            // 读不出来就从头计，不影响功能
        }
    }

    /// <summary>记一轮探测结果。served=false 表示这一轮一个可用候选都没有。</summary>
    public static void RecordRound(bool served, bool preferredOk)
    {
        bool save;
        lock (Gate)
        {
            _rounds++;
            // 连续健康轮次：搜下去只为决定"要不要把预热节奏放宽一倍"，
            // 任何一次失败（首选没坐实/整轮全灭）立刻清零，绝不让降频延迟故障发现。
            if (served && preferredOk) _streak++; else _streak = 0;
            if (served)
            {
                _served++;
                if (preferredOk) _prefOk++;
            }
            var now = Environment.TickCount64;
            save = _rounds - _lastSaved >= SaveRounds || now - _lastSaveAt >= SaveIntervalMs;
            if (save)
            {
                _lastSaved = _rounds;
                _lastSaveAt = now;
            }
        }
        if (save) Persist();
    }

    /// <summary>连续多少轮"首选坐实"。WarmScheduler 用它决定是否放宽活跃期节奏。</summary>
    public static int HealthyStreak { get { lock (Gate) return _streak; } }

    public static long Rounds { get { lock (Gate) return _rounds; } }
    public static long Served { get { lock (Gate) return _served; } }
    public static long PreferredOk { get { lock (Gate) return _prefOk; } }

    /// <summary>首选可用率（0..1）；还没有样本时返回 -1。</summary>
    public static double PreferredRate()
    {
        lock (Gate)
        {
            return _served <= 0 ? -1.0 : (double)_prefOk / _served;
        }
    }

    /// <summary>人话："99.9700%"；无样本时 "—"。</summary>
    public static string PreferredRateText()
    {
        var r = PreferredRate();
        return r < 0 ? "—" : $"{r * 100:0.0000}%";
    }

    public static void Reset()
    {
        lock (Gate)
        {
            _rounds = 0;
            _served = 0;
            _prefOk = 0;
            _streak = 0;
            _lastSaved = 0;
            _lastSaveAt = Environment.TickCount64;
        }
        Persist();
    }

    private static void Persist()
    {
        if (_path.Length == 0) return;
        try
        {
            long r, s, p;
            lock (Gate)
            {
                r = _rounds; s = _served; p = _prefOk;
                _lastSaved = _rounds;
                _lastSaveAt = Environment.TickCount64;
            }
            var sb = new StringBuilder();
            sb.AppendLine("rounds=" + r);
            sb.AppendLine("served=" + s);
            sb.AppendLine("pref_ok=" + p);
            var dir = Path.GetDirectoryName(_path);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            File.WriteAllText(_path, sb.ToString(), Encoding.UTF8);
        }
        catch
        {
            // 落盘失败不影响统计功能
        }
    }
}