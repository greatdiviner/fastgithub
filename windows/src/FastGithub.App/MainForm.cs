using System.Drawing;
using System.Net;
using System.Runtime.InteropServices;
using System.Net.Sockets;
using FastGithub.App.Windows;
using FastGithub.Core;
using FastGithub.Core.Dns;

namespace FastGithub.App;

/// <summary>
/// 主窗口。刻意用"按钮式开关"而不是自定义 Switch 控件：
/// 自定义控件在不同 DPI / 主题下的渲染差异最容易出事故，而这里的功能根本不依赖开关的动画。
/// </summary>
public sealed class MainForm : Form
{
    private static readonly Color Bg = Color.FromArgb(0x0D, 0x11, 0x17);
    private static readonly Color Card = Color.FromArgb(0x16, 0x1B, 0x22);
    private static readonly Color TextColor = Color.FromArgb(0xE6, 0xED, 0xF3);
    private static readonly Color Muted = Color.FromArgb(0x8B, 0x94, 0x9E);
    private static readonly Color Ok = Color.FromArgb(0x3F, 0xB9, 0x50);
    private static readonly Color Warn = Color.FromArgb(0xFF, 0xB7, 0x4D);
    private static readonly Color Err = Color.FromArgb(0xF8, 0x51, 0x49);
    private static readonly Color Primary = Color.FromArgb(0x1F, 0x6F, 0xEB);

    private readonly Label _title = new();
    private readonly Label _version = new();
    private readonly Panel _versionBadge = new();
    private readonly Label _subtitle = new();
    private readonly Label _sectionLabel = new();
    private readonly Label _status = new();
    private readonly Label _warn = new();
    private readonly Label _stats = new();
    private readonly Label _traffic = new();
    private readonly Button _toggle = new();
    private readonly Button _refresh = new();
    private readonly Button _copyLog = new();
    /// <summary>强制省流量：桌面端判不出蜂窝，热点/5G CPE 会被当成 WiFi，只能让用户自己钉住。</summary>
    private readonly Button _lean = new();
    private readonly Button _openLog = new();
    private readonly TextBox _logBox = new();
    private readonly System.Windows.Forms.Timer _statsTimer = new();

    /// <summary>
    /// 网络变化防抖：一次换网会连发多个 NetworkAddressChanged（网卡上下线、路由重算、VPN 起落），
    /// 合并成一次处理，否则会把同一批 IP 连续重测好几遍。
    /// </summary>
    private readonly System.Windows.Forms.Timer _netTimer = new();

    private Accelerator _accel;
    private DnsPacketServer _server;
    private UpstreamForwarder _upstream;
    private DnsGateway _gateway;
    private DnsSnapshot _snapshot;
    private CancellationTokenSource _warmCts;
    private volatile bool _running;
    private bool _busy;

    /// <summary>
    /// 日志是否"粘底跟随最新"。规则与终端一致：默认跟随；用户手动滚动后，
    /// 若下方还有未读内容则暂停；滚回底部恢复。
    /// </summary>
    private bool _followLog = true;

    /// <summary>日志窗口：全量数据 + 可见区间，逻辑见 Core.LogWindow。</summary>
    private readonly LogWindow _logWindow = new()
    {
        AllMaxLines = 20000,
        ViewMaxLines = 8000,
        LoadPage = 1000,
    };

    /// <summary>正在重建视图，期间忽略滚动事件（否则会被当成用户操作）。</summary>
    private bool _rebuildingLog;

    /// <summary>启动时先渲染最近这些行，其余按需加载。</summary>
    private const int InitialViewLines = 2000;

    public MainForm()
    {
        BuildUi();
        Load += OnFormLoad;
        FormClosing += OnFormClosing;

        _netTimer.Interval = 1500;
        _netTimer.Tick += OnNetTimerTick;
        System.Net.NetworkInformation.NetworkChange.NetworkAddressChanged += OnNetworkAddressChanged;
    }

    // ------------------------------------------------------------------ UI

    private void BuildUi()
    {
        ClientSize = new Size(544, 656);
        MinimumSize = new Size(560, 520);
        StartPosition = FormStartPosition.CenterScreen;
        BackColor = Bg;
        ForeColor = TextColor;
        Font = new Font("Microsoft YaHei UI", 9.5f, FontStyle.Regular, GraphicsUnit.Point);
        AutoScaleMode = AutoScaleMode.Dpi;
        AutoScaleDimensions = new SizeF(96F, 96F);
        DoubleBuffered = true;

        // 版本号：标题栏与窗口右上角各放一份——任务栏悬停/切窗口看到的是标题栏那份，
        // 打开窗口一眼看到的是右上角徽章那份。从程序集读，不写死，避免升级时忘了改。
        var version = AppVersion();

        Text = "GitHub 加速  v" + version;
        _title.Text = "GitHub 加速";
        _title.Font = new Font("Microsoft YaHei UI", 19f, FontStyle.Bold, GraphicsUnit.Point);
        _title.ForeColor = TextColor;
        _title.AutoSize = false;
        _title.Bounds = new Rectangle(20, 14, 380, 36);

        _versionBadge.BackColor = Card;
        _versionBadge.Bounds = new Rectangle(440, 20, 84, 26);
        _versionBadge.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        _version.Text = "v" + version;
        _version.Font = new Font("Microsoft YaHei UI", 10f, FontStyle.Bold, GraphicsUnit.Point);
        _version.ForeColor = TextColor;
        _version.TextAlign = ContentAlignment.MiddleCenter;
        _version.AutoSize = false;
        _version.Dock = DockStyle.Fill;
        _versionBadge.Controls.Add(_version);

        _subtitle.Text = "DNS 接管 · 最优 IP 选路 · 不改 TLS";
        _subtitle.ForeColor = Muted;
        _subtitle.AutoSize = false;
        _subtitle.Bounds = new Rectangle(20, 52, 500, 20);

        _sectionLabel.Text = "启用加速";
        _sectionLabel.Font = new Font("Microsoft YaHei UI", 11f, FontStyle.Bold, GraphicsUnit.Point);
        _sectionLabel.ForeColor = TextColor;
        _sectionLabel.AutoSize = false;
        _sectionLabel.Bounds = new Rectangle(20, 88, 500, 24);

        _status.Text = "未运行";
        _status.Font = new Font("Microsoft YaHei UI", 11.5f, FontStyle.Bold, GraphicsUnit.Point);
        _status.ForeColor = Ok;
        _status.AutoSize = false;
        _status.Bounds = new Rectangle(20, 114, 500, 26);

        _warn.Text = "需要管理员权限（UAC 提权）。加速期间本程序接管 127.0.0.1:53；停止或退出会自动还原 DNS。" +
                     "若 Windows 11 开启了「加密 DNS（DoH）」，请先关闭，否则部分流量会绕过本程序。";
        _warn.ForeColor = Warn;
        _warn.AutoSize = false;
        _warn.Bounds = new Rectangle(20, 142, 504, 60);

        StyleButton(_toggle, "启用加速", Primary, Color.FromArgb(0x38, 0x8B, 0xFD));
        _toggle.Bounds = new Rectangle(20, 206, 236, 44);
        _toggle.Font = new Font("Microsoft YaHei UI", 11f, FontStyle.Bold, GraphicsUnit.Point);
        _toggle.Click += ToggleClick;

        StyleButton(_refresh, "刷新 IP 池", Card, Color.FromArgb(0x30, 0x36, 0x3D));
        _refresh.Bounds = new Rectangle(268, 206, 130, 44);
        _refresh.Click += RefreshClick;

        StyleButton(_openLog, "日志文件", Card, Color.FromArgb(0x30, 0x36, 0x3D));
        _openLog.Bounds = new Rectangle(410, 206, 114, 44);
        _openLog.Click += OpenLogClick;

        StyleButton(_copyLog, "复制日志", Card, Color.FromArgb(0x30, 0x36, 0x3D));
        _copyLog.Bounds = new Rectangle(20, 258, 110, 32);
        _copyLog.Font = new Font("Microsoft YaHei UI", 9f, FontStyle.Regular, GraphicsUnit.Point);
        _copyLog.Click += CopyLogClick;

        StyleButton(_lean, "省流量档：关", Card, Color.FromArgb(0x30, 0x36, 0x3D));
        _lean.Bounds = new Rectangle(416, 84, 108, 26);
        _lean.Font = new Font("Microsoft YaHei UI", 8.5f, FontStyle.Regular, GraphicsUnit.Point);
        _lean.Anchor = AnchorStyles.Top | AnchorStyles.Right;
        _lean.Click += LeanClick;

        _stats.Text = "服务未运行";
        _stats.ForeColor = Muted;
        _stats.AutoSize = false;
        _stats.Bounds = new Rectangle(140, 264, 384, 22);

        // 探测流量：移动数据 / WiFi / 合计 三桶，外加"当前走哪条网络、累计了多久"
        _traffic.Text = "探测流量 移动数据 0 B · WiFi 0 B · 合计 0 B";
        _traffic.ForeColor = Muted;
        _traffic.AutoSize = false;
        _traffic.Bounds = new Rectangle(20, 290, 504, 34);
        _traffic.Cursor = Cursors.Hand;
        _traffic.DoubleClick += OnTrafficReset;

        _logBox.Multiline = true;
        _logBox.ReadOnly = true;
        _logBox.ScrollBars = ScrollBars.Vertical;
        _logBox.BackColor = Card;
        _logBox.ForeColor = Color.FromArgb(0xC9, 0xD1, 0xD9);
        _logBox.BorderStyle = BorderStyle.FixedSingle;
        _logBox.Font = new Font("Consolas", 9f, FontStyle.Regular, GraphicsUnit.Point);
        _logBox.Bounds = new Rectangle(20, 330, 504, 306);
        _logBox.Anchor = AnchorStyles.Top | AnchorStyles.Left | AnchorStyles.Right | AnchorStyles.Bottom;
        _logBox.WordWrap = true;

        Controls.Add(_title);
        Controls.Add(_versionBadge);
        Controls.Add(_subtitle);
        Controls.Add(_sectionLabel);
        Controls.Add(_status);
        Controls.Add(_warn);
        Controls.Add(_toggle);
        Controls.Add(_refresh);
        Controls.Add(_openLog);
        Controls.Add(_copyLog);
        Controls.Add(_lean);
        Controls.Add(_stats);
        Controls.Add(_traffic);
        Controls.Add(_logBox);

        HookLogScroll();

        _statsTimer.Interval = 1000;
        _statsTimer.Tick += (_, _) => UpdateStats();
    }

    private static void StyleButton(Button button, string text, Color back, Color border)
    {
        button.Text = text;
        button.FlatStyle = FlatStyle.Flat;
        button.FlatAppearance.BorderSize = 1;
        button.FlatAppearance.BorderColor = border;
        button.FlatAppearance.MouseOverBackColor = ControlPaint.Light(back, 0.15f);
        button.FlatAppearance.MouseDownBackColor = ControlPaint.Dark(back, 0.1f);
        button.BackColor = back;
        button.ForeColor = TextColor;
        button.UseVisualStyleBackColor = false;
        button.Cursor = Cursors.Hand;
    }

    // ------------------------------------------------------------------ 生命周期

    private void OnFormLoad(object sender, EventArgs e)
    {
        AppLog.Appended += OnLogAppended;

        // 探测流量统计：读回上次的累计值，再按当前网卡类型定桶
        TrafficMeter.Init(System.IO.Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "FastGithubWin", "traffic.txt"));
        Profiles.Log = m => AppLog.Write("selector  " + m);
        // 先按上次的选择钉住档位，再让网络监听去判——否则启动瞬间会有一轮按标准档跑。
        Profiles.SetForceLean(SettingsLoad()["force_lean"] == "1");
        UpdateLeanButton();
        HealthStats.Init(System.IO.Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "FastGithubWin", "health.txt"));
        NetworkKindWatcher.Refresh(force: true);
        UpdateTrafficLine();
        _logWindow.Seed(AppLog.Snapshot(), InitialViewLines);
        RebuildLogView(scrollToBottom: true);

        Log("应用启动 v" + AppVersion());
        Log($"日志文件：{AppLog.FilePath}");
        _accel = new Accelerator(msg => AppLog.Write("selector  " + msg));
        var dataDir = System.IO.Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "FastGithubWin");
        _accel.SetPoolCachePath(System.IO.Path.Combine(dataDir, "pool-cache.json"));
        _accel.SetMetaEtagFile(System.IO.Path.Combine(dataDir, "meta-etag.txt"));

        _ = RestoreLeftoverAsync();
    }

    /// <summary>上次异常退出会留下 state.json：先还原，避免机器处于"DNS 指向没人监听的 53 端口"状态。</summary>
    private async Task RestoreLeftoverAsync()
    {
        var leftover = WindowsDns.TryLoadState();
        if (leftover == null)
        {
            SetStatus("未运行", Ok);
            return;
        }

        SetStatus("正在还原上次残留的 DNS 配置…", Warn);
        Log($"检测到上次未清理的 DNS 快照（{leftover.CapturedAt}），正在还原");
        try
        {
            var failures = await Task.Run(() => WindowsDns.Restore(leftover));
            WindowsDns.FlushDns();
            WindowsDns.ClearState();
            foreach (var f in failures) Log("  " + f);
            if (failures.Count == 0)
            {
                SetStatus("未运行（已修复上次残留的 DNS 配置）", Ok);
                Log("残留 DNS 已还原");
            }
            else
            {
                SetStatus("未运行（部分网卡还原失败，见日志）", Warn);
            }
        }
        catch (Exception ex)
        {
            Log($"还原残留失败：{ex.Message}");
            SetStatus("未运行（残留 DNS 未还原，见日志）", Err);
        }
        RefreshNetworkSummary();
    }

    private async void OnFormClosing(object sender, FormClosingEventArgs e)
    {
        AppLog.Appended -= OnLogAppended;
        System.Net.NetworkInformation.NetworkChange.NetworkAddressChanged -= OnNetworkAddressChanged;
        _netTimer.Stop();
        _logIdleTimer.Stop();
        if (!_running) return;

        // 关窗时必须把 DNS 还回去，否则用户一退出就断网。
        SetStatus("正在停止并还原 DNS…", Warn);
        e.Cancel = true;
        try
        {
            await StopAsync();
        }
        catch (Exception ex)
        {
            Log($"停止时异常：{ex.Message}");
        }
        Close();
    }

    // ------------------------------------------------------------------ 启停

    private async void ToggleClick(object sender, EventArgs e)
    {
        if (_busy) return;
        if (_running) await StopAsync();
        else await StartAsync();
    }

    private async Task StartAsync()
    {
        _busy = true;
        _toggle.Enabled = false;
        SetStatus("正在启动…", Muted);
        Log("开始启用加速");

        DnsPacketServer server = null;
        try
        {
            // 1) 先把 53 端口占住，再动系统 DNS —— 顺序反了会出现"系统已经指向一个没人听的端口"的窗口期。
            try
            {
                server = new DnsPacketServer(IPAddress.Loopback, 53, HandleQueryAsync, m => AppLog.Write("dns  " + m));
                server.Start();
            }
            catch (SocketException ex)
            {
                throw new InvalidOperationException(
                    $"无法监听 127.0.0.1:53（{ex.SocketErrorCode}）。常见原因：Internet 连接共享(ICS)、其它 DNS 服务占用、" +
                    "或上一个实例没退干净。请先在 服务 里停掉「Internet Connection Sharing (ICS)」，再重试。", ex);
            }

            // 2) 抓快照（必须在改动之前）
            var snapshot = await Task.Run(() => WindowsDns.Capture());
            foreach (var line in snapshot.Describe()) Log("  网卡 " + line);

            // 3) 写崩溃兜底，再改 DNS
            WindowsDns.SaveState(snapshot);
            var failures = await Task.Run(() => WindowsDns.Apply(snapshot));
            foreach (var f in failures) Log("  " + f);

            var configured = await Task.Run(() => WindowsDns.CurrentConfigured());
            var taken = configured.Count(kv => kv.Value.Contains(WindowsDns.LocalDns));
            Log($"DNS 已指向 127.0.0.1 的网卡数：{taken}");

            if (taken == 0)
            {
                WindowsDns.Restore(snapshot);
                WindowsDns.ClearState();
                throw new InvalidOperationException("所有网卡的 DNS 都没能改成功，加速未生效（详见日志）。");
            }

            WindowsDns.FlushDns();

            _server = server;
            _upstream = new UpstreamForwarder(snapshot.Upstreams, m => AppLog.Write("upstream  " + m));
            _gateway = new DnsGateway(_accel, q => _upstream.Forward(q), m => AppLog.Write("gateway  " + m));

            // 多源候选（与 Android 同口径）：系统上游解析器 + dig 式公共明文 53。
            // 两路都只是"补充候选"，最后都要过 TLS + 内容指纹 + 证书 SAN 校验。
            _accel.SystemResolver = async (h, ct) =>
            {
                var q = DnsCodec.BuildDohQuery(h);
                var resp = await Task.Run(() => _upstream.Forward(q), ct);
                return resp == null ? new List<string>() : DnsCodec.ParseAAnswers(resp);
            };
            _accel.PublicResolver = (h, ct) => FastGithub.Core.Dns.PlainDnsClient.QueryAsync(h, ct);
            // IPv6 通道（AAAA）与 v4 同口径：系统解析器 + public 明文 53，按需探测
            _accel.SystemResolver6 = async (h, ct) =>
            {
                var q = DnsCodec.BuildDohQuery(h, DnsCodec.TypeAAAA);
                var resp = await Task.Run(() => _upstream.Forward(q), ct);
                return resp == null ? new List<string>() : DnsCodec.ParseAnswers(resp, DnsCodec.TypeAAAA);
            };
            _accel.PublicResolver6 = (h, ct) => FastGithub.Core.Dns.PlainDnsClient.QueryAsync(h, DnsCodec.TypeAAAA, ct);
            _snapshot = snapshot;
            _running = true;

            SetStatus($"运行中（已接管 {taken} 张网卡的 DNS）", Ok);
            _toggle.Text = "停止加速";
            _toggle.FlatAppearance.BorderColor = Color.FromArgb(0xF8, 0x51, 0x49);
            _toggle.BackColor = Color.FromArgb(0x2D, 0x1A, 0x1C);
            _statsTimer.Start();
            UpdateStats();
            RefreshNetworkSummary();
            StartWarmLoop();
            Log($"加速：开 mode={Profiles.ModeKey} upstream={string.Join(",", _upstream.Servers)}");
        }
        catch (Exception ex)
        {
            Log("启动失败：" + ex.Message);
            SetStatus("启动失败（见日志）", Err);
            if (server != null)
            {
                try { await server.DisposeAsync(); } catch { }
            }
            _server = null;
            _running = false;
        }
        finally
        {
            _busy = false;
            _toggle.Enabled = true;
        }
    }

    private async Task StopAsync()
    {
        _busy = true;
        _toggle.Enabled = false;
        SetStatus("正在停止…", Muted);
        Log("开始停止加速");

        _statsTimer.Stop();
        try { _warmCts?.Cancel(); } catch { }

        try
        {
            if (_server != null)
            {
                await _server.DisposeAsync();
                _server = null;
            }
        }
        catch (Exception ex)
        {
            Log("关闭 DNS 服务异常：" + ex.Message);
        }

        try { _upstream?.Dispose(); } catch { }
        _upstream = null;
        _gateway = null;

        if (_snapshot != null)
        {
            try
            {
                var failures = await Task.Run(() => WindowsDns.Restore(_snapshot));
                foreach (var f in failures) Log("  " + f);
                WindowsDns.FlushDns();
                WindowsDns.ClearState();
                Log(failures.Count == 0 ? "DNS 已按快照还原" : "DNS 还原部分失败（见日志，可重启网卡或手动改回）");
            }
            catch (Exception ex)
            {
                Log("还原 DNS 失败：" + ex.Message + "（快照保留在 state.json，下次启动会自动重试）");
            }
        }

        _snapshot = null;
        _running = false;
        SetStatus("未运行", Ok);
        _toggle.Text = "启用加速";
        _toggle.FlatAppearance.BorderColor = Color.FromArgb(0x38, 0x8B, 0xFD);
        _toggle.BackColor = Primary;
        _stats.Text = "服务未运行";
        UpdateTrafficLine();
        RefreshNetworkSummary();

        _busy = false;
        _toggle.Enabled = true;
        Log($"加速：关 mode={Profiles.ModeKey}");
    }

    // ------------------------------------------------------------------ DNS 处理

    /// <summary>真正的分发逻辑在 Core 的 DnsGateway 里（可被构建机端到端验证），这里只做委托。</summary>
    private Task<byte[]> HandleQueryAsync(byte[] packet, CancellationToken ct)
        => _gateway != null ? _gateway.HandleAsync(packet, ct) : Task.FromResult<byte[]>(null);

    // ------------------------------------------------------------------ 网络变化

    private void OnNetworkAddressChanged(object sender, EventArgs e)
    {
        // 事件在非 UI 线程触发；只做"排队"，重活留给计时器回调
        if (IsDisposed || !_running) return;
        try { BeginInvoke(new Action(QueueNetworkRefresh)); } catch { }
    }

    /// <summary>重启计时器：1.5s 内的连续事件只处理最后一次。</summary>
    private void QueueNetworkRefresh()
    {
        if (IsDisposed) return;
        _netTimer.Stop();
        _netTimer.Start();
    }

    /// <summary>
    /// 换网（换 WiFi / 插拔网线 / 切热点 / 起落 VPN）后最优 IP 完全不同，旧结论全部作废。
    /// 这里做三件事：换上游 DNS、清缓存与拉黑表、立刻在新网络上重测热点域名，
    /// 而不是等下一次用户查询或下一个 60 秒预热周期。
    /// </summary>
    private void OnNetTimerTick(object sender, EventArgs e)
    {
        _netTimer.Stop();
        NetworkKindWatcher.Refresh(force: true);
        if (IsDisposed || !_running || _accel == null) return;

        Log("检测到网络变化，作废旧选路并重新测速");
        try
        {
            var fresh = WindowsDns.CurrentUpstreams(_snapshot?.Adapters);
            if (fresh.Count > 0)
            {
                _upstream?.Update(fresh);
                Log($"上游 DNS 更新为 {string.Join(", ", fresh)}");
            }
        }
        catch (Exception ex)
        {
            Log("更新上游 DNS 失败：" + ex.Message);
        }

        _accel.InvalidateCache();
        // 有人正在用才立刻重测；后台空闲时换网只作废、不烧流量，等下一个请求再叫醒。
        if (_accel.IdleMs >= WarmScheduler.ActiveWindowMs) return;
        var ct = _warmCts?.Token ?? CancellationToken.None;
        _ = Task.Run(async () =>
        {
            try { await _accel.RefreshWarmAsync(ct); }
            catch (OperationCanceledException) { }
            catch (Exception ex) { AppLog.Write("换网后重测异常：" + ex.Message); }
        }, ct);
    }

    // ------------------------------------------------------------------ 预热

    private void StartWarmLoop()
    {
        _warmCts = new CancellationTokenSource();
        var ct = _warmCts.Token;

        _ = Task.Run(async () =>
        {
            long nextWarmAt = 0;
            string lastPace = "";
            while (!ct.IsCancellationRequested)
            {
                var now = Environment.TickCount64;
                var idle = _accel.IdleMs;
                var throttled = _accel.IsThrottled;
                var interval = WarmScheduler.IntervalMs(idle, throttled);
                // 只用"节奏状态"当键：抖动每次都不一样，拿间隔当键会每轮都打日志
                var pace = throttled ? "throttled" : "normal";
                if (pace != lastPace)
                {
                    lastPace = pace;
                    if (idle < WarmScheduler.ActiveWindowMs && throttled)
                        AppLog.Write($"预热节奏：{WarmScheduler.Describe(interval)}一轮（被限流，压力降到最低，mode={Profiles.ModeKey}）");
                    else if (idle < WarmScheduler.ActiveWindowMs)
                        AppLog.Write($"预热节奏：{WarmScheduler.Describe(interval)}一轮（检测到 GitHub 请求，mode={Profiles.ModeKey}）");
                    else
                        AppLog.Write($"空闲 {idle / 60_000} 分钟，预热间隔放宽到 {WarmScheduler.Describe(interval)}（mode={Profiles.ModeKey}）");
                }

                // 过期补刷优先：只刷刚过期的那几个域名，比跑一整套预热域名省得多
                var stale = _accel.ConsumeStaleHosts();
                if (stale.Count > 0)
                {
                    try { await _accel.RefreshHostsAsync(stale, ct); }
                    catch (OperationCanceledException) { return; }
                    catch (Exception ex) { AppLog.Write("补刷异常：" + ex.Message); }
                }

                if (_accel.ConsumeWarmRequest() || now >= nextWarmAt)
                {
                    try
                    {
                        await _accel.RefreshWarmAsync(ct);
                    }
                    catch (OperationCanceledException)
                    {
                        return;
                    }
                    catch (Exception ex)
                    {
                        AppLog.Write("预热异常：" + ex.Message);
                    }
                    nextWarmAt = Environment.TickCount64 + interval;
                }

                // 1 秒粒度检查：空闲退避时几乎空转，但任何真实请求都能在 1 秒内把预热叫醒
                try { await Task.Delay(1000, ct); }
                catch { return; }
            }
        });
    }

    // ------------------------------------------------------------------ 按钮

    private async void RefreshClick(object sender, EventArgs e)
    {
        if (_busy) return;
        _busy = true;
        _refresh.Enabled = false;
        var previous = _status.Text;
        SetStatus("正在刷新 IP 池…", Muted);
        try
        {
            _accel ??= new Accelerator(msg => AppLog.Write("selector  " + msg));
            // 顺序很重要：先作废旧结论，再预热。反过来会把自己刚测好的结果立刻清掉。
            _accel.InvalidateCache();
            await Task.Run(async () =>
            {
                await _accel.SyncMetaAsync(true);
                await _accel.RefreshWarmAsync();
            });
            Log("IP 池已刷新：" + PoolSummary());
        }
        catch (Exception ex)
        {
            Log("刷新 IP 池失败：" + ex.Message);
        }
        finally
        {
            _refresh.Enabled = true;
            _busy = false;
            SetStatus(previous, _running ? Ok : Ok);
        }
    }

    private void CopyLogClick(object sender, EventArgs e)
    {
        try
        {
            Clipboard.SetText(AppLog.Dump());
            Log($"日志已复制到剪贴板（{AppLog.Dump().Split('\n').Length} 行）");
        }
        catch (Exception ex)
        {
            Log("复制失败：" + ex.Message);
        }
    }

    private void OpenLogClick(object sender, EventArgs e)
    {
        try
        {
            var dir = Path.GetDirectoryName(AppLog.FilePath);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo
            {
                FileName = AppLog.FilePath,
                UseShellExecute = true,
            });
        }
        catch (Exception ex)
        {
            Log("打开日志失败：" + ex.Message);
        }
    }

    // ------------------------------------------------------------------ 杂项

    private string PoolSummary()
    {
        if (_accel == null) return "（未初始化）";
        var parts = new List<string>();
        foreach (Family f in Enum.GetValues(typeof(Family)))
        {
            parts.Add($"{f}={_accel.Pool.Snapshot(f).Count}");
        }
        return string.Join(" ", parts);
    }

    /// <summary>WMI 查询有一两百毫秒开销，放到线程池里做，别卡界面。</summary>
    private void RefreshNetworkSummary()
    {
        _ = Task.Run(() =>
        {
            try
            {
                var configured = WindowsDns.CurrentConfigured();
                var local = configured.Count(kv => kv.Value.Contains(WindowsDns.LocalDns));
                Log($"当前系统 DNS：{configured.Count} 张活动网卡，其中 {local} 张指向 127.0.0.1");
            }
            catch (Exception ex)
            {
                Log("读取当前 DNS 失败：" + ex.Message);
            }
        });
    }

    private void UpdateStats()
    {
        if (!_running || _server == null)
        {
            _stats.Text = "服务未运行";
            return;
        }
        var upstream = _snapshot?.Upstreams?.FirstOrDefault() ?? "-";
        _stats.Text = $"查询 {_server.QueryCount} · 应答 {_server.AnswerCount} · 缓存域名 {_accel?.CachedHostCount ?? 0} · 上游 {upstream}";
        UpdateTrafficLine();
    }

    /// <summary>每秒刷新一次：数字要跟着探测实时爬，用户才信这是真的在记。</summary>
    private void UpdateTrafficLine()
    {
        NetworkKindWatcher.Refresh();
        UpdateLeanButton();
        _traffic.Text = TrafficMeter.Summary() + Environment.NewLine + TrafficMeter.Detail()
            + Environment.NewLine
            + $"首选可用 {HealthStats.PreferredRateText()}（{HealthStats.PreferredOk}/{HealthStats.Served} 轮）";
    }

    /// <summary>双击清零（不弹确认框，因为只清统计、不动选路）。</summary>
    // ------------------------------------------------------------------ 强制省流量档

    private static string SettingsPath => System.IO.Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "FastGithubWin", "settings.txt");

    private static Dictionary<string, string> SettingsLoad()
    {
        var map = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        try
        {
            if (!File.Exists(SettingsPath)) return map;
            foreach (var line in File.ReadAllLines(SettingsPath))
            {
                var i = line.IndexOf('=');
                if (i <= 0) continue;
                map[line[..i].Trim()] = line[(i + 1)..].Trim();
            }
        }
        catch
        {
            // 设置文件坏了就用默认值，绝不影响启动
        }
        return map;
    }

    private static void SettingsSave(bool forceLean)
    {
        try
        {
            var dir = System.IO.Path.GetDirectoryName(SettingsPath);
            if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
            File.WriteAllText(SettingsPath, "force_lean=" + (forceLean ? "1" : "0") + Environment.NewLine);
        }
        catch
        {
            // 存不下去也不影响本次运行
        }
    }

    private void UpdateLeanButton()
    {
        var mobileNet = TrafficMeter.Kind == TrafficMeter.NetKind.Mobile;
        // 移动网络只能是省流量档，开关不可操作；WiFi / 有线下才由用户选择开或关
        _lean.Enabled = !mobileNet;
        _lean.Text = mobileNet ? "移动网络·始终省流" : (Profiles.ForceLean ? "WiFi 省流：开" : "WiFi 省流：关");
        _lean.FlatAppearance.BorderColor = Profiles.ForceLean ? Color.FromArgb(0x38, 0x8B, 0xFD) : Color.FromArgb(0x30, 0x36, 0x3D);
    }

    private void LeanClick(object sender, EventArgs e)
    {
        var on = !Profiles.ForceLean;
        Profiles.SetForceLean(on);
        // 关闭时立刻按当前网络重新判一次档（安静模式：不额外打日志），
        // 这样开关自己那条日志里的 mode 就是真实结果。
        if (!on) NetworkKindWatcher.Refresh(force: true, quiet: true);
        SettingsSave(on);
        UpdateLeanButton();
        Log(on
            ? $"省流量模式：开 mode={Profiles.ModeKey} interval={WarmScheduler.ActiveIntervalNowMs / 1000}s"
            : $"省流量模式：关 mode={Profiles.ModeKey}");
    }

    private void OnTrafficReset(object sender, EventArgs e)
    {
        TrafficMeter.Reset();
        UpdateTrafficLine();
        Log("探测流量累计已清零");
    }

    /// <summary>读程序集版本（csproj 里的 &lt;Version&gt;），去掉 "+commit" 之类的元数据后缀。</summary>
    private static string AppVersion()
    {
        var v = Application.ProductVersion;
        if (string.IsNullOrEmpty(v)) return "?";
        var plus = v.IndexOf('+');
        return plus > 0 ? v[..plus] : v;
    }

    private void SetStatus(string text, Color color)
    {
        if (InvokeRequired)
        {
            BeginInvoke(new Action(() => SetStatus(text, color)));
            return;
        }
        _status.Text = text;
        _status.ForeColor = color;
    }

    private void Log(string message) => AppLog.Write(message);

    // ---------------------------------------------------------------- 日志滚动

    private const int WM_VSCROLL = 0x0115;
    private const int SB_VERT = 1;
    private const int SB_TOP = 6;
    private const int SB_BOTTOM = 7;
    private const int EM_LINESCROLL = 0x00B6;
    private const uint SIF_ALL = 0x17; // RANGE|PAGE|POS|TRACKPOS

    [StructLayout(LayoutKind.Sequential)]
    private struct SCROLLINFO
    {
        public uint cbSize;
        public uint fMask;
        public int nMin;
        public int nMax;
        public uint nPage;
        public int nPos;
        public int nTrackPos;
    }

    [DllImport("user32.dll")]
    private static extern bool GetScrollInfo(IntPtr hWnd, int nBar, ref SCROLLINFO info);

    [DllImport("user32.dll")]
    private static extern IntPtr SendMessage(IntPtr hWnd, int msg, IntPtr wParam, IntPtr lParam);

    private void HookLogScroll()
    {
        _logBox.MouseWheel += (_, _) => UpdateLogFollow();
        _logBox.MouseUp += (_, _) => UpdateLogFollow();
        _logBox.MouseDown += (_, _) => _lastLogInteract = Environment.TickCount64;

        _logIdleTimer.Interval = 1000;
        _logIdleTimer.Tick += OnLogIdleTick;
        _logIdleTimer.Start();
        _logBox.KeyUp += (_, e) =>
        {
            if (e.KeyCode is Keys.Up or Keys.Down or Keys.PageUp or Keys.PageDown
                or Keys.Home or Keys.End)
            {
                UpdateLogFollow();
            }
        };

        // 拖动滚动条时鼠标事件落在滚动条上，TextBox 自身可能收不到 MouseUp，
        // 因此额外监听窗口的消息循环，滚动条一变就重新判定。
        _logBox.HandleCreated += (_, _) => UpdateLogFollow();

        // 最小化→恢复、最大化↔还原、拖拽改尺寸都会让 TextBox 重新排版，滚动位置随之漂移；
        // 与 Android 端 onResume 同一口径：回到可见状态就重新粘底。
        Resize += OnFormResize;
        _logBox.SizeChanged += (_, _) =>
        {
            if (WindowState == FormWindowState.Minimized) return;
            if (_followLog) QueueScrollToBottom();
        };
    }

    private bool _wasMinimized;
    private bool _scrollPending;

    /// <summary>
    /// 用户向上翻看历史后，若 10 秒内没有任何操作（滚轮、拖动、按键）就自动回到底部继续跟随。
    /// 只补"人已经走了"这一种情形，不改变"手动滚动即暂停跟随"的原有语义。
    /// </summary>
    private const int LogIdleBackMs = 10_000;
    private readonly System.Windows.Forms.Timer _logIdleTimer = new();
    private long _lastLogInteract = Environment.TickCount64;

    private void OnFormResize(object sender, EventArgs e)
    {
        var minimized = WindowState == FormWindowState.Minimized;
        var restored = _wasMinimized && !minimized;
        _wasMinimized = minimized;
        if (minimized) return;

        // 从最小化回来时一律复位为跟随：后台期间的一次布局漂移
        // （nPage 随尺寸变化）足以把跟随永久关掉，和 Android 侧是同一个坑。
        if (restored) _followLog = true;
        if (_followLog) QueueScrollToBottom();
    }

    /// <summary>
    /// 滚到底，并在下一拍再补一次。
    /// Resize 期间控件还没完成最终排版，单次 SB_BOTTOM 可能按旧高度算，
    /// 补一帧后才是真正的底部。
    /// </summary>
    private void QueueScrollToBottom()
    {
        if (IsDisposed || !_logBox.IsHandleCreated) return;
        ScrollLogToBottom();
        if (_scrollPending) return;
        _scrollPending = true;
        BeginInvoke(new Action(() =>
        {
            _scrollPending = false;
            if (IsDisposed || !_followLog) return;
            ScrollLogToBottom();
        }));
    }

    /// <summary>
    /// 滚动发生在事件之后才生效，所以延后一拍再判定，否则读到的是旧位置。
    /// </summary>
    private void UpdateLogFollow()
    {
        if (IsDisposed || _rebuildingLog) return;
        BeginInvoke(new Action(() =>
        {
            if (IsDisposed || _rebuildingLog) return;
            _lastLogInteract = Environment.TickCount64;   // 任何一次真实滚动都在刷新静止计时
            _followLog = IsLogAtBottom();
            if (IsLogAtTop()) LoadOlderLogs();
        }));
    }

    /// <summary>
    /// 静止 10 秒就回到底部：翻完历史后没人再动，界面不该一直吊在半截。
    /// 判定只在"未跟随"时进行，跟随状态下计时器什么都不做。
    /// </summary>
    private void OnLogIdleTick(object sender, EventArgs e)
    {
        if (IsDisposed || _followLog || _rebuildingLog) return;
        if (Environment.TickCount64 - _lastLogInteract < LogIdleBackMs) return;
        _followLog = true;
        QueueScrollToBottom();
    }

    private bool IsLogAtTop()
    {
        var info = new SCROLLINFO
        {
            cbSize = (uint)Marshal.SizeOf<SCROLLINFO>(),
            fMask = SIF_ALL,
        };
        if (!GetScrollInfo(_logBox.Handle, SB_VERT, ref info)) return false;
        return info.nPos <= 0;
    }

    /// <summary>
    /// 向上滚到顶时，从完整日志里再取一段更早的行插入视图，
    /// 然后把视口滚回原来那一行，保证用户"继续往上读"而不是被瞬移。
    /// </summary>
    private void LoadOlderLogs()
    {
        var n = _logWindow.LoadOlder();
        if (n == 0) return;
        RebuildLogView(scrollToBottom: false);
        // 新内容插在前部，原视口内容整体下移 n 行，向下滚回 n 行即可复原
        SendMessage(_logBox.Handle, EM_LINESCROLL, IntPtr.Zero, (IntPtr)n);
        UpdateLogStats();
    }

    /// <summary>用当前窗口重建文本（加载更早日志、裁剪时才调用，不是每条都重建）。</summary>
    private void RebuildLogView(bool scrollToBottom)
    {
        if (!_logBox.IsHandleCreated) return;
        _rebuildingLog = true;
        try
        {
            _logBox.Text = _logWindow.VisibleText();
            if (scrollToBottom) QueueScrollToBottom();
            else ScrollLogToTop();
        }
        finally
        {
            _rebuildingLog = false;
        }
    }

    private void ScrollLogToTop()
    {
        SendMessage(_logBox.Handle, WM_VSCROLL, (IntPtr)SB_TOP, IntPtr.Zero);
    }

    private void UpdateLogStats()
    {
        var shown = _logWindow.VisibleCount;
        var hidden = _logWindow.HiddenCount;
        _stats.Text = hidden > 0
            ? $"显示最近 {shown} 行，上方另有 {hidden} 行（滚到顶部自动加载）"
            : $"共 {shown} 行";
    }

    /// <summary>
    /// 判断日志框是否停在底部。用 GetScrollInfo 而不是比较 SelectionStart：
    /// 后者在只读、未聚焦、且内容是程序追加的情况下并不可靠。
    /// </summary>
    private bool IsLogAtBottom()
    {
        var info = new SCROLLINFO
        {
            cbSize = (uint)Marshal.SizeOf<SCROLLINFO>(),
            fMask = SIF_ALL,
        };
        if (!GetScrollInfo(_logBox.Handle, SB_VERT, ref info))
        {
            // 没有滚动条 = 内容没超出一屏 = 天然在底部
            return true;
        }
        // nMax 是"最大可滚动位置 + 1"，nPage 是可见行数
        return info.nPos >= info.nMax - (int)info.nPage - 1;
    }

    /// <summary>
    /// 滚到最新一行。直接发 Win32 消息：TextBox.ScrollToCaret 依赖焦点与选择位置，
    /// 在只读、无焦点的日志框里表现不稳定。
    /// </summary>
    private void ScrollLogToBottom()
    {
        if (!_logBox.IsHandleCreated) return;
        SendMessage(_logBox.Handle, WM_VSCROLL, (IntPtr)SB_BOTTOM, IntPtr.Zero);
    }

    private void OnLogAppended(string line)
    {
        if (IsDisposed) return;
        try
        {
            if (InvokeRequired)
            {
                BeginInvoke(new Action<string>(OnLogAppended), line);
                return;
            }
            // 需要重建说明窗口被裁剪了；否则直接增量追加，避免每次重排全文。
            if (_logWindow.Append(line, _followLog))
            {
                RebuildLogView(scrollToBottom: _followLog);
            }
            else
            {
                _logBox.AppendText(line + Environment.NewLine);
                if (_followLog) QueueScrollToBottom();
            }
            UpdateLogStats();
        }
        catch
        {
            // 关窗过程中控件可能已释放
        }
    }
}
