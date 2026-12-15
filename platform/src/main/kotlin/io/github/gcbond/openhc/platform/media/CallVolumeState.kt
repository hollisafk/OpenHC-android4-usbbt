package io.github.gcbond.openhc.platform.media

/**
 * 此刻要不要把车机的音量键转给「通话音量」（纯逻辑，可在电脑上测）。
 *
 * 为什么需要它：通话那一路按 `USAGE_VOICE_COMMUNICATION` 建音轨（[AudioUsage.CALL]，车机要靠它做回声消除的参考信号），
 * 系统把它算在 `STREAM_VOICE_CALL` 上。可是我们没有走真正的通话模式（不调 `AudioManager.setMode`），
 * 车机以为在放媒体，音量键只调 `STREAM_MUSIC`——rk3399 实测：按三次音量加，`STREAM_MUSIC` 1→3，
 * `STREAM_VOICE_CALL` 一直是 1，通话声音大小完全动不了。
 *
 * 所以在通话声音响着的时候，音量键由我们自己接住、改成调 `STREAM_VOICE_CALL`（见 [CallVolumeKeys]）。
 * 两个来源任一为真就算在通话：
 * - 手机报的通话状态（来电、通话中）—— 主要依据；
 * - 通话那一路的音轨正在响 —— 兜底，手机不报通话状态时也能拦住（例如微信语音这类 VoIP）。
 *
 * 不是线程安全的：调用方在同一个线程上串行调用（全局那一份由 [CallVolumeGate] 在锁里调）。
 */
class CallVolumeState {

    private val callPhases = HashSet<Any>()
    private val soundingTracks = HashSet<Any>()

    /** 手机报的通话状态是不是「来电」或「通话中」。 */
    fun setCallPhase(owner: Any, on: Boolean) {
        if (on) callPhases += owner else callPhases -= owner
    }

    /** 通话那一路的音轨是不是正在响。 */
    fun setCallTrack(owner: Any, on: Boolean) {
        if (on) soundingTracks += owner else soundingTracks -= owner
    }

    /** 连接收尾：把这个来源的两类标记都撤掉。 */
    fun clear(owner: Any) {
        callPhases -= owner
        soundingTracks -= owner
    }

    /** 现在要不要接住音量键。 */
    val active: Boolean get() = callPhases.isNotEmpty() || soundingTracks.isNotEmpty()
}

/**
 * 全进程唯一的那一份 [CallVolumeState]（有线和无线同时只有一个连接）。任意线程可读写。
 *
 * [owner] 用连接自己的对象（`AudioOutput`），连接收尾时 [clear] 一次，免得标记漏掉。
 */
object CallVolumeGate {

    private val state = CallVolumeState()

    @Synchronized
    fun setCallPhase(owner: Any, on: Boolean) = state.setCallPhase(owner, on)

    @Synchronized
    fun setCallTrack(owner: Any, on: Boolean) = state.setCallTrack(owner, on)

    @Synchronized
    fun clear(owner: Any) = state.clear(owner)

    @Synchronized
    fun active(): Boolean = state.active
}
