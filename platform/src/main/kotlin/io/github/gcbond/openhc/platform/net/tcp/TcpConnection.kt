package io.github.gcbond.openhc.platform.net.tcp

/**
 * TCP 连接状态（RFC 793）。本栈只实现车机侧需要的子集。
 *
 * 车机主要是**服务端**（手机连进来）：LISTEN → SYN_RECEIVED → ESTABLISHED。
 * 车机主动连手机（投屏的 RTSP/视频/回控连接）走 SYN_SENT。
 */
enum class TcpState {
    /** 监听中，还没收到 SYN。 */
    LISTEN,

    /** 已发 SYN，等对方 SYN+ACK。 */
    SYN_SENT,

    /** 收到 SYN、回了 SYN+ACK，等对方的 ACK。 */
    SYN_RECEIVED,

    /** 连接已建立，可以收发。 */
    ESTABLISHED,

    /** 本机发了 FIN，等对方的 ACK。 */
    FIN_WAIT_1,

    /** 本机 FIN 已被确认，等对方的 FIN。 */
    FIN_WAIT_2,

    /** 对方先发了 FIN，本机已确认，但本机还没关（应用还要读完数据）。 */
    CLOSE_WAIT,

    /** 本机在 CLOSE_WAIT 之后也发了 FIN，等它被确认。 */
    LAST_ACK,

    /** 双方都发完 FIN，等 2MSL 超时后彻底关闭。 */
    TIME_WAIT,

    /** 连接已关闭。 */
    CLOSED;

    /** 是否还能收发数据。 */
    val canTransfer: Boolean get() = this == ESTABLISHED || this == CLOSE_WAIT
}

/** 一条 TCP 连接的四元组。地址用 Int 存（网络序 4 字节按大端读成一个 Int）。 */
data class TcpTuple(
    val localAddress: Int,
    val localPort: Int,
    val remoteAddress: Int,
    val remotePort: Int,
) {
    override fun toString(): String =
        "${TcpTuple.formatAddress(localAddress)}:$localPort→${TcpTuple.formatAddress(remoteAddress)}:$remotePort"

    companion object {
        fun formatAddress(address: Int): String =
            "${address ushr 24 and 0xFF}.${address ushr 16 and 0xFF}.${address ushr 8 and 0xFF}.${address and 0xFF}"

        fun bytesToInt(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)
    }
}

/**
 * 一条 TCP 连接的状态机。
 *
 * 职责：
 * - 处理收到的段（握手、数据、ACK、FIN、RST）；
 * - 生成要回给对方的段（SYN+ACK、ACK、数据、FIN、RST）；
 * - 维护发送缓冲、接收缓冲、窗口、超时重传。
 *
 * **不做 I/O**：所有要发出去的段都写进待发列表，由上层（UserSpaceStack）加 IP 头、以太网头后发出。
 * 所以本类能在纯单元测试里跑完整握手和数据流，不需要真网卡。
 *
 * **序号规则（最容易出错的地方）**：
 * - SYN 和 FIN 各占一个序号，必须推进发送缓冲的 nxt/end（[SendBuffer.reserveSequence]）；
 * - 收到对方 SYN 后 `rcvNxt` 是 `seq + 1`，收到 FIN 后同理；
 * - 已发出的数据只有在被 ACK 之后才能从发送缓冲里丢掉。
 *
 * 线程：**不加锁**。所有方法由上层在同一线程上串行调用。
 */
class TcpConnection(
    val tuple: TcpTuple,
    /** 本机初始序号。生产用随机数，测试给固定值以便断言。 */
    private val iss: Int,
    private val options: Options = Options(),
) {

    class Options(
        val sendBufferBytes: Int = 64 * 1024,
        val receiveBufferBytes: Int = 64 * 1024,
        /** 本机通告的 MSS。以太网 MTU 1500 - IP 20 - TCP 20 = 1460。 */
        val mss: Int = 1460,
        val initialRtoMillis: Long = 1_000,
        val maxRtoMillis: Long = 8_000,
        val maxRetransmits: Int = 8,
        /** TIME_WAIT 保持时间。真实 TCP 是 2MSL=60 秒，这里够用即可。 */
        val timeWaitMillis: Long = 30_000,
    )

    var state: TcpState = TcpState.LISTEN
        private set

    private val sendBuffer = SendBuffer(options.sendBufferBytes)
    private val receiveBuffer = ReceiveBuffer(options.receiveBufferBytes)

    /** 对方通告的窗口（发送时不能超过它）。 */
    private var sendWindow: Int = 0

    /** 对方通告的窗口缩放因子。 */
    private var sendWindowScale: Int = 0

    /** 对端最大段长。 */
    private var sendMss: Int = options.mss

    /** 上次收到对方数据的时间（毫秒）。 */
    var lastReceiveAtMillis: Long = 0
        private set

    private var retransmitAtMillis: Long? = null
    private var currentRto: Long = options.initialRtoMillis
    private var retransmitCount = 0
    private var timeWaitUntilMillis: Long = 0

    private var localFinSent = false
    private var localFinSeq = 0
    private var closeRequested = false

    private val out = ArrayList<OutgoingSegment>()
    private val inbound = ArrayList<ByteArray>()

    var finished = false
        private set

    var endReason: String = ""
        private set

    /** 本机是否已发出 FIN。 */
    val finSent: Boolean get() = localFinSent

    /** 是否是被动打开（从 LISTEN 收 SYN 进来的），用于决定要不要交给上层 accept。 */
    var listenedPassively: Boolean = false
        private set

    /** 接收缓冲里已收到但还没被取走的字节数，用于计算通告窗口。 */
    fun bufferedForWindow(): Int = receiveBuffer.bufferedBytes()

    /** 对端是否已发来 FIN。 */
    val peerFinReceived: Boolean get() = state == TcpState.CLOSE_WAIT || state == TcpState.LAST_ACK ||
        state == TcpState.TIME_WAIT || (state == TcpState.FIN_WAIT_1 && peerFinArrived) ||
        (state == TcpState.FIN_WAIT_2 && peerFinArrived)

    private var peerFinArrived = false

    // ------------------------------------------------------------------ 上层接口

    /** 开始监听，等对方发 SYN。 */
    fun listen() {
        check(state == TcpState.LISTEN) { "只能从 LISTEN 开始" }
        sendBuffer.reset(iss)
        receiveBuffer.reset(0)
    }

    /** 主动连接：立刻发 SYN。 */
    fun connect(nowMillis: Long) {
        check(state == TcpState.LISTEN) { "只能从 LISTEN 开始" }
        sendBuffer.reset(iss)
        receiveBuffer.reset(0)
        state = TcpState.SYN_SENT
        val seq = sendBuffer.nxt
        // SYN 占一个序号。
        sendBuffer.reserveSequence(1)
        out.add(OutgoingSegment(seq, 0, FLAG_SYN, EMPTY, 0))
        retransmitAtMillis = nowMillis + currentRto
    }

    /** 上层写数据。返回实际被接受的字节数（可能小于 [length]，表示缓冲满）。 */
    fun write(data: ByteArray, offset: Int, length: Int, nowMillis: Long): Int {
        if (!state.canTransfer || length <= 0) return 0
        val accepted = sendBuffer.write(data, offset, length)
        if (accepted > 0) flushData(nowMillis)
        return accepted
    }

    /**
     * 上层读数据，返回读到的字节数（0 表示暂时没有）。
     *
     * 数据在 [deliverToApp] 时已经从接收缓冲搬进 [inbound] 队列，所以这里消费的是那个队列，
     * **不能再去 receiveBuffer 取**——那里已经被取空了。
     */
    fun read(out: ByteArray): Int {
        var written = 0
        while (written < out.size && inbound.isNotEmpty()) {
            val head = inbound[0]
            val count = minOf(head.size, out.size - written)
            System.arraycopy(head, 0, out, written, count)
            written += count
            if (count == head.size) {
                inbound.removeAt(0)
            } else {
                inbound[0] = head.copyOfRange(count, head.size)
            }
        }
        return written
    }

    /** 还有多少已收到但没被上层取走的字节（接收缓冲 + 已交付队列）。 */
    fun availableToRead(): Int = Seq.minus(receiveBuffer.rcvNxt, receiveBuffer.delivered)

    /**
     * 上层关闭写方向（发 FIN）。之后本机不再发数据，但仍可读。
     *
     * 握手还没完成时先记下，等 ESTABLISHED 再发。
     */
    fun close(nowMillis: Long) {
        closeRequested = true
        when (state) {
            TcpState.ESTABLISHED, TcpState.CLOSE_WAIT -> sendFin(nowMillis)
            else -> Unit
        }
    }

    /** 上层取走待发出的段。 */
    fun takeOutgoing(): List<OutgoingSegment> {
        if (out.isEmpty()) return emptyList()
        val copy = ArrayList(out)
        out.clear()
        return copy
    }

    /** 上层取走已收到的数据块。 */
    fun takeInbound(): List<ByteArray> {
        if (inbound.isEmpty()) return emptyList()
        val copy = ArrayList(inbound)
        inbound.clear()
        return copy
    }

    // ------------------------------------------------------------------ 收包

    /**
     * 处理一个收到的 TCP 段。`segment[offset, offset+length)` 是传输层那一段。
     *
     * 返回是否应继续保留这条连接（false 表示可回收）。
     */
    fun onSegment(segment: ByteArray, offset: Int, length: Int, nowMillis: Long): Boolean {
        if (finished) return false
        val header = TcpHeader.parse(segment, offset, length) ?: return true
        lastReceiveAtMillis = nowMillis
        val payloadOffset = offset + header.headerLength
        val payloadLength = length - header.headerLength

        if (header.rst) {
            end("收到 RST", nowMillis)
            return false
        }

        return when (state) {
            TcpState.LISTEN -> onListen(header, segment, payloadOffset, payloadLength, nowMillis)
            TcpState.SYN_SENT -> onSynSent(header, segment, payloadOffset, payloadLength, nowMillis)
            TcpState.SYN_RECEIVED -> onSynReceived(header, segment, payloadOffset, payloadLength, nowMillis)
            else -> onEstablished(header, segment, payloadOffset, payloadLength, nowMillis)
        }
    }

    /** LISTEN：只接受不带 ACK 的 SYN。 */
    private fun onListen(
        header: TcpHeader, segment: ByteArray, payloadOffset: Int, payloadLength: Int, now: Long,
    ): Boolean {
        if (!header.syn || header.ackFlag) {
            emitReset(header, payloadLength, now)
            return true
        }
        receiveBuffer.reset(header.seq + 1)
        adoptPeerParameters(header)
        state = TcpState.SYN_RECEIVED
        listenedPassively = true
        // SYN+ACK 的序号用我们的 iss（sendBuffer.nxt 就是 iss），占一个序号。
        val seq = sendBuffer.nxt
        sendBuffer.reserveSequence(1)
        out.add(OutgoingSegment(seq, receiveBuffer.rcvNxt, FLAG_SYN or FLAG_ACK, EMPTY, 0))
        retransmitAtMillis = now + currentRto
        return true
    }

    /** SYN_SENT：等 SYN+ACK。 */
    private fun onSynSent(
        header: TcpHeader, segment: ByteArray, payloadOffset: Int, payloadLength: Int, now: Long,
    ): Boolean {
        if (header.syn && header.ackFlag) {
            // 确认的必须是我们的 SYN（seq = iss，ack 应为 iss+1）。
            if (header.ack != sendBuffer.nxt) {
                emitReset(header, payloadLength, now)
                return false
            }
            sendBuffer.acknowledge(header.ack)
            receiveBuffer.reset(header.seq + 1)
            adoptPeerParameters(header)
            enterEstablished(now)
            emitAck()
            if (closeRequested) sendFin(now)
            return true
        }
        // 同时打开：简化处理为回 RST。
        if (header.syn) {
            emitReset(header, payloadLength, now)
            return false
        }
        return true
    }

    /** SYN_RECEIVED：等对方对我们 SYN+ACK 的 ACK。 */
    private fun onSynReceived(
        header: TcpHeader, segment: ByteArray, payloadOffset: Int, payloadLength: Int, now: Long,
    ): Boolean {
        if (!header.ackFlag || header.ack != sendBuffer.nxt) {
            // 可能是重传的 SYN：再回一次 SYN+ACK（不重复占序号）。
            if (header.syn && !header.ackFlag) {
                out.add(OutgoingSegment(iss, receiveBuffer.rcvNxt, FLAG_SYN or FLAG_ACK, EMPTY, 0))
            }
            return true
        }
        sendBuffer.acknowledge(header.ack)
        enterEstablished(now)
        if (payloadLength > 0) handleData(header, segment, payloadOffset, payloadLength, now)
        if (closeRequested) sendFin(now)
        return true
    }

    /** ESTABLISHED 及之后的所有状态。 */
    private fun onEstablished(
        header: TcpHeader, segment: ByteArray, payloadOffset: Int, payloadLength: Int, now: Long,
    ): Boolean {
        if (header.ackFlag) handleAck(header, now)

        // 先收数据，再处理 FIN（FIN 之前的数据不能丢）。
        if (payloadLength > 0) handleData(header, segment, payloadOffset, payloadLength, now)

        if (header.fin) {
            handleFin(header, payloadLength, now)
            return !finished
        }

        flushData(now)
        return !finished
    }

    /** 处理数据段。 */
    private fun handleData(
        header: TcpHeader, segment: ByteArray, payloadOffset: Int, payloadLength: Int, now: Long,
    ) {
        val advanced = receiveBuffer.receive(header.seq, segment, payloadOffset, payloadLength)
        if (advanced > 0) deliverToApp()
        // 无论有没有新数据都要回 ACK：乱序段要让对方知道我们期望的序号，重复段也要回应。
        emitAck()
    }

    /** 把接收缓冲里的连续数据取出来，放进等上层读取的队列。 */
    private fun deliverToApp() {
        // 注意用接收缓冲自己的可用量，不能用 availableToRead（那是含队列的总量）。
        val available = Seq.minus(receiveBuffer.rcvNxt, receiveBuffer.delivered)
        if (available <= 0) return
        val chunk = ByteArray(available)
        val count = receiveBuffer.drain(chunk, 0, chunk.size)
        if (count > 0) inbound.add(if (count == chunk.size) chunk else chunk.copyOf(count))
    }

    /** 处理 FIN。 */
    private fun handleFin(header: TcpHeader, payloadLength: Int, now: Long) {
        val finSeq = header.seq + payloadLength
        // 已经收过这个 FIN 了：只回 ACK。
        if (Seq.atOrAfter(receiveBuffer.rcvNxt, finSeq + 1)) {
            emitAck()
            return
        }
        // FIN 之前可能有数据，接收缓冲要能接上：把它推进到 finSeq。
        if (Seq.before(receiveBuffer.rcvNxt, finSeq)) {
            // 有数据空洞，先只回 ACK，等数据补齐后再处理 FIN（对方会重传 FIN）。
            emitAck()
            return
        }
        peerFinArrived = true
        receiveBuffer.reset(finSeq + 1)
        emitAck()

        when (state) {
            TcpState.ESTABLISHED -> {
                state = TcpState.CLOSE_WAIT
                // 应用已经要求关闭的话，顺势发 FIN。
                if (closeRequested) sendFin(now)
            }
            TcpState.FIN_WAIT_1 -> {
                // 我们的 FIN 可能刚被这个段确认了。
                state = TcpState.TIME_WAIT
                timeWaitUntilMillis = now + options.timeWaitMillis
                retransmitAtMillis = null
            }
            TcpState.FIN_WAIT_2 -> {
                state = TcpState.TIME_WAIT
                timeWaitUntilMillis = now + options.timeWaitMillis
            }
            TcpState.LAST_ACK -> {
                state = TcpState.CLOSED
                end("挥手完成", now)
            }
            else -> Unit
        }
    }

    /** 处理 ACK：推进发送缓冲、更新窗口、停重传计时器。 */
    private fun handleAck(header: TcpHeader, now: Long) {
        val ack = header.ack
        // 确认号必须在 [sndUna, sndNxt] 之间，否则忽略（旧的重复 ACK）。
        if (Seq.before(ack, sendBuffer.una) || Seq.after(ack, sendBuffer.nxt)) return

        val advanced = sendBuffer.acknowledge(ack)
        if (advanced) {
            retransmitCount = 0
            currentRto = options.initialRtoMillis
            if (sendBuffer.outstanding == 0) retransmitAtMillis = null else retransmitAtMillis = now + currentRto
        }
        sendWindow = header.window
        if (sendWindowScale > 0) sendWindow = sendWindow shl sendWindowScale

        // FIN 被确认了？
        if (localFinSent && ack == sendBuffer.nxt && Seq.atOrAfter(ack, localFinSeq + 1)) {
            when (state) {
                TcpState.FIN_WAIT_1 -> state = TcpState.FIN_WAIT_2
                TcpState.LAST_ACK -> {
                    state = TcpState.CLOSED
                    end("挥手完成", now)
                }
                else -> Unit
            }
        }
    }

    /** 记下对方的窗口、MSS、缩放因子。 */
    private fun adoptPeerParameters(header: TcpHeader) {
        sendWindow = header.window
        sendWindowScale = header.windowScale ?: 0
        sendMss = (header.mss ?: DEFAULT_MSS).coerceIn(MIN_MSS, options.mss)
    }

    private fun enterEstablished(now: Long) {
        state = TcpState.ESTABLISHED
        retransmitAtMillis = null
        retransmitCount = 0
        currentRto = options.initialRtoMillis
    }

    // ------------------------------------------------------------------ 发包

    /** 发纯 ACK。 */
    private fun emitAck() {
        out.add(OutgoingSegment(sendBuffer.nxt, receiveBuffer.rcvNxt, FLAG_ACK, EMPTY, 0))
    }

    /** 发 RST。 */
    private fun emitReset(header: TcpHeader, payloadLength: Int, now: Long) {
        if (header.rst) return
        if (header.ackFlag) {
            out.add(OutgoingSegment(header.ack, 0, FLAG_RST, EMPTY, 0))
        } else {
            out.add(OutgoingSegment(0, header.seq + payloadLength, FLAG_RST or FLAG_ACK, EMPTY, 0))
        }
        end("发出 RST", now)
    }

    /** 发 FIN（占一个序号）。 */
    private fun sendFin(now: Long) {
        if (localFinSent) return
        localFinSent = true
        localFinSeq = sendBuffer.nxt
        val seq = sendBuffer.nxt
        sendBuffer.reserveSequence(1)
        out.add(OutgoingSegment(seq, receiveBuffer.rcvNxt, FLAG_FIN or FLAG_ACK, EMPTY, 0))
        when (state) {
            TcpState.ESTABLISHED -> state = TcpState.FIN_WAIT_1
            TcpState.CLOSE_WAIT -> state = TcpState.LAST_ACK
            else -> Unit
        }
        if (retransmitAtMillis == null) retransmitAtMillis = now + currentRto
    }

    /** 把待发数据按窗口和 MSS 切段发出。 */
    private fun flushData(now: Long) {
        if (!state.canTransfer) return
        var guard = 0
        while (guard++ < 64) {
            val pending = sendBuffer.pendingLength()
            if (pending <= 0) break
            val inFlight = Seq.minus(sendBuffer.nxt, sendBuffer.una)
            val windowLeft = sendWindow - inFlight
            if (windowLeft <= 0) break
            val count = minOf(pending, windowLeft, sendMss)
            if (count <= 0) break

            val payload = ByteArray(count)
            val copied = sendBuffer.peekPending(payload, 0, count)
            if (copied <= 0) break
            out.add(
                OutgoingSegment(
                    sendBuffer.nxt,
                    receiveBuffer.rcvNxt,
                    FLAG_ACK or FLAG_PSH,
                    if (copied == count) payload else payload.copyOf(copied),
                    copied,
                ),
            )
            sendBuffer.advanceSent(copied)
            if (retransmitAtMillis == null) retransmitAtMillis = now + currentRto
        }
    }

    // ------------------------------------------------------------------ 定时

    /** 下次该被调用的时间（重传、TIME_WAIT 到期）。 */
    fun nextTimeoutMillis(): Long? {
        if (finished) return null
        val candidates = ArrayList<Long>(2)
        retransmitAtMillis?.let { candidates.add(it) }
        if (state == TcpState.TIME_WAIT) candidates.add(timeWaitUntilMillis)
        return candidates.minOrNull()
    }

    /** 定时推进：超时重传、TIME_WAIT 到期。返回是否继续保留。 */
    fun onTimeout(nowMillis: Long): Boolean {
        if (finished) return false

        if (state == TcpState.TIME_WAIT && nowMillis >= timeWaitUntilMillis) {
            end("TIME_WAIT 到期", nowMillis)
            return false
        }

        val due = retransmitAtMillis ?: return true
        if (nowMillis < due) return true

        if (retransmitCount >= options.maxRetransmits) {
            end("重传超过 ${options.maxRetransmits} 次", nowMillis)
            return false
        }
        retransmitCount++
        currentRto = minOf(currentRto * 2, options.maxRtoMillis)

        when {
            state == TcpState.SYN_SENT ->
                out.add(OutgoingSegment(iss, 0, FLAG_SYN, EMPTY, 0))
            state == TcpState.SYN_RECEIVED ->
                out.add(OutgoingSegment(iss, receiveBuffer.rcvNxt, FLAG_SYN or FLAG_ACK, EMPTY, 0))
            sendBuffer.outstanding > 0 -> {
                sendBuffer.rewindForRetransmit()
                retransmitOldest()
            }
            localFinSent ->
                out.add(OutgoingSegment(localFinSeq, receiveBuffer.rcvNxt, FLAG_FIN or FLAG_ACK, EMPTY, 0))
        }
        retransmitAtMillis = nowMillis + currentRto
        return true
    }

    /** 重传最老的一段未确认数据。 */
    private fun retransmitOldest() {
        val count = minOf(sendBuffer.pendingLength(), sendMss)
        if (count <= 0) return
        val payload = ByteArray(count)
        val copied = sendBuffer.peekPending(payload, 0, count)
        if (copied <= 0) return
        out.add(
            OutgoingSegment(
                sendBuffer.nxt,
                receiveBuffer.rcvNxt,
                FLAG_ACK or FLAG_PSH,
                if (copied == count) payload else payload.copyOf(copied),
                copied,
            ),
        )
        sendBuffer.advanceSent(copied)
    }

    private fun end(reason: String, now: Long) {
        if (finished) return
        finished = true
        state = TcpState.CLOSED
        endReason = reason
        retransmitAtMillis = null
    }

    // ------------------------------------------------------------------ 内部类型

    /** 要发出去的一个 TCP 段（还没加 IP 头）。 */
    class OutgoingSegment(
        val seq: Int,
        val ack: Int,
        val flags: Int,
        val payload: ByteArray,
        val payloadLength: Int,
    ) {
        override fun toString(): String =
            "Seg(seq=${Seq.format(seq)} ack=${Seq.format(ack)} flags=0x${Integer.toHexString(flags)} len=$payloadLength)"
    }

    /** 调试用：当前发送缓冲状态。 */
    override fun toString(): String =
        "Tcp(${tuple} $state snd=${Seq.format(sendBuffer.una)}..${Seq.format(sendBuffer.nxt)} " +
            "rcv=${Seq.format(receiveBuffer.rcvNxt)})"

    companion object {
        const val FLAG_FIN = TcpHeader.FLAG_FIN
        const val FLAG_SYN = TcpHeader.FLAG_SYN
        const val FLAG_RST = TcpHeader.FLAG_RST
        const val FLAG_PSH = TcpHeader.FLAG_PSH
        const val FLAG_ACK = TcpHeader.FLAG_ACK

        /** 能接受的最小 MSS。 */
        const val MIN_MSS = 536

        /** 对方没报 MSS 时的默认值（RFC 1122 要求至少 536）。 */
        const val DEFAULT_MSS = 536

        private val EMPTY = ByteArray(0)
    }
}
