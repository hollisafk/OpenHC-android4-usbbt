package io.github.gcbond.openhc.settings

import android.util.Log

/**
 * 应用层的 logcat 出口，跟着「记录连接日志」开关走（见 [DiagnosticLog.setEnabled]）。
 *
 * 为什么要有这一层：投屏时协议线程上每秒几十上百条日志，就算不落盘，字符串拼接和 logcat 写入
 * 也是实打实的开销（老车机上尤其明显）。关掉开关后连 logcat 一起不打，才真的「一行都不记」。
 *
 * 用法和 [Log] 一样，只是把 `Log.i` 换成 `AppLog.i`。
 */
object AppLog {

    /** 和 [DiagnosticLog] 用同一个开关，避免两处状态不一致。 */
    private val enabled: Boolean get() = DiagnosticLog.isEnabled()

    /** 和诊断日志同一个版本前缀，出问题时一眼看出跑的是哪个包。 */
    private val prefix: String get() = DiagnosticLog.versionPrefix()

    fun i(tag: String, message: String) {
        if (enabled) Log.i(tag, prefix + message)
    }

    fun d(tag: String, message: String) {
        if (enabled) Log.d(tag, prefix + message)
    }

    fun w(tag: String, message: String) {
        if (enabled) Log.w(tag, prefix + message)
    }

    fun w(tag: String, message: String, t: Throwable?) {
        if (enabled) Log.w(tag, prefix + message, t)
    }

    fun e(tag: String, message: String) {
        if (enabled) Log.e(tag, prefix + message)
    }

    fun e(tag: String, message: String, t: Throwable?) {
        if (enabled) Log.e(tag, prefix + message, t)
    }
}
