package com.fastgithub.android.core

import android.util.Log
import com.fastgithub.android.dns.Accelerator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全局运行状态与滚动日志。Activity 与服务共享同一份，避免跨进程/跨组件同步开销。
 */
object AppState {

    /**
     * 一行日志：文本与着色级别分开存。
     *
     * 界面渲染时按级别套 [android.text.style.ForegroundColorSpan]，复制到剪贴板时只取文本，
     * 所以"复制日志"不会带上任何标记字符。
     */
    data class Line(val text: String, val level: LogLevel = LogLevel.NONE)

    /** 服务运行期间持有加速器实例，供界面手动刷新使用；服务停止后置空。 */
    @Volatile
    var accelerator: Accelerator? = null

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    private val _logs = MutableStateFlow<List<Line>>(emptyList())
    val logs: StateFlow<List<Line>> = _logs

    private val buffer = ArrayDeque<Line>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private const val MAX_LINES = 400

    fun setRunning(v: Boolean) {
        _running.value = v
    }

    /** 清空日志缓冲（界面上的"清空"入口与测试共用）。 */
    fun clearLogs() {
        synchronized(buffer) {
            buffer.clear()
            _logs.value = emptyList()
        }
    }

    fun log(msg: String) = log(msg, LogLevel.NONE)

    fun log(msg: String, level: LogLevel) {
        Log.i(TAG, msg)
        val line = Line("${fmt.format(Date())}  $msg", level)
        synchronized(buffer) {
            buffer.addLast(line)
            while (buffer.size > MAX_LINES) buffer.removeFirst()
            _logs.value = buffer.toList()
        }
    }

    /** 纯文本快照：复制日志走它，不带着色信息。 */
    fun logText(): String = _logs.value.joinToString("\n") { it.text }

    private const val TAG = "FastGithub"
}
