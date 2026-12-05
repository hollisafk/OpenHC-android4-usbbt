package io.github.gcbond.openhc.platform.usbbt

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * SDP 服务端的行为测试。
 *
 * 重点是两个「看起来能用、其实连不上」的坑：
 * 1. 手机按 128 位基址 UUID 查、车机按 16 位登记时必须能匹配上；
 * 2. 回包里必须带上 `0x0004 ProtocolDescriptorList` 里的通道号——少这一个属性，
 *    手机只会看到「有服务」，然后连不上，而两边都不报错。
 */
class SdpServerTest {

    private val fe35 = Sdp.Uuid.of16(0xFE35)
    private val fe35Long = Sdp.Uuid.parse("0000FE35-0000-1000-8000-00805F9B34FB")!!

    private fun server(): Pair<SdpServer, Int> {
        val server = SdpServer()
        val handle = server.registerRfcomm("HiCar", fe35, channel = 3)
        return server to handle
    }

    @Test
    fun `按 16 位 UUID 查服务能拿到句柄`() {
        val (server, handle) = server()
        val response = assertNotNull(server.onPdu(serviceSearchRequest(1, uuid16(0xFE35))))
        assertEquals(SdpServer.PDU_SERVICE_SEARCH_RESPONSE, response[0].toInt() and 0xFF)
        assertEquals(1, be16(response, 5), "TotalServiceRecordCount")
        assertEquals(1, be16(response, 7), "CurrentServiceRecordCount")
        assertEquals(handle, be32(response, 9), "记录句柄")
    }

    @Test
    fun `手机按 128 位写法查也能命中`() {
        val (server, _) = server()
        val response = assertNotNull(server.onPdu(serviceSearchRequest(2, uuid128(fe35Long.bytes))))
        assertEquals(1, be16(response, 5), "128 位写法必须和 16 位登记匹配上")
    }

    @Test
    fun `查不存在的服务返回 0 条`() {
        val (server, _) = server()
        val response = assertNotNull(server.onPdu(serviceSearchRequest(3, uuid16(0xFE36))))
        assertEquals(0, be16(response, 5))
    }

    @Test
    fun `一步查服务加属性时带着 RFCOMM 通道号`() {
        val (server, _) = server()
        val response = assertNotNull(server.onPdu(searchAttributeRequest(4, uuid16(0xFE35))))
        assertEquals(SdpServer.PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE, response[0].toInt() and 0xFF)
        // ProtocolDescriptorList 里的这一段：UUID16 0x0003（RFCOMM）+ UINT8 通道号 3
        val expected = byteArrayOf(0x19, 0x00, 0x03, 0x08, 0x03)
        assertTrue(indexOf(response, expected) >= 0, "回包里没找到通道号，实际：${Hci.hex(response)}")
    }

    /**
     * 0x07 响应的 `AttributeLists` 外面**必须**有一层 SEQUENCE。
     *
     * 这是手机断链的直接原因。AOSP 客户端（sdp_discovery.cc 的
     * `process_service_search_attr_rsp`）这么解析：
     * ```
     * type = *p++;
     * if ((type >> 3) != DATA_ELE_SEQ_DESC_TYPE) → SDP_ILLEGAL_PARAMETER，断开
     * p = sdpu_get_len_from_type(p, …, type, &seq_len);
     * if ((p + seq_len) != p_end)              → SDP_INVALID_CONT_STATE，断开
     * ```
     * 两道关卡：第一个字节必须是 SEQUENCE，且它声明的长度要精确覆盖后面的全部字节。
     * 少了外层包装，手机看到的就是「属性列表不是 SEQUENCE」，当场断链 ——
     * 表现是手机扫码后一直转圈然后失败，而车机这边毫无报错。
     */
    @Test
    fun `一步查的响应外层是 SEQUENCE 且长度精确覆盖`() {
        val (server, _) = server()
        val response = assertNotNull(server.onPdu(searchAttributeRequest(11, uuid16(0xFE35))))
        assertEquals(SdpServer.PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE, response[0].toInt() and 0xFF)

        // 参数区：AttributeListsByteCount(2) + AttributeLists + ContinuationState(1)
        val count = be16(response, 5)
        val lists = response.copyOfRange(7, 7 + count)
        assertEquals(response.size - 8, count, "AttributeListsByteCount 应覆盖列表字节（不含续包字节）")

        // 外层第一个字节必须是 SEQUENCE（类型 6，低 3 位是长度索引）
        val header = lists[0].toInt() and 0xFF
        assertEquals(6, header shr 3, "AttributeLists 外面必须有 SEQUENCE 头，实际首字节 0x${header.toString(16)}")

        // 长度必须精确覆盖剩余字节
        val seqLen = when (header and 0x07) {
            5 -> lists[1].toInt() and 0xFF
            6 -> be16(lists, 1)
            else -> -1
        }
        val headerSize = if ((header and 0x07) == 6) 3 else 2
        assertEquals(lists.size - headerSize, seqLen, "外层 SEQUENCE 长度必须精确覆盖剩余字节")

        // 外层里面每条记录各是一个 SEQUENCE
        val outer = Sdp.Cursor(lists.copyOfRange(headerSize, lists.size))
        val record = assertNotNull(outer.readElement(), "外层 SEQUENCE 里应该有记录")
        assertEquals(6, record.type, "每条记录也要是 SEQUENCE")
    }

    /** 0x0000 是记录句柄，不是属性；塞进属性表会让客户端解析错位。 */
    @Test
    fun `属性表里不带记录句柄`() {
        val (server, _) = server()
        val response = assertNotNull(server.onPdu(searchAttributeRequest(12, uuid16(0xFE35))))
        // 属性 ID 序列里不该出现 0x0000（`09 00 00`）
        assertTrue(indexOf(response, byteArrayOf(0x09, 0x00, 0x00)) < 0, "属性表里不该有句柄属性")
    }

    @Test
    fun `只要不存在的属性时不带服务名`() {
        val (server, handle) = server()
        // 0x0000 是记录句柄，不是属性 —— 属性表里没有它，回的应该是空列表
        val response = assertNotNull(server.onPdu(attributeRequest(5, handle, listOf(0x0000))))
        assertEquals(SdpServer.PDU_SERVICE_ATTRIBUTE_RESPONSE, response[0].toInt() and 0xFF)
        assertTrue(indexOf(response, "HiCar".toByteArray()) < 0, "没请求 ServiceName 就不该回它")
    }

    @Test
    fun `要全部属性时带着服务名`() {
        val (server, handle) = server()
        // 区间 0x0000～0xFFFF：一条 UINT32，高 16 位起始、低 16 位结束
        val response = assertNotNull(server.onPdu(attributeRequest(6, handle, listOf(AttrRange(0x0000, 0xFFFF)))))
        assertTrue(indexOf(response, "HiCar".toByteArray()) >= 0, "全量请求要带服务名")
    }

    @Test
    fun `未知句柄回错误响应`() {
        val (server, _) = server()
        val response = assertNotNull(server.onPdu(attributeRequest(7, 0x7FFF, listOf(0x0000))))
        assertEquals(SdpServer.PDU_ERROR_RESPONSE, response[0].toInt() and 0xFF)
        assertEquals(SdpServer.ERROR_INVALID_HANDLE, be16(response, 5))
    }

    @Test
    fun `事务号原样带回`() {
        val (server, _) = server()
        val response = assertNotNull(server.onPdu(searchAttributeRequest(0x1234, uuid16(0xFE35))))
        // 事务号属于 PDU 头，和长度一样是大端。
        assertEquals(0x12, response[1].toInt() and 0xFF)
        assertEquals(0x34, response[2].toInt() and 0xFF)
    }

    /**
     * 手机真实发来的请求原样喂进去（2026-12-03 实机抓包）：
     * ```
     * 06 | 00 00 | 00 0f | 35 03 19 fe 35 | 03 f0 | 35 05 0a 00 00 ff ff | 00
     * ```
     * 属性 ID 列表里的 `00 00 ff ff` 是 UINT32 **区间** 0x0000～0xFFFF（要全部属性）。
     *
     * 之前两处错都栽在这里：PDU 头按小端读，区间被当成单个 ID 0xFFFF。
     * 表现是「手机连上了 ACL、也开了 SDP 通道，但车机一直没回包」。
     */
    @Test
    fun `手机真实发来的全量属性查询能正确应答`() {
        val (server, _) = server()
        val request = byteArrayOf(
            0x06, 0x00, 0x00, 0x00, 0x0F,
            0x35, 0x03, 0x19, 0xFE.toByte(), 0x35,
            0x03, 0xF0.toByte(),
            0x35, 0x05, 0x0A, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(),
            0x00,
        )
        val response = assertNotNull(server.onPdu(request), "手机这条真实请求必须被受理")
        assertEquals(SdpServer.PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE, response[0].toInt() and 0xFF)
        // 事务号原样带回
        assertEquals(0x00, response[1].toInt() and 0xFF)
        assertEquals(0x00, response[2].toInt() and 0xFF)
        // 参数长度大端，且与实际长度一致
        val length = be16(response, 3)
        assertEquals(response.size - 5, length, "PDU 头里的长度是大端")
        // 要了全部属性 → RFCOMM 通道号必须在包里，手机靠它连过来
        val expected = byteArrayOf(0x19, 0x00, 0x03, 0x08, 0x03)
        assertTrue(indexOf(response, expected) >= 0, "回包里没找到通道号，实际：${Hci.hex(response)}")
        // 全量请求也要带服务名
        assertTrue(indexOf(response, "HiCar".toByteArray()) >= 0, "全量请求要带服务名")
    }

    // ---------------------------------------------------------------- 请求构造

    private fun uuid16(value: Int): ByteArray =
        byteArrayOf(0x19, (value ushr 8).toByte(), (value and 0xFF).toByte())

    private fun uuid128(bytes: ByteArray): ByteArray = byteArrayOf(0x1C) + bytes

    /**
     * SDP 的 PDU 头是**大端**（事务号、长度都是高位在前），和参数里的整数一致。
     *
     * 这一点写反了服务端会当成「长度不对」直接丢弃，而且不报错。
     * 依据：手机真实发出的请求是 `06 00 00 00 0f …`，参数区正好 15 字节，
     * 长度字段 `00 0f` 按大端读才是 15。
     */
    private fun pdu(id: Int, tid: Int, params: ByteArray): ByteArray = byteArrayOf(
        id.toByte(),
        ((tid ushr 8) and 0xFF).toByte(),
        (tid and 0xFF).toByte(),
        ((params.size ushr 8) and 0xFF).toByte(),
        (params.size and 0xFF).toByte(),
    ) + params

    private fun pattern(uuidElement: ByteArray): ByteArray =
        byteArrayOf(0x35, uuidElement.size.toByte()) + uuidElement

    private fun searchAttributeRequest(tid: Int, uuidElement: ByteArray): ByteArray {
        // 属性 ID 列表：一条 UINT32 区间 0x0000～0xFFFF（高 16 位起始、低 16 位结束），
        // 手机查全量属性时就是这么发的。
        val attributes = byteArrayOf(
            0x35, 0x05,
            0x0A, 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(),
        )
        val params = pattern(uuidElement) +
            byteArrayOf(0x04, 0x00) + // 最多 1024 字节
            attributes +
            byteArrayOf(0x00) // 没有续包
        return pdu(SdpServer.PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST, tid, params)
    }

    private fun serviceSearchRequest(tid: Int, uuidElement: ByteArray): ByteArray =
        pdu(
            SdpServer.PDU_SERVICE_SEARCH_REQUEST,
            tid,
            pattern(uuidElement) + byteArrayOf(0x00, 0x08) + byteArrayOf(0x00),
        )

    /**
     * [ids] 里每一项：
     * - `AttrRange(start, end)` → 区间（UINT32，高 16 位起始、低 16 位结束）；
     * - 其它整数 → 单个属性 ID（UINT16）。
     *
     * 区间必须单独表示，不能拿数值区分：`0x0000FFFF`（= 65535）这个**数值**既像单 ID 又像
     * 「0x0000~0xFFFF 全都要」的区间，写成整数就分不清了。
     */
    private class AttrRange(val start: Int, val end: Int)

    private fun attributeRequest(tid: Int, handle: Int, ids: List<Any>): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        for (id in ids) {
            if (id is AttrRange) {
                body.write(
                    byteArrayOf(
                        0x0A,
                        ((id.start ushr 8) and 0xFF).toByte(), (id.start and 0xFF).toByte(),
                        ((id.end ushr 8) and 0xFF).toByte(), (id.end and 0xFF).toByte(),
                    ),
                )
            } else {
                val value = id as Int
                body.write(byteArrayOf(0x09, ((value ushr 8) and 0xFF).toByte(), (value and 0xFF).toByte()))
            }
        }
        val attributes = byteArrayOf(0x35, body.size().toByte()) + body.toByteArray()
        val params = byteArrayOf(
            ((handle ushr 24) and 0xFF).toByte(),
            ((handle ushr 16) and 0xFF).toByte(),
            ((handle ushr 8) and 0xFF).toByte(),
            (handle and 0xFF).toByte(),
        ) + byteArrayOf(0x04, 0x00) + attributes + byteArrayOf(0x00)
        return pdu(SdpServer.PDU_SERVICE_ATTRIBUTE_REQUEST, tid, params)
    }

    // ---------------------------------------------------------------- 小工具

    private fun be16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun be32(bytes: ByteArray, offset: Int): Int {
        var value = 0
        for (i in 0 until 4) value = (value shl 8) or (bytes[offset + i].toInt() and 0xFF)
        return value
    }

    private fun be32Bytes(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun le32(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
    )

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
