package io.github.gcbond.openhc.connection.stack

import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.core.session.SessionAction
import io.github.gcbond.openhc.core.session.SessionChannel
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SessionLogic
import io.github.gcbond.openhc.core.session.SessionOutput
import io.github.gcbond.openhc.platform.net.Ethernet
import io.github.gcbond.openhc.platform.net.EthernetEndpoint
import io.github.gcbond.openhc.platform.net.Ntb16
import io.github.gcbond.openhc.platform.net.stack.UserSpaceStack
import io.github.gcbond.openhc.platform.net.tcp.TcpState
import io.github.gcbond.openhc.platform.net.tcp.TcpTuple
import io.github.gcbond.openhc.platform.net.NtbPort
import io.github.gcbond.openhc.platform.net.NtbPortError
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 用**用户态协议栈**执行 [SessionLogic] 给出的 I/O 动作。
 *
 * 这是 [io.github.gcbond.openhc.core.session.SocketRunner] 的替代品，对外契约一致：
 * 都吃 [SessionLogic]、都吐 [SessionEvent]、都执行 [SessionAction]。
 * 区别只在底层：
 * ```
 * SocketRunner   → java.net（要内核网络栈、要 TUN 网卡、要配 IP 的权限）
 * UsbSocketRunner → 用户态 TCP + 直接收发 USB 网卡帧（不需要任何特权）
 * ```
 * 协议层（ReceiverSession 等）**一行都不用改**。
 *
 * ## 为什么不用 TUN
 * 普通应用没有 `CAP_NET_ADMIN`，不能给网卡配 IP（`ip addr add` 被拒，rk3399 实测）。
 * `VpnService` 能绕开这个限制，但部分安卓 4 车机没有可用的 VPN 授权页或 libcore 里没有 `Os` 接口。
 * 本类彻底绕开内核网络栈：ARP 自己答、TCP 握手自己完成、数据自己搬。
 *
 * ## 数据通路
 * ```
 * USB bulk-IN → NTB 拆包 → 以太网帧 → UserSpaceStack（ARP/IPv4/TCP）
 *   → 按 id 分派 → SessionLogic.onData
 * 反方向：SessionAction.Write → UserSpaceStack → IPv4 包 → 以太网头 → NTB → USB bulk-OUT
 * ```
 *
 * ## 线程
 * - 一条**接收线程**：从 USB 读 NTB，拆出帧投递给协议线程；
 * - 一条**协议线程**：所有 [SessionLogic] 调用、协议栈推进、发包都在这里串行执行。
 *
 * 协议层因此不需要考虑并发（和 SocketRunner 一样）。
 */
class UsbSocketRunner(
    private val session: SessionLogic,
    private val events: (SessionEvent) -> Unit,
    /**
     * 已经打开的 USB 网卡链路（[NtbPort] 由 NcmUsbLink 实现）。
     * 本类接管它的收发，但不负责打开和关闭。
     */
    private val link: NtbPort,
    private val carAddress: ByteArray,
    private val options: Options = Options(),
) : Closeable {

    class Options(
        val carMac: ByteArray = EthernetEndpoint.DEFAULT_CAR_MAC,
        val readBufferBytes: Int = 64 * 1024,
        val stopGraceMillis: Long = 3_000,
        val threadName: String = "openhc-usb-stack",
        val log: (String) -> Unit = {},
        /** 没有定时任务时协议线程多久醒一次（毫秒）。 */
        val idlePollMillis: Long = 20,
        /** 主动连接的超时（毫秒）。 */
        val connectTimeoutMillis: Long = 5_000,
        /** USB 读超时（毫秒）。 */
        val usbReadTimeoutMillis: Int = 500,
        /** 连续读错多少次算链路断开。 */
        val maxConsecutiveUsbErrors: Int = 25,
        /**
         * 刚开链路这段时间（毫秒）里 USB 读失败不算断链。
         *
         * 手机切进 NCM 后，数据口要先被 SET_INTERFACE 切到带端点的备用设置，端点才就绪；
         * 在这之前 bulk-IN 会一直立刻返回 -1。按 25 次 × 20ms 算，0.5 秒就"连续出错 25 次"，
         * 链路刚开就被误判成断了（实测日志里每次都是 0.58 秒后判定断开）。
         */
        val startupGraceMillis: Long = 5_000,
        /**
         * 连续出错至少要持续这么久（毫秒）才判链路断开。
         *
         * 光看次数不够：有的车机上 `bulkTransfer` 在「这段时间没有数据」时也会立刻返回 -1
         * （而不是等满超时），0.5 秒就凑满次数。次数和时长两个条件都满足才判死。
         */
        val minErrorDurationMillis: Long = 1_500,
        /** 单个以太网帧的上限（MTU 1500 足够，留些余量）。 */
        val maxFrameBytes: Int = 2048,
        /**
         * 待发 NTB 队列的上限（块数）。
         *
         * 发送在单独的线程上做，队列是协议线程和发送线程之间的缓冲。手机收得慢时队列会积压，
         * 积到上限就丢最老的帧——投屏丢几帧比把协议线程堵死（画面卡住、保活判死断连）好得多。
         * 一帧一块，投屏满速约 60 帧/秒，128 块相当于 2 秒的余量。
         */
        val maxQueuedBlocks: Int = 128,
    )

    /** 一个 [SessionAction] 分配的 id 对应什么。 */
    private sealed class Resource(val id: Int) {
        /** 一条已建立的 TCP 连接（服务端 accept 的或主动 connect 的）。 */
        class Tcp(id: Int, val tuple: TcpTuple) : Resource(id)

        /** 一个监听（[SessionAction.Listen]）。 */
        class Listen(id: Int, val channel: SessionChannel, val port: Int, val acceptId: Int) : Resource(id)

        /** 一个 UDP 绑定。 */
        class Udp(id: Int, val port: Int) : Resource(id)
    }

    /** 主动连接，等协议栈把它推进到 ESTABLISHED。 */
    private class PendingConnect(val id: Int, val tuple: TcpTuple, val startedAt: Long)

    private val endpoint = EthernetEndpoint(carAddress, options.carMac)
    private val stack = UserSpaceStack(carAddress)

    private val lock = Any()
    private val resources = LinkedHashMap<Int, Resource>()
    private val pendingConnects = LinkedHashMap<Int, PendingConnect>()

    /** 出向 UDP 的目标（[SessionAction.OpenUdp] 的 remoteHost:remotePort）。 */
    private val remoteUdpTargets = HashMap<Int, Pair<String, Int>>()

    /** 收到的以太网帧（接收线程 → 协议线程）。 */
    private val inboundFrames = LinkedBlockingQueue<Frame>()

    private val running = AtomicBoolean(true)
    private val terminated = CountDownLatch(1)
    private var started = false
    private var receiveThread: Thread? = null

    @Volatile
    private var loopThread: Thread? = null

    @Volatile
    var failure: Throwable? = null
        private set

    /** 链路是不是因为 USB 出错而断了。 */
    @Volatile
    var linkLost: Boolean = false
        private set

    val isTerminated: Boolean get() = terminated.count == 0L

    /** 一块从 USB 读上来的帧；[task] 非空时是一个要在协议线程上执行的任务（不是网络数据）。 */
    private class Frame(
        val data: ByteArray,
        val length: Int,
        val task: ((Long) -> List<SessionOutput>)? = null,
    )

    // 计数，排查用。
    private val framesFromPhone = AtomicLong()
    private val framesToPhone = AtomicLong()
    private val malformedNtb = AtomicLong()
    private val handledFrames = AtomicLong()

    /** 交给会话的 UDP 数据报数（声音走 UDP 时能看出有没有到）。 */
    private val datagramCount = AtomicLong()

    /** NTB 发送序号；与 [sendLock] 一起保证按实际发送顺序递增。 */
    private val sequence = AtomicInteger(0)
    private val sendLock = Any()

    /** [deliverReceivedData] 复用的读缓冲和 TCP 资源快照（只在协议线程上用，不用加锁保护内容）。 */
    private val readBuffer = ByteArray(options.readBufferBytes)
    private val tcpSnapshot = ArrayList<Resource.Tcp>()

    /** 协议线程组好的 NTB，等 [sendLoop] 写进 USB。 */
    private val outboundBlocks = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    private var sendThread: Thread? = null
    private val droppedBlocks = AtomicLong()
    private val failedSends = AtomicLong()

    // ------------------------------------------------------------------ 生命周期

    /** 启动接收线程和协议线程。只能调用一次。 */
    fun start() {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        val receiver = Thread({ receiveLoop() }, "${options.threadName}-usb")
        receiver.isDaemon = true
        receiveThread = receiver
        receiver.start()

        val protocol = Thread({ runLoop() }, options.threadName)
        protocol.isDaemon = true
        loopThread = protocol
        protocol.start()

        val sender = Thread({ sendLoop() }, "${options.threadName}-send")
        sender.isDaemon = true
        sendThread = sender
        sender.start()
    }

    /** 请求结束会话（非阻塞）。 */
    fun stop() {
        running.set(false)
        inboundFrames.add(Frame(STOP_MARKER, 0))
    }

    /**
     * 在协议线程上执行 [task]（例如 `session.sendInput(…)`），执行它返回的动作。参数是当前单调时钟毫秒。
     *
     * 和 [SocketRunner.submit] 同义：上层按当前走的是 TUN 还是用户态协议栈，挑一个执行器投任务即可。
     */
    fun submit(task: (Long) -> List<SessionOutput>) {
        inboundFrames.add(Frame(STOP_MARKER, 0, task))
    }

    fun awaitTermination(timeoutMillis: Long): Boolean = terminated.await(timeoutMillis, TimeUnit.MILLISECONDS)

    override fun close() {
        synchronized(lock) {
            if (!started) {
                started = true
                terminated.countDown()
                return
            }
        }
        stop()
        if (Thread.currentThread() === loopThread) return
        if (!awaitTermination(options.stopGraceMillis)) options.log("协议线程没有按时结束")
        receiveThread?.let { thread ->
            try {
                thread.join(options.stopGraceMillis)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        // 发送线程用 200ms 轮询等队列，running=false 之后最多再跑一轮就退出。
        sendThread?.let { thread ->
            try {
                thread.join(options.stopGraceMillis)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        outboundBlocks.clear()
    }

    // ------------------------------------------------------------------ 接收线程

    /** 从 USB 读 NTB，拆出以太网帧投给协议线程。 */
    private fun receiveLoop() {
        val buffer = ByteArray(link.receiveSize)
        val sink = Ntb16.DatagramSink { frame, offset, length ->
            if (length <= 0) return@DatagramSink
            if (length > options.maxFrameBytes) return@DatagramSink
            framesFromPhone.incrementAndGet()
            // 复制一份投递：USB 缓冲马上会被下一次读复用。
            inboundFrames.add(Frame(frame.copyOfRange(offset, offset + length), length))
        }
        var consecutiveErrors = 0
        var firstErrorAt = 0L
        val startedAt = System.currentTimeMillis()
        var loggedFrames = 0L
        var loggedEmptyReads = 0L
        var loggedErrors = 0L
        var reclaimed = false
        while (running.get()) {
            val count = try {
                link.receive(buffer, options.usbReadTimeoutMillis)
            } catch (e: Exception) {
                -1
            }
            if (count < 0) {
                if (loggedErrors++ % 50L == 0L) {
                    val why = (link as? NtbPortError)?.lastError
                    options.log("USB 读返回 $count（第 ${loggedErrors} 次），继续重试${if (why != null) "：$why" else ""}")
                }
                if (consecutiveErrors == 0) firstErrorAt = System.currentTimeMillis()
                consecutiveErrors++
                val nowMs = System.currentTimeMillis()
                // 两个条件都满足才算断链：出错次数够多，而且已经连续错了够久；刚开链路那段还额外给宽限期。
                // 只看次数会在 0.5 秒内判死（手机网卡刚切过来时读会一直立刻返回 -1）。
                val inStartupGrace = nowMs - startedAt < options.startupGraceMillis
                val lastedLongEnough = nowMs - firstErrorAt >= options.minErrorDurationMillis
                if (!inStartupGrace && lastedLongEnough && consecutiveErrors >= options.maxConsecutiveUsbErrors) {
                    // 判死之前先试一次把接口抢回来：车机上装了系统级投屏应用（sharedUserId=android.uid.system）
                    // 时，它不需要 USB 授权就能直接操作 usbfs，会在收发期间把数据口抢走。
                    // 抢得回来就接着跑，抢不回来才当链路真断了。
                    val errorPort = link as? NtbPortError
                    if (!reclaimed && errorPort != null && errorPort.reclaim()) {
                        reclaimed = true
                        options.log("USB 接口被别的进程抢走过，已重新抢回来，继续收发")
                        consecutiveErrors = 0
                        firstErrorAt = 0L
                        continue
                    }
                    linkLost = true
                    options.log("USB 读连续出错 $consecutiveErrors 次（持续 ${nowMs - firstErrorAt}ms），判定链路断开")
                    running.set(false)
                    inboundFrames.add(Frame(STOP_MARKER, 0))
                    return
                }
                try {
                    Thread.sleep(20)
                } catch (e: InterruptedException) {
                    return
                }
                continue
            }
            consecutiveErrors = 0
            firstErrorAt = 0L
            if (count == 0) {
                // 读超时：手机还一个包都没发过来时，这个日志能区分"USB 没数据"和"解析丢了"。
                if (loggedEmptyReads++ % 20L == 0L) options.log("USB 读超时无数据（第 ${loggedEmptyReads} 次），已收帧 ${framesFromPhone.get()}")
                continue
            }
            if (loggedFrames == 0L) options.log("首次从 USB 读到 ${count} 字节")
            try {
                Ntb16.parse(buffer, 0, count, sink)
                if (framesFromPhone.get() > loggedFrames) {
                    loggedFrames = framesFromPhone.get()
                    if (loggedFrames <= 5L || loggedFrames % 200L == 0L) options.log("累计收到 $loggedFrames 个以太网帧")
                }
            } catch (e: MalformedMessageException) {
                // 单块坏数据只丢这一块，线程必须活着，否则整条链路会静默失效。
                if (malformedNtb.incrementAndGet() == 1L) options.log("收到格式不对的 NTB：${e.message}")
            } catch (e: Exception) {
                if (malformedNtb.incrementAndGet() == 1L) options.log("解析 NTB 出错：${describe(e)}")
            }
        }
    }

    // ------------------------------------------------------------------ 协议线程

    private fun runLoop() {
        try {
            execute(session.start(now()))
            while (!session.isEnded && running.get()) {
                val frame = inboundFrames.poll(waitMillis(), TimeUnit.MILLISECONDS)
                if (!running.get() && (frame == null || (frame.length == 0 && frame.task == null))) break
                if (frame != null) {
                    val task = frame.task
                    if (task != null) {
                        execute(task(now()))
                    } else if (frame.length > 0) {
                        handleFrame(frame)
                    }
                }
                tick()

                val due = session.nextTickAtMillis
                if (!session.isEnded && due != null && now() >= due) {
                    execute(session.onTick(now()))
                }
            }
        } catch (t: Throwable) {
            failure = t
            options.log("协议线程意外结束：${describe(t)}")
        } finally {
            running.set(false)
            terminated.countDown()
        }
    }

    private fun waitMillis(): Long {
        val sessionDue = session.nextTickAtMillis
        val stackDue = stack.nextTimeoutMillis()
        val due = listOfNotNull(sessionDue, stackDue).minOrNull() ?: return options.idlePollMillis
        return (due - now()).coerceIn(0, options.idlePollMillis)
    }

    /** 处理一个收到的以太网帧。 */
    private fun handleFrame(frame: Frame) {
        val handled = handledFrames.incrementAndGet()
        try {
            val result = endpoint.handleFromPhone(frame.data, 0, frame.length, endpointOutput)
            // 只在前 20 帧打明细（握手那几帧，排查最有用）。以前条件是「非 ARP 忽略就打」，等于每个 TCP
            // 数据帧都打一条：投屏时每秒几十帧，日志刷爆 logcat（chatty 开始丢日志）、还要写诊断文件，
            // 协议线程被拖慢，画面跟着卡。后面的帧只走计数器，见 receiveLoop 的「累计收到」。
            if (handled <= 20L) {
                options.log("收到帧：${describeFrame(frame)} → $result")
            }
        } catch (e: Exception) {
            options.log("处理帧出错：${describe(e)}")
        }
        drainStack(now())
    }

    /** 帧的类型摘要，排查用（不解析内容，只看以太网类型和 IP 协议号）。 */
    private fun describeFrame(frame: Frame): String {
        if (frame.length < Ethernet.HEADER_LENGTH) return "太短(${frame.length})"
        val type = ((frame.data[12].toInt() and 0xFF) shl 8) or (frame.data[13].toInt() and 0xFF)
        val base = "len=${frame.length} etherType=0x${Integer.toHexString(type)}"
        if (type == 0x0806 && frame.length >= Ethernet.HEADER_LENGTH + 28) {
            val arp = Ethernet.HEADER_LENGTH
            fun ip(at: Int) = (0..3).joinToString(".") { (frame.data[arp + at + it].toInt() and 0xFF).toString() }
            val op = ((frame.data[arp + 6].toInt() and 0xFF) shl 8) or (frame.data[arp + 7].toInt() and 0xFF)
            return "$base ARP op=$op sender=${ip(14)} target=${ip(24)}" +
                " targetMacOk=${frame.data[arp + 18] != 0.toByte() || frame.data[arp + 19] != 0.toByte()}"
        }
        if (type != 0x0800 || frame.length < Ethernet.HEADER_LENGTH + 20) return base
        val ip = Ethernet.HEADER_LENGTH
        val protocol = frame.data[ip + 9].toInt() and 0xFF
        val src = (0..3).joinToString(".") { (frame.data[ip + 12 + it].toInt() and 0xFF).toString() }
        val dst = (0..3).joinToString(".") { (frame.data[ip + 16 + it].toInt() and 0xFF).toString() }
        return "$base ip $src -> $dst proto=$protocol"
    }

    /** [EthernetEndpoint] 的处理结果去处。 */
    private val endpointOutput = object : EthernetEndpoint.Output {
        override fun sendToPhone(frame: ByteArray, offset: Int, length: Int) {
            sendEthernetFrame(frame, offset, length)
        }

        override fun deliverToTunnel(packet: ByteArray, offset: Int, length: Int) {
            // TUN 的替代品就是用户态协议栈：把 IPv4 包直接交给它。
            stack.onIpv4Packet(packet, offset, length, now())
        }
    }

    /** 协议线程每次循环：推进栈定时器、检查主动连接、搬运数据。 */
    private fun tick() {
        val nowMillis = now()
        stack.onTick(nowMillis)
        checkPendingConnects(nowMillis)
        drainStack(nowMillis)
    }

    /** 把协议栈攒下的输出全部送出去，并把收到的数据交给会话。 */
    private fun drainStack(nowMillis: Long) {
        // 1. 栈里待发的 IP 包 → 加以太网头发出去。
        for (packet in stack.takeOutboundPackets()) sendIpPacket(packet)

        // 2. 新完成的入向连接 → 通知会话"accept 到一条"。
        while (true) {
            val connection = stack.acceptTcp() ?: break
            val listener = findListenByPort(connection.tuple.localPort)
            if (listener == null) {
                options.log("accept 到连接但找不到对应监听（端口 ${connection.tuple.localPort}），丢弃")
                stack.closeTcp(connection.tuple, nowMillis)
                continue
            }
            synchronized(lock) {
                resources[listener.acceptId] = Resource.Tcp(listener.acceptId, connection.tuple)
            }
            val remote = TcpTuple.formatAddress(connection.tuple.remoteAddress)
            execute(session.onAccepted(listener.acceptId, remote, nowMillis))
        }

        // 3. 已建立连接上收到的数据 → 交给会话。
        deliverReceivedData(nowMillis)

        // 3b. 收到的 UDP 数据报 → 交给会话。声音（老鸿蒙走 UDP）和保活都靠它，少了就是「连上了没声音」。
        deliverDatagrams(nowMillis)

        // 4. 栈里已关闭的连接 → 通知会话。
        // 带上原因（RST / 重传耗尽 / 挥手完成 / TIME_WAIT 到期）：以前只通知「关了一条」，
        // 「连上一会儿自己断」时完全看不出是手机主动断、还是我们的包没发出去、还是保活判死。
        for (closed in stack.takeClosedConnections()) {
            val id = findTcpId(closed.tuple) ?: continue
            synchronized(lock) { resources.remove(id) }
            val reason = "${closed.tuple}：${closed.reason}"
            options.log("连接已关闭 —— $reason")
            execute(session.onClosed(id, nowMillis))
        }
    }

    /** 把各条连接上收到的数据交给会话。 */
    private fun deliverReceivedData(nowMillis: Long) {
        // 复用同一块读缓冲：以前每帧都新建 64KB 数组（投屏 30+ 帧/秒 ≈ 每秒 2MB），
        // GC 一忙画面就卡、就不跟手。这里只分配一次，后面一直用它。
        val buffer = readBuffer
        // 资源表可能在这个线程之外被改（execute 里 accept 新连接），先取一份快照，但快照列表也复用。
        val tcpResources: List<Resource.Tcp>
        synchronized(lock) {
            tcpSnapshot.clear()
            for (resource in resources.values) {
                if (resource is Resource.Tcp) tcpSnapshot.add(resource)
            }
            tcpResources = tcpSnapshot
        }
        for (resource in tcpResources) {
            val connection = stack.connectionByTuple(resource.tuple) ?: continue
            while (true) {
                val count = connection.read(buffer)
                if (count <= 0) break
                // 只有真的读满整块时才复制：短读直接用 copyOf(count)，和以前行为一致。
                val data = if (count == buffer.size) buffer.copyOf() else buffer.copyOf(count)
                execute(session.onData(resource.id, data, 0, data.size, nowMillis))
            }
        }
    }

    /**
     * 把用户态栈收到的 UDP 数据报交给会话。
     *
     * 会话里有两类 UDP 端点：保活（[SessionAction.OpenUdp]，绑的是我们自己分配的本地端口）和
     * 音频（[SessionAction.BindUdp]，老鸿蒙手机走 UDP 送声音）。两者都按**本地端口**对应回 id，
     * 找不回的说明是没人要的包，直接丢。
     */
    private fun deliverDatagrams(nowMillis: Long) {
        val datagrams = stack.takeDatagrams()
        if (datagrams.isEmpty()) return
        for (datagram in datagrams) {
            val id = findUdpIdByPort(datagram.destinationPort)
            if (id == null) {
                options.log("收到 UDP 数据报但找不到对应绑定（端口 ${datagram.destinationPort}），丢弃")
                continue
            }
            datagramCount.incrementAndGet()
            execute(session.onDatagram(id, datagram.payload, 0, datagram.payload.size, nowMillis))
        }
    }

    /** 按本地端口找 UDP 端点 id。 */
    private fun findUdpIdByPort(port: Int): Int? = synchronized(lock) {
        resources.values.filterIsInstance<Resource.Udp>().firstOrNull { udp -> udp.port == port }?.id
    }

    /** 主动连接建立或超时。 */
    private fun checkPendingConnects(nowMillis: Long) {
        val established = ArrayList<PendingConnect>()
        for (pending in synchronized(lock) { pendingConnects.values.toList() }) {
            when (stack.stateOf(pending.tuple)) {
                TcpState.ESTABLISHED -> established.add(pending)
                null -> {
                    synchronized(lock) { pendingConnects.remove(pending.id) }
                    execute(session.onIoError(pending.id, "连接已关闭", nowMillis))
                }
                else -> if (nowMillis - pending.startedAt > options.connectTimeoutMillis) {
                    synchronized(lock) { pendingConnects.remove(pending.id) }
                    execute(session.onIoError(pending.id, "连接超时", nowMillis))
                }
            }
        }
        for (pending in established) {
            synchronized(lock) { pendingConnects.remove(pending.id) }
            execute(session.onConnected(pending.id, nowMillis))
        }
    }

    // ------------------------------------------------------------------ 发送

    /** 把一个 IPv4 包加以太网头发出去。 */
    private fun sendIpPacket(packet: ByteArray) {
        // 在包前面腾出以太网头的位置，让 EthernetEndpoint 填。
        val framed = ByteArray(Ethernet.HEADER_LENGTH + packet.size)
        System.arraycopy(packet, 0, framed, Ethernet.HEADER_LENGTH, packet.size)
        when (endpoint.wrapForPhone(framed, Ethernet.HEADER_LENGTH, packet.size)) {
            EthernetEndpoint.Outbound.WRAPPED -> {
                val length = endpoint.frameLength(framed, Ethernet.HEADER_LENGTH)
                sendEthernetFrame(framed, 0, length)
            }
            EthernetEndpoint.Outbound.NO_PHONE_YET ->
                options.log("还不知道手机的 MAC，丢弃一个出向包")
            EthernetEndpoint.Outbound.DROPPED ->
                options.log("出向包格式不对，已丢弃")
        }
    }

    /**
     * 一个以太网帧 → 一块 NTB → 交给发送线程。
     *
     * **NTB 头必须由 [Ntb16.frameInPlace] 写**：签名、块长度、序号、NDP16 都在里面，
     * 只把数据拷进去、头留 0 的话手机收到会当垃圾丢掉（ARP 应答发不出去就是这么来的）。
     * 序号在组帧时（协议线程上，[sendLock] 里）就取，保证和实际发送顺序一致。
     *
     * **写 USB 不在协议线程上做**：`bulkTransfer` 是同步的，OUT 端点一忙（手机收得慢、端点 NAK）
     * 就要等到超时才返回。以前它直接在这里调，整个协议线程跟着停——读帧、推进栈、跑保活全停，
     * 表现就是画面卡住不跟手，停够 10 秒保活判死、连接自己断掉。现在只组帧入队，由 [sendLoop]
     * 那条线程去写；队列有上限，积压到上限说明链路真堵了，丢掉最老的帧（投屏丢帧比卡死好）。
     */
    private fun sendEthernetFrame(frame: ByteArray, offset: Int, length: Int) {
        if (length <= 0 || length > options.maxFrameBytes) return
        val layout = link.outLayout
        val block = Ntb16.blockLength(layout, length, link.zlpPacketSize)
        if (block > link.maxOutBlockLength) {
            options.log("帧太长，组出来的 NTB 超过手机能收的上限（$length 字节 → $block），已丢弃")
            return
        }
        val buffer = ByteArray(block)
        System.arraycopy(frame, offset, buffer, layout.datagramOffset, length)
        synchronized(sendLock) {
            Ntb16.frameInPlace(buffer, layout, length, sequence.getAndIncrement(), link.zlpPacketSize)
        }
        // 队列满就丢最老的：协议线程绝不能因为发送而阻塞。
        while (outboundBlocks.size >= options.maxQueuedBlocks) {
            outboundBlocks.poll() ?: break
            droppedBlocks.incrementAndGet()
        }
        outboundBlocks.add(buffer)
    }

    /**
     * 发送线程：把协议线程组好的 NTB 写进 USB。
     *
     * 单独一条线程的意义见 [sendEthernetFrame]：`bulkTransfer` 是同步的，不能占着协议线程。
     */
    private fun sendLoop() {
        while (running.get()) {
            val block = try {
                outboundBlocks.poll(200, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                return
            } ?: continue
            val ok = try {
                link.send(block, block.size, SEND_TIMEOUT_MILLIS)
            } catch (e: Exception) {
                options.log("发帧出错：${describe(e)}")
                false
            }
            if (ok) {
                framesToPhone.incrementAndGet()
            } else {
                // 发送失败按次记太吵（链路抖动时会连成串），每 50 次记一条。
                if (failedSends.incrementAndGet() % 50L == 1L) {
                    options.log("发帧失败（${block.size} 字节），已丢弃；累计失败 ${failedSends.get()} 次")
                }
            }
        }
    }

    // ------------------------------------------------------------------ 动作执行

    private fun execute(outputs: List<SessionOutput>) {
        for (output in outputs) {
            when (output) {
                is SessionAction.Listen -> listen(output)
                is SessionAction.Connect -> connect(output)
                is SessionAction.Write -> write(output)
                is SessionAction.Close -> closeResource(output.id)
                is SessionAction.OpenUdp -> openUdp(output)
                is SessionAction.BindUdp -> bindUdp(output)
                is SessionAction.SendDatagram -> sendDatagram(output)
                is SessionAction.SendDatagramTo -> sendDatagramTo(output)
                is SessionEvent -> deliver(output)
            }
        }
    }

    private fun deliver(event: SessionEvent) {
        try {
            events(event)
        } catch (e: Exception) {
            options.log("事件回调抛出异常（${describe(e)}），已忽略")
        }
    }

    private fun listen(action: SessionAction.Listen) {
        // 会话里 AUTH / DMSDP / 麦克风的监听都是 port = 0（要系统分配），
        // 内核版由 ServerSocket.localPort 回报；这里必须用用户态栈分配出的实际端口，
        // 否则 0 会一路传下去（曾经直接 require 失败，报"端口非法: 0"）。
        val port = stack.listenTcp(action.port)
        synchronized(lock) {
            resources[action.id] = Resource.Listen(action.id, action.channel, port, action.acceptId)
        }
        execute(session.onListening(action.id, port, now()))
    }

    private fun connect(action: SessionAction.Connect) {
        val address = ipv4ToInt(action.host)
        if (address == null) {
            execute(session.onIoError(action.id, "连接目标地址不合法：${action.host}", now()))
            return
        }
        val connection = stack.connectTcp(address, action.port, now())
        if (connection == null) {
            execute(session.onIoError(action.id, "连接 ${action.host}:${action.port} 失败：连接数已满", now()))
            return
        }
        synchronized(lock) {
            resources[action.id] = Resource.Tcp(action.id, connection.tuple)
            pendingConnects[action.id] = PendingConnect(action.id, connection.tuple, now())
        }
    }

    private fun write(action: SessionAction.Write) {
        val resource = synchronized(lock) { resources[action.id] } as? Resource.Tcp ?: return
        stack.writeTcp(resource.tuple, action.bytes, 0, action.bytes.size, now())
    }

    private fun openUdp(action: SessionAction.OpenUdp) {
        // 用户态栈统一按"绑本地端口"处理，发送时再指定目标。
        val port = stack.bindUdp(0)
        synchronized(lock) { resources[action.id] = Resource.Udp(action.id, port) }
        remoteUdpTargets[action.id] = action.remoteHost to action.remotePort
    }

    private fun bindUdp(action: SessionAction.BindUdp) {
        val port = stack.bindUdp(action.localPort)
        synchronized(lock) { resources[action.id] = Resource.Udp(action.id, port) }
        options.log("绑 UDP 端口 ${action.localHost}:$port（${action.channel.name}）")
        execute(session.onListening(action.id, port, now()))
    }

    private fun sendDatagram(action: SessionAction.SendDatagram) {
        val resource = synchronized(lock) { resources[action.id] } as? Resource.Udp ?: return
        val target = remoteUdpTargets[action.id]
        if (target == null) {
            options.log("UDP 发送缺少目标地址（id=${action.id}）")
            return
        }
        val address = ipv4ToInt(target.first) ?: return
        stack.sendUdp(address, target.second, resource.port, action.bytes)
        for (packet in stack.takeOutboundPackets()) sendIpPacket(packet)
    }

    /** 往指定地址发一个 UDP 数据报（socket 是 bind 出来的，目标逐包给）。 */
    private fun sendDatagramTo(action: SessionAction.SendDatagramTo) {
        val resource = synchronized(lock) { resources[action.id] } as? Resource.Udp ?: return
        val address = ipv4ToInt(action.host)
        if (address == null) {
            options.log("UDP 发送的目标地址不是 IPv4：${action.host}")
            return
        }
        stack.sendUdp(address, action.port, resource.port, action.bytes)
        for (packet in stack.takeOutboundPackets()) sendIpPacket(packet)
    }

    private fun closeResource(id: Int) {
        val resource = synchronized(lock) { resources.remove(id) } ?: return
        when (resource) {
            is Resource.Listen -> stack.stopListening(resource.port)
            is Resource.Tcp -> stack.closeTcp(resource.tuple, now())
            is Resource.Udp -> Unit
        }
        synchronized(lock) { pendingConnects.remove(id) }
        remoteUdpTargets.remove(id)
    }

    // ------------------------------------------------------------------ 工具

    private fun findListenByPort(port: Int): Resource.Listen? = synchronized(lock) {
        resources.values.filterIsInstance<Resource.Listen>().firstOrNull { listen -> listen.port == port }
    }

    private fun findTcpId(tuple: TcpTuple): Int? = synchronized(lock) {
        resources.values.filterIsInstance<Resource.Tcp>().firstOrNull { tcp -> tcp.tuple == tuple }?.id
    }

    /** 把 "192.168.66.1" 转成 Int（网络序）。格式不对返回 null。 */
    private fun ipv4ToInt(host: String): Int? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        var value = 0
        for (part in parts) {
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            value = (value shl 8) or octet
        }
        return value
    }

    private fun now(): Long = System.nanoTime() / 1_000_000

    private fun describe(t: Throwable): String = "${t.javaClass.simpleName}: ${t.message}"

    companion object {
        /** 发一块 NTB 的超时（毫秒）。 */
        private const val SEND_TIMEOUT_MILLIS = 1_000

        /** 结束标记：一个长度为 0 的"帧"。 */
        private val STOP_MARKER = ByteArray(0)
    }
}
