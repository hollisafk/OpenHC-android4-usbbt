package io.github.gcbond.openhc.platform.usbbt

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build

/**
 * 一个能当「外置蓝牙」用的 USB dongle：一条 class `0xE0`/subclass `0x01`/protocol `0x01` 的接口，
 * 带三个端点——中断 IN（事件）、批量 IN（ACL 入）、批量 OUT（ACL 出）。
 *
 * 识别条件与 CarUp 4.0 一致：**不认 VID/PID，只看接口形态**。所以常见的 CSR8510、RTL8761、
 * BCM20702 这类标准 HCI dongle 都能用；反过来，需要先下载固件才能工作的芯片（厂家定制模组）不适用。
 */
class UsbBtDongle(
    val device: UsbDevice,
    val usbInterface: UsbInterface,
    val events: UsbEndpoint,
    val aclIn: UsbEndpoint,
    val aclOut: UsbEndpoint,
) {

    /** 排错用的简短描述：VID:PID + 接口号 + 端点地址。 */
    fun describe(): String {
        val vid = device.vendorId.toString(16).padStart(4, '0')
        val pid = device.productId.toString(16).padStart(4, '0')
        return "$vid:$pid if#${usbInterface.id} ev=0x${events.address.toString(16)} " +
            "in=0x${aclIn.address.toString(16)} out=0x${aclOut.address.toString(16)}"
    }
}

/** 在已插上的 USB 设备里找蓝牙 dongle。 */
object UsbBtDongles {

    /** 找到第一个可用作外置蓝牙的设备；没有返回 null。 */
    fun find(context: Context): UsbBtDongle? {
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
        for (device in manager.deviceList.values) {
            val dongle = inspect(device)
            if (dongle != null) return dongle
        }
        return null
    }

    /** 现在 USB 上插着几个设备：用来区分「压根没插」和「插了但认不出是蓝牙接收器」。 */
    fun deviceCount(context: Context): Int {
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return 0
        return manager.deviceList.size
    }

    /** 诊断用：把插着的设备都描述一遍，判断车机到底枚举到了什么。 */
    fun describeAll(context: Context): String {
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return "取不到 UsbManager（这个系统没有 USB host？）"
        if (manager.deviceList.isEmpty()) return "USB 上没有设备"
        val lines = ArrayList<String>()
        for (device in manager.deviceList.values) {
            val dongle = inspect(device)
            val shape = StringBuilder()
            shape.append("${device.deviceName}  vid=${device.vendorId} pid=${device.productId} ")
            shape.append("class=${device.deviceClass}/${device.deviceSubclass}/${device.deviceProtocol} ")
            shape.append("ifaces=${device.interfaceCount}")
            if (dongle != null) shape.append("  ← 可作外置蓝牙")
            lines.add(shape.toString())
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                var endpoints = 0
                for (j in 0 until iface.endpointCount) endpoints++
                lines.add(
                    "    接口#$i class=${iface.interfaceClass}/${iface.interfaceSubclass}/" +
                        "${iface.interfaceProtocol} 端点数=$endpoints",
                )
            }
        }
        return lines.joinToString("\n")
    }

    /** 判断单个设备能不能用；能用时把接口与端点挑出来。 */
    fun inspect(device: UsbDevice): UsbBtDongle? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            val byInterface = iface.interfaceClass == USB_CLASS_WIRELESS &&
                iface.interfaceSubclass == USB_SUBCLASS_RF &&
                iface.interfaceProtocol == USB_PROTOCOL_BLUETOOTH
            val byDevice = device.deviceClass == USB_CLASS_WIRELESS &&
                device.deviceSubclass == USB_SUBCLASS_RF &&
                device.deviceProtocol == USB_PROTOCOL_BLUETOOTH
            if (!byInterface && !byDevice) continue
            val picked = endpoints(iface) ?: continue
            return UsbBtDongle(device, iface, picked[0], picked[1], picked[2])
        }
        return null
    }

    /** 三个端点：中断 IN / 批量 IN / 批量 OUT。缺一个都不算数。 */
    private fun endpoints(iface: UsbInterface): Array<UsbEndpoint>? {
        var events: UsbEndpoint? = null
        var aclIn: UsbEndpoint? = null
        var aclOut: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val endpoint = iface.getEndpoint(i)
            val inbound = endpoint.direction == UsbConstants.USB_DIR_IN
            when (endpoint.type) {
                UsbConstants.USB_ENDPOINT_XFER_INT -> if (inbound && events == null) events = endpoint
                UsbConstants.USB_ENDPOINT_XFER_BULK -> if (inbound) {
                    if (aclIn == null) aclIn = endpoint
                } else {
                    if (aclOut == null) aclOut = endpoint
                }
            }
        }
        val e = events ?: return null
        val input = aclIn ?: return null
        val output = aclOut ?: return null
        return arrayOf(e, input, output)
    }

    const val USB_CLASS_WIRELESS = 0xE0
    const val USB_SUBCLASS_RF = 0x01
    const val USB_PROTOCOL_BLUETOOTH = 0x01
}

/**
 * USB 设备权限：安卓对每个 USB 设备单独授权，车机上没人点屏幕时这一步是最大的坑。
 *
 * 权限广播在安卓 12 起要求 `PendingIntent` 用 `FLAG_MUTABLE`（系统要往里塞结果），
 * 安卓 13 起注册接收器要显式声明「不对外导出」。
 */
object UsbBtPermission {

    const val ACTION = "io.github.gcbond.openhc.usbbt.USB_PERMISSION"

    fun has(context: Context, device: UsbDevice): Boolean {
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        return manager.hasPermission(device)
    }

    /** 申请权限；结果在主线程回调一次。已经有权限时立即回调 true。 */
    fun request(context: Context, device: UsbDevice, onResult: (Boolean) -> Unit) {
        if (has(context, device)) {
            onResult(true)
            return
        }
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
        if (manager == null) {
            onResult(false)
            return
        }
        val app = context.applicationContext
        // 只回调一次：广播可能重复到达（用户点了「始终允许」之后系统还会再发一次）。
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                if (intent?.action != ACTION) return
                if (!done.compareAndSet(false, true)) return
                try {
                    app.unregisterReceiver(this)
                } catch (ignored: IllegalArgumentException) {
                }
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                onResult(granted)
            }
        }
        val filter = IntentFilter(ACTION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            app.registerReceiver(receiver, filter)
        }
        val intent = Intent(ACTION).setPackage(app.packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pending = PendingIntent.getBroadcast(app, 0, intent, flags)
        try {
            manager.requestPermission(device, pending)
        } catch (e: RuntimeException) {
            if (done.compareAndSet(false, true)) {
                try {
                    app.unregisterReceiver(receiver)
                } catch (ignored: IllegalArgumentException) {
                }
                onResult(false)
            }
        }
    }
}
