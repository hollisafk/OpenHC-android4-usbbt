package io.github.gcbond.openhc.relay

import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.hisight.HiSightInput
import java.io.DataInputStream
import java.io.OutputStream

/**
 * 中转协议：中转手机（server）↔ 车机瘦客户端（client）之间的单条 TCP 帧格式。
 *
 * 帧 = `[1 字节 type][4 字节大端 length][length 字节 payload]`。
 *
 * 设计目标：中转手机只做「解密但不解码」，把明文 H.264 / 音频载荷转发给车机，车机解码显示；反方向把车机的
 * 触摸/按键原样回传，由中转手机注入 HiCar。协议只走同一条 TCP，简单、低延迟。
 */
object RelayProtocol {
    const val TYPE_VIDEO = 0x01          // payload = [8B ptsUs][H.264 Annex-B 帧]
    const val TYPE_AUDIO_CONFIG = 0x02   // payload = [1B route][1B codec(0=PCM,1=AAC)][4B sampleRate][1B channels][1B bits]
    const val TYPE_AUDIO = 0x03          // payload = [1B route][8B tsUs][音频载荷]（编码随该 route 最近一次 CONFIG）
    const val TYPE_INPUT = 0x11          // 车机→中转手机：payload = 序列化的 HiSightInput
    const val TYPE_CTRL = 0x20           // 控制指令（1 字节）；方向由收发端决定
    const val CTRL_STOP = 1              // 车机→中转手机：让中转端停止它的 HiCar 连接
    const val CMD_REMOTE_STOP = 1        // 中转手机→车机：中转端已停止，接收端退出投屏回接收首页
    const val CMD_REMOTE_HOME = 2        // 中转手机→车机：点了「车机」图标，接收端回设备桌面

    class Frame(val type: Int, val payload: ByteArray)

    /** 写一帧（大端长）。对同一个 out 的写入串行化。 */
    fun writeFrame(out: OutputStream, type: Int, payload: ByteArray) {
        val n = payload.size
        val header = byteArrayOf(
            type.toByte(),
            (n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte(),
        )
        synchronized(out) {
            out.write(header)
            out.write(payload)
            out.flush()
        }
    }

    /** 读一帧；流关闭返回 null。长度做了合法性上限保护。 */
    fun readFrame(input: DataInputStream): Frame? {
        val t = input.read()
        if (t < 0) return null
        val len = input.readInt()
        if (len < 0 || len > MAX_FRAME) throw java.io.IOException("帧长度非法：$len")
        val buf = ByteArray(len)
        input.readFully(buf)
        return Frame(t, buf)
    }

    const val MAX_FRAME = 32 * 1024 * 1024

    // ---------------- 视频/音频 payload 组装 ----------------

    fun videoPayload(frame: ByteArray, ptsUs: Long): ByteArray {
        val out = ByteArray(8 + frame.size)
        putLong(out, 0, ptsUs)
        System.arraycopy(frame, 0, out, 8, frame.size)
        return out
    }

    fun audioConfig(route: Int, codec: Int, sampleRate: Int, channels: Int, bits: Int): ByteArray {
        val out = ByteArray(AUDIO_CONFIG_BYTES)
        out[0] = route.toByte()
        out[1] = codec.toByte()
        putInt(out, 2, sampleRate)
        out[6] = channels.toByte()
        out[7] = bits.toByte()
        return out
    }

    fun audioPayload(route: Int, sample: ByteArray, tsUs: Long): ByteArray {
        val out = ByteArray(AUDIO_HEAD_BYTES + sample.size)
        out[0] = route.toByte()
        putLong(out, 1, tsUs)
        System.arraycopy(sample, 0, out, AUDIO_HEAD_BYTES, sample.size)
        return out
    }

    // ---------------- 声音渠道（按 HiCar 用途分路） ----------------
    // 中转端把每一路声音该放的通道（AudioRoute，见 SpeakerSession 的 AudioRouter）一并转过来，
    // 接收端按渠道各建一个播放器、用对应音轨用途（媒体/导航/通话/提示/铃声），从而按用途分开音量档和输出路径。

    const val ROUTE_MEDIA = 0
    const val ROUTE_NAVIGATION = 1
    const val ROUTE_VOICE = 2
    const val ROUTE_CALL = 3
    const val ROUTE_RINGTONE = 4

    /** 音频 CONFIG 帧载荷长度：[route][codec][sampleRate 4][channels][bits]。 */
    const val AUDIO_CONFIG_BYTES = 8

    /** 音频数据帧头部长度：[route][tsUs 8]，其后是载荷。 */
    const val AUDIO_HEAD_BYTES = 9

    /** [AudioRoute] 稳定的线上编号（与枚举声明顺序无关，两端同版本即可）。 */
    fun routeCode(route: AudioRoute): Int = when (route) {
        AudioRoute.MEDIA -> ROUTE_MEDIA
        AudioRoute.NAVIGATION -> ROUTE_NAVIGATION
        AudioRoute.VOICE -> ROUTE_VOICE
        AudioRoute.CALL -> ROUTE_CALL
        AudioRoute.RINGTONE -> ROUTE_RINGTONE
    }

    /** 线上编号还原成 [AudioRoute]；不认识的一律按媒体。 */
    fun routeFromCode(code: Int): AudioRoute = when (code) {
        ROUTE_NAVIGATION -> AudioRoute.NAVIGATION
        ROUTE_VOICE -> AudioRoute.VOICE
        ROUTE_CALL -> AudioRoute.CALL
        ROUTE_RINGTONE -> AudioRoute.RINGTONE
        else -> AudioRoute.MEDIA
    }

    // ---------------- 输入事件序列化（车机 → 中转手机） ----------------
    // kind: 0 触摸 / 1 按键 / 2 文本

    fun encodeInput(input: HiSightInput): ByteArray = when (input) {
        is HiSightInput.Touch -> {
            val n = input.points.size
            val out = ByteArray(2 + 1 + 2 + 2 + n * 9)
            var p = 0
            out[p++] = 0
            out[p++] = when (input.action) {
                HiSightInput.Touch.Action.DOWN -> 0
                HiSightInput.Touch.Action.UP -> 1
                HiSightInput.Touch.Action.MOVE -> 2
            }
            out[p++] = n.toByte()
            putShort(out, p, input.width); p += 2
            putShort(out, p, input.height); p += 2
            for (pt in input.points) {
                out[p++] = pt.id.toByte()
                putInt(out, p, pt.x); p += 4
                putInt(out, p, pt.y); p += 4
            }
            out
        }
        is HiSightInput.Key -> {
            val out = ByteArray(1 + 1 + 2 + 8)
            out[0] = 1
            out[1] = if (input.action == HiSightInput.Key.Action.DOWN) 0 else 1
            putShort(out, 2, input.keyCode)
            putLong(out, 4, input.metaState)
            out
        }
        is HiSightInput.Text -> {
            val u = input.text.toByteArray(Charsets.UTF_8)
            val out = ByteArray(1 + 4 + u.size)
            out[0] = 2
            putInt(out, 1, u.size)
            System.arraycopy(u, 0, out, 5, u.size)
            out
        }
    }

    fun decodeInput(p: ByteArray): HiSightInput? {
        if (p.isEmpty()) return null
        return when (p[0].toInt()) {
            0 -> {
                val action = when (p[1].toInt()) {
                    0 -> HiSightInput.Touch.Action.DOWN
                    1 -> HiSightInput.Touch.Action.UP
                    else -> HiSightInput.Touch.Action.MOVE
                }
                val n = p[2].toInt()
                val width = getShort(p, 3)
                val height = getShort(p, 5)
                val pts = ArrayList<HiSightInput.Point>(n)
                var q = 7
                repeat(n) {
                    val id = p[q].toInt(); q += 1
                    val x = getInt(p, q); q += 4
                    val y = getInt(p, q); q += 4
                    pts.add(HiSightInput.Point(id, x, y))
                }
                HiSightInput.Touch(action, pts, width, height)
            }
            1 -> {
                val action = if (p[1].toInt() == 0) HiSightInput.Key.Action.DOWN else HiSightInput.Key.Action.UP
                HiSightInput.Key(action, getShort(p, 2), getLong(p, 4))
            }
            2 -> {
                val len = getInt(p, 1)
                HiSightInput.Text(String(p, 5, len, Charsets.UTF_8))
            }
            else -> null
        }
    }

    // ---------------- 字节小工具（大端） ----------------
    private fun putShort(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 8).toByte(); b[o + 1] = v.toByte()
    }
    private fun putInt(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte(); b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
    }
    private fun putLong(b: ByteArray, o: Int, v: Long) {
        b[o] = (v ushr 56).toByte(); b[o + 1] = (v ushr 48).toByte(); b[o + 2] = (v ushr 40).toByte(); b[o + 3] = (v ushr 32).toByte()
        b[o + 4] = (v ushr 24).toByte(); b[o + 5] = (v ushr 16).toByte(); b[o + 6] = (v ushr 8).toByte(); b[o + 7] = v.toByte()
    }
    private fun getShort(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
    private fun getInt(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
    private fun getLong(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
        return v
    }
}