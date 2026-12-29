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
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.fastgithub.android.R
import com.fastgithub.android.core.AppState
import com.fastgithub.android.databinding.ActivityMainBinding
import com.fastgithub.android.vpn.GithubVpnService
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding

    /** 程序化修改开关状态时置 true，避免触发用户事件逻辑。 */
    private var suppressSwitchEvent = false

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

        wireSwitch()
        wireButtons()
        observeState()
        showWarnings()
        askNotificationPermission()
    }

    override fun onResume() {
        super.onResume()
        showWarnings()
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

    private fun wireButtons() {
        b.btnRefresh.setOnClickListener {
            val accel = AppState.accelerator
            if (accel == null) {
                AppState.log("服务未运行，无法刷新 IP 池")
                return@setOnClickListener
            }
            AppState.log("手动刷新：清空缓存并重新测速")
            lifecycleScope.launch {
                accel.onNetworkChanged()
                runCatching { accel.refreshWarm() }
                    .onFailure { AppState.log("刷新失败：${it.message}") }
                AppState.log("刷新完成，缓存域名数=${accel.cacheSize()}")
            }
        }

        b.btnLogs.setOnClickListener {
            val text = AppState.logs.value.joinToString("\n")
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
                    AppState.logs.collect { lines ->
                        b.tvLog.text = lines.joinToString("\n")
                    }
                }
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
}
