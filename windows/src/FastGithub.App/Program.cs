using System.Threading;
using FastGithub.App.Windows;

namespace FastGithub.App;

internal static class Program
{
    private static Mutex _singleInstance;

    [STAThread]
    private static void Main()
    {
        AppLog.FilePath = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "FastGithubWin", "app.log");

        // 两个实例同时改 DNS 会互相踩，必须只允许一个。
        _singleInstance = new Mutex(true, @"Global\FastGithubWin_SingleInstance", out var isNew);
        if (!isNew)
        {
            MessageBox.Show("「GitHub 加速」已经在运行了，请从任务栏切换过去。", "GitHub 加速",
                MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }

        Application.SetHighDpiMode(HighDpiMode.PerMonitorV2);
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);

        Application.ThreadException += (_, e) => ReportCrash(e.Exception);
        AppDomain.CurrentDomain.UnhandledException += (_, e) => ReportCrash(e.ExceptionObject as Exception);
        TaskScheduler.UnobservedTaskException += (_, e) =>
        {
            AppLog.Write("未观察的任务异常：" + e.Exception.Message);
            e.SetObserved();
        };

        try
        {
            Application.Run(new MainForm());
        }
        catch (Exception ex)
        {
            ReportCrash(ex);
        }
        finally
        {
            try { _singleInstance.ReleaseMutex(); } catch { }
        }
    }

    /// <summary>
    /// 崩溃兜底：如果进程在加速期间挂掉，DNS 还指着 127.0.0.1，用户就断网了。
    /// 所以任何未处理异常都先把 state.json 里的快照还原掉，再提示用户。
    /// </summary>
    private static void ReportCrash(Exception ex)
    {
        try
        {
            var snapshot = WindowsDns.TryLoadState();
            if (snapshot != null)
            {
                WindowsDns.Restore(snapshot);
                WindowsDns.FlushDns();
                WindowsDns.ClearState();
                AppLog.Write("崩溃兜底：已还原 DNS");
            }
        }
        catch (Exception restoreError)
        {
            AppLog.Write("崩溃兜底还原失败：" + restoreError.Message);
        }

        try { AppLog.Write("==== 未处理异常 ====" + Environment.NewLine + ex); } catch { }

        try
        {
            MessageBox.Show(
                "程序遇到未处理的错误。已尽力还原 DNS，若仍无法上网请手动把网卡 DNS 改回「自动获取」。\n\n" +
                "日志：" + AppLog.FilePath + "\n\n" + ex?.Message,
                "GitHub 加速", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
        catch
        {
            // 弹窗失败就静默，日志已经写了
        }
    }
}
