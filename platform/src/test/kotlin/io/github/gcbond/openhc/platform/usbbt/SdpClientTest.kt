package io.github.gcbond.openhc.platform.usbbt

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SDP 客户端的编解码测试。
 *
 * 主动回连时全靠这一层拿到手机的 RFCOMM 通道号；错了的表现是「SDP 查不到服务、连不上」，
 * 而蓝牙那边一切正常，很难从日志看出来，所以这里把字节摊开逐项对。
 */
class SdpClientTest {

    @Test
    fun `查询请求是 ServiceSearchAttributeRequest 且要协议描述表和服务类列表`() {
        val uuid = Sdp.Uuid.of16(0xFE35)
        val request = SdpClient.request(uuid, transaction = 0x1234)
        assertEquals(SdpClient.PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST, request[0].toInt() and 0xFF)
        // 事务号大端
        assertEquals(0x12, request[1].toInt() and 0xFF)
        assertEquals(0x34, request[2].toInt() and 0xFF)
        // 长度也是大端
        val length = ((request[3].toInt() and 0xFF) shl 8) or (request[4].toInt() and 0xFF)
        assertEquals(request.size - 5, length, "PDU 头里的长度是大端")
        val params = request.copyOfRange(5, request.size)
        // SEQUENCE { UUID16 FE35 }：0x35 = SEQUENCE、长度 3；16 位 UUID 用定长形式 0x19
        assertEquals(0x35, params[0].toInt() and 0xFF)
        assertEquals(3, params[1].toInt() and 0xFF, "序列里只有一个 16 位 UUID")
        assertEquals(0x19, params[2].toInt() and 0xFF, "UUID 用定长编码，不带长度字节")
        assertEquals(0xFE, params[3].toInt() and 0xFF)
        assertEquals(0x35, params[4].toInt() and 0xFF)
        // MaximumAttributeByteCount 是参数里的大端写法
        assertEquals(0xFF, params[5].toInt() and 0xFF)
        assertEquals(0xFF, params[6].toInt() and 0xFF)
        // 属性 ID 列表：SEQUENCE { UINT16 0x0001, UINT16 0x0004 }
        // 两个都要：只有 0x0004 的话分不出哪条记录才是 FE35（实车踩过这个坑）。
        assertEquals(0x35, params[7].toInt() and 0xFF)
        assertEquals(6, params[8].toInt() and 0xFF, "属性 ID 列表里有两个 2 字节的 UINT16，各占 3 字节")
        assertEquals(0x09, params[9].toInt() and 0xFF)
        assertEquals(SdpClient.ATTR_SERVICE_CLASS_ID_LIST, ((params[10].toInt() and 0xFF) shl 8) or (params[11].toInt() and 0xFF))
        assertEquals(0x09, params[12].toInt() and 0xFF)
        assertEquals(SdpClient.ATTR_PROTOCOL_DESCRIPTOR_LIST, ((params[13].toInt() and 0xFF) shl 8) or (params[14].toInt() and 0xFF))
        assertTrue(params.last() == 0.toByte(), "末尾的 ContinuationState 要是 0")
    }

    @Test
    fun `按服务 UUID 能挑出对应的那条记录`() {
        val records = SdpClient.parseResponse(response(channel = 9, realWorldRecord = true)).records
        assertEquals(1, records.size)
        assertTrue(SdpClient.containsService(records[0], Sdp.Uuid.of16(0xFE35)), "这条记录登的就是 FE35")
        assertEquals(9, records[0].channel)
        assertTrue(!SdpClient.containsService(records[0], Sdp.Uuid.of16(0x1101)), "SPP 不是我们找的")
    }

    @Test
    fun `从响应里取出 RFCOMM 通道号`() {
        assertEquals(5, SdpClient.parseResponse(response(channel = 5)).records.firstOrNull()?.channel)
    }

    @Test
    fun `手机那种带一堆别的属性的记录也能挑出通道号`() {
        // 真实的手机记录里有 0x0000 / 0x0001(128 位 UUID) / 0x0005 / 0x0100，按属性 ID 升序排
        assertEquals(9, SdpClient.parseResponse(response(channel = 9, realWorldRecord = true)).records.firstOrNull()?.channel)
    }

    @Test
    fun `错误响应、空记录、截断的包都解析不出记录`() {
        val error = byteArrayOf(0x01, 0x01, 0x00, 0x02, 0x00, 0x00, 0x02)
        assertTrue(SdpClient.parseResponse(error).records.isEmpty(), "错误响应没有记录")
        assertTrue(SdpClient.parseResponse(byteArrayOf(0x07, 0x01)).records.isEmpty(), "截断的包没有记录")
        // 服务没登记通道号：记录在，但通道号是 0，不在合法范围（1～30）内，
        // 调用方要按「没查到」处理（见 UsbBtHost 里 `it.channel in 1..30` 那个判断）。
        val noChannel = SdpClient.parseResponse(response(channel = null)).records.firstOrNull()
        assertTrue(noChannel != null && noChannel.channel !in 1..30, "没有登记通道号时不该给出合法通道")
    }

    @Test
    fun `查完的应答没有续查状态`() {
        // response() 末尾已经带了一个全零的 ContinuationState —— 那就是「后面没有了」。
        assertNull(SdpClient.parseResponse(response(channel = 5)).continuation)
    }

    @Test
    fun `应答装不下时给出续查状态`() {
        // 手机登记的服务多，第一包装不下时会切包：尾部带一个非全零的 ContinuationState。
        // 不认它就会把后面那几包整段丢掉 —— 手机�� nearby 服务排在中间的话，
        // 恰恰就是它被丢掉，表现为「SDP 里查不到服务 FE35」。
        val parsed = SdpClient.parseResponse(response(channel = 5, continuation = byteArrayOf(0x0A, 0x0B)))
        assertEquals(2, parsed.continuation?.size)
        assertEquals(0x0A, parsed.continuation!![0].toInt() and 0xFF)
        assertEquals(0x0B, parsed.continuation!![1].toInt() and 0xFF)
        // 这一包里已经有的记录还是要解析出来
        assertEquals(5, parsed.records.firstOrNull()?.channel)
    }

    @Test
    fun `续查请求沿用原事务号、参数只带续查状态`() {
        val request = SdpClient.continueRequest(byteArrayOf(0x0A, 0x0B), transaction = 0x1234)
        assertEquals(SdpClient.PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST, request[0].toInt() and 0xFF)
        // 事务号大端，且必须和原来那条一样
        assertEquals(0x12, request[1].toInt() and 0xFF)
        assertEquals(0x34, request[2].toInt() and 0xFF)
        // 参数里只有续查状态，没有服务搜索模式、没有属性列表
        assertEquals(2, request.size - 5)
        assertEquals(0x0A, request[5].toInt() and 0xFF)
        assertEquals(0x0B, request[6].toInt() and 0xFF)
    }

    /**
     * 组一条 `ServiceSearchAttributeResponse`。
     *
     * 结构按 AOSP 服务端（`sdp_server.cc` 的 `process_service_search_attr_req`）的形状：
     * ```
     * AttributeListsByteCount(2)
     * SEQUENCE {              ← 外层，手机解析时第一字节必须是它
     *   SEQUENCE { 属性项… } ← 每条记录一个 SEQUENCE
     * }
     * ContinuationState(1)
     * ```
     *
     * [realWorldRecord] 为 true 时按手机（安卓）登记的形状把 0x0000/0x0001/0x0005/0x0100 都带上，
     * 模拟「要的属性夹在别的属性中间」。
     */
    private fun response(channel: Int?, realWorldRecord: Boolean = false, continuation: ByteArray = byteArrayOf(0)): ByteArray {
        val pdl = Sdp.sequence(
            Sdp.sequence(Sdp.Uuid.of16(0x0100).element(), Sdp.uint16(0x0003)),
            Sdp.sequence(Sdp.Uuid.of16(0x0003).element(), Sdp.uint8(channel ?: 0)),
        )
        val record = if (realWorldRecord) {
            Sdp.sequence(
                Sdp.uint16(0x0000),
                Sdp.uint32(0x00010000),
                Sdp.uint16(0x0001),
                Sdp.sequence(Sdp.Uuid.of16(0xFE35).element()),
                Sdp.uint16(0x0004),
                pdl,
                Sdp.uint16(0x0005),
                Sdp.sequence(Sdp.Uuid.of16(0x1002).element()),
                Sdp.uint16(0x0100),
                Sdp.text("OpenHC"),
            )
        } else {
            Sdp.sequence(Sdp.uint16(0x0004), pdl)
        }
        // 外层 SEQUENCE 包住各条记录
        val attributes = Sdp.sequence(record)
        val params = be16(attributes.size) + attributes + continuation
        val head = byteArrayOf(
            SdpClient.PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE.toByte(),
            0x00,
            0x01,
            ((params.size ushr 8) and 0xFF).toByte(),
            (params.size and 0xFF).toByte(),
        )
        return head + params
    }

    private fun be16(value: Int): ByteArray =
        byteArrayOf(((value ushr 8) and 0xFF).toByte(), (value and 0xFF).toByte())
}
