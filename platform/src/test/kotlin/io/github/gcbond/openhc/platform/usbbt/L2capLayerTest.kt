package io.github.gcbond.openhc.platform.usbbt

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * L2CAP 的信令握手：不接真机，用假的「ACL 写」把对端的回执喂进去，验证我方发出的字节符合规范。
 *
 * 覆盖两条路：我方发起（车机主动回连手机）、对端发起（手机扫码连车机）。
 */
class L2capLayerTest {

    private class Recorder : L2capLayer.Writer {
        val written = ArrayList<ByteArray>()

        override fun writeAcl(handle: Int, packetBoundary: Int, payload: ByteArray): Boolean {
            written.add(payload.copyOf())
            return true
        }

        /** 取出一条写出的信令：code 与参数。 */
        fun signal(index: Int): Pair<Int, ByteArray>? {
            val packet = written.getOrNull(index) ?: return null
            if (packet.size < 8) return null
            if (Hci.u16(packet, 2) != 1) return null
            val code = packet[4].toInt() and 0xFF
            val length = Hci.u16(packet, 6)
            return code to packet.copyOfRange(8, 8 + length)
        }

        fun size() = written.size
    }

    private class Sink : L2capLayer.Events {
        val opened = ArrayList<Triple<Int, Int, Int>>()
        val requested = ArrayList<Triple<Int, Int, Int>>()
        val data = ArrayList<Pair<Int, ByteArray>>()
        val closed = ArrayList<Int>()
        var accept = true

        override fun onChannelRequested(handle: Int, cid: Int, psm: Int): Boolean {
            requested.add(Triple(handle, cid, psm))
            return accept
        }

        override fun onChannelOpen(handle: Int, cid: Int, psm: Int) {
            opened.add(Triple(handle, cid, psm))
        }

        override fun onChannelData(handle: Int, cid: Int, data: ByteArray) {
            this.data.add(cid to data)
        }

        override fun onChannelClosed(handle: Int, cid: Int) {
            closed.add(cid)
        }

        override fun onLinkLost(handle: Int) = Unit
    }

    private fun build(
        events: Sink = Sink(),
        rec: Recorder = Recorder(),
    ): Triple<L2capLayer, Recorder, Sink> {
        val layer = L2capLayer(rec, events) { }
        return Triple(layer, rec, events)
    }

    /** 组一条对端发来的信令 PDU（L2CAP 头 + 信令）。 */
    private fun peerSignal(code: Int, id: Int, params: ByteArray, cid: Int = 1): ByteArray {
        val body = ByteArray(4 + params.size)
        body[0] = code.toByte()
        body[1] = id.toByte()
        body[2] = (params.size and 0xFF).toByte()
        body[3] = ((params.size ushr 8) and 0xFF).toByte()
        params.copyInto(body, 4)
        return l2capPdu(cid, body)
    }

    private fun l2capPdu(cid: Int, body: ByteArray): ByteArray {
        val pdu = ByteArray(4 + body.size)
        pdu[0] = (body.size and 0xFF).toByte()
        pdu[1] = ((body.size ushr 8) and 0xFF).toByte()
        pdu[2] = (cid and 0xFF).toByte()
        pdu[3] = ((cid ushr 8) and 0xFF).toByte()
        body.copyInto(pdu, 4)
        return pdu
    }

    @Test
    fun `我方发起连接时先发 Connection Request`() {
        val (layer, rec, _) = build()
        val cid = layer.connect(7, L2capLayer.PSM_RFCOMM)
        assertNotNull(cid)
        assertEquals(0x0040, cid)

        val (code, params) = assertNotNull(rec.signal(0))
        assertEquals(0x02, code)
        assertEquals(L2capLayer.PSM_RFCOMM, Hci.u16(params, 0))
        assertEquals(cid, Hci.u16(params, 2))
    }

    @Test
    fun `我方发起的通道走完响应与配置后打开`() {
        val (layer, rec, sink) = build()
        val cid = requireNotNull(layer.connect(7, L2capLayer.PSM_RFCOMM))

        // 对端回连接成功：dcid 0x0050、scid 是我方的 0x0040
        val response = ByteArray(8)
        putU16(response, 0, 0x0050)
        putU16(response, 2, cid)
        putU16(response, 4, 0)
        putU16(response, 6, 0)
        layer.onAcl(7, 2, peerSignal(0x03, 1, response))

        val (configCode, configParams) = assertNotNull(rec.signal(1))
        assertEquals(0x04, configCode)
        assertEquals(0x0050, Hci.u16(configParams, 0))

        // 对端也发配置请求（它要连的是我方 cid），我方回成功
        val peerConfig = ByteArray(8)
        putU16(peerConfig, 0, cid)
        putU16(peerConfig, 2, 0)
        peerConfig[4] = 1
        peerConfig[5] = 2
        putU16(peerConfig, 6, 1024)
        layer.onAcl(7, 2, peerSignal(0x04, 2, peerConfig))
        assertEquals(0x05, rec.signal(2)?.first)

        // 对端回我方的配置请求 → 通道打开
        val configResponse = ByteArray(6)
        putU16(configResponse, 0, cid)
        putU16(configResponse, 2, 0)
        putU16(configResponse, 4, 0)
        layer.onAcl(7, 2, peerSignal(0x05, 3, configResponse))

        assertEquals(1, sink.opened.size)
        assertEquals(cid, sink.opened[0].second)
        assertEquals(L2capLayer.PSM_RFCOMM, sink.opened[0].third)
    }

    @Test
    fun `对端发起时直接回成功并给出正确的 CID`() {
        val (layer, rec, sink) = build()
        val request = ByteArray(4)
        putU16(request, 0, L2capLayer.PSM_RFCOMM)
        putU16(request, 2, 0x0060)
        layer.onAcl(7, 2, peerSignal(0x02, 9, request))

        assertEquals(1, sink.requested.size)
        val local = sink.requested[0].second

        // 回执：offset0 = 我们自己新分配的 CID，offset2 = 对方的 CID，结果直接是成功。
        val (code, params) = assertNotNull(rec.signal(0))
        assertEquals(0x03, code)
        assertEquals(local, Hci.u16(params, 0))
        assertEquals(0x0060, Hci.u16(params, 2))
        assertEquals(0, Hci.u16(params, 4), "不能回「等待中」，否则双方死等")

        // 配置交换完成后通道打开，不需要再补一条成功回执
        val config = ByteArray(8)
        putU16(config, 0, local)
        putU16(config, 2, 0)
        config[4] = 1
        config[5] = 2
        putU16(config, 6, 1024)
        layer.onAcl(7, 2, peerSignal(0x04, 10, config))

        val response = ByteArray(6)
        putU16(response, 0, local)
        putU16(response, 2, 0)
        putU16(response, 4, 0)
        layer.onAcl(7, 2, peerSignal(0x05, 11, response))

        assertEquals(1, sink.opened.size)
        assertEquals(1, rec.signals(0x03).size, "只应有一条连接回执")
    }

    @Test
    fun `不支持的 PSM 直接拒绝`() {
        val (layer, rec, sink) = build()
        val request = ByteArray(4)
        putU16(request, 0, 0x0005)
        putU16(request, 2, 0x0060)
        layer.onAcl(7, 2, peerSignal(0x02, 3, request))

        assertTrue(sink.requested.isEmpty())
        val (code, params) = assertNotNull(rec.signal(0))
        assertEquals(0x03, code)
        assertEquals(2, Hci.u16(params, 4), "结果码 2 = PSM 不支持")
    }

    @Test
    fun `发数据时带上 L2CAP 头与对端 CID`() {
        val (layer, rec, _) = build()
        val cid = requireNotNull(layer.connect(7, L2capLayer.PSM_RFCOMM))
        openOutgoing(layer, cid, remoteCid = 0x0050)

        rec.written.clear()
        assertTrue(layer.send(7, cid, byteArrayOf(1, 2, 3)))
        val packet = rec.written.single()
        assertEquals(3, Hci.u16(packet, 0))
        assertEquals(0x0050, Hci.u16(packet, 2))
        assertContentEquals(byteArrayOf(1, 2, 3), packet.copyOfRange(4, 7))
    }

    @Test
    fun `收到数据时按 CID 交给上层`() {
        val (layer, _, sink) = build()
        val cid = requireNotNull(layer.connect(7, L2capLayer.PSM_RFCOMM))
        openOutgoing(layer, cid, remoteCid = 0x0050)

        layer.onAcl(7, 2, l2capPdu(cid, byteArrayOf(9, 8, 7)))
        assertEquals(1, sink.data.size)
        assertEquals(cid, sink.data[0].first)
        assertContentEquals(byteArrayOf(9, 8, 7), sink.data[0].second)
    }

    @Test
    fun `大包按 ACL MTU 分片`() {
        val (layer, rec, _) = build()
        layer.aclMtu = 64
        val cid = requireNotNull(layer.connect(7, L2capLayer.PSM_RFCOMM))
        openOutgoing(layer, cid, remoteCid = 0x0050)

        rec.written.clear()
        val payload = ByteArray(200) { it.toByte() }
        assertTrue(layer.send(7, cid, payload))
        // 4 字节 L2CAP 头 + 200 = 204，按 64 切片 = 4 片
        assertEquals(4, rec.written.size)
        for (piece in rec.written) assertTrue(piece.size <= 64)
    }

    private fun openOutgoing(layer: L2capLayer, cid: Int, remoteCid: Int) {
        val response = ByteArray(8)
        putU16(response, 0, remoteCid)
        putU16(response, 2, cid)
        putU16(response, 4, 0)
        putU16(response, 6, 0)
        layer.onAcl(7, 2, peerSignal(0x03, 21, response))

        val peerConfig = ByteArray(4)
        putU16(peerConfig, 0, cid)
        putU16(peerConfig, 2, 0)
        layer.onAcl(7, 2, peerSignal(0x04, 22, peerConfig))

        val configResponse = ByteArray(6)
        putU16(configResponse, 0, cid)
        putU16(configResponse, 2, 0)
        putU16(configResponse, 4, 0)
        layer.onAcl(7, 2, peerSignal(0x05, 23, configResponse))
    }

    private fun Recorder.signals(code: Int): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        for (index in written.indices) {
            val signal = signal(index) ?: continue
            if (signal.first == code) result.add(signal.second)
        }
        return result
    }

    private fun putU16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }
}
