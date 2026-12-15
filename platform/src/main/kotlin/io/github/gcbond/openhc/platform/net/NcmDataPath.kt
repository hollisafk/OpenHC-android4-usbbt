package io.github.gcbond.openhc.platform.net

import io.github.gcbond.openhc.core.common.MalformedMessageException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** USB 那一头：一次 bulk 传输收发一整块 NTB。 */
interface NtbPort {
    /** 一次接收的最大字节数，不小于手机单块 NTB 的上限。 */
    val receiveSize: Int

    /** 出向 NTB 的布局。 */
    val outLayout: NtbOutLayout

    /** 手机能收的单块 NTB 上限（dwNtbOutMaxSize），超过的块直接丢掉。 */
    val maxOutBlockLength: Int

    /** 发送端点的最大包长，见 [Ntb16.blockLength]。 */
    val zlpPacketSize: Int

    /** 读一块到 `buffer[0, receiveSize)`。返回字节数（>0）；0 表示这段时间没有数据；负数表示链路出错。 */
    fun receive(buffer: ByteArray, timeoutMs: Int): Int

    /** 发 `buffer[0, length)` 这一块，整块发出才返回 true。 */
    fun send(buffer: ByteArray, length: Int, timeoutMs: Int): Boolean
}

/**
 * 能说清「上一次读为什么失败」的 [NtbPort]（可选）。
 *
 * `bulkTransfer` 失败只回 -1，超时和设备没了长得一样；实现方在这里留一句人话，数据面把它写进诊断日志。
 */
interface NtbPortError {
    /** 上一次读失败的原因；没有失败时为 null。 */
    val lastError: String?

    /**
     * 把 USB 接口重新抢回来。链路还在、但接口被别的进程抢走时（车机上装了系统级投屏应用时会这样）调用。
     *
     * 返回 true 表示已经重新拿到接口，可以接着收发；false 表示抢不回来（设备没了、或被更强势的进程占着）。
     * 默认返回 false：不能自愈的实现就照旧当链路断了。
     */
    fun reclaim(): Boolean = false
}

/** TUN 那一头：一次读写一个 IP 包。 */
interface PacketTunnel {
    /**
     * 阻塞读一个包到 `buffer[offset, offset + maxLength)`，返回长度（>0）；
     * 0 表示暂时没有，接着读；负数表示隧道已关闭或已被 [wakeup] 唤醒，不要再读。
     */
    fun read(buffer: ByteArray, offset: Int, maxLength: Int): Int

    /** 写一个包；写不进去返回 false（包被丢弃）。 */
    fun write(buffer: ByteArray, offset: Int, length: Int): Boolean

    /** 让正在阻塞和以后的 [read] 尽快返回负数。可在任意线程、重复调用。 */
    fun wakeup()
}

/**
 * USB 网卡数据面的两个搬运线程：
 * - 收：bulk-IN 读 NTB → 拆出以太网帧 → [EthernetEndpoint]（ARP 当场应答，IPv4 写进 TUN）；
 * - 发：TUN 读 IPv4 包 → 补以太网头 → 组 NTB → bulk-OUT。
 *
 * 本类不拥有也不关闭 [port] 和 [tunnel]。[stop] 等两个线程都退出后才返回，调用方之后再关资源，
 * 保证关的时候没有线程还在用它们（老系统上 USB 连接的关闭与传输并发不安全，文件描述符关早了还可能被复用）。
 */
class NcmDataPath(
    private val port: NtbPort,
    private val tunnel: PacketTunnel,
    private val endpoint: EthernetEndpoint,
    private val listener: Listener,
    private val timing: Timing = Timing(),
) {
    /** 数据面自己发现的断开原因。 */
    enum class LinkDown {
        /** USB 读持续出错（设备没了、权限被收回等）。 */
        USB_LINK_LOST,

        /** TUN 被关闭（VPN 被撤销、被别的 VPN 顶掉等）。 */
        TUNNEL_CLOSED,

        /** 搬运线程遇到意外异常（程序缺陷）。 */
        INTERNAL_ERROR,
    }

    /** 只用于日志与排查的里程碑，每种只报一次。 */
    enum class Milestone {
        FIRST_NTB_FROM_PHONE,
        FIRST_ARP_REPLY,
        FIRST_PACKET_TO_TUNNEL,
        FIRST_PACKET_TO_PHONE,

        /** 手机在找别的车机地址：多半是它按另一条 carInfo（例如车机自带的投屏应用发的）在找车机。 */
        ARP_FOR_OTHER_ADDRESS,
        FIRST_MALFORMED_NTB,

        /** 第一次 USB 读失败（bulk-IN 拿不到数据）；[Listener.onMilestone] 的 detail 里带原因。 */
        FIRST_USB_READ_ERROR,

        /** USB 接口被别的进程抢走后重新抢回来了（车机上常是系统级投屏应用在抢）。 */
        USB_INTERFACE_RECLAIMED,
    }

    interface Listener {
        /**
         * 数据面自己发现链路断了（不是 [stop] 引起的）。在搬运线程上调用，只调一次。
         * 可以在这里调 [stop]，但更好的做法是转到自己的线程再收尾。
         */
        fun onLinkDown(reason: LinkDown)

        /** 在搬运线程上调用，不要做耗时操作。 */
        fun onMilestone(milestone: Milestone, detail: String) {}
    }

    /** 时序参数；测试里可以调小。 */
    class Timing(
        /** 每次 USB 读的超时；也是 [stop] 后收线程最慢多久退出。 */
        val receiveTimeoutMs: Int = 500,
        val sendTimeoutMs: Int = 1000,
        /** USB 读出错后歇多久再读，免得设备没了时空转。 */
        val errorBackoffMs: Long = 20,
        /** 连续出错多少次算链路断开。 */
        val maxConsecutiveErrors: Int = 25,
        /**
         * 刚开链路这段时间（毫秒）里 USB 读失败不算断链。
         *
         * 手机切进 NCM 后，网卡的数据口要先被 SET_INTERFACE 切到备用设置、端点状态才就绪；
         * 在这之前 bulk-IN 会一直立刻返回 -1。按 25 次 × 20ms 算，0.5 秒就"连续出错 25 次"，
         * 链路刚开就被误判成断了（实测日志里每次都是 0.58 秒后 LINK_LOST）。
         */
        val startupGraceMs: Long = 5_000,
        /**
         * 连续出错至少要持续这么久（毫秒）才判链路断开。
         *
         * 光看次数不够：有的安卓 4.4 车机上，`bulkTransfer` 在「这段时间没有数据」时也会立刻返回 -1
         * （而不是等满超时），按 25 次 × 20ms 算 0.5 秒就凑满次数，链路刚开就被判死。
         */
        val minErrorDurationMs: Long = 1_500,
        /** [stop] 等线程退出的最长时间。 */
        val joinTimeoutMs: Long = 3000,
    )

    /** 计数快照。 */
    data class Stats(
        val ntbFromPhone: Long,
        val bytesFromPhone: Long,
        val malformedNtb: Long,
        val arpReplies: Long,
        val arpForOtherAddress: Long,
        val packetsToTunnel: Long,
        val packetsToPhone: Long,
        val bytesToPhone: Long,
        val droppedFromPhone: Long,
        val droppedToPhone: Long,
        val usbReceiveErrors: Long,
        val usbSendFailures: Long,
    ) {
        companion object {
            /** 全零快照（用户态协议栈模式没有数据面计数）。 */
            val EMPTY = Stats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        }
    }

    private val running = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val sequence = AtomicInteger(0)
    private val sendLock = Any()
    private val reported = AtomicInteger(0)

    private val ntbFromPhone = AtomicLong()
    private val bytesFromPhone = AtomicLong()
    private val malformedNtb = AtomicLong()
    private val arpReplies = AtomicLong()
    private val arpForOtherAddress = AtomicLong()
    private val packetsToTunnel = AtomicLong()
    private val packetsToPhone = AtomicLong()
    private val bytesToPhone = AtomicLong()
    private val droppedFromPhone = AtomicLong()
    private val droppedToPhone = AtomicLong()
    private val usbReceiveErrors = AtomicLong()
    private val usbSendFailures = AtomicLong()

    @Volatile
    private var receiver: Thread? = null

    @Volatile
    private var transmitter: Thread? = null

    val isRunning: Boolean get() = running.get()

    /** 起两个搬运线程。只能调一次。 */
    fun start() {
        check(started.compareAndSet(false, true)) { "数据面只能启动一次" }
        running.set(true)
        receiver = Thread({ receiveLoop() }, "OpenHC-NcmRx").apply {
            isDaemon = true
            start()
        }
        transmitter = Thread({ transmitLoop() }, "OpenHC-NcmTx").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 停止并等两个线程退出（最多 [Timing.joinTimeoutMs]）。可在任意线程、重复调用；
     * 在搬运线程上调时不等它自己。返回两个线程是否都已退出。
     */
    fun stop(): Boolean {
        running.set(false)
        tunnel.wakeup()
        val deadline = System.nanoTime() + timing.joinTimeoutMs * 1_000_000
        var allStopped = true
        for (thread in listOf(receiver, transmitter)) {
            if (thread == null || thread === Thread.currentThread()) continue
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000
            if (remainingMs > 0) {
                try {
                    thread.join(remainingMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (thread.isAlive) allStopped = false
        }
        return allStopped
    }

    fun stats(): Stats = Stats(
        ntbFromPhone = ntbFromPhone.get(),
        bytesFromPhone = bytesFromPhone.get(),
        malformedNtb = malformedNtb.get(),
        arpReplies = arpReplies.get(),
        arpForOtherAddress = arpForOtherAddress.get(),
        packetsToTunnel = packetsToTunnel.get(),
        packetsToPhone = packetsToPhone.get(),
        bytesToPhone = bytesToPhone.get(),
        droppedFromPhone = droppedFromPhone.get(),
        droppedToPhone = droppedToPhone.get(),
        usbReceiveErrors = usbReceiveErrors.get(),
        usbSendFailures = usbSendFailures.get(),
    )

    // ---------------------------------------------------------------- 手机 → 车机

    private fun receiveLoop() {
        val buffer = ByteArray(port.receiveSize)
        val replyBuffer = ByteArray(Ntb16.blockLength(port.outLayout, MAX_REPLY_FRAME, port.zlpPacketSize))
        val output = object : EthernetEndpoint.Output {
            override fun sendToPhone(frame: ByteArray, offset: Int, length: Int) {
                if (length > MAX_REPLY_FRAME) {
                    droppedToPhone.incrementAndGet()
                    return
                }
                System.arraycopy(frame, offset, replyBuffer, port.outLayout.datagramOffset, length)
                sendFrame(replyBuffer, length)
            }

            override fun deliverToTunnel(packet: ByteArray, offset: Int, length: Int) {
                if (tunnel.write(packet, offset, length)) {
                    if (packetsToTunnel.incrementAndGet() == 1L) {
                        milestone(Milestone.FIRST_PACKET_TO_TUNNEL, "$length 字节")
                    }
                } else {
                    droppedFromPhone.incrementAndGet()
                }
            }
        }
        val sink = Ntb16.DatagramSink { frame, offset, length -> handleFrame(frame, offset, length, output) }
        var consecutiveErrors = 0
        var firstErrorAt = 0L
        // 已经 reclaim 过几次。喵驾这类系统级应用会反复抢接口，一次抢不回来不等于链路死了，
        // 但也不能无限重试（设备真拔了就白转）。
        var reclaimAttempts = 0
        val startedAt = System.currentTimeMillis()
        try {
            while (running.get()) {
                val n = port.receive(buffer, timing.receiveTimeoutMs)
                if (n < 0) {
                    usbReceiveErrors.incrementAndGet()
                    if (usbReceiveErrors.get() == 1L) {
                        // 第一次读错就把现场记下来：设备拔了 / 接口被内核驱动抢回去 / 手机网卡还没起来，
                        // 三种情况 bulkTransfer 都只回 -1，只能靠这里的细节区分。
                        milestone(Milestone.FIRST_USB_READ_ERROR, (port as? NtbPortError)?.lastError ?: "")
                    }
                    val nowMs = System.currentTimeMillis()
                    if (consecutiveErrors == 0) firstErrorAt = nowMs
                    consecutiveErrors++
                    // 两个条件都满足才算断链：出错次数够多，而且已经连续错了够久。
                    // 只看次数会在 0.5 秒内就判死——手机网卡刚切过来、端点还没就绪时读会一直立刻返回 -1；
                    // 只看时间又会让"偶尔一次失败"慢慢积累成断链。刚开链路那段还额外给一个宽限期。
                    val inStartupGrace = nowMs - startedAt < timing.startupGraceMs
                    val lastedLongEnough = nowMs - firstErrorAt >= timing.minErrorDurationMs
                    if (!inStartupGrace && lastedLongEnough && consecutiveErrors >= timing.maxConsecutiveErrors) {
                        // 断之前先试着把接口抢回来：车机上常有系统级投屏应用（系统 uid，能直接操作 usbfs）
                        // 在我们收发期间把数据口抢走，表现就是读一直失败，但设备和权限都还在。
                        val errorPort = port as? NtbPortError
                        if (errorPort != null && reclaimAttempts < MAX_RECLAIM_ATTEMPTS && errorPort.reclaim()) {
                            reclaimAttempts++
                            milestone(Milestone.USB_INTERFACE_RECLAIMED, errorPort.lastError ?: "")
                            consecutiveErrors = 0
                            firstErrorAt = 0L
                            continue
                        }
                        linkDown(LinkDown.USB_LINK_LOST)
                        return
                    }
                    Thread.sleep(timing.errorBackoffMs)
                    continue
                }
                consecutiveErrors = 0
                if (n == 0) continue
                if (ntbFromPhone.incrementAndGet() == 1L) milestone(Milestone.FIRST_NTB_FROM_PHONE, "$n 字节")
                bytesFromPhone.addAndGet(n.toLong())
                try {
                    Ntb16.parse(buffer, 0, n, sink)
                } catch (e: MalformedMessageException) {
                    // 单块坏数据只丢这一块，线程必须活着，否则整条链路会静默失效。
                    if (malformedNtb.incrementAndGet() == 1L) {
                        milestone(Milestone.FIRST_MALFORMED_NTB, e.message ?: "")
                    }
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: RuntimeException) {
            // 不让异常带出线程（安卓上未捕获的异常会结束整个应用），按链路断开收尾。
            linkDown(LinkDown.INTERNAL_ERROR)
        }
    }

    private fun handleFrame(frame: ByteArray, offset: Int, length: Int, output: EthernetEndpoint.Output) {
        when (endpoint.handleFromPhone(frame, offset, length, output)) {
            EthernetEndpoint.Inbound.ARP_REPLIED -> {
                if (arpReplies.incrementAndGet() == 1L) {
                    milestone(Milestone.FIRST_ARP_REPLY, endpoint.phoneAddress?.let { Ipv4.format(it) } ?: "")
                }
            }
            EthernetEndpoint.Inbound.ARP_FOR_OTHER_ADDRESS -> {
                if (arpForOtherAddress.incrementAndGet() == 1L) {
                    val target = frame.copyOfRange(
                        offset + Ethernet.HEADER_LENGTH + 24,
                        offset + Ethernet.HEADER_LENGTH + 28,
                    )
                    milestone(Milestone.ARP_FOR_OTHER_ADDRESS, Ipv4.format(target))
                }
            }
            EthernetEndpoint.Inbound.DELIVERED, EthernetEndpoint.Inbound.ARP_IGNORED -> Unit
            EthernetEndpoint.Inbound.NOT_FOR_US,
            EthernetEndpoint.Inbound.UNSUPPORTED_TYPE,
            EthernetEndpoint.Inbound.MALFORMED,
            -> droppedFromPhone.incrementAndGet()
        }
    }

    // ---------------------------------------------------------------- 车机 → 手机

    private fun transmitLoop() {
        val layout = port.outLayout
        val packetOffset = layout.datagramOffset + Ethernet.HEADER_LENGTH
        val buffer = ByteArray(Ntb16.blockLength(layout, Ethernet.HEADER_LENGTH + MAX_PACKET, port.zlpPacketSize))
        try {
            while (running.get()) {
                val n = tunnel.read(buffer, packetOffset, MAX_PACKET)
                if (n < 0) {
                    linkDown(LinkDown.TUNNEL_CLOSED)
                    return
                }
                if (n == 0) continue
                when (endpoint.wrapForPhone(buffer, packetOffset, n)) {
                    EthernetEndpoint.Outbound.WRAPPED -> {
                        val frameLength = endpoint.frameLength(buffer, packetOffset)
                        if (sendFrame(buffer, frameLength)) {
                            bytesToPhone.addAndGet(frameLength.toLong())
                            if (packetsToPhone.incrementAndGet() == 1L) {
                                milestone(Milestone.FIRST_PACKET_TO_PHONE, "$frameLength 字节")
                            }
                        }
                    }
                    EthernetEndpoint.Outbound.NO_PHONE_YET, EthernetEndpoint.Outbound.DROPPED ->
                        droppedToPhone.incrementAndGet()
                }
            }
        } catch (e: RuntimeException) {
            linkDown(LinkDown.INTERNAL_ERROR)
        }
    }

    /** 以太网帧已放在 `buffer[outLayout.datagramOffset, … + frameLength)`：组 NTB 并发出。 */
    private fun sendFrame(buffer: ByteArray, frameLength: Int): Boolean {
        val layout = port.outLayout
        val block = Ntb16.blockLength(layout, frameLength, port.zlpPacketSize)
        if (block > port.maxOutBlockLength || block > buffer.size) {
            droppedToPhone.incrementAndGet()
            return false
        }
        // 序号与发送放在同一把锁里，保证序号按实际发送顺序递增。
        val sent = synchronized(sendLock) {
            Ntb16.frameInPlace(buffer, layout, frameLength, sequence.getAndIncrement(), port.zlpPacketSize)
            port.send(buffer, block, timing.sendTimeoutMs)
        }
        if (!sent) usbSendFailures.incrementAndGet()
        return sent
    }

    private fun linkDown(reason: LinkDown) {
        if (running.compareAndSet(true, false)) {
            tunnel.wakeup()
            try {
                listener.onLinkDown(reason)
            } catch (e: RuntimeException) {
                // 同上：异常不能带出搬运线程。
            }
        }
    }

    private fun milestone(milestone: Milestone, detail: String) {
        // 每种只报一次：用位图记已报过的。
        val bit = 1 shl milestone.ordinal
        while (true) {
            val current = reported.get()
            if (current and bit != 0) return
            if (reported.compareAndSet(current, current or bit)) break
        }
        try {
            listener.onMilestone(milestone, detail)
        } catch (e: RuntimeException) {
            // 日志回调出错不能影响搬运。
        }
    }

    companion object {
        /** 从 TUN 读一个包的上限。TUN 的 MTU 是 1500，留余量是为了不静默截断异常大的包，超过手机接收上限的会被丢掉。 */
        const val MAX_PACKET = 4096

        /** 收方向线程自己发出的帧（ARP 应答）的上限。 */
        private const val MAX_REPLY_FRAME = Ethernet.HEADER_LENGTH + Arp.LENGTH

        /**
         * 一次连接里最多 reclaim 几次。
         *
         * 喵驾这类系统级应用（系统 uid，不经 USB 授权直接操作 usbfs）会反复抢 NCM 数据口，
         * 抢的时候如果传输正在进行，端点会留在 HALT。实测（2026-12-02）每次 reclaim 都"成功"但读还是 0ms -1，
         * 根因是没清 HALT；清掉之后应该能真正恢复。留 5 次余量：真被反复抢也够撑到用户察觉。
         */
        private const val MAX_RECLAIM_ATTEMPTS = 5
    }
}
