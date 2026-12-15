package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit
import io.github.gcbond.openhc.connection.DisplayPlan

/**
 * 应用设置（SharedPreferences）。改动在下一次连接时生效。任意线程可读写。
 */
class AppSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 声明给手机的帧率；0 表示按屏幕刷新率。 */
    var fps: Int
        get() = prefs.getInt(KEY_FPS, 0).coerceAtLeast(0)
        set(value) = prefs.edit { putInt(KEY_FPS, value.coerceAtLeast(0)) }

    /** 「界面大小」：声明给手机的 DPI 按这个百分比缩小，只认设置页列出的档位，别的值按默认。下次连接生效。 */
    var uiScalePercent: Int
        get() = prefs.getInt(KEY_UI_SCALE, DisplayPlan.DEFAULT_UI_SCALE).takeIf { it in DisplayPlan.UI_SCALE_CHOICES }
            ?: DisplayPlan.DEFAULT_UI_SCALE
        set(value) = prefs.edit { putInt(KEY_UI_SCALE, value) }

    /**
     * 上次主动回连手机时试出来的蓝牙控制通道号（按手机地址记）；没试过为 null。
     *
     * 有的车机蓝牙栈按 SDP 连是坏的，只能按通道号直连；通道号是手机端 App 分配的，试一次就能记住。
     * 记住之后下次直接连这个通道，不用再从 30 往下试。
     */
    fun rememberedControlChannel(phoneAddress: String): Int? =
        prefs.getInt(channelKey(phoneAddress), 0).takeIf { it in 1..30 }

    fun rememberControlChannel(phoneAddress: String, channel: Int) {
        if (channel !in 1..30) return
        prefs.edit { putInt(channelKey(phoneAddress), channel) }
    }

    /**
     * 忘掉这台手机记住的控制通道号。按号连不上、或者连上了没走通握手就被手机关掉（撞上 PBAP/MAP 这类
     * 系统服务通道）时调用，免得下次回连又先在那个错号上白撞一次、多弹一次授权框。
     */
    fun forgetControlChannel(phoneAddress: String) {
        prefs.edit { remove(channelKey(phoneAddress)) }
    }

    /** 用户手填的车机蓝牙地址（原样保存，用的时候再校验）；没填为 null。 */
    var manualBluetoothAddress: String?
        get() = prefs.getString(KEY_MANUAL_BT, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit {
            if (value.isNullOrBlank()) remove(KEY_MANUAL_BT) else putString(KEY_MANUAL_BT, value.trim())
        }

    /**
     * 应用被「设备接入」拉起过：用户在系统框里同意过用本应用打开手机（勾了「默认」之后系统会自动授权）。
     * 这之后（「插线时不再弹窗」开着时）有线会话先等一会儿看系统会不会自动授权，再自己弹授权框，免掉一个多余的框。
     */
    var usbAttachAccepted: Boolean
        get() = prefs.getBoolean(KEY_USB_ATTACH_ACCEPTED, false)
        set(value) = prefs.edit { putBoolean(KEY_USB_ATTACH_ACCEPTED, value) }

    /**
     * 「全屏显示」：开（默认）时投屏藏起状态栏和底部导航栏、铺满整屏；关时保留底部导航栏，画面让出它的位置，
     * 声明给手机的尺寸也随之变小。下次连接生效。
     */
    var fullScreen: Boolean
        get() = prefs.getBoolean(KEY_FULL_SCREEN, true)
        set(value) = prefs.edit { putBoolean(KEY_FULL_SCREEN, value) }

    /** 界面用深色（默认）还是浅色：页面顶上的太阳 / 月亮切换。 */
    var darkTheme: Boolean
        get() = prefs.getBoolean(KEY_DARK_THEME, true)
        set(value) = prefs.edit { putBoolean(KEY_DARK_THEME, value) }

    /** 安卓 13 起的通知权限问过一次了（拒绝了也不再追问）。 */
    var notificationPermissionAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATION_ASKED, false)
        set(value) = prefs.edit { putBoolean(KEY_NOTIFICATION_ASKED, value) }

    /**
     * 「使用外置蓝牙」：车机系统蓝牙被厂商锁死、应用层开不了 RFCOMM 时，插一个 USB 蓝牙接收器，
     * 由 OpenHC 自己驱动它当蓝牙主机。开着时蓝牙监听和二维码里的地址都走这颗 dongle；
     * 关着时完全走系统蓝牙，和原厂行为一致。
     */
    var externalBluetooth: Boolean
        get() = prefs.getBoolean(KEY_EXTERNAL_BLUETOOTH, false)
        set(value) = prefs.edit { putBoolean(KEY_EXTERNAL_BLUETOOTH, value) }

    /**
     * 外置接收器报给手机的名字（手机蓝牙列表里显示的那一条）。空表示用默认名。
     *
     * 车主改它的理由通常是车里还装过别的投屏应用，两个都用同一颗接收器时，名字分开好认。
     */
    var usbBluetoothName: String
        get() = prefs.getString(KEY_USB_BT_NAME, null)?.trim().orEmpty()
        set(value) = prefs.edit {
            if (value.isBlank()) remove(KEY_USB_BT_NAME) else putString(KEY_USB_BT_NAME, value.trim())
        }

    /** 外置接收器开着「可被发现」：手机能在蓝牙列表里搜到它，手动配对要靠这个。 */
    var usbBluetoothDiscoverable: Boolean
        get() = prefs.getBoolean(KEY_USB_BT_DISCOVERABLE, true)
        set(value) = prefs.edit { putBoolean(KEY_USB_BT_DISCOVERABLE, value) }

    /**
     * 「记录连接日志」：开（默认）时把连接过程写进诊断日志文件；关掉后一行都不记，
     * 连 logcat 也不打，投屏时省掉全部日志开销（见 [DiagnosticLog]）。改动立即生效。
     */
    var diagnosticLogEnabled: Boolean
        get() = prefs.getBoolean(KEY_DIAGNOSTIC_LOG, true)
        set(value) = prefs.edit { putBoolean(KEY_DIAGNOSTIC_LOG, value) }

    /**
     * 上次进程有没有正常走到收尾。
     *
     * 为什么要记：车机上进程被系统或别的应用杀掉时（典型场景：插线后喵驾抢到前台，OpenHC 退到后台被清掉），
     * 应用里什么都来不及记——没有崩溃堆栈、没有会话结束，日志上看起来就像「连接凭空消失」，
     * 只剩一个反复回到「第 1 次连接」的编号能猜到进程重启过。有了这个标记，下次启动就能直接写出
     * 「上次是被强杀的」，不用再靠编号去猜。
     *
     * 启动时置 true；只有 [android.app.Application.onTerminate]（真机上从不调用）才会清掉。
     * 所以看到 true 就是被杀。
     */
    var processRunning: Boolean
        get() = prefs.getBoolean(KEY_PROCESS_RUNNING, false)
        set(value) = prefs.edit { putBoolean(KEY_PROCESS_RUNNING, value) }

    /**
     * 已经发给手机、但还没收尾的控制端口；0 表示没有待接管的会话。
     *
     * 车机上插线后喵驾会抢到前台，本应用退到后台被系统清掉，而这时手机已经切成 USB 网卡、正拿着
     * carInfo 里的端口来连车机。新进程如果换端口，手机连不上就只能干等。
     * 发 carInfo 之前记下端口，正常收尾（收到手机连接、或用户停止、或连接彻底结束）时清零。
     */
    var pendingControlPort: Int
        get() = prefs.getInt(KEY_PENDING_PORT, 0)
        set(value) = prefs.edit {
            if (value <= 0) remove(KEY_PENDING_PORT) else putInt(KEY_PENDING_PORT, value)
        }

    private companion object {
        /** 按手机地址分别存，键是「前缀 + 去掉冒号的地址」。 */
        fun channelKey(address: String) = "control_channel_" + address.replace(":", "").lowercase()

        const val FILE = "openhc-settings"
        const val KEY_PROCESS_RUNNING = "process_running"
        const val KEY_PENDING_PORT = "pending_control_port"
        const val KEY_FPS = "fps"
        const val KEY_UI_SCALE = "ui_scale_percent"
        const val KEY_MANUAL_BT = "manual_bluetooth_address"
        const val KEY_USB_ATTACH_ACCEPTED = "usb_attach_accepted"
        const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"
        const val KEY_FULL_SCREEN = "full_screen"
        const val KEY_DARK_THEME = "dark_theme"
        const val KEY_EXTERNAL_BLUETOOTH = "external_bluetooth"
        const val KEY_USB_BT_NAME = "usb_bluetooth_name"
        const val KEY_USB_BT_DISCOVERABLE = "usb_bluetooth_discoverable"
        const val KEY_DIAGNOSTIC_LOG = "diagnostic_log_enabled"
    }
}
