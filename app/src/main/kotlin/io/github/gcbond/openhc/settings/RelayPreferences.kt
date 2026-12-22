package io.github.gcbond.openhc.settings

import android.content.Context

/**
 * 中转方案的本地配置与运行模式。
 *
 * 运行模式 [mode]（默认车机）：
 * - [MODE_CAR]：车机模式——本机连 HiCar 并在本机显示/播放（原有功能）。
 * - [MODE_RELAY]：中转模式——本机连 HiCar，但**不再本地显示**，把画面/声音经 TCP 转发给「接收模式」的设备。
 * - [MODE_RECEIVER]：接收模式——本机不做 HiCar，连到中转设备，收取画面/声音并显示，回传触摸。
 *
 * [port]：中转服务监听端口（中转模式用；接收模式默认连中转的 port，音频走 port+1）。
 * [serverIp]：接收模式要连的中转设备 IP（同一网段或有线连接）。
 */
class RelayPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 运行模式：车机 / 中转 / 接收。 */
    var mode: Int
        get() = prefs.getInt(KEY_MODE, MODE_CAR)
        set(value) = prefs.edit().putInt(KEY_MODE, value).apply()

    /** 是否“中转模式”：本机不解码/不放音，音视频经 TCP 转发给接收端。 */
    val isRelay: Boolean get() = mode == MODE_RELAY

    /** 是否“接收模式”。 */
    val isReceiver: Boolean get() = mode == MODE_RECEIVER

    /** 中转服务监听端口。 */
    var port: Int
        get() = prefs.getInt(KEY_PORT, DEFAULT_PORT)
        set(value) = prefs.edit().putInt(KEY_PORT, value).apply()

    /** 接收模式连接的中转设备 IP。 */
    var serverIp: String
        get() = prefs.getString(KEY_IP, "") ?: ""
        set(value) = prefs.edit().putString(KEY_IP, value).apply()

    /** 中转模式选中的接收端设备 IP 及其分辨率/帧率/清晰度（勾选后存，连接时用于通知接收端并采用其参数）。 */
    var selectedIp: String
        get() = prefs.getString(KEY_SEL_IP, "") ?: ""
        set(value) = prefs.edit().putString(KEY_SEL_IP, value).apply()
    var recvWidth: Int
        get() = prefs.getInt(KEY_SEL_W, 0)
        set(value) = prefs.edit().putInt(KEY_SEL_W, value).apply()
    var recvHeight: Int
        get() = prefs.getInt(KEY_SEL_H, 0)
        set(value) = prefs.edit().putInt(KEY_SEL_H, value).apply()
    var recvFps: Int
        get() = prefs.getInt(KEY_SEL_FPS, 0)
        set(value) = prefs.edit().putInt(KEY_SEL_FPS, value).apply()
    var recvClarity: Int
        get() = prefs.getInt(KEY_SEL_CL, 0)
        set(value) = prefs.edit().putInt(KEY_SEL_CL, value).apply()
    var recvDpi: Int
        get() = prefs.getInt(KEY_SEL_DPI, 0)
        set(value) = prefs.edit().putInt(KEY_SEL_DPI, value).apply()
    var recvDensity: Float
        get() = prefs.getFloat(KEY_SEL_DEN, 0f)
        set(value) = prefs.edit().putFloat(KEY_SEL_DEN, value).apply()

    companion object {
        const val MODE_CAR = 0
        const val MODE_RELAY = 1
        const val MODE_RECEIVER = 2

        private const val FILE = "openhc-relay"
        private const val KEY_MODE = "mode"
        private const val KEY_PORT = "port"
        private const val KEY_IP = "server_ip"
        private const val KEY_SEL_IP = "sel_ip"
        private const val KEY_SEL_W = "sel_w"
        private const val KEY_SEL_H = "sel_h"
        private const val KEY_SEL_FPS = "sel_fps"
        private const val KEY_SEL_CL = "sel_cl"
        private const val KEY_SEL_DPI = "sel_dpi"
        private const val KEY_SEL_DEN = "sel_den"
        const val DEFAULT_PORT = 39100
    }
}