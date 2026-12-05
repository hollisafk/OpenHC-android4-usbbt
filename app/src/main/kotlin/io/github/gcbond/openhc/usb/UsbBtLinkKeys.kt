package io.github.gcbond.openhc.usb

import android.content.Context
import io.github.gcbond.openhc.platform.usbbt.UsbBtHost

/**
 * 链路密钥的落地存放。
 *
 * 手机第一次扫码时和 dongle 配对，控制器算出 16 字节的链路密钥；存下来之后，重启车机、拔插 dongle
 * 都还能用它回连——手机那边不会每次都弹「配对新设备」。
 *
 * 存在应用私有的 SharedPreferences 里（`/data/data/<包名>/shared_prefs`，其它应用读不到）。
 * 只存地址和密钥，没有别的信息；手机在系统蓝牙里「取消配对」后这里的记录就作废，不影响使用。
 */
class UsbBtLinkKeys(context: Context) : UsbBtHost.LinkKeyStore {

    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override fun load(): Map<String, ByteArray> = prefs.all.entries.mapNotNull { (address, value) ->
        val key = parse(value as? String) ?: return@mapNotNull null
        address.uppercase() to key
    }.toMap()

    override fun save(address: String, key: ByteArray) {
        require(key.size == 16) { "链路密钥 16 字节" }
        prefs.edit().putString(address.uppercase(), key.joinToString("") { hex(it) }).commit()
    }

    override fun remove(address: String) {
        prefs.edit().remove(address.uppercase()).apply()
    }

    /** 清掉和这颗 dongle 配对过的全部密钥。切换蓝牙通道时调用：旧的配对关系不再作数。 */
    fun clear() {
        prefs.edit().clear().apply()
    }

    /** 已配对并存下密钥的手机数量（设置页显示用）。 */
    fun size(): Int = prefs.all.size

    private fun parse(text: String?): ByteArray? {
        if (text == null || text.length != 32) return null
        val out = ByteArray(16)
        for (i in 0 until 16) {
            out[i] = text.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: return null
        }
        return out
    }

    private fun hex(byte: Byte): String {
        val value = byte.toInt() and 0xFF
        return "0123456789abcdef"[value ushr 4].toString() + "0123456789abcdef"[value and 0x0F]
    }

    private companion object {
        const val FILE = "openhc_usbbt_linkkeys"
    }
}
