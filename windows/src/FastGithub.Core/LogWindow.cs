using System.Text;

namespace FastGithub.Core;

/// <summary>
/// 日志视图窗口。
///
/// 解决的问题：日志超过 1 MB（约 1~2 万行）后，如果把它们全部塞进 TextBox，
/// 每次 AppendText 都会让控件重排整篇文本，界面肉眼可见地变卡；而用户实际
/// 同时只能看几十行。
///
/// 做法：数据源保留全量（<see cref="AllMaxLines"/> 行），界面只渲染最近的
/// 一个有界窗口；用户把滚动条拖到顶部时，再从数据源里"往前翻一页"补上更早的
/// 内容（<see cref="LoadOlder"/>）。这就是懒加载：没有渲染过的行始终只是字符串，
/// 不占任何控件资源。
///
/// 这个类刻意不碰任何 UI 类型，因此可以被自测直接覆盖——索引、裁剪、翻页的
/// 边界错误正是这类代码最容易出问题的地方。
/// </summary>
public sealed class LogWindow
{
    private readonly List<string> _all = new();

    /// <summary>全量保留上限。约 2 万行 / 1~2 MB。</summary>
    public int AllMaxLines { get; set; } = 20000;

    /// <summary>界面窗口上限。超过就裁掉最上面的行。</summary>
    public int ViewMaxLines { get; set; } = 8000;

    /// <summary>每次向上懒加载的行数。</summary>
    public int LoadPage { get; set; } = 1000;

    /// <summary>窗口起始索引：可见部分是 _all[ViewStart..]。</summary>
    public int ViewStart { get; private set; }

    public int TotalLines => _all.Count;

    public int VisibleCount => _all.Count - ViewStart;

    /// <summary>上方还有多少行没渲染（界面据此提示"上方另有 N 行"）。</summary>
    public int HiddenCount => ViewStart;

    public bool HasOlder => ViewStart > 0;

    public IReadOnlyList<string> Visible =>
        _all.GetRange(ViewStart, VisibleCount);

    public string VisibleText() => string.Join(Environment.NewLine, Visible);

    /// <summary>用已有日志初始化，只保留最近 InitialView 行可见。</summary>
    public void Seed(IEnumerable<string> lines, int initialView)
    {
        _all.Clear();
        _all.AddRange(lines);
        TrimAll();
        ViewStart = Math.Max(0, _all.Count - Math.Max(0, initialView));
    }

    /// <summary>
    /// 追加一行。返回值表示"视图是否需要重建"：
    /// 需要重建说明窗口被裁剪了，界面应整体重设文本；否则可以直接 AppendText。
    /// </summary>
    public bool Append(string line, bool follow)
    {
        _all.Add(line);
        TrimAll();

        var viewCount = _all.Count - ViewStart;

        if (viewCount > ViewMaxLines && !follow)
        {
            // 用户正停在历史里：先别裁，否则内容会突然上移、视线被打断。
            // 窗口涨到两倍上限时才强制裁剪。
            if (viewCount > ViewMaxLines * 2)
            {
                ViewStart += viewCount - ViewMaxLines;
                return true;
            }
            return false;
        }

        if (viewCount >= ViewMaxLines)
        {
            ViewStart += viewCount - ViewMaxLines;
            return true;
        }

        return false;
    }

    /// <summary>
    /// 向上翻一页更早的日志，返回本次加载的行数（0 表示已经到最早）。
    /// 界面调用后需要把视口向下滚回同样行数，内容才不会"瞬移"。
    /// </summary>
    public int LoadOlder()
    {
        if (ViewStart <= 0) return 0;
        var n = Math.Min(LoadPage, ViewStart);
        ViewStart -= n;
        return n;
    }

    /// <summary>数据源超过上限时丢掉最早的行，并同步修正窗口索引。</summary>
    private void TrimAll()
    {
        if (_all.Count <= AllMaxLines) return;
        var drop = _all.Count - AllMaxLines;
        _all.RemoveRange(0, drop);
        ViewStart = Math.Max(0, ViewStart - drop);
    }

    /// <summary>整体重设（清空等场景）。</summary>
    public void Clear()
    {
        _all.Clear();
        ViewStart = 0;
    }
}
