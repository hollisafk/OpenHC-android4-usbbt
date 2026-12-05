package io.github.gcbond.openhc.wireless

import android.content.Context
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.BluetoothChannel
import io.github.gcbond.openhc.platform.wifi.MacText

/**
 * 界面上怎么称呼一台手机。
 *
 * 记录里存的是蓝牙地址（[io.github.gcbond.openhc.settings.WirelessPreferences.lastPhone]），
 * 直接摆到界面上车主认不出是哪台手机——「快速连接」的说明和提示要说的是「上次那台手机」，
 * 所以优先用车机蓝牙里配过对的名字；读不到名字时退成打码的地址（`80:**:**:**:73:A3`），
 * 既能对上是哪台，又不把完整地址摆在屏幕上。
 *
 * 名字从哪来由当前蓝牙通道决定（[BluetoothChannel.phoneName]）：外置 dongle 那边没有「已配对设备名字」
 * 这个概念，只有系统蓝牙才有，所以外置模式下一律退成打码地址。
 */
internal object PhoneLabel {

    /** 这台手机在界面上叫什么。 */
    fun of(context: Context, address: String): String =
        BluetoothChannel.phoneName(context, address) ?: maskedAddress(context, address)

    /** 读不到名字时的替代：打码的蓝牙地址。 */
    fun maskedAddress(context: Context, address: String): String =
        context.getString(R.string.phone_label_unknown, MacText.mask(address))
}
