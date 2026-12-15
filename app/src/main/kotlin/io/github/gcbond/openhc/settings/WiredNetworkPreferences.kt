package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit

/**
 * 有线连接走哪条路（默认「自动」）。改动在下一次连接时生效。任意线程可读写。
 *
 * 两条路的区别（USB 层完全一样，都是 [io.github.gcbond.openhc.platform.usb.NcmUsbLink]）：
 * - **TUN**：要 VPN 授权，手机和车机之间的 IP 包走内核转发，开销小、吞吐高。
 * - **用户态协议栈**：不要任何授权，TCP/IP 由应用自己跑（[io.github.gcbond.openhc.connection.stack.UsbSocketRunner]），
 *   但纯 Kotlin 实现，吞吐和 CPU 占用都不如内核转发。
 */
enum class WiredNetworkMode(val storageValue: String) {
    /** 有 VPN 授权就走 TUN，没有就自动降级到用户态协议栈（老行为，默认）。 */
    AUTO("auto"),

    /** 总是走 TUN。没有授权时明确报「需要授权」，不再悄悄降级——车机上有代理类 VPN 应用时选它会冲突。 */
    TUN("tun"),

    /** 总是走用户态协议栈。完全不碰 VPN：车机上常开代理（Clash 之类）时选它，两者不抢。 */
    USER_STACK("user_stack"),
    ;

    companion object {
        fun fromStorage(value: String?): WiredNetworkMode =
            entries.firstOrNull { it.storageValue == value } ?: AUTO
    }
}

/**
 * 有线连接方式的选择结果：真正走哪条路，以及为什么。
 *
 * @param userStack true 走用户态协议栈，false 走 TUN。
 * @param reason 给诊断日志的一句话，说明是用户选的还是自动降级的。
 */
data class WiredRoute(val userStack: Boolean, val reason: String)

/** 按设置和 VPN 授权状态决定这次有线连接走哪条路。纯函数，便于测试。 */
object WiredRoutePolicy {

    /**
     * @param mode 设置里选的方式。
     * @param vpnGranted 当前有没有 VPN 授权（[io.github.gcbond.openhc.platform.net.VpnConsent.isGranted]）。
     */
    fun decide(mode: WiredNetworkMode, vpnGranted: Boolean): WiredRoute = when (mode) {
        WiredNetworkMode.USER_STACK ->
            WiredRoute(userStack = true, reason = "设置里指定走用户态协议栈（不碰 VPN）")
        WiredNetworkMode.TUN ->
            WiredRoute(userStack = false, reason = "设置里指定走 TUN")
        WiredNetworkMode.AUTO ->
            if (vpnGranted) {
                WiredRoute(userStack = false, reason = "自动：有 VPN 授权，走 TUN")
            } else {
                WiredRoute(userStack = true, reason = "自动：没有 VPN 授权，降级到用户态协议栈")
            }
    }
}

/**
 * 有线连接方式（单独一个 SharedPreferences 文件，和无线那份分开）。任意线程可读写。
 */
class WiredNetworkPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 设置页选的方式；默认 [WiredNetworkMode.AUTO]。 */
    var mode: WiredNetworkMode
        get() = WiredNetworkMode.fromStorage(prefs.getString(KEY_MODE, null))
        set(value) = prefs.edit { putString(KEY_MODE, value.storageValue) }

    private companion object {
        const val FILE = "openhc-wired-network"
        const val KEY_MODE = "wired_network_mode"
    }
}
