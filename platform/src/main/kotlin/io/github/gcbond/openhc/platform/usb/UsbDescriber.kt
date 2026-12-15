package io.github.gcbond.openhc.platform.usb

import android.hardware.usb.UsbDevice

/** 安卓 `UsbDevice` → [UsbDeviceDescription]。 */
object UsbDescriber {

    fun describe(device: UsbDevice): UsbDeviceDescription {
        // 备用设置号：`getAlternateSetting` 是 API 21 才有，低版本只能按描述符顺序数（见 [AlternateSettings.derive]）。
        // 安卓会把一个接口的每个备用设置各展开成一项，所以「这个接口号第几次出现」就是它的备用设置号。
        val count = device.interfaceCount
        val ifaces = (0 until count).map { device.getInterface(it) }
        val alternates = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
            ifaces.map { it.alternateSetting }
        } else {
            AlternateSettings.derive(ifaces.map { it.id })
        }
        val interfaces = ifaces.mapIndexed { i, iface ->
            UsbInterfaceDescription(
                index = i,
                id = iface.id,
                alternateSetting = alternates[i],
                interfaceClass = iface.interfaceClass,
                interfaceSubclass = iface.interfaceSubclass,
                interfaceProtocol = iface.interfaceProtocol,
                endpoints = (0 until iface.endpointCount).map { e ->
                    val endpoint = iface.getEndpoint(e)
                    UsbEndpointDescription(
                        index = e,
                        address = endpoint.address,
                        type = endpoint.type,
                        maxPacketSize = endpoint.maxPacketSize,
                    )
                },
            )
        }
        return UsbDeviceDescription(device.vendorId, device.productId, device.deviceClass, interfaces)
    }

    /** 这台设备从有线投屏的角度看处于哪种状态，给界面显示用。 */
    fun phoneMode(device: UsbDevice): PhoneUsbMode =
        if (!HuaweiPhone.isHuaweiVendor(device.vendorId)) PhoneUsbMode.NOT_A_PHONE else HuaweiPhone.classify(describe(device))

    /** 日志用的简短描述：厂商号、产品号、接口类别（`类/子类#备用设置`）。不含序列号等设备标识。 */
    fun summary(device: UsbDevice): String {
        val d = describe(device)
        val interfaces = d.interfaces.joinToString(" ") {
            "${it.interfaceClass}/${it.interfaceSubclass}#${it.alternateSetting}"
        }
        return "%04x:%04x 类 %d 接口 [%s]".format(java.util.Locale.ROOT, d.vendorId, d.productId, d.deviceClass, interfaces)
    }
}
