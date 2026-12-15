package io.github.gcbond.openhc.platform.net.stack

import io.github.gcbond.openhc.platform.net.InternetChecksum
import io.github.gcbond.openhc.platform.net.Ipv4
import io.github.gcbond.openhc.platform.net.putU16be
import io.github.gcbond.openhc.platform.net.u16be
import io.github.gcbond.openhc.platform.net.tcp.TcpConnection
import io.github.gcbond.openhc.platform.net.tcp.TcpHeader
import io.github.gcbond.openhc.platform.net.tcp.TcpState
import io.github.gcbond.openhc.platform.net.tcp.TcpTuple
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 用户态协议栈的端到端测试。
 *
 * 模拟真实链路：手工构造手机发来的 IPv4+TCP 包，喂给 [UserSpaceStack]，
 * 再检查它吐出来的回包。这样能验证"手机连进来 → 握手 → 收发"整条路径，
 * 而且不需要网卡。
 */
class UserSpaceStackTest {

    private val carIp = byteArrayOf(192.toByte(), 168.toByte(), 66, 150.toByte())
    private val phoneIpBytes = byteArrayOf(192.toByte(), 168.toByte(), 66, 1)
    private val phoneIp = TcpTuple.bytesToInt(phoneIpBytes, 0)
    private val carIpInt = TcpTuple.bytesToInt(carIp, 0)

    private fun newStack(): UserSpaceStack = UserSpaceStack(
        carIp,
        UserSpaceStack.Options(sendBufferBytes = 8192, receiveBufferBytes = 8192),
    )

    /** 构造一个手机发来的 IPv4+TCP 包。 */
    private fun tcpPacket(
        sourcePort: Int,
        destinationPort: Int,
        seq: Int,
        ack: Int,
        flags: Int,
        payload: ByteArray = ByteArray(0),
        window: Int = 8192,
        mss: Int = 0,
    ): ByteArray {
        val withOptions = mss > 0 && flags and TcpHeader.FLAG_SYN != 0
        val tcpHeaderLength = if (withOptions) 28 else 20
        val tcpLength = tcpHeaderLength + payload.size
        val packet = ByteArray(Ipv4.MIN_HEADER_LENGTH + tcpLength)

        // IPv4 头。
        packet[0] = 0x45
        packet.putU16be(2, packet.size)
        packet.putU16be(6, 0x4000)
        packet[8] = 64
        packet[9] = Ipv4.PROTOCOL_TCP.toByte()
        System.arraycopy(phoneIpBytes, 0, packet, 12, 4)
        System.arraycopy(carIp, 0, packet, 16, 4)
        packet.putU16be(10, InternetChecksum.compute(packet, 0, 20))

        // TCP 头。
        val tcpOffset = Ipv4.MIN_HEADER_LENGTH
        TcpHeader.write(
            packet, tcpOffset, sourcePort, destinationPort, seq, ack, flags, window,
            mss = if (withOptions) mss else 0,
            windowScale = if (withOptions) 0 else -1,
        )
        if (payload.isNotEmpty()) System.arraycopy(payload, 0, packet, tcpOffset + tcpHeaderLength, payload.size)
        packet.putU16be(tcpOffset + 16, InternetChecksum.transport(packet, 0))
        return packet
    }

    /** 从栈吐出的包里解析出 TCP 头和数据。 */
    private class Parsed(val header: TcpHeader, val payload: ByteArray)

    private fun parse(packet: ByteArray): Parsed {
        val tcpOffset = Ipv4.headerLength(packet, 0)
        val tcpLength = Ipv4.totalLength(packet, 0) - tcpOffset
        val header = TcpHeader.parse(packet, tcpOffset, tcpLength)
        assertNotNull(header, "回包应有合法的 TCP 头")
        val payload = ByteArray(tcpLength - header.headerLength)
        System.arraycopy(packet, tcpOffset + header.headerLength, payload, 0, payload.size)
        return Parsed(header, payload)
    }

    /** 检查包里的校验和都对。 */
    private fun assertChecksumsValid(packet: ByteArray) {
        assertTrue(
            InternetChecksum.isValid(packet, 0, Ipv4.headerLength(packet, 0)),
            "IPv4 头校验和应正确",
        )
        val tcpOffset = Ipv4.headerLength(packet, 0)
        assertTrue(transportChecksumValid(packet, tcpOffset, 16), "TCP 校验和应正确")
    }

    /**
     * 校验 TCP/UDP 的校验和（带伪首部）。
     *
     * 不能用 InternetChecksum.isValid：那是普通校验和，不含伪首部，对 TCP/UDP 永远为 false。
     * 正确做法是清零字段后重算，应等于收到的值。
     */
    private fun transportChecksumValid(packet: ByteArray, transportOffset: Int, checksumFieldOffset: Int): Boolean {
        val at = transportOffset + checksumFieldOffset
        val received = packet.u16be(at)
        packet.putU16be(at, 0)
        val computed = InternetChecksum.transport(packet, 0)
        packet.putU16be(at, received)
        return received == computed
    }

    // ---------------------------------------------------------------- 监听与握手

    @Test
    fun `没有监听时收到 SYN 回 RST`() {
        val stack = newStack()
        val syn = tcpPacket(50000, 8000, 1000, 0, TcpHeader.FLAG_SYN)
        stack.onIpv4Packet(syn, 0, syn.size, 0)

        val out = stack.takeOutboundPackets()
        assertEquals(1, out.size)
        val parsed = parse(out[0])
        assertTrue(parsed.header.rst, "应回 RST")
        assertChecksumsValid(out[0])
    }

    @Test
    fun `监听端口收到 SYN 回 SYN+ACK`() {
        val stack = newStack()
        stack.listenTcp(8000)

        val syn = tcpPacket(50000, 8000, 1000, 0, TcpHeader.FLAG_SYN, mss = 1460)
        stack.onIpv4Packet(syn, 0, syn.size, 0)

        val out = stack.takeOutboundPackets()
        assertEquals(1, out.size)
        val parsed = parse(out[0])
        assertTrue(parsed.header.syn && parsed.header.ackFlag, "应回 SYN+ACK")
        assertEquals(8000, parsed.header.sourcePort)
        assertEquals(50000, parsed.header.destinationPort)
        assertEquals(1001, parsed.header.ack, "确认对方的 SYN")
        assertChecksumsValid(out[0])
    }

    @Test
    fun `完整握手后连接可被 accept`() {
        val stack = newStack()
        stack.listenTcp(8000)

        // 1. 手机发 SYN。
        val syn = tcpPacket(50000, 8000, 1000, 0, TcpHeader.FLAG_SYN, mss = 1460)
        stack.onIpv4Packet(syn, 0, syn.size, 0)
        val synAck = parse(stack.takeOutboundPackets().single())
        assertNull(stack.acceptTcp(), "握手没完成时不该能 accept")

        // 2. 手机回 ACK，确认我们的 SYN。
        val ack = tcpPacket(50000, 8000, 1001, synAck.header.seq + 1, TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(ack, 0, ack.size, 10)

        val connection = stack.acceptTcp()
        assertNotNull(connection, "握手完成后应能 accept")
        assertEquals(TcpState.ESTABLISHED, connection.state)
        assertEquals(1, stack.connectionCount())
    }

    // ---------------------------------------------------------------- 数据收发

    /** 把栈推进到有一条已建立的连接，返回它。 */
    private fun established(stack: UserSpaceStack, serverPort: Int = 8000, clientPort: Int = 50000): TcpConnection {
        stack.listenTcp(serverPort)
        val syn = tcpPacket(clientPort, serverPort, 1000, 0, TcpHeader.FLAG_SYN, mss = 1460)
        stack.onIpv4Packet(syn, 0, syn.size, 0)
        val synAck = parse(stack.takeOutboundPackets().single())
        val ack = tcpPacket(clientPort, serverPort, 1001, synAck.header.seq + 1, TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(ack, 0, ack.size, 10)
        return stack.acceptTcp()!!
    }

    @Test
    fun `收到手机数据后能读到`() {
        val stack = newStack()
        val connection = established(stack)

        val data = byteArrayOf(11, 22, 33, 44)
        val packet = tcpPacket(50000, 8000, 1001, 1001, TcpHeader.FLAG_ACK, data)
        stack.onIpv4Packet(packet, 0, packet.size, 20)

        val buffer = ByteArray(16)
        assertEquals(4, connection.read(buffer))
        assertEquals(11, buffer[0].toInt())
        assertEquals(44, buffer[3].toInt())
    }

    @Test
    fun `收到的数据会回 ACK`() {
        val stack = newStack()
        established(stack)

        val data = byteArrayOf(1, 2, 3)
        val packet = tcpPacket(50000, 8000, 1001, 1001, TcpHeader.FLAG_ACK, data)
        stack.onIpv4Packet(packet, 0, packet.size, 20)

        val out = stack.takeOutboundPackets()
        assertEquals(1, out.size)
        val parsed = parse(out[0])
        assertTrue(parsed.header.ackFlag)
        assertEquals(1004, parsed.header.ack, "确认号 = 1001 + 3")
        assertChecksumsValid(out[0])
    }

    @Test
    fun `本机写数据后能发出合法包`() {
        val stack = newStack()
        val connection = established(stack)

        val payload = ByteArray(100) { it.toByte() }
        assertEquals(100, stack.writeTcp(connection.tuple, payload, 0, 100, 30))

        val out = stack.takeOutboundPackets()
        assertEquals(1, out.size)
        val parsed = parse(out[0])
        assertEquals(100, parsed.payload.size)
        assertEquals(0, parsed.payload[0].toInt())
        assertEquals(99, parsed.payload[99].toInt())
        assertChecksumsValid(out[0])
    }

    @Test
    fun `数据超过 MSS 会分成多个包`() {
        val stack = UserSpaceStack(
            carIp,
            UserSpaceStack.Options(sendBufferBytes = 8192, receiveBufferBytes = 8192, mss = 1000),
        )
        val connection = established(stack)

        stack.writeTcp(connection.tuple, ByteArray(2500), 0, 2500, 30)
        val out = stack.takeOutboundPackets()
        // MSS=1000：2500 → 1000 + 1000 + 500。
        assertEquals(3, out.size)
        assertEquals(1000, parse(out[0]).payload.size)
        assertEquals(1000, parse(out[1]).payload.size)
        assertEquals(500, parse(out[2]).payload.size)
        out.forEach { assertChecksumsValid(it) }
    }

    // ---------------------------------------------------------------- 挥手

    @Test
    fun `手机发 FIN 后连接进入 CLOSE_WAIT`() {
        val stack = newStack()
        val connection = established(stack)

        val fin = tcpPacket(50000, 8000, 1001, 1001, TcpHeader.FLAG_FIN or TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(fin, 0, fin.size, 20)

        assertEquals(TcpState.CLOSE_WAIT, connection.state)
        val parsed = parse(stack.takeOutboundPackets().single())
        assertEquals(1002, parsed.header.ack, "FIN 占一个序号")
    }

    @Test
    fun `本机关闭后连接最终被回收`() {
        val stack = newStack()
        val connection = established(stack)

        stack.closeTcp(connection.tuple, 20)
        stack.takeOutboundPackets()

        // 手机确认 FIN。
        val ack = tcpPacket(50000, 8000, 1001, 1002, TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(ack, 0, ack.size, 30)

        // 手机也发 FIN。
        val fin = tcpPacket(50000, 8000, 1001, 1002, TcpHeader.FLAG_FIN or TcpHeader.FLAG_ACK)
        stack.onIpv4Packet(fin, 0, fin.size, 40)

        // TIME_WAIT 到期后连接被回收。
        stack.onTick(40 + 60_000)
        assertEquals(0, stack.connectionCount(), "TIME_WAIT 到期后连接应被回收")
    }

    // ---------------------------------------------------------------- UDP

    @Test
    fun `绑定的 UDP 端口能收到数据报`() {
        val stack = newStack()
        stack.bindUdp(9000)
        assertEquals(9000, stack.boundUdpPort())

        // 构造手机发来的 UDP 包。
        val payload = byteArrayOf(7, 8, 9)
        val udpLength = 8 + payload.size
        val packet = ByteArray(Ipv4.MIN_HEADER_LENGTH + udpLength)
        packet[0] = 0x45
        packet.putU16be(2, packet.size)
        packet[9] = Ipv4.PROTOCOL_UDP.toByte()
        packet[8] = 64
        System.arraycopy(phoneIpBytes, 0, packet, 12, 4)
        System.arraycopy(carIp, 0, packet, 16, 4)
        packet.putU16be(10, InternetChecksum.compute(packet, 0, 20))

        val udpOffset = Ipv4.MIN_HEADER_LENGTH
        packet.putU16be(udpOffset, 55000)
        packet.putU16be(udpOffset + 2, 9000)
        packet.putU16be(udpOffset + 4, udpLength)
        System.arraycopy(payload, 0, packet, udpOffset + 8, payload.size)
        packet.putU16be(udpOffset + 6, InternetChecksum.transport(packet, 0))

        stack.onIpv4Packet(packet, 0, packet.size, 0)

        val datagrams = stack.takeDatagrams()
        assertEquals(1, datagrams.size)
        assertEquals(55000, datagrams[0].sourcePort)
        assertEquals(9000, datagrams[0].destinationPort)
        assertTrue(payload.contentEquals(datagrams[0].payload))
    }

    @Test
    fun `发 UDP 数据报产生合法包`() {
        val stack = newStack()
        stack.bindUdp(9000)
        stack.sendUdp(phoneIp, 55000, 9000, byteArrayOf(1, 2, 3))

        val out = stack.takeOutboundPackets()
        assertEquals(1, out.size)
        val packet = out[0]
        assertEquals(Ipv4.PROTOCOL_UDP, Ipv4.protocol(packet, 0))
        val udpOffset = Ipv4.headerLength(packet, 0)
        assertEquals(9000, packet[udpOffset].toInt() and 0xFF shl 8 or (packet[udpOffset + 1].toInt() and 0xFF))
        assertTrue(transportChecksumValid(packet, udpOffset, 6), "UDP 校验和应正确")
    }

    // ---------------------------------------------------------------- 异常

    @Test
    fun `校验和错误的包被丢弃`() {
        val stack = newStack()
        stack.listenTcp(8000)

        val syn = tcpPacket(50000, 8000, 1000, 0, TcpHeader.FLAG_SYN, mss = 1460)
        // 破坏 TCP 校验和。
        syn[syn.size - 1] = (syn[syn.size - 1].toInt() xor 0xFF).toByte()
        stack.onIpv4Packet(syn, 0, syn.size, 0)

        assertTrue(stack.takeOutboundPackets().isEmpty(), "校验和错的包不该有回应")
    }

    @Test
    fun `连接数上限生效`() {
        val stack = UserSpaceStack(carIp, UserSpaceStack.Options(maxConnections = 2))
        stack.listenTcp(8000)

        // 建两条连接。
        repeat(2) { index ->
            val clientPort = 50000 + index
            val syn = tcpPacket(clientPort, 8000, 1000, 0, TcpHeader.FLAG_SYN, mss = 1460)
            stack.onIpv4Packet(syn, 0, syn.size, 0)
            val synAck = parse(stack.takeOutboundPackets().single())
            val ack = tcpPacket(clientPort, 8000, 1001, synAck.header.seq + 1, TcpHeader.FLAG_ACK)
            stack.onIpv4Packet(ack, 0, ack.size, 10)
        }
        assertEquals(2, stack.connectionCount())

        // 主动连接应该被拒绝。
        assertNull(stack.connectTcp(phoneIp, 9999, 20), "连接数满了不该再建")
    }
}
