package io.github.gcbond.openhc.platform.usbbt

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * RFCOMM 多路复用器的行为测试。
 *
 * 测的都是「错了就连不上、但两边都不报错」的地方：
 * - 帧尾的 FCS 对不对（错了手机直接丢帧，两边干等）
 * - 控制帧的 P/F 位（错了 AOSP 判 "Bad UA"）
 * - PN/MSC 是不是装在 DLCI 0 的 UIH 里（不是裸控制帧）
 * - PN 载荷里 MTU/K 的位置（差一个字节就全错）
 * - DLCI 的奇偶方向（TS 07.10 5.1）
 */
class RfcommLayerTest {

    private val sent = ArrayList<ByteArray>()
    private val opened = ArrayList<Int>()
    private val closed = ArrayList<Int>()
    private val received = ArrayList<ByteArray>()

    private fun layer(accept: Boolean = true): RfcommLayer = RfcommLayer(
        send = { _, frame ->
            sent.add(frame)
            true
        },
        events = object : RfcommLayer.Events {
            override fun onChannelRequested(handle: Int, channel: Int): Boolean = accept
            override fun onChannelOpened(handle: Int, channel: Int) {
                opened.add(channel)
            }

            override fun onData(handle: Int, channel: Int, data: ByteArray) {
                received.add(data)
            }

            override fun onChannelClosed(handle: Int, channel: Int, reason: String) {
                closed.add(channel)
            }
        },
        log = {},
    )

    // ---------------------------------------------------------------- 空口帧构造

    /** 和 AOSP 的 rfc_crctable 一致的 CRC-8 表（反射多项式 0xE0）。 */
    private val crcTable = IntArray(256) { i ->
        var c = i
        repeat(8) {
            val bit = c and 1
            c = c ushr 1
            if (bit != 0) c = c xor 0xE0
        }
        c
    }

    private fun fcs(data: ByteArray, count: Int): Int {
        var c = 0xFF
        for (i in 0 until count) c = crcTable[c xor (data[i].toInt() and 0xFF)]
        return 0xFF - c
    }

    /**
     * 造一帧。
     *
     * @param credit 信用字节（只给 UIH 用），放在长度字段之后、Info 之前，且不计入长度
     */
    private fun frame(
        dlci: Int,
        type: Int,
        info: ByteArray = ByteArray(0),
        cr: Int = 1,
        credit: Int? = null,
    ): ByteArray {
        val address = 0x01 or (cr shl 1) or ((dlci and 0x3F) shl 2)
        val head = byteArrayOf(address.toByte(), type.toByte())
        val len = if (info.size <= 127) {
            byteArrayOf(((info.size shl 1) or 0x01).toByte())
        } else {
            byteArrayOf((((info.size and 0x7F) shl 1) and 0xFF).toByte(), ((info.size ushr 7) and 0xFF).toByte())
        }
        val body = if (credit != null) byteArrayOf(credit.toByte()) + info else info
        val partial = head + len + body
        // FCS 是最后一个字节：控制帧覆盖前 3 字节，UIH 只覆盖前 2 字节
        val cover = if ((type and 0xEF) == 0xEF) 2 else 3
        return partial + byteArrayOf(fcs(partial, cover).toByte())
    }

    /** 造一个装在 DLCI 0 的 UIH 里的 MX 消息。 */
    private fun mxFrame(mxType: Int, isCommand: Boolean, value: ByteArray): ByteArray {
        val header = 0x01 or (if (isCommand) 0x02 else 0x00) or mxType
        val info = byteArrayOf(header.toByte(), (((value.size shl 1) or 0x01).toByte())) + value
        return frame(0, 0xEF, info, cr = 1)
    }

    /** 解析发出的帧：地址、DLCI、类型、Info（不含 FCS、不含信用字节）。 */
    private class Parsed(val dlci: Int, val cr: Int, val type: Int, val credit: Int, val info: ByteArray)

    private fun parse(raw: ByteArray): Parsed {
        val address = raw[0].toInt() and 0xFF
        val dlci = (address ushr 2) and 0x3F
        val cr = (address ushr 1) and 0x01
        val typeByte = raw[1].toInt() and 0xFF
        val type = typeByte and 0xEF
        val pf = (typeByte and 0x10) != 0
        var offset = 2
        val lenByte = raw[offset].toInt() and 0xFF
        val len: Int
        if (lenByte and 0x01 == 1) {
            len = lenByte ushr 1
            offset += 1
        } else {
            len = (lenByte ushr 1) or ((raw[offset + 1].toInt() and 0xFF) shl 7)
            offset += 2
        }
        var credit = -1
        if (type == 0xEF && dlci != 0 && pf) {
            credit = raw[offset].toInt() and 0xFF
            offset += 1
        }
        return Parsed(dlci, cr, type, credit, raw.copyOfRange(offset, offset + len))
    }

    // ---------------------------------------------------------------- 控制帧

    @Test
    fun `多路复用会话建立时回 UA 且带 P F 位和正确的 FCS`() {
        val layer = layer()
        // 手机发来的 SABME（DLCI 0，C/R=1）
        layer.onFrame(1, frame(0, 0x3F))
        assertEquals(1, sent.size)
        val raw = sent[0]
        val parsed = parse(raw)
        assertEquals(0, parsed.dlci)
        assertEquals(0x63, parsed.type)
        assertEquals(0x73, raw[1].toInt() and 0xFF, "UA 必须带 P/F 位，否则 AOSP 判 Bad UA")
        assertEquals(1, parsed.cr, "接受方的应答 C/R=1")
        assertTrue(parsed.info.isEmpty())
        // 整帧 4 字节：地址+类型+长度+FCS
        assertEquals(4, raw.size)
        assertEquals(fcs(raw, 3), raw[3].toInt() and 0xFF, "控制帧的 FCS 覆盖前 3 字节")
        assertTrue(layer.isMuxOpen(1))
    }

    @Test
    fun `UA 的 FCS 和实机抓到的字节一致`() {
        // 实机：手机发 SABME「03 3f 01 1c」，我们回 UA「03 73 01 d7」
        assertEquals(0x1c, fcs(byteArrayOf(0x03, 0x3F, 0x01), 3))
        assertEquals(0xd7, fcs(byteArrayOf(0x03, 0x73, 0x01), 3))
    }

    @Test
    fun `FCS 校验不过的帧被丢弃`() {
        val layer = layer()
        val bad = frame(0, 0x3F).copyOf()
        bad[bad.size - 1] = (bad[bad.size - 1].toInt() xor 0xFF).toByte()
        layer.onFrame(1, bad)
        assertTrue(sent.isEmpty(), "FCS 不对就该丢帧")
        assertTrue(!layer.isMuxOpen(1))
    }

    // ---------------------------------------------------------------- PN 协商

    @Test
    fun `收到 PN 请求时回 PN 响应且装在 UIH 里`() {
        val layer = layer()
        // 手机的 PN 请求：DLCI 6（通道 3），CL=15，MTU=990，K=7
        val pn = byteArrayOf(6, 0xF0.toByte(), 0, 0, 0xDE.toByte(), 0x03, 0, 7)
        layer.onFrame(1, mxFrame(0x80, true, pn))

        assertEquals(1, sent.size)
        val parsed = parse(sent[0])
        assertEquals(0, parsed.dlci, "MX 消息走 DLCI 0")
        assertEquals(0xEF, parsed.type, "PN 必须装在 UIH 帧里，不是裸控制帧")
        // MX 头：EA=1，类型 PN=0x80
        assertEquals(0x81, parsed.info[0].toInt() and 0xFF, "PN 响应的 MX 头 C/R=0")
        assertEquals(0x11, parsed.info[1].toInt() and 0xFF, "MX 长度：8 字节的 PN 载荷")
        val reply = parsed.info.copyOfRange(2, parsed.info.size)
        assertEquals(8, reply.size)
        assertEquals(6, reply[0].toInt() and 0xFF, "DLCI 原样带回")
        assertEquals(0xE0, reply[1].toInt() and 0xFF, "应答方用 CL=14")
        assertEquals(990, (reply[4].toInt() and 0xFF) or ((reply[5].toInt() and 0xFF) shl 8), "MTU 在 4、5 字节，小端")
        assertEquals(7, reply[7].toInt() and 0xFF, "K 是我们允许对方发多少帧")
    }

    @Test
    fun `PN 载荷的 MTU 是小端且位置在第 4 5 字节`() {
        val layer = layer()
        val pn = byteArrayOf(6, 0xF0.toByte(), 0, 0, 0xDE.toByte(), 0x03, 0, 7)
        layer.onFrame(1, mxFrame(0x80, true, pn))
        val reply = parse(sent[0]).info.copyOfRange(2, 10)
        // 990 = 0x03DE → 小端是 DE 03
        assertEquals(0xDE, reply[4].toInt() and 0xFF)
        assertEquals(0x03, reply[5].toInt() and 0xFF)
    }

    @Test
    fun `PN 请求的 K 限定我们能发多少帧`() {
        val layer = layer()
        // 手机给的 K=3：我们最多只能发 3 帧，第 4 帧要等它再授信
        val pn = byteArrayOf(6, 0xF0.toByte(), 0, 0, 0xDE.toByte(), 0x03, 0, 3)
        layer.onFrame(1, mxFrame(0x80, true, pn))
        layer.onFrame(1, frame(6, 0x3F))
        sent.clear()
        assertTrue(layer.write(1, 3, byteArrayOf('1'.code.toByte())))
        assertTrue(layer.write(1, 3, byteArrayOf('2'.code.toByte())))
        assertTrue(layer.write(1, 3, byteArrayOf('3'.code.toByte())))
        assertEquals(3, sent.size, "K=3 就只能发 3 帧")
        assertTrue(layer.write(1, 3, byteArrayOf('4'.code.toByte())))
        assertEquals(3, sent.size, "第 4 帧要排队等授信，不能硬发")
    }

    // ---------------------------------------------------------------- 数据通道

    @Test
    fun `数据通道的 SABM 回 UA 并报打开`() {
        val layer = layer()
        layer.onFrame(1, frame(7, 0x3F))
        assertEquals(listOf(3), opened)
        val parsed = parse(sent[0])
        assertEquals(7, parsed.dlci, "DLCI 原样回，不自己改方向位")
        assertEquals(0x63, parsed.type)
        assertEquals(0x73, sent[0][1].toInt() and 0xFF)
    }

    @Test
    fun `没有服务在听的通道回 DM`() {
        val layer = layer(accept = false)
        layer.onFrame(1, frame(7, 0x3F))
        assertEquals(0x0F, parse(sent[0]).type)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `收到带信用的 UIH 时把信用字节摘掉`() {
        val layer = layer()
        layer.onFrame(1, frame(7, 0x3F))
        sent.clear()
        // P/F=1 的 UIH，信用 5 + 数据 "ab"
        layer.onFrame(1, frame(7, 0xFF, byteArrayOf('a'.code.toByte(), 'b'.code.toByte()), credit = 5))
        assertEquals(1, received.size)
        assertContentEquals(byteArrayOf('a'.code.toByte(), 'b'.code.toByte()), received[0])
    }

    @Test
    fun `写数据时 DLCI 用对端给的那个`() {
        val layer = layer()
        // 客户端（手机）开通道用偶数 DLCI：SCN 3 → DLCI 6
        layer.onFrame(1, frame(6, 0x3F))
        sent.clear()
        assertTrue(layer.write(1, 3, byteArrayOf('x'.code.toByte())))
        val parsed = parse(sent[0])
        // 数据帧要用**对端给的** DLCI 原样回，不能自己按方向位重算。
        assertEquals(6, parsed.dlci)
        assertEquals(0xEF, parsed.type)
        assertContentEquals(byteArrayOf('x'.code.toByte()), parsed.info)
    }

    @Test
    fun `窗口快满时补发信用字节且不计入长度字段`() {
        val layer = layer()
        // 手机给的窗口是 7 帧
        val pn = byteArrayOf(6, 0xF0.toByte(), 0, 0, 0xDE.toByte(), 0x03, 0, 7)
        layer.onFrame(1, mxFrame(0x80, true, pn))
        layer.onFrame(1, frame(6, 0x3F))
        sent.clear()

        // 窗口 7 帧还没用完：先不发信用
        layer.write(1, 3, byteArrayOf('x'.code.toByte()))
        assertEquals(0xEF, sent[0][1].toInt() and 0xFF, "窗口还够，不必带信用字节")

        // 手机连发 5 帧，我们的窗口降到 2 → 要补信用
        sent.clear()
        repeat(5) { layer.onFrame(1, frame(6, 0xFF, byteArrayOf('d'.code.toByte()))) }
        assertTrue(sent.isNotEmpty(), "窗口快满要补信用")
        val credit = parse(sent[0])
        assertEquals(0xFF, sent[0][1].toInt() and 0xFF, "带信用字节的 UIH 要置 P/F 位")
        assertTrue(credit.credit > 0, "补的信用要大于 0")
        // 信用字节不计入长度字段：长度字段只算 Info
        val lenByte = sent[0][2].toInt() and 0xFF
        assertEquals(0, lenByte ushr 1, "这条是纯信用帧，Info 为空")
    }

    @Test
    fun `对端 DISC 时回 UA 并报关闭`() {
        val layer = layer()
        layer.onFrame(1, frame(7, 0x3F))
        sent.clear()
        layer.onFrame(1, frame(7, 0x43))
        assertEquals(listOf(3), closed)
        assertEquals(0x63, parse(sent[0]).type)
    }

    @Test
    fun `本机关通道时先发 DISC`() {
        val layer = layer()
        layer.onFrame(1, frame(7, 0x3F))
        sent.clear()
        layer.closeLocal(1, 3)
        assertEquals(0x43, parse(sent[0]).type)
        assertEquals(listOf(3), closed)
    }

    @Test
    fun `不认识的控制帧回 NSC`() {
        val layer = layer()
        layer.onFrame(1, frame(0, 0x9F))
        assertTrue(sent.any { parse(it).type == 0xEF }, "回 NSC 也是装在 UIH 里")
    }

    @Test
    fun `MSC 收到后回 MSC 响应`() {
        val layer = layer()
        // MSC 命令：DLCI 6，值是 dlci|3 和信号字节
        val value = byteArrayOf(((6 shl 2) or 3).toByte(), 0x8D.toByte())
        layer.onFrame(1, mxFrame(0xE0, true, value))
        assertEquals(1, sent.size)
        val parsed = parse(sent[0])
        assertEquals(0xEF, parsed.type)
        assertEquals(0xE1, parsed.info[0].toInt() and 0xFF, "MSC 响应的 MX 头 C/R=0")
        assertContentEquals(value, parsed.info.copyOfRange(2, parsed.info.size))
    }

    // ---------------------------------------------------------------- 主动发起（车机回连手机）

    @Test
    fun `主动发起：SABM 到 PN 应答再到 SABM，UA 之后才算打开`() {
        val layer = layer()
        layer.openChannel(1, 5)

        // 1) 先开多路复用会话：DLCI 0 的 SABM，我方是发起方，命令的 C/R 位是 1
        val mux = parse(sent[0])
        assertEquals(0, mux.dlci)
        assertEquals(0x2F, mux.type)
        assertEquals(0x3F, sent[0][1].toInt() and 0xFF)
        assertEquals(1, mux.cr, "发起方的命令 C/R = 1")
        assertTrue(opened.isEmpty(), "多路复用会话建好还不能报通道打开")

        // 2) 对端回 UA
        layer.onFrame(1, frame(0, 0x73, cr = 1))
        assertTrue(layer.isMuxOpen(1))

        // 3) 我方发 PN：DLCI = 5<<1 = 10（TS 07.10 5.1：多路复用发起方用偶数 DLCI）
        val pn = parse(sent[1])
        assertEquals(0, pn.dlci, "PN 走 DLCI 0")
        assertEquals(0xEF, pn.type)
        assertEquals(0x83, pn.info[0].toInt() and 0xFF, "PN 请求的 MX 头 C/R=1")
        val request = pn.info.copyOfRange(2, pn.info.size)
        assertEquals(10, request[0].toInt() and 0xFF, "发起方用偶数 DLCI")
        assertEquals(0xF0, request[1].toInt() and 0xFF, "发起方用 CL=15")

        // 4) 对端回 PN 响应（CL=14，MTU 990）
        val response = byteArrayOf(10, 0xE0.toByte(), 0, 0, 0xDE.toByte(), 0x03, 0, 7)
        layer.onFrame(1, mxFrame(0x80, false, response))

        // 5) 我方发 SABM 打开数据通道 —— 这一步不能被当成「对端来开通道」
        val sabm = parse(sent[2])
        assertEquals(10, sabm.dlci)
        assertEquals(0x2F, sabm.type)
        assertTrue(opened.isEmpty())

        // 6) 对端 UA 才算开
        layer.onFrame(1, frame(10, 0x73, cr = 0))
        assertEquals(listOf(5), opened)
    }

    @Test
    fun `主动发起后能写数据，DLCI 跟着通道走`() {
        val layer = layer()
        openInitiator(layer, channel = 5)
        sent.clear()
        assertTrue(layer.write(1, 5, byteArrayOf('h'.code.toByte())))
        val parsed = parse(sent[0])
        assertEquals(10, parsed.dlci, "数据帧用这条通道的 DLCI")
        assertEquals(0xEF, parsed.type)
        assertContentEquals(byteArrayOf('h'.code.toByte()), parsed.info)
    }

    @Test
    fun `主动发起时对端 DM 会报通道关闭`() {
        val layer = layer()
        layer.openChannel(1, 3)
        layer.onFrame(1, frame(0, 0x73, cr = 1))
        val response = byteArrayOf(7, 0xE0.toByte(), 0, 0, 0xDE.toByte(), 0x03, 0, 7)
        layer.onFrame(1, mxFrame(0x80, false, response))
        layer.onFrame(1, frame(7, 0x0F, cr = 0))
        assertEquals(listOf(3), closed, "没连上的通道也要报关闭，上层靠它判失败")
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `多路复用会话已开时直接进 PN`() {
        val layer = layer()
        layer.onFrame(1, frame(0, 0x3F))
        sent.clear()
        layer.openChannel(1, 2)
        val pn = parse(sent[0])
        assertEquals(0, pn.dlci)
        assertEquals(0xEF, pn.type, "PN 装在 UIH 里")
        assertEquals(5, pn.info[2].toInt() and 0xFF, "车机是接受方，开的通道用奇数 DLCI")
    }

    /** 走完主动发起的整套握手，让通道 5 处于已打开状态。 */
    private fun openInitiator(layer: RfcommLayer, channel: Int) {
        layer.openChannel(1, channel)
        layer.onFrame(1, frame(0, 0x73, cr = 1))
        val dlci = channel shl 1
        val response = byteArrayOf(dlci.toByte(), 0xE0.toByte(), 0, 0, 0xDE.toByte(), 0x03, 0, 7)
        layer.onFrame(1, mxFrame(0x80, false, response))
        layer.onFrame(1, frame(dlci, 0x73, cr = 0))
    }

    // ---------------------------------------------------------------- FCS 单元

    @Test
    fun `FCS 表和 AOSP 一致`() {
        // AOSP rfc_crctable 的前几个值
        assertEquals(0x00, crcTable[0])
        assertEquals(0x91, crcTable[1])
        assertEquals(0xE3, crcTable[2])
        assertEquals(0x72, crcTable[3])
        // 校验用余数
        assertEquals(0xCF, crcTable[0xFF])
    }
}
