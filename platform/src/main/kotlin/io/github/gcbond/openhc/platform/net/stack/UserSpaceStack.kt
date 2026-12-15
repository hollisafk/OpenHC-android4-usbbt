package io.github.gcbond.openhc.platform.net.stack

import io.github.gcbond.openhc.platform.net.InternetChecksum
import io.github.gcbond.openhc.platform.net.Ipv4
import io.github.gcbond.openhc.platform.net.putU16be
import io.github.gcbond.openhc.platform.net.tcp.TcpConnection
import io.github.gcbond.openhc.platform.net.tcp.TcpHeader
import io.github.gcbond.openhc.platform.net.tcp.TcpState
import io.github.gcbond.openhc.platform.net.tcp.TcpTuple
import io.github.gcbond.openhc.platform.net.u16be
import io.github.gcbond.openhc.platform.net.u8
import java.util.Random

/**
 * 用户态 TCP/UDP 协议栈。
 *
 * ## 为什么需要它
 *
 * 普通安卓应用没有 `CAP_NET_ADMIN`，**不能给网卡配 IP 地址**（`ip addr add` 会 Permission denied，
 * 在 rk3399 上实测确认）。而 HiCar 协议要求车机在 USB 网卡上有 `192.168.66.150` 这个地址，
 * 手机才会把 TCP 连过来。
 *
 * 官方做法是用 `VpnService` 建一块 TUN 网卡（地址由自己定，绕开权限限制），
 * 但部分安卓 4 车机的系统里没有可用的 VPN 授权页、或 libcore 里没有 `Os` 接口，这条路走不通。
 *
 * 本类的思路是**彻底绕开内核网络栈**：
 * ```
 * USB 网卡 → 原始以太网帧 → 本类解析 ARP/IP → 自己实现 TCP 状态机 → 数据交给协议层
 * ```
 * 我们在用户态假装自己是一台主机，ARP 自己答、TCP 握手自己完成。
 * 内核完全不知情，也就不需要任何特权。
 *
 * ## 分层
 * - [EthernetEndpoint] 负责 ARP 应答、MAC 学习、IPv4 校验；
 * - 本类负责把 IPv4 包分派到 TCP/UDP、维护连接表、加 IP 头后交回去发；
 * - [TcpConnection] 负责单条连接的状态机。
 *
 * ## 线程
 * **单线程**。所有方法必须由同一个线程串行调用（USB 收发的线程）。内部不加锁。
 */
class UserSpaceStack(
    /** 车机的 IPv4 地址（4 字节），例如 192.168.66.150。 */
    carAddress: ByteArray,
    private val options: Options = Options(),
) {

    class Options(
        /** 一条连接发送缓冲的默认大小。 */
        val sendBufferBytes: Int = 64 * 1024,
        /** 一条连接接收缓冲的默认大小。 */
        val receiveBufferBytes: Int = 64 * 1024,
        /** 本机通告的 MSS。 */
        val mss: Int = 1460,
        /** 最多同时存在的连接数（防止手机开太多把内存吃光）。 */
        val maxConnections: Int = 64,
        /** 监听积压上限。 */
        val maxBacklog: Int = 16,
    )

    /** 监听中的端口。 */
    private class Listener(val port: Int, val backlog: Int) {
        /** 已经完成握手、等上层接走的连接。 */
        val pending = ArrayDeque<TcpConnection>()
    }

    /** 一条 UDP 绑定的端口。 */
    private class UdpBinding(val port: Int)

    /** 收到的 UDP 数据报。 */
    class Datagram(
        val sourceAddress: Int,
        val sourcePort: Int,
        val destinationPort: Int,
        val payload: ByteArray,
    )

    private val carAddressInt = TcpTuple.bytesToInt(carAddress, 0)
    private val carAddressBytes = carAddress.copyOf()

    /** 所有 TCP 连接，键是四元组。 */
    private val connections = LinkedHashMap<TcpTuple, TcpConnection>()

    /** 监听端口 → 监听器。 */
    private val listeners = LinkedHashMap<Int, Listener>()

    /** UDP 绑定端口 → 绑定。 */
    private val udpBindings = LinkedHashMap<Int, UdpBinding>()

    /** 收到但还没被上层取走的 UDP 数据报。 */
    private val inboundDatagrams = ArrayList<Datagram>()

    /** 待发出的 IPv4 包（已含 IP 头，还没加以太网头）。 */
    private val outboundPackets = ArrayList<ByteArray>()

    /** 已经建立、等上层接走的连接（服务端被动打开完成的）。 */
    private val acceptQueue = ArrayList<TcpConnection>()

    /** 随机数发生器，用来产生初始序号（ISS）。 */
    private val random = Random()

    /** 上一条连接被关闭时，上层需要知道的四元组。 */
    private val closedTuples = ArrayList<TcpTuple>()

    /** 已关闭连接的原因，和 [closedTuples] 一一对应；[takeClosedConnections] 取走后清掉。 */
    private val closeReasons = HashMap<TcpTuple, String>()

    /** 自动分配临时端口的游标。 */
    private var ephemeralPort = 49152

    // ------------------------------------------------------------------ 上层接口

    /**
     * 在 [port] 上监听 TCP，返回实际监听的端口。
     *
     * [port] 为 0 时由本栈分配一个临时端口（与内核 `bind(0)` 的语义一致）：
     * 会话里的 AUTH / DMSDP / 麦克风监听都是这么开的，必须把实际端口回报给会话。
     */
    fun listenTcp(port: Int): Int {
        require(port in 0..65535) { "端口非法: $port" }
        val actual = if (port == 0) allocateEphemeralPort() else port
        if (!listeners.containsKey(actual)) listeners[actual] = Listener(actual, options.maxBacklog)
        return actual
    }

    /** 停止监听。已建立的连接不受影响。 */
    fun stopListening(port: Int) {
        listeners.remove(port)
    }

    /** 绑一个 UDP 端口，收到的数据报通过 [takeDatagrams] 取。返回实际绑上的端口。 */
    fun bindUdp(port: Int): Int {
        require(port in 0..65535) { "端口非法: $port" }
        val actual = if (port == 0) allocateEphemeralPort() else port
        udpBindings[actual] = UdpBinding(actual)
        return actual
    }

    /** 实际绑上的 UDP 端口（`bindUdp(0)` 时由本栈分配）。 */
    fun boundUdpPort(): Int = udpBindings.keys.lastOrNull() ?: 0

    /**
     * 主动连接对方 [address]:[port]。
     *
     * 返回新连接；连不上（连接数满）时返回 null。连接是异步建立的，用 [stateOf] 查状态。
     */
    fun connectTcp(address: Int, port: Int, nowMillis: Long): TcpConnection? {
        if (connections.size >= options.maxConnections) return null
        val localPort = allocateEphemeralPort()
        val tuple = TcpTuple(carAddressInt, localPort, address, port)
        val connection = TcpConnection(tuple, random.nextInt(), connectionOptions())
        connection.listen()
        connection.connect(nowMillis)
        connections[tuple] = connection
        return connection
    }

    /**
     * 往一条连接里写数据。
     *
     * 数据先进连接的发送缓冲，然后立刻被切成段搬进本栈的待发队列（[takeOutboundPackets] 取）。
     * 返回实际被接受的字节数（发送缓冲满时会小于 [length]）。
     */
    fun writeTcp(tuple: TcpTuple, data: ByteArray, offset: Int, length: Int, nowMillis: Long): Int {
        val connection = connections[tuple] ?: return 0
        val accepted = connection.write(data, offset, length, nowMillis)
        if (accepted > 0) flushConnection(connection, nowMillis)
        return accepted
    }

    /** 上层关闭一条连接的写方向（发 FIN）。 */
    fun closeTcp(tuple: TcpTuple, nowMillis: Long) {
        val connection = connections[tuple] ?: return
        connection.close(nowMillis)
        flushConnection(connection, nowMillis)
    }

    /** 取走一个已经完成握手的入向连接（没有时返回 null）。 */
    fun acceptTcp(): TcpConnection? = if (acceptQueue.isEmpty()) null else acceptQueue.removeAt(0)

    /** 取走收到的 UDP 数据报。 */
    fun takeDatagrams(): List<Datagram> {
        if (inboundDatagrams.isEmpty()) return emptyList()
        val copy = ArrayList(inboundDatagrams)
        inboundDatagrams.clear()
        return copy
    }

    /** 取走待发出的 IPv4 包。 */
    fun takeOutboundPackets(): List<ByteArray> {
        if (outboundPackets.isEmpty()) return emptyList()
        val copy = ArrayList(outboundPackets)
        outboundPackets.clear()
        return copy
    }

    /** 一条已经关闭的连接：四元组 + 为什么关（排查「连上一会儿自己断」时唯一能看的东西）。 */
    class ClosedConnection(val tuple: TcpTuple, val reason: String)

    /**
     * 取走已关闭的连接（上层据此通知应用"对端关了"）。
     *
     * 带上 [TcpConnection.endReason]：RST、重传耗尽、挥手完成、TIME_WAIT 到期，四种原因的处理完全不同，
     * 只记「关了一条」等于没记。
     */
    fun takeClosedConnections(): List<ClosedConnection> {
        if (closedTuples.isEmpty()) return emptyList()
        val copy = ArrayList<ClosedConnection>(closedTuples.size)
        for (tuple in closedTuples) {
            copy.add(ClosedConnection(tuple, closeReasons.remove(tuple) ?: "原因未知"))
        }
        closedTuples.clear()
        return copy
    }

    /** 按四元组取连接（用于读写数据）。 */
    fun connectionByTuple(tuple: TcpTuple): TcpConnection? = connections[tuple]

    /** 查一条连接的状态。 */
    fun stateOf(tuple: TcpTuple): TcpState? = connections[tuple]?.state

    /** 当前连接数。 */
    fun connectionCount(): Int = connections.size

    // ------------------------------------------------------------------ 收包

    /**
     * 处理一个从手机收到的 IPv4 包。`packet[offset, offset+length)` 是完整的 IPv4 包。
     *
     * 调用方（[EthernetEndpoint]）已经确认目的地址是本机、包完整、校验和正确。
     */
    fun onIpv4Packet(packet: ByteArray, offset: Int, length: Int, nowMillis: Long) {
        when (Ipv4.protocol(packet, offset)) {
            Ipv4.PROTOCOL_TCP -> onTcpSegment(packet, offset, length, nowMillis)
            Ipv4.PROTOCOL_UDP -> onUdpDatagram(packet, offset, length)
            else -> Unit // ICMP 等不需要处理。
        }
    }

    private fun onTcpSegment(packet: ByteArray, ipOffset: Int, ipLength: Int, now: Long) {
        val headerLength = Ipv4.headerLength(packet, ipOffset)
        val segmentOffset = ipOffset + headerLength
        val segmentLength = Ipv4.totalLength(packet, ipOffset) - headerLength
        if (segmentLength < TcpHeader.MIN_HEADER_LENGTH) return

        // 校验和不对的段直接丢（可能被篡改或传输损坏）。
        // 注意 TCP 用的是**带伪首部**的校验和，不能直接用 isValid（那是普通校验和）。
        if (!tcpChecksumValid(packet, ipOffset, segmentOffset, segmentLength)) return

        val header = TcpHeader.parse(packet, segmentOffset, segmentLength) ?: return
        val sourceAddress = TcpTuple.bytesToInt(packet, Ipv4.sourceAt(ipOffset))
        val destinationAddress = TcpTuple.bytesToInt(packet, Ipv4.destinationAt(ipOffset))
        val tuple = TcpTuple(destinationAddress, header.destinationPort, sourceAddress, header.sourcePort)

        val existing = connections[tuple]
        if (existing != null) {
            if (!existing.onSegment(packet, segmentOffset, segmentLength, now)) {
                connections.remove(tuple)
                closedTuples.add(tuple)
                closeReasons[tuple] = existing.endReason
            }
            flushConnection(existing, now)
            return
        }

        // 没有这条连接：可能是新连接（SYN），也可能是对已关闭连接的重传。
        val listener = listeners[header.destinationPort]
        if (listener == null) {
            // 没有监听：回 RST 让对面别再等。
            sendReset(tuple, header, now)
            return
        }
        if (!header.syn || header.ackFlag) {
            // 不是 SYN：没有对应连接，回 RST。
            sendReset(tuple, header, now)
            return
        }
        if (listener.pending.size >= listener.backlog) return // 积压满了，丢弃（对方会重试）。

        // 新连接：建状态机，喂这个 SYN。
        val connection = TcpConnection(tuple, random.nextInt(), connectionOptions())
        connection.listen()
        connections[tuple] = connection
        if (!connection.onSegment(packet, segmentOffset, segmentLength, now)) {
            connections.remove(tuple)
            closedTuples.add(tuple)
            closeReasons[tuple] = connection.endReason
            return
        }
        flushConnection(connection, now)
    }

    private fun onUdpDatagram(packet: ByteArray, ipOffset: Int, ipLength: Int) {
        val headerLength = Ipv4.headerLength(packet, ipOffset)
        val offset = ipOffset + headerLength
        val total = Ipv4.totalLength(packet, ipOffset) - headerLength
        if (total < 8) return
        if (!udpChecksumValid(packet, ipOffset, offset, total)) return

        val sourcePort = packet.u16be(offset)
        val destinationPort = packet.u16be(offset + 2)
        val udpLength = packet.u16be(offset + 4)
        if (udpLength < 8 || udpLength > total) return
        if (!udpBindings.containsKey(destinationPort)) return

        val payload = ByteArray(udpLength - 8)
        System.arraycopy(packet, offset + 8, payload, 0, payload.size)
        inboundDatagrams.add(
            Datagram(
                sourceAddress = TcpTuple.bytesToInt(packet, Ipv4.sourceAt(ipOffset)),
                sourcePort = sourcePort,
                destinationPort = destinationPort,
                payload = payload,
            ),
        )
    }

    // ------------------------------------------------------------------ 发包

    /** 把一条连接产生的待发段全部包成 IP 包排进待发队列。 */
    private fun flushConnection(connection: TcpConnection, now: Long) {
        val segments = connection.takeOutgoing()
        if (segments.isEmpty()) {
            maybeAccept(connection)
            return
        }
        for (segment in segments) {
            val packet = buildTcpPacket(connection.tuple, segment)
            if (packet != null) outboundPackets.add(packet)
        }
        maybeAccept(connection)
    }

    /** 连接刚完成握手就交给上层的 accept 队列。 */
    private fun maybeAccept(connection: TcpConnection) {
        if (connection.state != TcpState.ESTABLISHED) return
        if (acceptQueue.contains(connection)) return
        // 只把被动打开（监听侧）的连接交给 accept；主动连接的由调用方自己持有。
        val listener = listeners[connection.tuple.localPort] ?: return
        if (!connection.listenedPassively) return
        acceptQueue.add(connection)
        listener.pending.add(connection)
    }

    /** 构造一个完整的 IPv4+TCP 包。 */
    private fun buildTcpPacket(tuple: TcpTuple, segment: TcpConnection.OutgoingSegment): ByteArray? {
        val headerLength = if (segment.flags and TcpHeader.FLAG_SYN != 0) 28 else 20
        val totalLength = headerLength + segment.payloadLength
        val packet = ByteArray(Ipv4.MIN_HEADER_LENGTH + totalLength)
        // IPv4 的总长度字段是「头 + 载荷」，不是只有载荷。
        writeIpv4Header(
            packet, 0, Ipv4.MIN_HEADER_LENGTH + totalLength,
            Ipv4.PROTOCOL_TCP, tuple.localAddress, tuple.remoteAddress,
        )

        val tcpOffset = Ipv4.MIN_HEADER_LENGTH
        TcpHeader.write(
            packet, tcpOffset,
            sourcePort = tuple.localPort,
            destinationPort = tuple.remotePort,
            seq = segment.seq,
            ack = segment.ack,
            flags = segment.flags,
            window = receiveWindowFor(tuple),
            mss = if (segment.flags and TcpHeader.FLAG_SYN != 0) options.mss else 0,
            windowScale = if (segment.flags and TcpHeader.FLAG_SYN != 0) 0 else -1,
        )
        if (segment.payloadLength > 0) {
            System.arraycopy(segment.payload, 0, packet, tcpOffset + headerLength, segment.payloadLength)
        }
        // 算 TCP 校验和。
        packet.putU16be(tcpOffset + 16, InternetChecksum.transport(packet, 0))
        return packet
    }

    /** 这条连接该通告的接收窗口。 */
    private fun receiveWindowFor(tuple: TcpTuple): Int {
        val connection = connections[tuple] ?: return options.receiveBufferBytes
        // 通告剩余空间：缓冲总大小减去已收到未取走的数据。
        val used = connection.bufferedForWindow()
        return (options.receiveBufferBytes - used).coerceIn(0, 65535)
    }

    /** 发一个 RST。 */
    private fun sendReset(tuple: TcpTuple, header: TcpHeader, now: Long) {
        val packet = if (header.ackFlag) {
            buildTcpPacket(tuple, TcpConnection.OutgoingSegment(header.ack, 0, TcpHeader.FLAG_RST, EMPTY, 0))
        } else {
            buildTcpPacket(
                tuple,
                TcpConnection.OutgoingSegment(
                    0,
                    header.seq + header.payloadLengthForReset(),
                    TcpHeader.FLAG_RST or TcpHeader.FLAG_ACK,
                    EMPTY,
                    0,
                ),
            )
        }
        if (packet != null) outboundPackets.add(packet)
    }

    /** 经一条已绑定的 UDP 端口发数据报。 */
    fun sendUdp(destinationAddress: Int, destinationPort: Int, sourcePort: Int, payload: ByteArray) {
        val total = 8 + payload.size
        val packet = ByteArray(Ipv4.MIN_HEADER_LENGTH + total)
        writeIpv4Header(packet, 0, Ipv4.MIN_HEADER_LENGTH + total, Ipv4.PROTOCOL_UDP, carAddressInt, destinationAddress)
        val offset = Ipv4.MIN_HEADER_LENGTH
        packet.putU16be(offset, sourcePort)
        packet.putU16be(offset + 2, destinationPort)
        packet.putU16be(offset + 4, total)
        packet.putU16be(offset + 6, 0)
        System.arraycopy(payload, 0, packet, offset + 8, payload.size)
        packet.putU16be(offset + 6, InternetChecksum.transport(packet, 0))
        outboundPackets.add(packet)
    }

    /** 写 IPv4 头（20 字节，无选项）并算头校验和。 */
    private fun writeIpv4Header(
        packet: ByteArray, offset: Int, totalLength: Int, protocol: Int, source: Int, destination: Int,
    ) {
        packet[offset] = 0x45 // 版本 4，头长 5×4=20
        packet[offset + 1] = 0
        packet.putU16be(offset + 2, totalLength)
        packet.putU16be(offset + 4, 0) // 标识
        packet.putU16be(offset + 6, 0x4000) // 不分片
        packet[offset + 8] = 64 // TTL
        packet[offset + 9] = protocol.toByte()
        packet.putU16be(offset + 10, 0) // 校验和先填 0
        putInt(packet, offset + 12, source)
        putInt(packet, offset + 16, destination)
        packet.putU16be(offset + 10, InternetChecksum.compute(packet, offset, Ipv4.MIN_HEADER_LENGTH))
    }

    // ------------------------------------------------------------------ 定时

    /** 所有连接里最早的超时时刻。上层用它决定多久调一次 [onTick]。 */
    fun nextTimeoutMillis(): Long? = connections.values.mapNotNull { it.nextTimeoutMillis() }.minOrNull()

    /** 定时推进：超时重传、TIME_WAIT 到期。 */
    fun onTick(nowMillis: Long) {
        if (connections.isEmpty()) return
        val dead = ArrayList<TcpTuple>()
        for ((tuple, connection) in connections) {
            if (!connection.onTimeout(nowMillis)) {
                dead.add(tuple)
                closeReasons[tuple] = connection.endReason
            } else {
                flushConnection(connection, nowMillis)
            }
        }
        for (tuple in dead) {
            connections.remove(tuple)
            closedTuples.add(tuple)
        }
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 校验 TCP 段的校验和。
     *
     * TCP 的校验和覆盖**伪首部**（源/目的地址、协议号、长度），所以不能用普通校验和函数。
     * [InternetChecksum.transport] 算的是"校验和字段为 0 时应该填的值"；
     * 把字段清零重算一遍，结果应正好等于收到的值。
     */
    private fun tcpChecksumValid(packet: ByteArray, ipOffset: Int, segmentOffset: Int, segmentLength: Int): Boolean {
        val checksumAt = segmentOffset + 16
        if (checksumAt + 2 > segmentOffset + segmentLength) return false
        val received = packet.u16be(checksumAt)
        packet.putU16be(checksumAt, 0)
        val computed = InternetChecksum.transport(packet, ipOffset)
        packet.putU16be(checksumAt, received)
        return received == computed
    }

    /** 校验 UDP 校验和（同样带伪首部）。校验和为 0 表示发送方没算，按 RFC 768 视为不校验。 */
    private fun udpChecksumValid(packet: ByteArray, ipOffset: Int, offset: Int, total: Int): Boolean {
        val checksumAt = offset + 6
        if (checksumAt + 2 > offset + total) return false
        val received = packet.u16be(checksumAt)
        if (received == 0) return true
        packet.putU16be(checksumAt, 0)
        val computed = InternetChecksum.transport(packet, ipOffset)
        packet.putU16be(checksumAt, received)
        return received == computed
    }

    private fun connectionOptions(): TcpConnection.Options = TcpConnection.Options(
        sendBufferBytes = options.sendBufferBytes,
        receiveBufferBytes = options.receiveBufferBytes,
        mss = options.mss,
    )

    private fun allocateEphemeralPort(): Int {
        var attempts = 0
        while (attempts < 1000) {
            val port = ephemeralPort
            ephemeralPort = if (ephemeralPort >= 65535) 49152 else ephemeralPort + 1
            // 已被连接、监听或 UDP 绑定占用的端口不能再用（否则会串到别人的监听上）。
            val used = connections.keys.any { it.localPort == port } ||
                listeners.containsKey(port) ||
                udpBindings.containsKey(port)
            if (!used) return port
            attempts++
        }
        return ephemeralPort
    }

    private fun putInt(data: ByteArray, offset: Int, value: Int) {
        data[offset] = (value ushr 24).toByte()
        data[offset + 1] = (value ushr 16).toByte()
        data[offset + 2] = (value ushr 8).toByte()
        data[offset + 3] = value.toByte()
    }

    companion object {
        private val EMPTY = ByteArray(0)
    }
}

/** RST 时用的 payload 长度（这里恒为 0，保留以便表达意图）。 */
private fun TcpHeader.payloadLengthForReset(): Int = 0
