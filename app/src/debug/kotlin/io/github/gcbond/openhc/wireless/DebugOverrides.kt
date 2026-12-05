package io.github.gcbond.openhc.wireless

/**
 * 仅调试构建：无线连接的试验开关，用 adb 设系统属性，下次连接时生效。正式包里是同名的空实现，开关恒为关。
 */
internal object DebugOverrides {
    /**
     * `adb shell setprop debug.openhc.rfcomm_sdp 1`：车机主动回连时，认证子通道不按手机给的通道号直连，
     * 改按 SDP 查（验证拿不到直连接口的车机上那条退路）。设回 0 或清空恢复。
     */
    val forceRfcommSdp: Boolean get() = property("debug.openhc.rfcomm_sdp") == "1"

    /**
     * `adb shell setprop debug.openhc.rfcomm_secure 1`：车机主动回连时走加密链路（要求认证 + 链路加密）。
     *
     * 用来分辨两种「连得上但手机一个字节不回」的情况：手机要求加密链路，还是我们连错了通道。
     */
    val forceSecureDial: Boolean get() = property("debug.openhc.rfcomm_secure") == "1"

    /**
     * `adb shell setprop debug.openhc.rfcomm_channel 8`：跳过 SDP，直接按这个 RFCOMM 通道号拨手机。
     *
     * 实测（2026-12-01，安卓 9 / MTK）按 FE35 的 UUID 查 SDP 会在协议栈里当场失败
     * （`find_rfc_slot_by_id unable to find RFCOMM slot id`），怀疑 FE35 的 SDP 记录里除了 RFCOMM
     * 还登记了 ATT，系统解析时挑错了协议描述符。这个开关用来把手机真正的控制通道号一个个试出来。
     */
    val forceDialChannel: Int?
        get() = property("debug.openhc.rfcomm_channel").toIntOrNull()?.takeIf { it in 1..30 }

    private fun property(key: String): String = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, key) as? String ?: ""
    } catch (e: Exception) {
        // ReflectiveOperationException 是 API 19 才有，安卓 4.1 上 catch 它本身会 NoClassDefFoundError，所以抓宽一点。
        ""
    }
}
