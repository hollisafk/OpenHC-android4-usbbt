package io.github.gcbond.openhc.platform.usbbt

import io.github.gcbond.openhc.core.nearby.NearbyGatt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [AttGattServer] 的纯逻辑测试：不用 HCI，直接喂 ATT PDU、断言响应。
 * 属性表句柄：0x0001 GAP 服务、0x0003 设备名、0x0004 GATT 服务、0x0005 FE35 服务、
 * 0x0006 2A00 声明、0x0007 2A00 值、0x0008 2A01 声明、0x0009 2A01 值、0x000A CCCD、
 * 0x000B 2A02 声明、0x000C 2A02 值、0x000D 2A03 声明、0x000E 2A03 值、0x000F CCCD、
 * 0x0010 046A 服务、0x0011 046C 声明、0x0012 046C 值。
 */
class AttGattServerTest {

    private class Harness {
        val sent = ArrayList<Pair<Int, ByteArray>>()
        val server = AttGattServer(deviceName = "OpenHC", log = { }).apply {
            sender = { handle, pdu -> sent += handle to pdu }
        }

        init {
            server.onConnected(0x20, "AA:BB:CC:DD:EE:FF")
        }

        /** 模拟手机发一条 ATT 请求（L2CAP 头由 server.onAcl 自己剥）。 */
        fun request(pdu: ByteArray): ByteArray? {
            val wrapped = ByteArray(4 + pdu.size)
            wrapped[0] = (pdu.size and 0xFF).toByte()
            wrapped[1] = (pdu.size ushr 8).toByte()
            wrapped[2] = 0x04
            wrapped[3] = 0x00
            pdu.copyInto(wrapped, 4)
            server.onAcl(0x20, wrapped)
            return sent.lastOrNull()?.second
        }
    }

    /** 每个参数按 16 位小端各占 2 字节。 */
    private fun u16s(vararg values: Int): ByteArray {
        val out = ByteArray(values.size * 2)
        values.forEachIndexed { i, v ->
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun op(op: Int, vararg args: Int): ByteArray {
        val out = ByteArray(1 + args.size)
        out[0] = op.toByte()
        args.forEachIndexed { i, v -> out[i + 1] = v.toByte() }
        return out
    }

    @Test
    fun mtuExchangeRepliesServerMtu() {
        val h = Harness()
        val rsp = h.request(op(0x02, 0x05, 0x02)) // 客户端要 MTU 0x0205
        assertNotNull(rsp)
        assertEquals(0x03, rsp[0].toInt() and 0xFF)
        assertEquals(23, (rsp[1].toInt() and 0xFF) or ((rsp[2].toInt() and 0xFF) shl 8))
    }

    @Test
    fun serviceDiscoveryListsAllFourServices() {
        val h = Harness()
        val rsp = h.request(op(0x10) + u16s(0x0001, 0xFFFF, 0x2800)) // Read By Group Type 0x2800 全表
        assertNotNull(rsp)
        assertEquals(0x11, rsp[0].toInt() and 0xFF)
        assertEquals(4, rsp[1].toInt()) // 4 个服务，每项 4 字节
        val text = rsp.joinToString(" ") { String.format("%02X", it) }
        assertTrue(text.contains(" 00 18"), "缺 GAP 服务：$text")
        assertTrue(text.contains(" 35 FE"), "缺 FE35 服务：$text")
        assertTrue(text.contains(" 6A 04"), "缺 046A 老版本服务：$text")
    }

    @Test
    fun characteristicDiscoveryFindsTwoA00Value() {
        val h = Harness()
        // Read By Type 0x2803，FE35 服务范围
        val rsp = h.request(op(0x08) + u16s(0x0005, 0x000F, 0x2803))
        assertNotNull(rsp)
        assertEquals(0x09, rsp[0].toInt() and 0xFF)
        assertEquals(7, rsp[1].toInt())
        val text = rsp.joinToString(" ") { String.format("%02X", it) }
        // 2A00 声明：句柄 0x0006，属性 0x0A（读+写），值句柄 0x0007，UUID 小端 00 2A
        assertTrue(text.contains("06 00 0A 07 00 00 2A"), "缺 2A00 声明：$text")
    }

    @Test
    fun readLegacyExchangeReturnsBusy() {
        val h = Harness()
        val rsp = h.request(op(0x0A) + u16s(0x0012)) // 读 046C 值
        assertNotNull(rsp)
        assertEquals(0x0B, rsp[0].toInt() and 0xFF)
        assertEquals("busy", String(rsp.copyOfRange(1, rsp.size), Charsets.US_ASCII))
    }

    @Test
    fun readOtherCharacteristicIsRejected() {
        val h = Harness()
        val rsp = h.request(op(0x0A) + u16s(0x0007)) // 读 2A00
        assertNotNull(rsp)
        assertEquals(0x01, rsp[0].toInt() and 0xFF) // Error Response
        assertEquals(0x0A, rsp[1].toInt() and 0xFF) // Read Request
        assertEquals(0x07, rsp[2].toInt() and 0xFF) // 句柄低字节
        assertEquals(0x02, rsp[4].toInt() and 0xFF) // Read Not Permitted
    }

    @Test
    fun writeTwoA00GetsWriteResponse() {
        val h = Harness()
        val value = byteArrayOf(0x7F, 0x01, 0x02)
        val rsp = h.request(op(0x12) + u16s(0x0007) + value)
        assertNotNull(rsp)
        assertEquals(0x13, rsp[0].toInt() and 0xFF) // Write Response
        assertEquals(1, rsp.size)
    }

    @Test
    fun findInformationReturnsCccd() {
        val h = Harness()
        val rsp = h.request(op(0x04) + u16s(0x000A, 0x000F))
        assertNotNull(rsp)
        assertEquals(0x05, rsp[0].toInt() and 0xFF)
        assertEquals(0x01, rsp[1].toInt() and 0xFF) // 格式 1：16 位 UUID
        val text = rsp.joinToString(" ") { String.format("%02X", it) }
        assertTrue(text.contains("02 29"), "缺 0x2902 CCCD：$text")
    }

    @Test
    fun cccdInitialValueForNotificationsOn() {
        val h = Harness()
        val rsp = h.request(op(0x0A) + u16s(0x000A)) // 读 2A01 的 CCCD
        assertNotNull(rsp)
        assertEquals(0x0B, rsp[0].toInt() and 0xFF)
        assertEquals(NearbyGatt.NOTIFICATIONS_ENABLED.toList(), rsp.copyOfRange(1, rsp.size).toList())
    }

    @Test
    fun unknownServiceRangeIsAttributeNotFound() {
        val h = Harness()
        val rsp = h.request(op(0x10) + u16s(0x00F0, 0x00FF, 0x2800))
        assertNotNull(rsp)
        assertEquals(0x01, rsp[0].toInt() and 0xFF)
        assertEquals(0x0A, rsp[4].toInt() and 0xFF) // Attribute Not Found
    }

    @Test
    fun nonAttChannelIsIgnored() {
        val h = Harness()
        val wrapped = byteArrayOf(0x04, 0x00, 0x05, 0x00, 0x12, 0x07, 0x00)
        h.server.onAcl(0x20, wrapped) // CID 0x0005，不是 ATT
        assertTrue(h.sent.isEmpty())
    }
}
