package io.github.gcbond.openhc.platform.usbbt

/**
 * L2CAP（经典蓝牙）：信令通道、动态 CID、MTU 协商、SDU 重组。
 *
 * 只做 HiCar 用得到的部分——面向连接的通道：SDP 用 PSM `0x0001`，RFCOMM 用 PSM `0x0003`。
 * 不做增强重传模式、不做 LE、不做固定通道（除信令 `0x0001`）。
 *
 * 线程：所有状态改动都在 [lock] 里；[onAcl] 在 ACL 线程上调用，[connect] 可能在别的线程上调用。
 */
class L2capLayer(
    private val writer: Writer,
    private val events: Events,
    private val log: (String) -> Unit,
) {

    interface Writer {
        fun writeAcl(handle: Int, packetBoundary: Int, payload: ByteArray): Boolean
    }

    interface Events {
        /** 对端连进来了（我们当服务端）。返回 true 表示接受。 */
        fun onChannelRequested(handle: Int, cid: Int, psm: Int): Boolean

        /** 通道可用（双方配置都完成）。 */
        fun onChannelOpen(handle: Int, cid: Int, psm: Int)

        fun onChannelData(handle: Int, cid: Int, data: ByteArray)

        /** 我方发起的通道没建成（对端拒绝、配置被拒）。[reason] 只用于日志和报错。 */
        fun onChannelFailed(handle: Int, cid: Int, reason: String) {}

        fun onChannelClosed(handle: Int, cid: Int)

        /** 链路断了，这条链路上的通道全部作废。 */
        fun onLinkLost(handle: Int)
    }

    private class Channel(
        val localCid: Int,
        val psm: Int,
        val outgoing: Boolean,
    ) {
        var remoteCid: Int = 0
        var state: State = if (outgoing) State.WAIT_CONNECT_RESPONSE else State.WAIT_CONFIG

        /** 我方配置已完成（对端回了成功的 Configure Response）。 */
        var ourConfigDone = false

        /** 对端配置已完成（我方回了成功的 Configure Response）。 */
        var peerConfigDone = false
        var mtu: Int = DEFAULT_MTU
        var pendingPayload: ByteArray? = null
    }

    private enum class State {
        WAIT_CONNECT_RESPONSE,
        WAIT_CONFIG,
        OPEN,
        CLOSED,
    }

    private class Link(val handle: Int) {
        var nextCid = FIRST_DYNAMIC_CID
        val channels = LinkedHashMap<Int, Channel>()
        var buffer = ByteArray(0)
        var expected = -1
    }

    private val lock = Any()
    private val links = HashMap<Int, Link>()
    private val signalIds = java.util.concurrent.atomic.AtomicInteger(1)

    /** 调试期打多少条信令日志。 */
    private var signalTrace = 0

    /** 调试期打多少条数据通道日志。 */
    private var dataTrace = 0

    /** 连接请求没人应时的重发定时器（守护线程，随进程退出）。 */
    private val retryTimer = java.util.Timer("l2cap-retry", true)

    /** ACL 分片大小（读缓冲大小命令得到的 ACL MTU）。 */
    @Volatile
    var aclMtu: Int = 1021

    /** 建一个通道（我方发起）。返回本地 CID；链路不存在时返回 null。 */
    fun connect(handle: Int, psm: Int): Int? = synchronized(lock) {
        val link = links.getOrPut(handle) { Link(handle) }
        val cid = link.nextCid
        if (cid > LAST_DYNAMIC_CID) {
            log("L2CAP CID 用尽")
            return null
        }
        link.nextCid += 2
        val channel = Channel(cid, psm, outgoing = true)
        link.channels[cid] = channel
        val data = ByteArray(4)
        putU16(data, 0, psm)
        putU16(data, 2, cid)
        signal(link, CODE_CONNECTION_REQUEST, data)
        log("L2CAP 发起连接：句柄 $handle 的 PSM 0x${psm.toString(16)}，本地 CID $cid")
        scheduleConnectRetry(link, channel, psm)
        cid
    }

    /**
     * 连接请求发出去没人应时重发一次。
     *
     * 手机那边刚建链时会先发一条 L2CAP 回声请求探活（我们已经按规范回了），它的信令管理器
     * 可能还没准备好接新请求——先发的 CONNECTION REQUEST 就这么被吞了，之后一直不说话。
     * 隔 1.2 秒用新的标识符再问一次，代价很小。
     */
    private fun scheduleConnectRetry(link: Link, channel: Channel, psm: Int) {
        retryTimer.schedule(
            object : java.util.TimerTask() {
                override fun run() {
                    synchronized(lock) {
                        if (channel.state != State.WAIT_CONNECT_RESPONSE) return
                        val data = ByteArray(4)
                        putU16(data, 0, psm)
                        putU16(data, 2, channel.localCid)
                        signal(link, CODE_CONNECTION_REQUEST, data)
                        log("L2CAP 重发连接请求：PSM 0x${psm.toString(16)}，CID ${channel.localCid}")
                    }
                }
            },
            CONNECT_RETRY_MS,
        )
    }

    /**
     * 找一条**已经打开**的、PSM 匹配的通道（返回本地 CID）。
     *
     * 用来复用现成的通道：手机那边在一条 L2CAP 上跑多个 RFCOMM 通道
     * （控制通道 + 认证子通道），车机主动回连时也该照做 —— 再建第二条 L2CAP，
     * 手机的多路复用会话配不上，手机会把新通道拆掉（实测手机日志
     * `RFCOMM_ConnectInd: p_mcb == nullptr` + `LCID: 0x0057 … UPPER_LAYER_DISCONNECT_REQ`）。
     */
    fun findOpenChannel(handle: Int, psm: Int): Int? = synchronized(lock) {
        links[handle]?.channels?.values
            ?.firstOrNull { it.psm == psm && it.state == State.OPEN }
            ?.localCid
    }

    /** 发数据。通道还没打开时先记账，打开后自动补发。 */
    fun send(handle: Int, cid: Int, data: ByteArray): Boolean = synchronized(lock) {
        val link = links[handle] ?: return@synchronized false
        val channel = link.channels[cid] ?: return@synchronized false
        if (channel.state != State.OPEN) {
            channel.pendingPayload = data
            return@synchronized true
        }
        writeSdu(link, channel, data)
    }

    /** 主动关通道。 */
    fun close(handle: Int, cid: Int) {
        synchronized(lock) {
            val link = links[handle] ?: return
            val channel = link.channels[cid] ?: return
            if (channel.remoteCid != 0) {
                val data = ByteArray(4)
                putU16(data, 0, channel.remoteCid)
                putU16(data, 2, channel.localCid)
                signal(link, CODE_DISCONNECTION_REQUEST, data)
            }
            channel.state = State.CLOSED
            link.channels.remove(cid)
        }
        events.onChannelClosed(handle, cid)
    }

    /** 链路断了：作废这条链路上的所有通道。 */
    fun onLinkClosed(handle: Int) {
        val closed = synchronized(lock) {
            val link = links.remove(handle) ?: return
            link.channels.keys.toList()
        }
        for (cid in closed) events.onChannelClosed(handle, cid)
        events.onLinkLost(handle)
    }

    /** 收到一包 ACL 数据。 */
    fun onAcl(handle: Int, packetBoundary: Int, payload: ByteArray) {
        val pdu = reassemble(handle, packetBoundary, payload) ?: return
        if (pdu.size < 4) return
        val cid = Hci.u16(pdu, 2)
        val body = pdu.copyOfRange(4, pdu.size)
        if (cid == CID_SIGNALING) {
            onSignaling(handle, body)
            return
        }
        val local = synchronized(lock) { links[handle]?.channels?.get(cid) }
        if (local == null) {
            log("L2CAP 收到未知 CID $cid 的数据，丢弃 ${body.size} 字节")
            return
        }
        // 数据通道的前几包打出来：手机连上后走的是 SDP / RFCOMM，
        // 这里能看出「对端到底发了什么、卡在哪一步」。
        if (dataTrace < DATA_TRACE) {
            log("L2CAP 数据：句柄 $handle，CID $cid（PSM 0x${local.psm.toString(16)}），${body.size} 字节 ${Hci.hex(body.copyOf(minOf(body.size, 24)))}")
            dataTrace++
        }
        events.onChannelData(handle, cid, body)
    }

    /** 拼 L2CAP PDU：ACL 起始标志（2 = 可自动冲刷的起始包）。 */
    private fun reassemble(handle: Int, boundary: Int, payload: ByteArray): ByteArray? {
        synchronized(lock) {
            val link = links.getOrPut(handle) { Link(handle) }
            val first = boundary == 2 || boundary == 0
            if (first) {
                link.buffer = payload.copyOf()
            } else {
                if (link.buffer.isEmpty()) {
                    log("L2CAP 收到续包但没有起始包，丢弃")
                    return null
                }
                link.buffer = link.buffer + payload
            }
            if (link.buffer.size < 4) return null
            val length = Hci.u16(link.buffer, 0)
            if (length < 0) return null
            val need = 4 + length
            if (link.buffer.size < need) return null
            val pdu = link.buffer.copyOfRange(0, need)
            link.buffer = if (link.buffer.size > need) link.buffer.copyOfRange(need, link.buffer.size) else ByteArray(0)
            return pdu
        }
    }

    private fun onSignaling(handle: Int, body: ByteArray) {
        if (body.size < 4) return
        val code = body[0].toInt() and 0xFF
        val id = body[1].toInt() and 0xFF
        val length = Hci.u16(body, 2)
        if (body.size < 4 + length) {
            log("L2CAP 信令长度不对：声明 $length，实到 ${body.size - 4}")
            return
        }
        val params = body.copyOfRange(4, 4 + length)
        if (signalTrace < SIGNAL_TRACE) {
            log("L2CAP 信令：code=0x${code.toString(16)} id=$id len=$length 参数 ${Hci.hex(params.copyOf(minOf(params.size, 24)))}")
            signalTrace++
        }
        when (code) {
            CODE_CONNECTION_REQUEST -> onConnectionRequest(handle, id, params)
            CODE_CONNECTION_RESPONSE -> onConnectionResponse(handle, params)
            CODE_CONFIGURATION_REQUEST -> onConfigurationRequest(handle, id, params)
            CODE_CONFIGURATION_RESPONSE -> onConfigurationResponse(handle, params)
            CODE_DISCONNECTION_REQUEST -> onDisconnectionRequest(handle, id, params)
            CODE_DISCONNECTION_RESPONSE -> Unit
            CODE_ECHO_REQUEST -> {
                synchronized(lock) {
                    val link = links[handle] ?: return
                    signal(link, CODE_ECHO_RESPONSE, params, id)
                }
            }

            CODE_INFORMATION_REQUEST -> onInformationRequest(handle, id, params)
            CODE_COMMAND_REJECT -> log("L2CAP 对端拒绝了一条信令（id $id）")
            else -> log("L2CAP 未知信令 0x${code.toString(16)}")
        }
    }

    private fun onConnectionRequest(handle: Int, id: Int, params: ByteArray) {
        if (params.size < 4) return
        val psm = Hci.u16(params, 0)
        if (!isSupportedPsm(psm)) {
            synchronized(lock) {
                val link = links.getOrPut(handle) { Link(handle) }
                val data = ByteArray(8)
                putU16(data, 0, 0)
                putU16(data, 2, Hci.u16(params, 2))
                putU16(data, 4, RESULT_REFUSED_PSM)
                putU16(data, 6, 0)
                signal(link, CODE_CONNECTION_RESPONSE, data, id)
            }
            log("L2CAP 拒绝 PSM 0x${psm.toString(16)}：不支持")
            return
        }
        var localCid = 0
        synchronized(lock) {
            val link = links.getOrPut(handle) { Link(handle) }
            val cid = link.nextCid
            if (cid > LAST_DYNAMIC_CID) {
                log("L2CAP CID 用尽，拒绝连接")
                return
            }
            link.nextCid += 2
            val channel = Channel(cid, psm, outgoing = false)
            channel.remoteCid = Hci.u16(params, 2)
            // 先回「等待中」，等双方配置都完成再回「成功」——部分手机不接受立刻成功。
            channel.state = State.WAIT_CONFIG
            link.channels[cid] = channel
            localCid = cid
        }
            if (!events.onChannelRequested(handle, localCid, psm)) {
                synchronized(lock) {
                    val link = links[handle] ?: return
                    val channel = link.channels.remove(localCid) ?: return
                    val data = ByteArray(8)
                    putU16(data, 0, 0)
                    putU16(data, 2, channel.remoteCid)
                    putU16(data, 4, RESULT_REFUSED_RESOURCES)
                    putU16(data, 6, 0)
                    signal(link, CODE_CONNECTION_RESPONSE, data, id)
                }
                log("L2CAP PSM 0x${psm.toString(16)} 上层不收，拒绝")
                return
            }
            synchronized(lock) {
                val link = links[handle] ?: return
                val channel = link.channels[localCid] ?: return
                val data = ByteArray(8)
                // 回执的字段顺序：offset0 = 我们自己新分配的 CID，offset2 = 对方的 CID。
                // 以前这两者填反了，手机会把 offset0 当成「车机的 CID」，于是用错 CID 发配置请求，
                // 双方在配置阶段死等——表现就是手机连上了 ACL 却一直转圈。
                putU16(data, 0, channel.localCid)
                putU16(data, 2, channel.remoteCid)
                // 直接回成功。回「等待中」的话，手机会等着我们之后再补一条成功回执，
                // 而那条回执要等配置阶段完成才发得出——又是一个死等。
                putU16(data, 4, 0)
                putU16(data, 6, 0)
                signal(link, CODE_CONNECTION_RESPONSE, data, id)
                sendConfigurationRequest(link, channel)
            }
        log("L2CAP 接受 PSM 0x${psm.toString(16)}，本地 CID $localCid")
    }

    private fun onConnectionResponse(handle: Int, params: ByteArray) {
        if (params.size < 8) return
        val remoteCid = Hci.u16(params, 0)
        val localCid = Hci.u16(params, 2)
        val result = Hci.u16(params, 4)
        synchronized(lock) {
            val link = links[handle] ?: return
            val channel = link.channels[localCid] ?: return
            if (result == RESULT_PENDING) {
                log("L2CAP 对端把连接挂起（CID $localCid），等它回成功")
                return
            }
            if (result != 0) {
                link.channels.remove(localCid)
                log("L2CAP 连接被拒：CID $localCid，结果 $result")
                events.onChannelFailed(handle, localCid, resultText(result))
                return
            }
            channel.remoteCid = remoteCid
            sendConfigurationRequest(link, channel)
        }
    }

    private fun sendConfigurationRequest(link: Link, channel: Channel) {
        val data = ByteArray(8)
        putU16(data, 0, channel.remoteCid)
        putU16(data, 2, 0)
        // 选项：MTU（类型 1，长度 2）
        data[4] = 1
        data[5] = 2
        putU16(data, 6, channel.mtu)
        signal(link, CODE_CONFIGURATION_REQUEST, data)
    }

    private fun onConfigurationRequest(handle: Int, id: Int, params: ByteArray) {
        if (params.size < 4) return
        val localCid = Hci.u16(params, 0)
        val flags = Hci.u16(params, 2)
        var mtu = 0
        var offset = 4
        while (offset + 2 <= params.size) {
            val type = params[offset].toInt() and 0xFF
            val length = params[offset + 1].toInt() and 0xFF
            if (offset + 2 + length > params.size) break
            if (type == 1 && length == 2) mtu = Hci.u16(params, offset + 2)
            offset += 2 + length
        }
        synchronized(lock) {
            val link = links[handle] ?: return
            val channel = link.channels[localCid] ?: return
            if (mtu > 0) channel.mtu = minOf(mtu, channel.mtu)
            channel.peerConfigDone = true
            val response = ByteArray(6)
            putU16(response, 0, channel.remoteCid)
            putU16(response, 2, flags)
            putU16(response, 4, 0)
            signal(link, CODE_CONFIGURATION_RESPONSE, response, id)
            maybeOpen(link, channel)
        }
    }

    private fun onConfigurationResponse(handle: Int, params: ByteArray) {
        if (params.size < 6) return
        val localCid = Hci.u16(params, 0)
        val result = Hci.u16(params, 4)
        synchronized(lock) {
            val link = links[handle] ?: return
            val channel = link.channels[localCid] ?: return
            if (result != 0) {
                link.channels.remove(localCid)
                log("L2CAP 配置被拒：CID $localCid，结果 $result")
                events.onChannelFailed(handle, localCid, "配置被拒（$result）")
                return
            }
            channel.ourConfigDone = true
            maybeOpen(link, channel)
        }
    }

    /** 双方配置都完成 → 通道打开。 */
    private fun maybeOpen(link: Link, channel: Channel) {
        if (channel.state == State.OPEN) return
        if (!channel.ourConfigDone) return
        if (!channel.peerConfigDone) return
        channel.state = State.OPEN
        log("L2CAP 通道打开：句柄 ${link.handle}，CID ${channel.localCid}，MTU ${channel.mtu}")
        events.onChannelOpen(link.handle, channel.localCid, channel.psm)
        channel.pendingPayload?.let { pending ->
            channel.pendingPayload = null
            writeSdu(link, channel, pending)
        }
    }

    private fun onDisconnectionRequest(handle: Int, id: Int, params: ByteArray) {
        if (params.size < 4) return
        val remoteCid = Hci.u16(params, 0)
        val localCid = Hci.u16(params, 2)
        synchronized(lock) {
            val link = links[handle] ?: return
            link.channels.remove(localCid)
            val data = ByteArray(4)
            putU16(data, 0, remoteCid)
            putU16(data, 2, localCid)
            signal(link, CODE_DISCONNECTION_RESPONSE, data, id)
        }
        events.onChannelClosed(handle, localCid)
    }

    private fun onInformationRequest(handle: Int, id: Int, params: ByteArray) {
        if (params.size < 2) return
        val type = Hci.u16(params, 0)
        synchronized(lock) {
            val link = links[handle] ?: return
            // Information Response 格式：info type(2) + result(2) + 按类型附带的数据。
            // 以前对支持的类型只回 4 字节（type + result=0），少了规范要求的附加数据；
            // 严格的手机栈读到「成功却没数据」会判链路异常，不再往下发 SDP/RFCOMM。
            //   type=1 Connectionless MTU → result=0 时带 2 字节 MTU
            //   type=2 Extended Features  → result=0 时带 4 字节 feature mask
            //   type=3 Fixed Channels     → result=0 时带 8 字节 channel mask
            val extra = when (type) {
                1 -> 2
                2 -> 4
                3 -> 8
                else -> 0
            }
            val data = ByteArray(4 + extra)
            putU16(data, 0, type)
            putU16(data, 2, if (extra > 0) 0 else 1) // 支持回 0，不支持回 1
            when (type) {
                1 -> putU16(data, 4, 0x0014) // connectionless MTU 最小 20
                3 -> data[4] = 0x02 // fixed channel bit 1 = CID 0x0001（信令通道）
                else -> Unit // type=2 的 feature mask 全 0：只支持基本 L2CAP，够用
            }
            signal(link, CODE_INFORMATION_RESPONSE, data, id)
        }
    }

    private fun writeSdu(link: Link, channel: Channel, data: ByteArray): Boolean {
        val payload = ByteArray(4 + data.size)
        putU16(payload, 0, data.size)
        putU16(payload, 2, channel.remoteCid)
        data.copyInto(payload, 4)
        var offset = 0
        var first = true
        while (offset < payload.size) {
            val size = minOf(aclMtu, payload.size - offset)
            val piece = payload.copyOfRange(offset, offset + size)
            if (!writer.writeAcl(link.handle, if (first) 2 else 1, piece)) {
                log("L2CAP 写 ACL 失败：句柄 ${link.handle}，CID ${channel.localCid}")
                return false
            }
            offset += size
            first = false
        }
        return true
    }

    private fun signal(link: Link, code: Int, data: ByteArray, id: Int = signalIds.getAndIncrement() and 0xFF) {
        val packet = ByteArray(4 + data.size)
        packet[0] = code.toByte()
        packet[1] = id.toByte()
        putU16(packet, 2, data.size)
        data.copyInto(packet, 4)
        writeSduRaw(link, CID_SIGNALING, packet)
    }

    private fun writeSduRaw(link: Link, cid: Int, data: ByteArray) {
        val payload = ByteArray(4 + data.size)
        putU16(payload, 0, data.size)
        putU16(payload, 2, cid)
        data.copyInto(payload, 4)
        var offset = 0
        var first = true
        while (offset < payload.size) {
            val size = minOf(aclMtu, payload.size - offset)
            val piece = payload.copyOfRange(offset, offset + size)
            if (!writer.writeAcl(link.handle, if (first) 2 else 1, piece)) return
            offset += size
            first = false
        }
    }

    private fun isSupportedPsm(psm: Int): Boolean = psm == PSM_SDP || psm == PSM_RFCOMM

    /** 拒绝原因，写进日志和报错里——「安全受阻」基本就是链路没认证/没配对。 */
    private fun resultText(result: Int): String = when (result) {
        1 -> "挂起中"
        2 -> "对端没有这个 PSM"
        3 -> "对端要求更安全的链路（需要先配对认证）"
        4 -> "对端资源不足"
        else -> "结果码 $result"
    }

    private fun putU16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    companion object {
        /** 调试期打多少条信令日志。 */
        private const val SIGNAL_TRACE = 30

        /** 调试期打多少条数据通道日志。 */
        private const val DATA_TRACE = 30

        /** 连接请求重发的等待时间。 */
        private const val CONNECT_RETRY_MS = 1_200L

        const val PSM_SDP = 0x0001
        const val PSM_RFCOMM = 0x0003

        private const val CID_SIGNALING = 0x0001
        private const val FIRST_DYNAMIC_CID = 0x0040
        private const val LAST_DYNAMIC_CID = 0xFFFD
        private const val DEFAULT_MTU = 672

        private const val CODE_COMMAND_REJECT = 0x01
        private const val CODE_CONNECTION_REQUEST = 0x02
        private const val CODE_CONNECTION_RESPONSE = 0x03
        private const val CODE_CONFIGURATION_REQUEST = 0x04
        private const val CODE_CONFIGURATION_RESPONSE = 0x05
        private const val CODE_DISCONNECTION_REQUEST = 0x06
        private const val CODE_DISCONNECTION_RESPONSE = 0x07
        private const val CODE_ECHO_REQUEST = 0x08
        private const val CODE_ECHO_RESPONSE = 0x09
        private const val CODE_INFORMATION_REQUEST = 0x0A
        private const val CODE_INFORMATION_RESPONSE = 0x0B

        private const val RESULT_PENDING = 1
        private const val RESULT_REFUSED_PSM = 2
        private const val RESULT_REFUSED_RESOURCES = 4
    }
}
