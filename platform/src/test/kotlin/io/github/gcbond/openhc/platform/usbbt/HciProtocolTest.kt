package io.github.gcbond.openhc.platform.usbbt

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** HCI 包的构造与解析。纯字节逻辑，不需要真机。 */
class HciProtocolTest {

    @Test
    fun `命令包是 opcode 加长度加参数，USB 上不带 0x01`() {
        val reset = Hci.command(Hci.RESET)
        assertContentEquals(byteArrayOf(0x03, 0x0C, 0x00), reset)
        assertEquals(Hci.RESET, Hci.opcodeOf(reset))

        val name = Hci.command(Hci.WRITE_LOCAL_NAME, Hci.localName("A"))
        assertEquals(0x13, name[0].toInt())
        assertEquals(0x0C, name[1].toInt())
        assertEquals(248, name[2].toInt() and 0xFF)
        assertEquals(3 + 248, name.size)
        assertEquals(Hci.WRITE_LOCAL_NAME, Hci.opcodeOf(name))
    }

    @Test
    fun `opcode 由 OGF 与 OCF 组成`() {
        assertEquals(0x0C03, Hci.RESET)
        assertEquals(0x1009, Hci.READ_BD_ADDR)
        assertEquals(0x0405, Hci.CREATE_CONNECTION)
        assertEquals(0x0C1A, Hci.WRITE_SCAN_ENABLE)
    }

    @Test
    fun `事件掩码按 事件码减一 置位`() {
        val mask = Hci.eventMask()
        assertEquals(8, mask.size)
        // 事件码 0x01 → 第 0 字节第 0 位
        assertEquals(1, mask[0].toInt() and 1)
        // 事件码 0x0E（Command Complete）→ 第 1 字节第 5 位
        assertEquals(0x20, mask[1].toInt() and 0x20)
        // 事件码 0x0F（Command Status）→ 第 1 字节第 6 位
        assertEquals(0x40, mask[1].toInt() and 0x40)
        // 事件码 0x13（Number Of Completed Packets，ACL 流控）→ 第 2 字节第 2 位
        assertEquals(0x04, mask[2].toInt() and 0x04)
        // 事件码 0x3D → 第 7 字节第 4 位
        assertEquals(0x10, mask[7].toInt() and 0x10)
        // 不开 LE Meta（0x3E）
        assertEquals(0, mask[7].toInt() and 0x20)
    }

    @Test
    fun `解析命令完成事件`() {
        // 0x04 事件、0x0E 命令完成、长度 4、1 条命令、opcode 0x0C03、状态 0
        val packet = byteArrayOf(0x04, 0x0E, 0x04, 0x01, 0x03, 0x0C, 0x00)
        val event = Hci.parseEvent(packet)
        assertNotNull(event)
        val complete = Hci.commandComplete(event)
        assertNotNull(complete)
        assertEquals(1, complete.numCommandPackets)
        assertEquals(0x0C03, complete.opcode)
        assertEquals(0, complete.status)
    }

    @Test
    fun `事件包长度不足时返回 null`() {
        assertNull(Hci.parseEvent(byteArrayOf(0x04, 0x0E)))
        assertNull(Hci.parseEvent(byteArrayOf(0x04, 0x0E, 0x08, 0x01)))
        assertNull(Hci.parseEvent(byteArrayOf(0x02, 0x0E, 0x00)))
    }

    @Test
    fun `蓝牙地址小端解析与格式化`() {
        val bytes = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66)
        assertEquals("66:55:44:33:22:11", Hci.bdAddress(bytes, 0))
    }

    @Test
    fun `蓝牙地址文本往返`() {
        val text = "AA:BB:CC:DD:EE:FF"
        val bytes = Hci.parseBdAddress(text)
        assertNotNull(bytes)
        assertContentEquals(
            byteArrayOf(
                0xFF.toByte(), 0xEE.toByte(), 0xDD.toByte(),
                0xCC.toByte(), 0xBB.toByte(), 0xAA.toByte(),
            ),
            bytes,
        )
        assertEquals(text, Hci.bdAddress(bytes, 0))
        assertNull(Hci.parseBdAddress("AA:BB:CC"))
        assertNull(Hci.parseBdAddress("AA:BB:CC:DD:EE:GG"))
    }

    @Test
    fun `ACL 包只有句柄与长度，没有指示字节`() {
        val payload = byteArrayOf(1, 2, 3)
        val packet = Hci.aclPacket(0x0042, 2, payload)
        assertEquals(4 + 3, packet.size)
        assertEquals(0x42, Hci.u16(packet, 0) and 0x0FFF)
        assertEquals(2, (Hci.u16(packet, 0) ushr 12) and 0x3)
        assertEquals(3, Hci.u16(packet, 2))
        assertContentEquals(payload, packet.copyOfRange(4, 7))
    }

    @Test
    fun `本机名按码点截断且补满 248 字节`() {
        val ascii = Hci.localName("OpenHC")
        assertEquals(248, ascii.size)
        assertEquals("OpenHC", String(ascii.copyOf(6), Charsets.UTF_8))
        assertEquals(0, ascii[6].toInt())

        // 100 个汉字 = 300 字节，装不下：应放满 82 个（246 字节），不切半个字
        val bytes = Hci.localName("车".repeat(100))
        assertEquals(248, bytes.size)
        val used = 82 * 3
        assertEquals(0, bytes[used].toInt())
        assertEquals(82, String(bytes, 0, used, Charsets.UTF_8).length)
    }

    @Test
    fun `EIR 超过 240 字节直接拒绝`() {
        val ok = Hci.extendedInquiryResponse(ByteArray(240))
        assertEquals(241, ok.size)
        assertEquals(1, ok[0].toInt())
        var threw = false
        try {
            Hci.extendedInquiryResponse(ByteArray(241))
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun `LE 广播参数按规范拼 15 字节`() {
        val params = Hci.leAdvertisingParameters(160)
        assertEquals(15, params.size)
        // 最小/最大间隔都是 160（0x00A0 小端）——系统蓝牙「低延迟档」的间隔。
        assertEquals(160, Hci.u16(params, 0))
        assertEquals(160, Hci.u16(params, 2))
        // ADV_IND 可连接不定向；本机地址类型公共地址；定向地址全 0。
        assertEquals(0x00, params[4].toInt())
        assertEquals(0x00, params[5].toInt())
        assertEquals(0x00, params[6].toInt())
        for (i in 7..12) assertEquals(0, params[i].toInt())
        // 三个广播通道全开，不按白名单过滤。
        assertEquals(0x07, params[13].toInt())
        assertEquals(0x00, params[14].toInt())
    }

    @Test
    fun `LE 广播数据带长度且超 31 字节拒绝`() {
        val data = Hci.leAdvertisingData(byteArrayOf(0x02, 0x01, 0x06))
        assertEquals(4, data.size)
        assertEquals(3, data[0].toInt())
        assertContentEquals(byteArrayOf(0x02, 0x01, 0x06), data.copyOfRange(1, 4))
        var threw = false
        try {
            Hci.leAdvertisingData(ByteArray(32))
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun `解析连接完成事件`() {
        val params = byteArrayOf(
            0x00, // 状态
            0x0B, 0x00, // 句柄 11
            0x11, 0x22, 0x33, 0x44, 0x55, 0x66, // 地址（小端）
            0x01, // 链路类型 ACL
            0x00, // 加密模式
        )
        val packet = byteArrayOf(0x04, Hci.EVT_CONNECTION_COMPLETE.toByte(), params.size.toByte()) + params
        val event = Hci.parseEvent(packet)
        assertNotNull(event)
        val complete = Hci.connectionComplete(event)
        assertNotNull(complete)
        assertEquals(0, complete.status)
        assertEquals(11, complete.handle)
        assertEquals("66:55:44:33:22:11", complete.address)
        assertEquals(1, complete.linkType)
    }

    @Test
    fun `读缓冲大小的返回参数按规范拆`() {
        // 状态、ACL MTU 0x03FF、SCO MTU 0xFF、ACL 包数 0x000A、SCO 包数 0x0002
        val returns = byteArrayOf(0x00, 0xFF.toByte(), 0x03, 0xFF.toByte(), 0x0A, 0x00, 0x02, 0x00)
        assertEquals(1023, Hci.u16(returns, 1))
        assertEquals(255, Hci.u8(returns, 3))
        assertEquals(10, Hci.u16(returns, 4))
        assertEquals(2, Hci.u16(returns, 6))
    }
}
