package io.github.gcbond.openhc.settings

/**
 * 「自动连接手机」的四种模式（设置页四张卡片）。默认 [CLIENT]：车机主动去拨上次连成功的那台手机（快速回连），
 * 实测最稳——不依赖车机能不能发 BLE 广播、也不依赖手机那边认不认广播。
 *
 * 纯逻辑，JVM 单元测试覆盖；接线见 WirelessPreferences、WirelessController。
 */
enum class AutoConnectMode {
    /** 自动：车机支持 BLE 广播就发广播等手机自己回连（[BEACON]），不支持就走车机客户端模式（[CLIENT]）。 */
    AUTO,

    /** 车机客户端模式：应用启动 / 回到前台时，车机主动去拨上次连成功的那台手机。 */
    CLIENT,

    /** BLE 广播：车机发 BLE 广播、开蓝牙监听，等已配对的手机自己连上来。 */
    BEACON,

    /** 关闭：不做任何自动连接，只能手动扫码或点「快速回连」。 */
    OFF,
    ;

    /** 会自动连（不是 [OFF]）。 */
    val enabled: Boolean get() = this != OFF

    companion object {
        /** 存储里的默认值：车机客户端模式。 */
        val DEFAULT = CLIENT

        /**
         * 真正要走的模式：[AUTO] 按车机能不能发 BLE 广播分流，其余原样。
         * [bleSupported] 由调用方按车机实际能力（[io.github.gcbond.openhc.platform.bluetooth.BleBeacon.support]）传入。
         */
        fun resolve(mode: AutoConnectMode, bleSupported: Boolean): AutoConnectMode = when {
            mode != AUTO -> mode
            bleSupported -> BEACON
            else -> CLIENT
        }

        /** 按名字取，认不出（旧版本写的、被改坏）时按默认。 */
        fun fromName(name: String?): AutoConnectMode =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}
