package io.github.gcbond.openhc.wireless

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.settings.AppLog
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AutoConnectMode
import io.github.gcbond.openhc.settings.WirelessPreferences

/**
 * 从界面开始无线连接：先拿运行时权限（见 [WirelessPermissions]），拿到了再交给调度；被拒时把原因交给调度显示。
 * 开着「无线自动回连」时顺带申请蓝牙广播权限（安卓 12 起）；它被拒不挡扫码，只是不发广播。
 * 另外提供两个跳系统页面的入口：本应用的系统设置（权限被永久拒绝时）、请系统打开蓝牙。
 *
 * 必须在 Activity 构造时创建（结果回调要在 onCreate 之前注册）。
 */
internal class WirelessStartFlow(
    private val activity: Activity,
    private val controller: () -> WirelessController,
) {
    private val settings by lazy { AppSettings(activity) }
    private val wirelessPrefs by lazy { WirelessPreferences(activity) }

    /** 申请权限期间要记住的那次拨号（设置页「让车机连这台手机」/ 首页「快速回连」），连同它在日志里怎么称呼。 */
    private var pendingReconnect: Pair<String, String>? = null

    /**
     * 车机主动去连 [address] 这台手机（设置页「让车机连这台手机」、首页「快速回连」共用）。权限齐了直接拨，
     * 缺就先申请（和 [start] 同一套），回来以后补上这次拨号。[why] 只用来在日志里区分是谁触发的。
     */
    fun reconnect(address: String, why: String = "设置页指定") {
        val sdk = Build.VERSION.SDK_INT
        if (WirelessPermissions.needsWriteSettings(sdk) && !canWriteSettings()) {
            AppLog.i(TAG, "安卓 8.0 以下开热点要「修改系统设置」：拉起系统设置页")
            controller().reportBlocked(WirelessNotice.WriteSettingsRequired)
            openWriteSettings()
            return
        }
        val missing = WirelessPermissions.missing(sdk, ::granted)
        if (missing.isEmpty()) {
            controller().reconnectPhone(address, why)
            return
        }
        pendingReconnect = address to why
        AppLog.i(TAG, "申请权限（拨号前）：${missing.joinToString()}")
        try {
            io.github.gcbond.openhc.compat.Compat.requestPermissions(activity, missing.toTypedArray(), REQUEST_CODE)
        } catch (e: ActivityNotFoundException) {
            pendingReconnect = null
            controller().reportBlocked(WirelessNotice.StartFailed("系统没有权限申请页"))
        }
    }


    /** 「开始无线连接」。 */
    fun start() {
        val sdk = Build.VERSION.SDK_INT
        // 只用数据线连接开着、或系统太老开不了热点：不用申请任何权限，交给调度直接说明原因。
        if (wirelessPrefs.wiredOnly || !WirelessNetworkPlan.hotspotSupported(sdk)) {
            controller().start()
            return
        }
        // 安卓 6～7 用旧接口开热点要「修改系统设置」：它不在运行时弹窗里，只能拉起系统设置页让用户打开。
        if (WirelessPermissions.needsWriteSettings(sdk) && !canWriteSettings()) {
            AppLog.i(TAG, "安卓 8.0 以下开热点要「修改系统设置」：拉起系统设置页")
            controller().reportBlocked(WirelessNotice.WriteSettingsRequired)
            openWriteSettings()
            return
        }
        val missing = WirelessPermissions.missing(sdk, ::granted)
        // 通知权限只问一次（和有线共用这个记号），拒绝了也照常连接。
        val askNotifications = sdk >= Build.VERSION_CODES.TIRAMISU && !settings.notificationPermissionAsked &&
            !granted(WirelessPermissions.POST_NOTIFICATIONS)
        // 广播权限被拒过也照样再问（系统拒绝两次后自己就不再弹框）：只有「BLE 广播」（或「自动」且车机支持广播）才用得上。
        val bleMode = AutoConnectMode.resolve(
            wirelessPrefs.autoConnectMode,
            io.github.gcbond.openhc.platform.bluetooth.BleBeacon.support(
                io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus.adapter(activity),
            ) is io.github.gcbond.openhc.platform.bluetooth.BleBeacon.Support.Available,
        ) == AutoConnectMode.BEACON
        val askAdvertise = bleMode && WirelessPermissions.advertise(sdk).any { !granted(it) }
        // 录音权限：无线这条路以前从来不问，全新安装后没有它就不声明车机麦克风，
        // 连带虚拟 Modem（通话音频通道）也不声明，手机就把通话声音全留在自己身上。
        val askMic = needMicPermission()
        if (missing.isEmpty() && !askNotifications && !askAdvertise && !askMic) {
            controller().start()
            return
        }
        if (askNotifications) settings.notificationPermissionAsked = true
        val base = if (missing.isEmpty()) {
            (if (askAdvertise) WirelessPermissions.advertise(sdk) else emptyList()) +
                (if (askNotifications) listOf(WirelessPermissions.POST_NOTIFICATIONS) else emptyList())
        } else {
            WirelessPermissions.toRequest(sdk, askNotifications, askAdvertise)
        }
        val request = if (askMic) base + MIC_PERMISSION else base
        AppLog.i(TAG, "申请权限：${request.joinToString()}")
        try {
            // requestPermissions 是 API 23 才有；Compat 在低版本上什么都不做（那时权限装即授予）。
            io.github.gcbond.openhc.compat.Compat.requestPermissions(activity, request.toTypedArray(), REQUEST_CODE)
        } catch (e: ActivityNotFoundException) {
            controller().reportBlocked(WirelessNotice.StartFailed("系统没有权限申请页"))
        }
    }

    /** 由 [Activity.onRequestPermissionsResult] 转进来。 */
    fun onPermissionResult() {
        // 设置页点「让车机连这台手机」时欠的权限：给齐了就把那次拨号补上。
        val pendingDial = pendingReconnect
        pendingReconnect = null
        val denied = WirelessPermissions.afterRequest(Build.VERSION.SDK_INT, ::granted) {
            io.github.gcbond.openhc.compat.Compat.shouldShowRationale(activity, it)
        }
        if (denied == null) {
            if (pendingDial != null) {
                controller().reconnectPhone(pendingDial.first, pendingDial.second)
            } else {
                controller().start()
            }
        } else {
            AppLog.i(TAG, "权限没有给全：$denied")
            controller().reportBlocked(denied)
        }
    }

    /**
     * 要不要顺带申请录音权限：设置里开着车机麦克风、还没拿到权限、且没自动问过。
     *
     * 为什么必须问：`ReceiverConfig` 里虚拟 Modem（通话音频的服务声明）跟着麦克风走，
     * `virtualModem = if (mic != null)`。没有录音权限就不声明车机麦克风，虚拟 Modem 跟着不声明，
     * 手机认为车机没有通话音频通道，通话声音全留在手机上（车机一点声都没有）。
     * 以前只有有线那条路在开始前问（`MainActivity.askNextPermission`），无线这条路从来不问，
     * 全新安装或清过数据之后无线连接通话必然没声音。
     */
    private fun needMicPermission(): Boolean {
        val audio = AudioPreferences(activity)
        if (!audio.micEnabled) return false
        if (MicPermission.granted(activity)) return false
        if (audio.micPermissionAsked) return false
        audio.micPermissionAsked = true
        AppLog.i(TAG, "申请录音权限：无线连接要用车机麦克风（也决定通话音频通道能不能声明）")
        return true
    }

    /** 打开本应用的系统设置页，让用户手动开权限。 */
    fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null))
        launchQuietly(intent, "应用设置页")
    }

    /**
     * 打开「修改系统设置」的系统设置页（安卓 6～7 用旧接口开热点要它）。
     * 系统没有这个页面时退到本应用的设置页。
     */
    fun openWriteSettings() {
        val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.fromParts("package", activity.packageName, null))
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            AppLog.w(TAG, "系统没有「修改系统设置」页，退到应用设置页")
            openAppSettings()
        } catch (e: SecurityException) {
            AppLog.w(TAG, "打不开「修改系统设置」页：${e.message}")
            openAppSettings()
        }
    }

    /** 现在有没有「修改系统设置」（appop，见 [WirelessPermissionCheck]）。 */
    private fun canWriteSettings(): Boolean = WirelessPermissionCheck.canWriteSettings(activity)

    /**
     * 请系统打开蓝牙（系统弹框）。安卓 12 起要先有「附近的设备」权限：没有就先走 [start] 申请。
     * 车机系统没有这个页面时只记日志，界面上的提示仍然让用户自己去打开。
     */
    // 上面先判断了权限，lint 认不出这种写法。
    @SuppressLint("MissingPermission")
    fun requestEnableBluetooth() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !granted(WirelessPermissions.BLUETOOTH_CONNECT)) {
            start()
            return
        }
        launchQuietly(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), "打开蓝牙的系统框")
    }

    private fun launchQuietly(intent: Intent, what: String) {
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            AppLog.w(TAG, "系统没有$what")
        } catch (e: SecurityException) {
            AppLog.w(TAG, "打不开$what：${e.message}")
        }
    }

    private fun granted(permission: String) = WirelessPermissionCheck.granted(activity, permission)

    companion object {
        /** 申请权限用的请求码；Activity 的 onRequestPermissionsResult 里按它回调 [onPermissionResult]。 */
        const val REQUEST_CODE = 3001
        /** 录音权限（车机麦克风、通话音频通道）。 */
        private val MIC_PERMISSION = listOf(Manifest.permission.RECORD_AUDIO)
        private const val TAG = "OpenHC-Wireless"
    }
}
