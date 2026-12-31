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
            if (logFollow.autoRestick()) scrollLogToBottom()
            b.scrollLog.postDelayed(this, 1000L)
        }
    }

    /** 程序自己滚动时置 true，避免被 onScrollChange 误判成"用户滑走了"。 */
    private var programmaticScroll = false

    /** 上次渲染出的日志文本；内容没变就不重绘，避免回前台时无谓地重建 TextView。 */
    private var lastLogText: String? = null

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
        // 再强制一次到底。onStart 的复位早于日志流重发（setText），而 setText
        // 会让 ScrollView 的滚动位置回到顶部，所以必须在这一帧之后再补一次。
        scrollLogToBottom()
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
            if (programmaticScroll) {
                logFollow.onProgrammaticScroll()
                return@setOnScrollChangeListener
            }
            val sv = v as ScrollView
            logFollow.onUserScrolled(hasNewerBelow = sv.canScrollVertically(1))
        }

        // 内容高度真正变化的那一刻才是"可以正确滚到底"的时机。
        // 只靠 setText 之后 post 一次 fullScroll 是不稳的：那时新文本还没测量，
        // fullScroll 会按旧高度计算，结果停在倒数第二屏。
        b.tvLog.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, oldBottom ->
            if (bottom != oldBottom && logFollow.following) scrollLogToBottom()
        }
    }

    private fun renderLogs(lines: List<AppState.Line>) {
        val text = lines.joinToString("\n") { it.text }
        // 回前台时 repeatOnLifecycle 会重新收集 StateFlow，立刻重发同一份快照；
        // 内容没变就不要再 setText —— 那次重绘正是"滚动条跳回顶部"的来源之一。
        if (text == lastLogText) return
        lastLogText = text
        b.tvLog.text = colored(lines)
        if (logFollow.following) scrollLogToBottom()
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
     * 滚到最新一行。必须 post：setText 之后控件还没重新测量，
     * 此时 fullScroll 用的是旧内容高度，会停在倒数第二屏（或干脆停在顶部）。
     */
    private fun scrollLogToBottom() {
        val sv = b.scrollLog
        sv.post { forceScrollToBottom(attempt = 0) }
    }

    /**
     * 反复补滚直到真的到底。
     *
     * 为什么要重试：回前台时 View 会重新走测量/布局，这一帧里文本高度可能还是旧值，
     * 第一次 fullScroll 会算错而不生效；等下一帧内容高度更新后补一次即可。
     * 每帧检查 canScrollVertically(1)，最多补 4 帧，异常情况下也不会自己转圈。
     */
    private fun forceScrollToBottom(attempt: Int) {
        if (isFinishing || isDestroyed) return
        val sv = b.scrollLog
        programmaticScroll = true
        sv.fullScroll(View.FOCUS_DOWN)
        sv.post {
            if (isFinishing || isDestroyed) return@post
            if (sv.canScrollVertically(1) && attempt < 3) {
                forceScrollToBottom(attempt + 1)
            } else {
                programmaticScroll = false
            }
        }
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
