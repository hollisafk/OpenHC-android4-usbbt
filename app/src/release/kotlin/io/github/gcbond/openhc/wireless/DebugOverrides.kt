package io.github.gcbond.openhc.wireless

/** 正式包：试验开关恒为关（调试构建里的同名对象才读系统属性）。 */
internal object DebugOverrides {
    const val forceRfcommSdp: Boolean = false
    const val forceSecureDial: Boolean = false

    /** 直接指定控制通道的 RFCOMM 通道号；null 表示按 SDP 查。 */
    val forceDialChannel: Int? get() = null
}
