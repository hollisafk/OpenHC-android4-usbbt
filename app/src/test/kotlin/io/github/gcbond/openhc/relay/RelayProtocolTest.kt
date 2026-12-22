package io.github.gcbond.openhc.relay

import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 中转音频帧的渠道（route）编号，以及音频 CONFIG / 数据帧的字节布局：
 * 中转端（[RelayServer]）编码、接收端（[RelayClient]）按同一偏移解码，两边必须严丝合缝。
 */
class RelayProtocolTest {

    @Test
    fun routeCodeRoundTripsForEveryRoute() {
        for (route in AudioRoute.entries) {
            assertEquals(route, RelayProtocol.routeFromCode(RelayProtocol.routeCode(route)), "渠道 $route 往返应一致")
        }
    }

    @Test
    fun unknownRouteCodeFallsBackToMedia() {
        assertEquals(AudioRoute.MEDIA, RelayProtocol.routeFromCode(99), "不认识的渠道号按媒体")
    }

    /** 各渠道编号固定且互不相同：改了这里就等于改了线上格式，两端要一起改。 */
    @Test
    fun routeCodesAreStable() {
        assertEquals(0, RelayProtocol.routeCode(AudioRoute.MEDIA))
        assertEquals(1, RelayProtocol.routeCode(AudioRoute.NAVIGATION))
        assertEquals(2, RelayProtocol.routeCode(AudioRoute.VOICE))
        assertEquals(3, RelayProtocol.routeCode(AudioRoute.CALL))
        assertEquals(4, RelayProtocol.routeCode(AudioRoute.RINGTONE))
    }

    /** 中转端 audioConfig 的字节，按接收端解析偏移读回来必须一致。 */
    @Test
    fun audioConfigLayoutMatchesReceiverParsing() {
        val route = RelayProtocol.ROUTE_NAVIGATION
        val p = RelayProtocol.audioConfig(route, codec = 1, sampleRate = 48000, channels = 2, bits = 16)
        assertEquals(RelayProtocol.AUDIO_CONFIG_BYTES, p.size)
        // 偏移与 RelayClient 的解析保持一致：[0]route [1]codec [2..5]sr [6]ch [7]bits
        assertEquals(route, p[0].toInt() and 0xFF)
        assertEquals(1, p[1].toInt())
        assertEquals(48000, readInt(p, 2))
        assertEquals(2, p[6].toInt())
        assertEquals(16, p[7].toInt())
    }

    /** 中转端 audioPayload 的字节，按接收端解析偏移读回来必须一致（含时间戳与载荷）。 */
    @Test
    fun audioPayloadLayoutMatchesReceiverParsing() {
        val data = byteArrayOf(1, 2, 3, 4, 5)
        val route = RelayProtocol.ROUTE_CALL
        val ts = 0x1122334455667788L
        val p = RelayProtocol.audioPayload(route, data, tsUs = ts)
        assertEquals(RelayProtocol.AUDIO_HEAD_BYTES + data.size, p.size)
        // 偏移与 RelayClient 的解析保持一致：[0]route [1..8]tsUs [9..]载荷
        assertEquals(route, p[0].toInt() and 0xFF)
        assertEquals(ts, readLong(p, 1))
        assertTrue(data.contentEquals(p.copyOfRange(RelayProtocol.AUDIO_HEAD_BYTES, p.size)))
    }

    /** 走一遍真实帧封装：server 用 writeFrame 写、client 用 readFrame 读，type 与载荷一致。 */
    @Test
    fun audioFrameRoundTripsThroughWriteReadFrame() {
        val data = ByteArray(300) { (it and 0xFF).toByte() }
        val ts = 123456789L
        val payload = RelayProtocol.audioPayload(RelayProtocol.ROUTE_MEDIA, data, ts)
        val bytes = ByteArrayOutputStream()
        RelayProtocol.writeFrame(bytes, RelayProtocol.TYPE_AUDIO, payload)
        val frame = RelayProtocol.readFrame(DataInputStream(ByteArrayInputStream(bytes.toByteArray())))
        requireNotNull(frame)
        assertEquals(RelayProtocol.TYPE_AUDIO, frame.type)
        assertEquals(RelayProtocol.ROUTE_MEDIA, frame.payload[0].toInt() and 0xFF)
        assertEquals(ts, readLong(frame.payload, 1))
        assertTrue(data.contentEquals(frame.payload.copyOfRange(RelayProtocol.AUDIO_HEAD_BYTES, frame.payload.size)))
    }

    private fun readInt(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun readLong(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
        return v
    }
}