package com.fastgithub.android.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.ScrollView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fastgithub.android.R
import com.fastgithub.android.core.AppState
import com.fastgithub.android.core.LogFollow
import com.fastgithub.android.core.LogViewport
import com.fastgithub.android.core.LogLevel
import com.fastgithub.android.core.HealthStats
import com.fastgithub.android.core.Profiles
import com.fastgithub.android.core.WarmScheduler
import com.fastgithub.android.core.TrafficMeter
import com.fastgithub.android.net.NetworkKind
import com.fastgithub.android.databinding.ActivityMainBinding
import com.fastgithub.android.vpn.GithubVpnService
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    /** 程序化修改开关状态时置 true，避免触发用户事件逻辑。 */
    private var suppressSwitchEvent = false

    /** 日志跟随状态机（默认跟随最新，用户滑走后暂停）。 */
    private val logFollow = LogFollow()

    /**
     * 静置回底的计时器：每秒问一次状态机"该不该回底"。
     * 只在未跟随时才可能触发，跟随状态下等于空转（一次布尔比较）。
     */
    private val idleBackTicker = object : Runnable {
        override fun run() {
            if (logFollow.autoRestick()) {
                requestScrollToBottom()
            } else if (logFollow.following && !logFollow.hasRecentInput()) {
                // 跟随状态下"没贴底"永远是不该发生的：不管是谁把位置动了（焦点、重建、夹值），
                // 每秒判定一次、就地贴回去。手指还在屏幕上（有近期输入）时绝不抢。
                snapToBottomIfNeeded()
            }
            b.scrollLog.postDelayed(this, 1000L)
        }
    }

    /** 程序自己滚动时置 true，避免被 onScrollChange 误判成"用户滑走了"。 */
    private var programmaticScroll = false

    /** 上次渲染出的日志文本；内容没变就不重绘，避免回前台时无谓地重建 TextView。 */
    private var lastLogText: String? = null

    /** 上次渲染出的日志行快照，用于算"头部被挤掉了几行"。 */
    private var lastLogLines: List<AppState.Line> = emptyList()

    /**
     * 本次重绘后要落到哪个滚动位置。
     *
     * 为什么要显式记一个目标，而不是"setText 完就滚"：`setText` 会让 ScrollView 把 scrollY
     * 夹回 0（内容高度在测量前一刻是未知的），这一夹就是用户看到的"日志自己跳到最上面"。
     * 所以重绘前先把目标定下来，等这一帧真正测量完、在布局回调里落到最终位置。
     */
    private sealed interface ScrollTarget {
        /** 贴底跟随最新一行。 */
        data object Bottom : ScrollTarget

        /** 钉在"第 line 行 + 行内 offset 像素"：暂停跟随时用它保住阅读位置。 */
        data class Anchor(val line: Int, val offsetInLine: Int) : ScrollTarget
    }

    private var pendingScroll: ScrollTarget? = null

    private val vpnPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            GithubVpnService.start(this)
        } else {
            AppState.log("VPN 授权被拒绝")
            syncSwitch(false)
        }
    }

    private val notifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) AppState.log("未授予通知权限，前台通知可能不显示")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        TrafficMeter.init(this)
        HealthStats.init(this)
        showVersion()
        wireSwitch()
        wireLean()
        wireButtons()
        wireTraffic()
        wireLogScroll()
        observeState()
        showWarnings()
        askNotificationPermission()
    }

    override fun onStart() {
        super.onStart()
        // 从后台回到前台先复位"粘底跟随"：后台期间视图可能被系统重建、
        // 也可能因为一次非用户滚动（布局把 scrollY 夹回 0）被误判成"用户滑走了"。
        logFollow.reset()
    }

    override fun onPause() {
        super.onPause()
        b.scrollLog.removeCallbacks(idleBackTicker)
        b.tvTraffic.removeCallbacks(trafficTicker)
    }

    override fun onResume() {
        super.onResume()
        showWarnings()
        b.scrollLog.postDelayed(idleBackTicker, 1000L)
        // 流量要"实时"：每秒重算一次文本，用户开着加速器就能看着数字往上爬
        renderTraffic()
        b.tvTraffic.postDelayed(trafficTicker, 1000L)
        // 回到前台时视图可能刚被重建：setText 会把 scrollY 夹回 0，这里直接按"贴底"重定位。
        // 真正落点由 tvLog 的布局回调给出（那一帧新高度才测量完）。
        requestScrollToBottom()
        // 回前台之后还可能有一串"系统动作"要晚几帧才发生（焦点恢复、可选中文本把插入点
        // 拉回第 0 个字符、视口重新测量）。隔几拍再贴一次，用户在顶部看到的第一帧就是底部。
        repinBottomSoon()
    }

    // ---------------------------------------------------------------- 交互

    private fun wireSwitch() {
        b.switchAccel.setOnCheckedChangeListener { _, checked ->
            if (suppressSwitchEvent) return@setOnCheckedChangeListener
            if (checked) {
                val consent = VpnService.prepare(this)
                if (consent != null) {
                    // 首次使用，系统要弹一次授权对话框
                    vpnPermission.launch(consent)
                } else {
                    GithubVpnService.start(this)
                }
            } else {
                GithubVpnService.stop(this)
            }
        }
    }

    /**
     * 强制省流量开关：热点 / 5G CPE / 某些运营商 APN 会被系统判成不限量，
     * 自动判档只能让用户自己钉住；选择落 SharedPreferences，重启后仍然生效。
     */
    private fun wireLean() {
        val sp = getSharedPreferences("fastgithub_settings", MODE_PRIVATE)
        val on = sp.getBoolean("force_lean", false)
        Profiles.setForceLean(on)
        b.switchLean.isChecked = on
        b.switchLean.setOnCheckedChangeListener { _, checked ->
            Profiles.setForceLean(checked)
            sp.edit().putBoolean("force_lean", checked).apply()
            // 关闭时立刻按当前网络重新判一次档（安静模式：不额外打日志），
            // 这样开关自己那条日志里的 mode 就是真实结果，也避免下一拍刷新再补一条。
            if (!checked) NetworkKind.refresh(getSystemService(ConnectivityManager::class.java), quiet = true)
            AppState.log(
                if (checked) "省流量模式：开 mode=${Profiles.modeKey} interval=${WarmScheduler.activeIntervalNowMs / 1000}s"
                else "省流量模式：关 mode=${Profiles.modeKey}"
            )
        }
    }

    private fun wireButtons() {
        b.btnRefresh.setOnClickListener {
            val accel = AppState.accelerator
            if (accel == null) {
                AppState.log("服务未运行，无法刷新 IP 池")
                return@setOnClickListener
            }
            // 锁定期间"手动刷新"是唯一的换选路入口：先解锁 + 清缓存，再重新探测。
            // 探出可用 IP 后会重新锁定，之后又不动了。
            AppState.log("手动刷新：解除锁定、清空缓存并重新探测")
            accel.noteDemand()
            lifecycleScope.launch {
                runCatching { accel.refreshFromScratch("手动刷新") }
                    .onFailure { AppState.log("刷新失败：${it.message}") }
                AppState.log(
                    "刷新完成，缓存域名数=${accel.cacheSize()}" +
                        if (accel.isLocked()) "，已重新锁定（网络不变不再切换）" else ""
                )
            }
        }

        b.btnLogs.setOnClickListener {
            val text = AppState.logText()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("FastGithub 日志", text))
            AppState.log("日志已复制到剪贴板（${text.lines().size} 行）")
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AppState.running.collect { running ->
                        syncSwitch(running)
                        b.tvStatus.text = getString(
                            if (running) R.string.status_running else R.string.status_idle
                        )
                        // 运行时绿色，未运行用中性灰，避免"未运行"看起来像成功状态
                        b.tvStatus.setTextColor(
                            if (running) 0xFF7EE787.toInt() else 0xFF8B949E.toInt()
                        )
                    }
                }
                launch {
                    AppState.logs.collect { lines -> renderLogs(lines) }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 版本号

    /**
     * 把版本号填进标题右端的徽章。
     *
     * 为什么从 PackageManager 读而不是写死字符串：版本写在 build.gradle.kts 里，
     * 写死会在某次升级时忘了改，变成"装的 1.0.15、界面显示 1.0.14"这种自欺欺人的事。
     * 用 PackageManager 读到的就是系统记的版本，跟「设置 → 应用信息」里一致。
     */
    private fun showVersion() {
        val name = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().takeUnless { it.isNullOrBlank() } ?: "?"
        b.tvVersion.text = "v$name"
    }

    // ---------------------------------------------------------------- 探测流量

    /** 每秒刷一次流量文本（秒级足够"实时"，又不会让 UI 线程空转）。 */
    private val trafficTicker = object : Runnable {
        override fun run() {
            renderTraffic()
            b.tvTraffic.postDelayed(this, 1000L)
        }
    }

    private fun wireTraffic() {
        // 长按清零：清零只动本机累计，不影响选路与缓存
        b.tvTraffic.setOnLongClickListener {
            TrafficMeter.reset()
            AppState.log("探测流量累计已清零")
            renderTraffic()
            true
        }
    }

    /**
     * 渲染三桶流量：移动数据 / WiFi / 合计。
     *
     * 服务没跑时也刷新当前网络类型，否则用户看到的永远是上一次留下的标签；
     * 判定与 NetMonitor 共用同一套逻辑（NetworkKind），两处口径不会打架。
     */
    private fun renderTraffic() {
        NetworkKind.refresh(getSystemService(ConnectivityManager::class.java))
        // 移动网络只能是省流量档，开关不可操作；WiFi / 有线下才由用户选择开或关
        val onMobile = TrafficMeter.kind() == TrafficMeter.Kind.MOBILE
        b.switchLean.isEnabled = !onMobile
        b.switchLean.alpha = if (onMobile) 0.5f else 1f
        val mobile = TrafficMeter.formatBytes(TrafficMeter.mobileBytes())
        val wifi = TrafficMeter.formatBytes(TrafficMeter.wifiBytes())
        val total = TrafficMeter.formatBytes(TrafficMeter.totalBytes())
        val net = TrafficMeter.networkName()
        val head = "探测流量 移动数据 $mobile · WiFi $wifi · 合计 $total"
        val tail = if (TrafficMeter.totalBytes() > 0L) {
            val dur = TrafficMeter.formatDuration(System.currentTimeMillis() - TrafficMeter.sinceMillis())
            "（已累计 $dur，当前 $net）· 长按清零"
        } else {
            "（当前 $net，等待首次探测）· 长按清零"
        }
        val health = "首选可用 ${HealthStats.preferredRateText()}（${HealthStats.preferredOkRounds()}/${HealthStats.servedRounds()} 轮）"
        b.tvTraffic.text = head + "\n" + tail + "\n" + health
    }

    // ---------------------------------------------------------------- 日志滚动

    /**
     * 只有"用户自己滚动"才改变粘底状态。
     *
     * 不能只看 onScrollChange：内容变长、程序主动滚到底都会触发它，
     * 若不区分来源，一次自动滚动就会把自己判成"用户滑走了"，跟随随即失效。
     */
    private fun wireLogScroll() {
        // 手指按住滚动条不动时不会有 scroll 事件，静止计时必须靠触摸回调来续期，
        // 否则"按着不放"也会被当成"人走了"。返回 false 表示不拦截，交给 ScrollView 自己处理。
        b.scrollLog.setOnTouchListener { _, _ ->
            logFollow.onUserInput()
            false
        }

        b.scrollLog.setOnScrollChangeListener { v, _, _, _, _ ->
            // 程序自己滚的（贴底 / 恢复锚点）不参与判定：否则一次自动滚动会把自己判成"用户滑走了"。
            if (programmaticScroll) {
                logFollow.onProgrammaticScroll()
                return@setOnScrollChangeListener
            }
            val sv = v as ScrollView
            // 没有真实输入却发生了滚动 → 这不是用户在滚，是控件自己动的：
            // 可选中文本（textIsSelectable）回前台后会把插入点拉回第 0 个字符、
            // 焦点恢复、视口重建把 scrollY 夹回 0，任何一个都能把日志拽到最上面。
            // 早先这里无条件当成"用户滑走了"，于是跟随状态被关掉、人永远停在顶部——
            // 这正是「每次切回前台都在最顶部」的直接原因。现在一律忽略并重新贴底。
            if (!logFollow.hasRecentInput()) {
                if (logFollow.following) requestScrollToBottom()
                return@setOnScrollChangeListener
            }
            logFollow.onUserScrolled(hasNewerBelow = sv.canScrollVertically(1))
        }

        // 内容高度真正变化的那一刻才是"可以正确定位"的时机：此刻新文本已经测量完、
        // 但这一帧还没绘制，在这里改 scrollY 用户看不到任何跳动。
        b.tvLog.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (bottom == oldBottom) return@addOnLayoutChangeListener
            if (pendingScroll != null) {
                applyPendingScroll()
            } else if (logFollow.following) {
                // 没有待定位目标、但内容变高了（比如别的路径改了文本）：仍然贴底
                requestScrollToBottom()
            }
        }

        // 视口高度本身也会变（回前台第一次布局、被系统重建、键盘/insets 变化）：
        // 高度还是 0 或旧值的时候算出的 maxY 是错的，那一帧必须重算一次。
        b.scrollLog.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (bottom == oldBottom) return@addOnLayoutChangeListener
            if (pendingScroll != null) applyPendingScroll() else if (logFollow.following) requestScrollToBottom()
        }
    }

    private fun renderLogs(lines: List<AppState.Line>) {
        val text = lines.joinToString("\n") { it.text }
        // 回前台时 repeatOnLifecycle 会重新收集 StateFlow，立刻重发同一份快照；
        // 内容没变就不要再 setText —— 那次重绘正是"滚动条跳回顶部"的来源之一。
        if (text == lastLogText) return

        val sv = b.scrollLog
        val tv = b.tvLog
        // 行高是固定的（等宽 11sp，单行不折行），所以"第几行 + 行内偏移"是个稳定锚点；
        // 像素值不稳：正文一变高、或者环形缓冲裁掉头部，同一个像素指向的内容就换了。
        val lineHeight = tv.lineHeight.coerceAtLeast(1)
        // 滚动位置换成"第几行 + 行内偏移"（换算细节见 LogViewport，那边有纯单测守着）。
        val (anchorLine, anchorOffset) = LogViewport.anchorOf(sv.scrollY, lineHeight, contentOriginY())
        val shift = LogViewport.headShift(lastLogLines.map { it.text }, lines.map { it.text })

        lastLogText = text
        lastLogLines = lines
        val target = if (logFollow.following) {
            ScrollTarget.Bottom
        } else {
            // 暂停跟随：正文只在末尾追加，所以按"行号 + 头部平移量"就能把同一行钉在原处。
            // shift 为 null 表示已渲染内容跟新列表对不上（清空 / 换了一份日志），没有锚点可依，
            // 退而求其次停在顶部，至少不会把人甩到别的行上。
            ScrollTarget.Anchor(shift?.let { (anchorLine + it).coerceAtLeast(0) } ?: 0, anchorOffset)
        }
        pendingScroll = target
        tv.text = colored(lines)
        // setText 已经把 scrollY 夹到 0 了，先尽力摆一次（高度还是旧的，可能不足）；
        // 真正的落点在上面那个布局回调里——新高度测量完、绘制之前。
        applyPendingScroll()
        if (target is ScrollTarget.Bottom) verifyAtBottom()
    }

    /**
     * 把日志行拼成一个带颜色的文本：只有 [LogLevel.GREEN] / [LogLevel.DIM] 的行套前景色，
     * 其余保持布局里的默认色。用 Spannable 而不是给整块 TextView 上色——
     * 上色的是"某几行"，不是整个日志区。
     */
    private fun colored(lines: List<AppState.Line>): CharSequence {
        val sb = SpannableStringBuilder()
        for ((i, line) in lines.withIndex()) {
            if (i > 0) sb.append('\n')
            val start = sb.length
            sb.append(line.text)
            val color = when (line.level) {
                LogLevel.GREEN -> COLOR_GREEN
                LogLevel.DIM -> COLOR_DIM
                LogLevel.NONE -> null
            }
            if (color != null) {
                sb.setSpan(
                    ForegroundColorSpan(color), start, sb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        return sb
    }

    /**
     * 贴底跟随。**不用 `fullScroll(FOCUS_DOWN)`**：那个 API 会顺手把焦点移到内容里的可聚焦控件上，
     * 而 `tvLog` 是可选中文本（`textIsSelectable` 让它可聚焦），焦点一动 TextView 就把插入点
     * 拉回第 0 个字符——表现就是"日志自己滚到最上面"。这里只改 scrollY，完全不碰焦点。
     */
    private fun requestScrollToBottom() {
        pendingScroll = ScrollTarget.Bottom
        applyPendingScroll()
        verifyAtBottom()
    }

    /**
     * 补一次"真到底了吗"。内容可能还在继续长高（这一帧只测量出部分高度），
     * 所以最多补 3 帧；确认到底之后才把"程序滚动"的标记放掉，避免把用户手势误判成程序滚动。
     */
    private fun verifyAtBottom(attempt: Int = 0) {
        val sv = b.scrollLog
        sv.post {
            if (isFinishing || isDestroyed) return@post
            if (pendingScroll !== ScrollTarget.Bottom) return@post
            if (sv.canScrollVertically(1) && attempt < 3) {
                applyPendingScroll()
                verifyAtBottom(attempt + 1)
            } else {
                pendingScroll = null
                programmaticScroll = false
            }
        }
    }

    /**
     * 内容坐标系的原点（第 0 行顶边）落在滚动坐标系的哪个位置。
     *
     * `scrollY` 是"视口顶边相对内容的位移"，而内容本身从 `paddingTop` 才开始，
     * 所以换算行号、换算落点都必须把这段 padding 扣掉/加上，否则会差出十几像素、永远停不到底。
     */
    private fun contentOriginY(): Int = b.scrollLog.paddingTop

    /**
     * 能滚到的最底位置。ScrollView 自己夹值时用的就是 `child.height + paddingTop + paddingBottom - 视口高度`，
     * 这里跟它对齐：算少了会停在底部上方一点（表现为"没贴底"）。
     */
    private fun maxScrollY(): Int {
        val sv = b.scrollLog
        return LogViewport.maxScrollY(b.tvLog.height, sv.paddingTop, sv.paddingBottom, sv.height)
    }

    /**
     * 把 [pendingScroll] 落到当前高度上。
     *
     * 只改 `scrollY`，所以不会像 `fullScroll` 那样顺带改焦点。贴底目标会一直留着，
     * 直到确认"真的到底"（内容长高的那一帧由布局回调再落一次）；锚点目标落一次就清。
     */
    private fun applyPendingScroll() {
        val target = pendingScroll ?: return
        if (isFinishing || isDestroyed) return
        val sv = b.scrollLog
        val tv = b.tvLog
        val lineHeight = tv.lineHeight.coerceAtLeast(1)
        val maxY = maxScrollY()
        val y = when (target) {
            ScrollTarget.Bottom -> maxY
            is ScrollTarget.Anchor ->
                LogViewport.scrollYOf(target.line, target.offsetInLine, lineHeight, contentOriginY(), maxY)
        }
        programmaticScroll = true
        sv.scrollTo(sv.scrollX, y)
        if (target is ScrollTarget.Anchor) {
            // 锚点目标：TextView 自己是可选中文本，setText 之后它可能把插入点拉回第 0 个字符，
            // 那个"顺带把父容器滚到顶"的动作是 post 出来的。下一帧再看一眼——
            // 位置被谁动了就再落一次（用户正在拖动时不抢），然后才清目标。
            sv.post {
                if (isFinishing || isDestroyed) return@post
                if (pendingScroll !== target) return@post
                if (!sv.isPressed && sv.scrollY != y) sv.scrollTo(sv.scrollX, y)
                if (pendingScroll === target) {
                    pendingScroll = null
                    programmaticScroll = false
                }
            }
        }
    }

    /**
     * 回前台后的多拍贴底：0 / 50 / 150 / 400ms 各检查一次。
     *
     * 这些都只改 `scrollY`、且只在"跟随状态 + 没有近期输入 + 不在底部"时动手，
     * 用户一旦碰屏幕就立刻让位（[LogFollow.hasRecentInput]）。
     */
    private fun repinBottomSoon() {
        val sv = b.scrollLog
        for (delay in longArrayOf(0L, 50L, 150L, 400L)) {
            sv.postDelayed({
                if (isFinishing || isDestroyed) return@postDelayed
                if (!logFollow.following || logFollow.hasRecentInput()) return@postDelayed
                snapToBottomIfNeeded()
            }, delay)
        }
    }

    /** 跟随状态下把位置贴回底部（已经贴底就什么也不做）。 */
    private fun snapToBottomIfNeeded() {
        val sv = b.scrollLog
        if (sv.isPressed) return
        val maxY = maxScrollY()
        if (maxY <= 0) return
        if (sv.scrollY >= maxY - 2) return
        programmaticScroll = true
        sv.scrollTo(sv.scrollX, maxY)
        // 落位后放掉标记：否则下一次真实手势会被当成程序滚动而忽略。
        sv.post { programmaticScroll = false }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 拿到窗口焦点时焦点系统会挑一个可聚焦控件（本例里的 tvLog 就是），
        // 顺带可能把父容器滚到插入点所在处。跟随状态下这里再贴一次。
        if (!hasFocus || !logFollow.following || logFollow.hasRecentInput()) return
        snapToBottomIfNeeded()
    }

    private fun syncSwitch(on: Boolean) {
        if (b.switchAccel.isChecked == on) return
        suppressSwitchEvent = true
        b.switchAccel.isChecked = on
        suppressSwitchEvent = false
    }

    // ---------------------------------------------------------------- 提示

    private fun showWarnings() {
        val warns = mutableListOf<String>()

        if (isPrivateDnsActive()) {
            warns += "系统已开启「私人 DNS」，它会绕过本应用的 DNS 接管。" +
                "请到 设置 → 网络和互联网 → 私人 DNS 选择「关闭」，否则加速不生效。"
        }
        if (!isIgnoringBatteryOptimizations()) {
            warns += "建议允许本应用后台运行（电池优化白名单），否则锁屏后可能被系统回收。"
        }

        if (warns.isEmpty()) {
            b.tvWarn.visibility = View.GONE
        } else {
            b.tvWarn.visibility = View.VISIBLE
            b.tvWarn.text = warns.joinToString("\n\n")
        }
    }

    private fun isPrivateDnsActive(): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val lp: LinkProperties = cm.getLinkProperties(cm.activeNetwork ?: return false) ?: return false
        return lp.isPrivateDnsActive
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private companion object {
        /** 主域名选路结果用的绿：与状态行「已启用」同一个绿，视觉上统一。 */
        val COLOR_GREEN = 0xFF7EE787.toInt()

        /** 刷新分割线用的暗灰：明确但不抢眼。 */
        val COLOR_DIM = 0xFF6E7681.toInt()
    }
}
