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

    /** 服务运行期间持有加速器实例，供界面手动刷新使用；服务停止后置空。 */
    @Volatile
    var accelerator: Accelerator? = null

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs

    private val buffer = ArrayDeque<String>()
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

    fun log(msg: String) {
        Log.i(TAG, msg)
        val line = "${fmt.format(Date())}  $msg"
        synchronized(buffer) {
            buffer.addLast(line)
            while (buffer.size > MAX_LINES) buffer.removeFirst()
            _logs.value = buffer.toList()
        }
    }

    private const val TAG = "FastGithub"
}
