using System.Text;

namespace FastGithub.App;

/// <summary>
/// 极简日志：内存环形缓冲（供界面显示/复制）+ 文件追加（供事后排查）。
/// 所有写入线程安全；界面订阅 Appended 事件后用 BeginInvoke 回到 UI 线程。
/// </summary>
public static class AppLog
{
    private static readonly object Gate = new();
    private static readonly List<string> Lines = new();
    // 内存保留约 2 万行（1~2 MB）：界面只渲染其中一段窗口，历史靠"向上滚动"按需加载。
    private const int MaxLines = 20000;

    public static string FilePath { get; set; } = "";

    public static event Action<string> Appended;

    public static void Write(string message)
    {
        var line = $"{DateTime.Now:HH:mm:ss}  {message}";

        lock (Gate)
        {
            Lines.Add(line);
            if (Lines.Count > MaxLines) Lines.RemoveRange(0, Lines.Count - MaxLines);
        }

        try
        {
            if (!string.IsNullOrEmpty(FilePath))
            {
                Directory.CreateDirectory(Path.GetDirectoryName(FilePath)!);
                File.AppendAllText(FilePath, line + Environment.NewLine, Encoding.UTF8);
            }
        }
        catch
        {
            // 日志写文件失败绝不能影响主流程
        }

        try { Appended?.Invoke(line); } catch { }
    }

    public static void Write(string format, params object[] args) => Write(string.Format(format, args));

    public static string Dump()
    {
        lock (Gate) return string.Join(Environment.NewLine, Lines);
    }

    /// <summary>
    /// 返回全部行的副本。界面启动时拿它做数据源，之后靠 Appended 事件增量维护，
    /// 因此不需要每次刷新都来这里拷一遍。
    /// </summary>
    public static IReadOnlyList<string> Snapshot()
    {
        lock (Gate) return Lines.ToArray();
    }
}
