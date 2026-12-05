package io.github.gcbond.openhc.usb

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import io.github.gcbond.openhc.platform.usbbt.UsbBtDongles
import io.github.gcbond.openhc.platform.usbbt.UsbBtPermission
import io.github.gcbond.openhc.settings.AppSettings

/**
 * 外置蓝牙的自动维护：开机后、插上 / 拔掉 dongle 时把这条栈拉起来或收掉。
 *
 * 车主只需要在设置里打开开关并授权一次；之后插上就用、拔掉就停，不用每次去设置页点。
 * 没打开开关时这里什么都不做，系统和正式路径不受影响。
 */
object ExternalBluetoothBootstrap {

    private const val TAG = "OpenHC-UsbBt"

    private var installed = false

    fun install(app: Application) {
        if (installed) return
        installed = true
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> onAttached(app)
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> onDetached(app)
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
        } catch (e: RuntimeException) {
            // 注册失败不影响设置页手动启用那条路。
            Log.w(TAG, "注册 USB 插拔监听失败：${e.message}")
        }
        // 进程起来时 dongle 可能早就插着了（开机自启、被别的入口拉起）。
        if (AppSettings(app).externalBluetooth) onAttached(app)
    }

    /** dongle 插上：有开关、有权限就直接起栈；没权限先要一次（车主可以在弹框里勾「默认使用」）。 */
    private fun onAttached(app: Application) {
        if (!AppSettings(app).externalBluetooth) return
        if (UsbBluetooth.isReady() || UsbBluetooth.busy) return
        val dongle = UsbBtDongles.find(app) ?: run {
            // 开关开着但没插：状态写清楚，设置页显示「USB 上没有找到蓝牙接收器」而不是含糊的「未启用」。
            UsbBluetooth.markDongleGone()
            return
        }
        if (UsbBtPermission.has(app, dongle.device)) {
            UsbBluetooth.autoStart(app)
            return
        }
        Log.i(TAG, "插上了 dongle，还没有 USB 权限，申请一次")
        UsbBtPermission.request(app, dongle.device) { granted ->
            if (granted) UsbBluetooth.autoStart(app) else Log.w(TAG, "USB 授权被拒绝")
        }
    }

    /** dongle 拔掉：栈用不了了，收掉并说明原因，免得无线流程拿着一个空壳等回连。 */
    private fun onDetached(app: Application) {
        if (!UsbBluetooth.isReady() && !UsbBluetooth.busy) return
        if (UsbBtDongles.find(app) != null) return // 插拔的是别的设备
        Log.i(TAG, "dongle 被拔掉，停掉外置蓝牙")
        UsbBluetooth.stop()
        UsbBluetooth.markDongleGone()
    }
}
