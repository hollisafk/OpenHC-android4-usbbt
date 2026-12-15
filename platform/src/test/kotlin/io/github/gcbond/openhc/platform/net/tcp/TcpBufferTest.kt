package io.github.gcbond.openhc.platform.net.tcp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 序号运算：重点是回绕点的行为。 */
class SeqTest {

    @Test
    fun `普通比较`() {
        assertTrue(Seq.before(100, 200))
        assertTrue(Seq.after(200, 100))
        assertFalse(Seq.before(200, 100))
        assertTrue(Seq.atOrBefore(100, 100))
        assertTrue(Seq.atOrAfter(100, 100))
    }

    @Test
    fun `跨越回绕点比较`() {
        val nearMax = -10 // 0xFFFFFFF6
        val nearZero = 10
        // 0xFFFFFFF6 在 10 之前（中间只差 20 个序号）。
        assertTrue(Seq.before(nearMax, nearZero), "接近回绕点的序号应判为更早")
        assertTrue(Seq.after(nearZero, nearMax))
        assertEquals(20, Seq.diff(nearMax, nearZero))
    }

    @Test
    fun `加减跨越回绕`() {
        val start = Int.MAX_VALUE - 5
        assertEquals(Int.MIN_VALUE + 4, start + 10)
        assertTrue(Seq.after(start + 10, start), "回绕后仍应判为更晚")
    }

    @Test
    fun `区间包含判断`() {
        assertTrue(Seq.inRange(105, 100, 10))
        assertTrue(Seq.inRange(100, 100, 10), "区间含起点")
        assertFalse(Seq.inRange(110, 100, 10), "区间不含终点")
        assertFalse(Seq.inRange(99, 100, 10))
        assertFalse(Seq.inRange(100, 100, 0), "空区间不包含任何序号")
    }

    @Test
    fun `区间跨越回绕点`() {
        val start = -3 // 0xFFFFFFFD
        assertTrue(Seq.inRange(start, start, 5))
        assertTrue(Seq.inRange(1, start, 5))
        assertFalse(Seq.inRange(2, start, 5))
    }
}

/** 发送缓冲：确认推进、重传回退、缓冲容量。 */
class SendBufferTest {

    @Test
    fun `写入并发出后推进 nxt`() {
        val buffer = SendBuffer(1024)
        buffer.reset(1000)
        val data = ByteArray(100) { it.toByte() }
        assertEquals(100, buffer.write(data, 0, 100))
        assertEquals(100, buffer.pendingLength())

        val out = ByteArray(100)
        assertEquals(100, buffer.peekPending(out, 0, 100))
        assertEquals(0, out[0].toInt())
        assertEquals(99, out[99].toInt())

        buffer.advanceSent(100)
        assertEquals(0, buffer.pendingLength())
        assertEquals(100, buffer.outstanding)
    }

    @Test
    fun `确认推进后可以复用空间`() {
        val buffer = SendBuffer(100)
        buffer.reset(0)
        val data = ByteArray(100) { 1 }
        assertEquals(100, buffer.write(data, 0, 100))
        buffer.advanceSent(100)
        assertEquals(0, buffer.writable, "未确认时缓冲满")

        assertTrue(buffer.acknowledge(50))
        assertEquals(50, buffer.writable, "确认一半后应空出一半")
        assertEquals(50, buffer.outstanding)

        val more = ByteArray(50) { 2 }
        assertEquals(50, buffer.write(more, 0, 50))
        assertEquals(100, buffer.outstanding)
    }

    @Test
    fun `非法确认被忽略`() {
        val buffer = SendBuffer(100)
        buffer.reset(1000)
        buffer.write(ByteArray(10), 0, 10)
        buffer.advanceSent(10)
        // 确认到还没发出去的序号之后：非法，忽略。
        assertFalse(buffer.acknowledge(1011))
        // 确认老序号：忽略。
        assertFalse(buffer.acknowledge(999))
        assertEquals(1000, buffer.una)
    }

    @Test
    fun `重传回退到 una`() {
        val buffer = SendBuffer(100)
        buffer.reset(0)
        buffer.write(ByteArray(50) { 7 }, 0, 50)
        buffer.advanceSent(50)
        assertEquals(0, buffer.pendingLength())

        assertTrue(buffer.rewindForRetransmit())
        assertEquals(50, buffer.pendingLength(), "回退后应重新有待发送数据")
        val out = ByteArray(50)
        assertEquals(50, buffer.peekPending(out, 0, 50))
        assertEquals(7, out[0].toInt())
    }

    @Test
    fun `确认后重传只发未确认部分`() {
        val buffer = SendBuffer(100)
        buffer.reset(0)
        buffer.write(ByteArray(100) { 9 }, 0, 100)
        buffer.advanceSent(100)
        assertTrue(buffer.acknowledge(60))
        assertTrue(buffer.rewindForRetransmit())
        assertEquals(40, buffer.pendingLength(), "只剩未确认的 40 字节")
    }

    @Test
    fun `缓冲满时不再写入`() {
        val buffer = SendBuffer(10)
        buffer.reset(0)
        assertEquals(10, buffer.write(ByteArray(10), 0, 10))
        assertEquals(0, buffer.write(ByteArray(5), 0, 5), "满了就不写")
    }

    @Test
    fun `跨越回绕点的序号`() {
        val buffer = SendBuffer(100)
        val start = Int.MAX_VALUE - 9
        buffer.reset(start)
        buffer.write(ByteArray(20) { 3 }, 0, 20)
        buffer.advanceSent(20)
        // 确认到回绕后的序号。
        assertTrue(buffer.acknowledge(start + 20))
        assertEquals(0, buffer.outstanding)
    }
}

/** 接收缓冲：顺序、乱序、重复、重叠。 */
class ReceiveBufferTest {

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `顺序到达直接交付`() {
        val buffer = ReceiveBuffer(1024)
        buffer.reset(100)
        assertEquals(3, buffer.receive(100, bytes(1, 2, 3), 0, 3))
        val out = ByteArray(10)
        assertEquals(3, buffer.drain(out, 0, 10))
        assertEquals(1, out[0].toInt())
        assertEquals(3, out[2].toInt())
        assertEquals(103, buffer.rcvNxt)
    }

    @Test
    fun `乱序到达先缓存等补齐`() {
        val buffer = ReceiveBuffer(1024)
        buffer.reset(100)
        // 先来第二段。
        assertEquals(0, buffer.receive(103, bytes(4, 5, 6), 0, 3), "有空洞时不交付")
        assertEquals(3, buffer.bufferedBytes())

        // 第一段补上，两段一起变连续。
        assertEquals(6, buffer.receive(100, bytes(1, 2, 3), 0, 3))
        val out = ByteArray(10)
        assertEquals(6, buffer.drain(out, 0, 10))
        assertEquals(1, out[0].toInt())
        assertEquals(6, out[5].toInt())
        assertEquals(106, buffer.rcvNxt)
    }

    @Test
    fun `重复段被忽略`() {
        val buffer = ReceiveBuffer(1024)
        buffer.reset(100)
        buffer.receive(100, bytes(1, 2, 3), 0, 3)
        buffer.drain(ByteArray(10), 0, 10)
        assertEquals(0, buffer.receive(100, bytes(1, 2, 3), 0, 3), "重复段不应推进")
        assertEquals(103, buffer.rcvNxt)
    }

    @Test
    fun `部分重叠段只取新数据`() {
        val buffer = ReceiveBuffer(1024)
        buffer.reset(100)
        buffer.receive(100, bytes(1, 2, 3), 0, 3)
        buffer.drain(ByteArray(10), 0, 10)
        // 从 102 开始，前 1 字节是旧的。
        assertEquals(2, buffer.receive(102, bytes(3, 4, 5), 0, 3))
        val out = ByteArray(10)
        assertEquals(2, buffer.drain(out, 0, 10))
        assertEquals(4, out[0].toInt())
        assertEquals(5, out[1].toInt())
        assertEquals(105, buffer.rcvNxt)
    }

    @Test
    fun `完全落在已收区间的段被丢弃`() {
        val buffer = ReceiveBuffer(1024)
        buffer.reset(100)
        buffer.receive(100, bytes(1, 2, 3, 4, 5), 0, 5)
        buffer.drain(ByteArray(10), 0, 10)
        assertEquals(0, buffer.receive(101, bytes(2, 3), 0, 2))
        assertEquals(105, buffer.rcvNxt)
    }

    @Test
    fun `多个乱序段一次补齐`() {
        val buffer = ReceiveBuffer(1024)
        buffer.reset(0)
        buffer.receive(6, bytes(7, 8), 0, 2)
        buffer.receive(3, bytes(4, 5), 0, 2)
        assertEquals(4, buffer.bufferedBytes(), "两段都在等")
        assertEquals(0, buffer.rcvNxt, "有空洞时 rcvNxt 不动")

        // [0,3) 补上后只能连通到 [0,5)，5 号字节仍是洞。
        val advanced = buffer.receive(0, bytes(1, 2, 3), 0, 3)
        assertEquals(5, advanced, "只能推进到空洞前：[0,5) 共 5 字节")
        assertEquals(5, buffer.rcvNxt)
        assertEquals(7, buffer.bufferedBytes(), "缓存占用 = 已连续未交付 5 + 乱序 2")

        // 补上 5 号字节的洞，全部连通。
        assertEquals(3, buffer.receive(5, bytes(6), 0, 1), "补洞后 [6,8) 也连上，共 3 字节")
        assertEquals(8, buffer.rcvNxt)

        val out = ByteArray(16)
        assertEquals(8, buffer.drain(out, 0, 16), "全部 8 字节都能取走")
        assertEquals(1, out[0].toInt())
        assertEquals(8, out[7].toInt())
        assertEquals(8, buffer.delivered)
    }

    @Test
    fun `空洞过大时丢弃并标记溢出`() {
        val buffer = ReceiveBuffer(16)
        buffer.reset(0)
        // 先塞一部分进缓存。
        buffer.receive(0, bytes(1, 2, 3, 4), 0, 4)
        // 再来 20 字节，超过 16 字节容量，应被丢弃并标记溢出。
        assertEquals(0, buffer.receive(100, ByteArray(20), 0, 20))
        assertTrue(buffer.overflowed, "超出容量应标记溢出")
    }

    @Test
    fun `输出缓冲不足时剩余留在原地`() {
        val buffer = ReceiveBuffer(1024)
        buffer.reset(0)
        buffer.receive(0, bytes(1, 2, 3, 4), 0, 4)
        // rcvNxt 表示"已经收到"，收到 4 字节就是 4，与上层取走多少无关。
        assertEquals(4, buffer.rcvNxt)

        val out = ByteArray(2)
        assertEquals(2, buffer.drain(out, 0, 2))
        assertEquals(1, out[0].toInt())
        assertEquals(2, out[1].toInt())
        assertEquals(2, buffer.delivered, "delivered 只推进取走的 2 字节")
        assertEquals(4, buffer.rcvNxt, "rcvNxt 不受取走影响")

        val rest = ByteArray(8)
        assertEquals(2, buffer.drain(rest, 0, 8))
        assertEquals(3, rest[0].toInt())
        assertEquals(4, rest[1].toInt())
        assertEquals(4, buffer.delivered)
    }
}
