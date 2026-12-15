package io.github.gcbond.openhc.platform.media

/**
 * 车机音量键在通话时该调哪个流（纯逻辑，可在电脑上测）。
 *
 * 背景见 [CallVolumeState]：通话那一路的音轨在 `STREAM_VOICE_CALL` 上，而车机在非通话模式下音量键只调
 * `STREAM_MUSIC`，所以通话中按音量键完全没反应（rk3399 实测：按三次音量加，`STREAM_MUSIC` 1→3，
 * `STREAM_VOICE_CALL` 一直是 1）。
 *
 * 这里的规则：通话声音在响时，把音量键接住、改成调 `STREAM_VOICE_CALL`；其余情况一律放行给系统（照旧调媒体音量）。
 * 接住时顺带让系统弹出音量条（`FLAG_SHOW_UI`），车机上有个反馈。
 */
object CallVolumeKeys {

    /** 音量加、音量减。其余键不管。 */
    const val KEYCODE_VOLUME_UP = 24
    const val KEYCODE_VOLUME_DOWN = 25

    /** 安卓 `AudioManager.ADJUST_RAISE` / `ADJUST_LOWER`。 */
    const val ADJUST_RAISE = 1
    const val ADJUST_LOWER = -1

    /** 是不是音量键（按下、抬起都算）。 */
    fun isVolumeKey(keyCode: Int): Boolean = keyCode == KEYCODE_VOLUME_UP || keyCode == KEYCODE_VOLUME_DOWN

    /**
     * 这个音量键该不该接住、接住时往哪调。
     *
     * @param inCall 现在有没有通话声音（[CallVolumeState.active]）。
     * @return 要调的档位（[ADJUST_RAISE] / [ADJUST_LOWER]）；null 表示不接住，交还系统。
     */
    fun adjust(inCall: Boolean, keyCode: Int): Int? {
        if (!inCall) return null
        return when (keyCode) {
            KEYCODE_VOLUME_UP -> ADJUST_RAISE
            KEYCODE_VOLUME_DOWN -> ADJUST_LOWER
            else -> null
        }
    }
}
