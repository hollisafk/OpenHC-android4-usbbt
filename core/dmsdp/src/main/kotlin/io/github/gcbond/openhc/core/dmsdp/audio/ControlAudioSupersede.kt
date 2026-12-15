package io.github.gcbond.openhc.core.dmsdp.audio

/**
 * 控制连接上的声音要不要丢掉：手机的声音数据连接已经在送声音时，控制连接那一路送的是**同一份声音**。
 *
 * 为什么要丢：两条路各自按自己的分路规则建播放器，控制连接那一路不带包尾路号（按 SSRC 1000 当第 0 路，判成媒体），
 * 数据连接那一路带包尾路号（第 1 路，用途 2 判成通话），于是同一句话被两个播放器各放一遍，缓冲还差两三百毫秒，
 * 听起来是糊、闷、像被压住（实机踩到，微信语音期间 23:55:29 建媒体播放器、23:55:30 又建通话播放器）。
 *
 * 判据只看时间：数据连接这么久之内收到过声音，就认为数据连接这条主路在工作，控制连接那一路是重复的。
 * 老鸿蒙（3.0 / 4.x）的数据连接一直连不上，只有控制连接在送声音，这时永远不会命中，照旧从控制连接放。
 *
 * 反过来（数据连接连上了但只有一部分声音走它）目前没有实机证据，先按「数据连接一旦在送，就是全部声音」处理。
 */
object ControlAudioSupersede {
    /** 数据连接上的声音这么久之内收到过，就算主路还在工作。 */
    const val DATA_ACTIVE_MILLIS = 1_500L

    /**
     * 这一包该不该丢。
     *
     * @param control 这一包是不是从控制连接来的
     * @param nowMillis 收到这一包的时刻（单调时钟毫秒）
     * @param lastDataAudioAt 最近一次收到数据连接上声音的时刻，从没收到过传 [NEVER]
     */
    fun drop(control: Boolean, nowMillis: Long, lastDataAudioAt: Long): Boolean {
        if (!control) return false
        if (lastDataAudioAt == NEVER) return false
        val since = nowMillis - lastDataAudioAt
        return since in 0..DATA_ACTIVE_MILLIS
    }

    /** 从没收到过数据连接上的声音。 */
    const val NEVER = Long.MIN_VALUE
}
