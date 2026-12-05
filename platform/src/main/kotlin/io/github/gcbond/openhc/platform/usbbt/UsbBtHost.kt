package io.github.gcbond.openhc.platform.usbbt

import io.github.gcbond.openhc.platform.bluetooth.RfcommEndpoint
import io.github.gcbond.openhc.platform.bluetooth.RfcommEvents
import java.util.UUID

/**
 * 外置蓝牙主机：把 HCI 控制器、L2CAP、SDP、RFCOMM 串成一条能用的链路，并实现 OpenHC 的 [RfcommEndpoint]。
 *
 * 一个手机连上来的完整路径：
 * ```
 * 手机 page 我们 → CONNECTION_REQUEST → ACCEPT_CONNECTION_REQUEST
 *              → CONNECTION_COMPLETE（拿到句柄、对端地址）
 *              → SSP：IO 能力交换 / 数字比对（车机无人值守，全部自动答应）
 * 手机连 L2CAP PSM 0x0001 → SDP 查 FE35 在哪个通道
 * 手机连 L2CAP PSM 0x0003 → RFCOMM：SABM(0) → PN → MSC → SABM(n) → 数据
 * ```
 * 会话层只看到 [RfcommEndpoint] 的两个回调（开了、有数据了），完全不用知道下面是自己写的协议栈。
 *
 * 线程：HCI 事件在事件线程、ACL 在 ACL 线程，状态都加锁；回调直接在这些线程上调，和系统栈的行为一致
 * （会话层本来就是按这个前提写的：回调里不阻塞）。
 */
class UsbBtHost(
    private val controller: UsbBtController,
    private val log: (String) -> Unit,
    private val keyStore: LinkKeyStore = LinkKeyStore.NONE,
) {

    /** 链路密钥的存放处：关机重启后还能回连，不必让手机重新配对。没有实现时只存内存。 */
    interface LinkKeyStore {
        fun load(): Map<String, ByteArray>

        fun save(address: String, key: ByteArray)

        fun remove(address: String)

        companion object {
            val NONE: LinkKeyStore = object : LinkKeyStore {
                override fun load(): Map<String, ByteArray> = emptyMap()
                override fun save(address: String, key: ByteArray) = Unit
                override fun remove(address: String) = Unit
            }
        }
    }

    /** 主动回连时往上层报的事件（和手机连进来那一路的 [RfcommEvents] 分开，语义是「我连不上」）。 */
    interface DialEvents {
        fun onConnected()

        fun onConnectFailed(message: String)

        fun onData(data: ByteArray)

        fun onClosed()

        fun onConnectionError(message: String)

        /** 只用于诊断的说明。 */
        fun onNote(message: String) {}
    }

    /**
     * 手机的经典蓝牙连上 / 断开车机（手机主动连上来的那种）。
     *
     * 为什么要有这个：系统蓝牙那条路上，靠系统的 `ACTION_ACL_CONNECTED` 广播知道手机连没连上车机。
     * 外置 dongle 是我们自己驱动的控制器，**系统不会发那个广播** —— 手机连的是 dongle，不是车机
     * 自带的蓝牙。没有这个回调，「手机蓝牙连上就自动连接」在外置模式下永远不触发。
     *
     * 只报手机主动连上来的（inbound）：车机自己拨出去的那条链路不算「手机连上了」。
     */
    interface LinkEvents {
        fun onPhoneConnected(address: String)

        fun onPhoneDisconnected(address: String)
    }

    private val l2cap: L2capLayer
    private val sdp = SdpServer(log)
    private val rfcomm: RfcommLayer

    /** LE 上的 ATT/GATT 服务端（外置蓝牙：手机连广播进来做服务发现）。 */
    private lateinit var att: AttGattServer

    private val lock = Any()

    /** 每条链路上各层用的 CID。 */
    private class LinkState(val handle: Int, var address: String = "") {
        var sdpCid = 0
        var rfcommCid = 0

        /** 这条链路是手机主动连上来的（true），还是车机自己拨出去的（false）。 */
        var inbound = false

        /** 这条链路已经完成过认证（控制器回报过 Authentication Complete 且成功）。 */
        var authenticated = false

        /** 这条链路已经开了链路加密（控制器回报过 Encryption Change 且 enable=1）。 */
        var encrypted = false
    }

    private val links = HashMap<Int, LinkState>()

    /**
     * 手机连上 / 断开的事件出口。
     *
     * 系统蓝牙那条路靠系统的 `ACTION_ACL_CONNECTED` 广播；外置 dongle 是我们自己驱动的控制器，
     * 系统不会发那个广播，所以这条事件由我们自己报（见 [LinkEvents]）。
     * 没设置时链路照样跑，只是不往上层报连上/断开。
     */
    @Volatile
    var linkEvents: LinkEvents? = null

    /**
     * 这台手机现在是不是已经和 dongle 建好链路了。
     *
     * 手机主动连上来（扫码）时链路就在这儿；车机主动拨的时候没有。
     * 上层用它判断「手机已经连着了就别再拨」—— 同一条链路上车机再去当 mux 发起方，
     * 会和手机的客户端角色撞车，手机那边收不到 UA，链路白断。
     */
    fun hasLinkTo(address: String): Boolean = synchronized(lock) {
        val target = address.uppercase()
        links.values.any { it.address.equals(target, ignoreCase = true) }
    }

    /** 通道号 → 服务（监听中的端点）。关监听后从这里移除，不再接受新连接。 */
    private val services = LinkedHashMap<Int, Endpoint>()

    /**
     * 通道号 → 已建立连接的服务端点。
     *
     * 系统栈里 listener 和 accepted socket 是两个对象，关监听不影响已建立的连接；
     * 我们这里两者共用一个 Endpoint（[services] 里的对象），关监听会把它从 services 移除，
     * 但那条连接还要继续收发（典型：手机连上认证子通道后车机立刻关监听）。
     * 所以连接建立后单独登记在这里，数据/关闭回调优先查它。
     */
    private val connectedServices = LinkedHashMap<Int, Endpoint>()

    /** 存下来的链路密钥，回连时还给手机，省掉重新配对的弹窗。 */
    private val linkKeys = HashMap<String, ByteArray>()

    /**
     * 已确认对不上的链路密钥（按手机地址）。
     *
     * 链路以 0x05（认证失败）/ 0x16（PIN or Key Missing）断开时，控制器**不会**发
     * Authentication Complete，所以走不到「认证失败 → 重新配对」那条逻辑 —— 得在这儿
     * 把这把 key 标成不可信。下次控制器来要 key 时回 Negative Reply，触发双方重新配对。
     *
     * 不这么做就是死循环：拿同一把废 key 连，每次都以 0x16 收场，永远连不上。
     * 实测踩过：2026-12-05 13:07，SDP 查到通道 5，拨过去 0.3 秒就被手机以 0x16 拆了。
     */
    private val untrustedKeys = HashSet<String>()

    /**
     * 正在主动连出去的会话。
     *
     * 同一条链路上可能同时挂着两个拨号会话：控制通道 + 认证子通道
     * （手机那边就是一条 L2CAP 上跑多个 RFCOMM 通道，车机主动回连时照做才对）。
     * 所以按地址、按句柄都存列表，找会话时按 RFCOMM 通道号挑。
     */
    private val dialsByAddress = HashMap<String, MutableList<Dial>>()
    private val dialsByHandle = HashMap<Int, MutableList<Dial>>()

    /** 还没连上的那个拨号会话：等认证/加密回报的都在它身上。 */
    private fun pendingDial(handle: Int): Dial? = synchronized(lock) {
        dialsByHandle[handle]?.firstOrNull { it.phase == PHASE_AUTH }
    }

    /**
     * 按地址找正在建链/认证的拨号会话（手机建链、配对那几步要用）。
     *
     * 只认「自己发过建链请求」的那个：认证子通道是复用已有链路的，
     * 它不能算进来 —— 否则手机自己连上来时会被误判成「车机拨的」。
     */
    private fun pendingDial(address: String): Dial? = synchronized(lock) {
        dialsByAddress[address]?.firstOrNull {
            it.phase == PHASE_LINKING || it.phase == PHASE_AUTH
        }
    }

    /** 按 RFCOMM 通道号找拨号会话：控制通道和认证子通道各占一个通道号。 */
    private fun dialForChannel(handle: Int, channel: Int): Dial? = synchronized(lock) {
        dialsByHandle[handle]?.firstOrNull { it.rfcommChannel == channel }
    }

    /**
     * 还在等建链结果的拨号会话。
     *
     * 控制器拒了建链请求时（Command Status 非 0）只会给 opcode，不带地址，
     * 所以只能按阶段找 —— 这种时候还停在建链阶段的只可能有一个。
     */
    private fun linkingDial(): Dial? = synchronized(lock) {
        dialsByAddress.values.flatten().firstOrNull { it.phase == PHASE_LINKING }
    }

    /** 等某个 L2CAP 通道打开的拨号会话。 */
    private fun dialForCid(handle: Int, cid: Int): Dial? = synchronized(lock) {
        dialsByHandle[handle]?.firstOrNull { it.awaitsCid(cid) }
    }

    /**
     * HCI 事件的排队队列。
     *
     * **必须声明在 [init] 之前**：Kotlin 按声明顺序初始化属性和 init 块，
     * 声明在 init 后面的话，init 里 [startEventWorker] 起的工作线程拿到的
     * 是还没赋值的 null —— 表现为应用一启动就崩
     * （`NullPointerException … LinkedBlockingQueue.take() on a null object reference`）。
     */
    private val eventQueue = java.util.concurrent.LinkedBlockingQueue<Hci.Event>()

    init {
        synchronized(lock) { linkKeys.putAll(keyStore.load().mapValues { it.value.copyOf() }) }
        if (linkKeys.isNotEmpty()) log("回连：已载入 ${linkKeys.size} 个手机配对的链路密钥")

        l2cap = L2capLayer(
            writer = object : L2capLayer.Writer {
                override fun writeAcl(handle: Int, packetBoundary: Int, payload: ByteArray): Boolean =
                    controller.writeAcl(handle, packetBoundary, payload)
            },
            events = object : L2capLayer.Events {
                override fun onChannelRequested(handle: Int, cid: Int, psm: Int): Boolean = true

                override fun onChannelOpen(handle: Int, cid: Int, psm: Int) {
                    synchronized(lock) {
                        val link = links.getOrPut(handle) { LinkState(handle) }
                        when (psm) {
                            L2capLayer.PSM_SDP -> link.sdpCid = cid
                            L2capLayer.PSM_RFCOMM -> link.rfcommCid = cid
                        }
                    }
                    log("L2CAP 通道就绪：句柄 $handle，PSM 0x${psm.toString(16)}，CID $cid")
                    val dial = dialForCid(handle, cid)
                    dial?.onL2capOpen(cid, psm)
                }

                override fun onChannelFailed(handle: Int, cid: Int, reason: String) {
                    val dial = dialForCid(handle, cid) ?: return
                    dial.onL2capFailed(cid, reason)
                }

                override fun onChannelData(handle: Int, cid: Int, data: ByteArray) {
                    // 主动回连时那条 SDP 通道是我方发起的，数据要交给客户端解析，不能当服务端请求处理。
                    val dial = dialForCid(handle, cid)
                    if (dial != null && dial.sdpCid == cid) {
                        dial.onSdpReply(data)
                        return
                    }
                    val psm = synchronized(lock) {
                        val link = links[handle] ?: return
                        when (cid) {
                            link.sdpCid -> L2capLayer.PSM_SDP
                            link.rfcommCid -> L2capLayer.PSM_RFCOMM
                            else -> 0
                        }
                    }
                    when (psm) {
                        L2capLayer.PSM_SDP -> {
                            val reply = sdp.onPdu(data) ?: return
                            l2cap.send(handle, cid, reply)
                        }

                        L2capLayer.PSM_RFCOMM -> rfcomm.onFrame(handle, data)
                        else -> log("L2CAP 收到 CID $cid 的数据，但没有登记过它，丢弃")
                    }
                }

                override fun onChannelClosed(handle: Int, cid: Int) {
                    val wasRfcomm = synchronized(lock) {
                        val link = links[handle] ?: return
                        if (link.rfcommCid == cid) {
                            link.rfcommCid = 0
                            true
                        } else {
                            if (link.sdpCid == cid) link.sdpCid = 0
                            false
                        }
                    }
                    if (wasRfcomm) rfcomm.onLinkClosed(handle)
                }

                override fun onLinkLost(handle: Int) {
                    synchronized(lock) { links.remove(handle) }
                    rfcomm.onLinkClosed(handle)
                    // 同一条链路上可能挂着控制通道和认证子通道两个会话，都要通知。
                    val dials = synchronized(lock) { dialsByHandle.remove(handle) } ?: emptyList()
                    for (dial in dials) dial.onLinkLost()
                }
            },
            log = log,
        )

        rfcomm = RfcommLayer(
            send = { handle, frame ->
                val cid = synchronized(lock) { links[handle]?.rfcommCid ?: 0 }
                if (cid == 0) {
                    log("RFCOMM 想发帧，但句柄 $handle 上没有 RFCOMM 通道")
                    false
                } else {
                    l2cap.send(handle, cid, frame)
                }
            },
            events = object : RfcommLayer.Events {
                override fun onChannelRequested(handle: Int, channel: Int): Boolean {
                    val endpoint = synchronized(lock) { services[channel] }
                    val ok = endpoint != null && endpoint.isListening
                    log("RFCOMM 请求打开通道 $channel：${if (ok) "接受" else "没有服务在听"}")
                    return ok
                }

                override fun onChannelOpened(handle: Int, channel: Int) {
                    val dial = dialForChannel(handle, channel)
                    if (dial != null) {
                        dial.onRfcommOpened()
                        return
                    }
                    val endpoint = synchronized(lock) {
                        // 连接建立后单独登记：即使上层随即关掉监听（services 被移除），
                        // 这条连接还要继续收数据和报关闭。
                        services[channel] ?: connectedServices[channel]
                    } ?: return
                    val address = synchronized(lock) { links[handle]?.address ?: "" }
                    endpoint.attach(handle)
                    synchronized(lock) { connectedServices[channel] = endpoint }
                    endpoint.events.onAccepted(address)
                }

                override fun onData(handle: Int, channel: Int, data: ByteArray) {
                    val dial = dialForChannel(handle, channel)
                    if (dial != null) {
                        dial.onRfcommData(data)
                        return
                    }
                    val endpoint = synchronized(lock) {
                        connectedServices[channel] ?: services[channel]
                    } ?: return
                    endpoint.events.onData(data)
                }

                override fun onChannelClosed(handle: Int, channel: Int, reason: String) {
                    log("RFCOMM 通道 $channel 关闭：$reason")
                    val dial = dialForChannel(handle, channel)
                    if (dial != null) {
                        dial.onRfcommClosed(reason)
                        return
                    }
                    val endpoint = synchronized(lock) {
                        val found = connectedServices[channel] ?: services[channel]
                        connectedServices.remove(channel)
                        found
                    } ?: return
                    if (endpoint.detach(handle)) endpoint.events.onClosed()
                }
            },
            log = log,
        )

        controller.onAcl = { handle, boundary, payload -> l2cap.onAcl(handle, boundary, payload) }
        // LE 链路（手机连广播进来的）：ACL 上是 ATT（固定通道 4），交给裸 ATT/GATT 服务端。
        att = AttGattServer(deviceName = controller.localName, log = log)
        att.sender = { handle, pdu ->
            // L2CAP 头：长度 + 固定通道 0x0004。LE ACL 缓冲 27 字节，ATT MTU 23 正好一包。
            val wrapped = ByteArray(4 + pdu.size)
            wrapped[0] = (pdu.size and 0xFF).toByte()
            wrapped[1] = ((pdu.size ushr 8) and 0xFF).toByte()
            wrapped[2] = 0x04
            wrapped[3] = 0x00
            pdu.copyInto(wrapped, 4)
            controller.writeAcl(handle, 0, wrapped)
        }
        controller.onLeAcl = { handle, _, payload -> att.onAcl(handle, payload) }
        // 事件不能就地处理：HCI 事件是在 USB 读线程上回调的，而在那里同步发命令（比如放行建链）
        // 要等同一条线程把回执读回来——自己等自己，必然死锁到超时。全部排进队列，另开线程处理。
        controller.onEvent = { event -> eventQueue.offer(event) }
        startEventWorker()
        controller.info?.let { l2cap.aclMtu = it.aclMtu }
    }

    @Volatile
    private var worker: Thread? = null

    private fun startEventWorker() {
        val thread = Thread({
            while (true) {
                val event = try {
                    eventQueue.take()
                } catch (e: InterruptedException) {
                    return@Thread
                }
                try {
                    onHciEvent(event)
                } catch (e: Throwable) {
                    // 这条线程不能死：死了之后建链请求再也没人处理，表现就是「手机连不上车机」。
                    log("处理 HCI 事件出错：${e.javaClass.simpleName} ${e.message}")
                }
            }
        }, "openhc-usbbt-host")
        thread.isDaemon = true
        thread.start()
        worker = thread
    }

    // ---------------------------------------------------------------- 对外

    /**
     * 开一个 RFCOMM 服务：[uuid] 登记进 SDP，[events] 收连接事件。
     *
     * 返回的 [RfcommEndpoint] 调 [RfcommEndpoint.start] 之后才会真正对外可见（和系统栈的语义一致：
     * 服务记录是在 start 时才登记的）。
     */
    fun openRfcomm(serviceName: String, uuid: UUID, events: RfcommEvents): RfcommEndpoint {
        val channel = synchronized(lock) {
            val used = services.keys
            val free = (RfcommChannelRange).firstOrNull { it !in used }
            requireNotNull(free) { "RFCOMM 通道号用尽（1～30）" }
            free
        }
        val endpoint = Endpoint(serviceName, uuid, channel, events)
        synchronized(lock) { services[channel] = endpoint }
        return endpoint
    }

    /**
     * 主动连手机：车机回连已经配对过的手机时走这条路。
     *
     * 和 [openRfcomm] 相反的方向——手机是服务端。完整路径：
     * ```
     * CREATE_CONNECTION → CONNECTION_COMPLETE → AUTHENTICATION_REQUESTED（用存下的链路密钥）
     * → L2CAP PSM 0x0001 → SDP 查 FE35 的通道号 → L2CAP PSM 0x0003 → RFCOMM PN/SABM → 数据
     * ```
     * [channel] 不为 null 时跳过 SDP，直接连这个通道（手机在应答里给过认证子通道号时用）。
     * [uuid] 只在需要查 SDP 时用得上。
     */
    fun dialRfcomm(
        address: String,
        uuid: UUID,
        channel: Int?,
        secure: Boolean,
        events: DialEvents,
    ): RfcommEndpoint {
        val sdpUuid = Sdp.Uuid.parse(uuid.toString()) ?: Sdp.Uuid.of16(0xFE35)
        // 车机当多路复用发起方时 DLCI 的奇偶位：固定偶数（TS 07.10 5.1）。
        //
        // 实测手机按 `SCN = DLCI >> 1` 匹配服务，奇偶两种都试过，不是问题；
        // 之前留过一个 `debug.openhc.usbbt.dlci.parity` 系统属性开关，
        // 但它每次拨号都要 fork 一个 getprop 进程，正式包不值得为此付这个代价 —— 去掉了。
        log("拨号 $address：多路复用发起方 DLCI 奇偶位取 ${RfcommLayer.INITIATOR_DLCI_BIT}（偶数）")
        val dial = Dial(address.uppercase(), sdpUuid, channel ?: 0, secure, events)
        synchronized(lock) {
            val list = dialsByAddress.getOrPut(dial.address) { mutableListOf() }
            if (!list.contains(dial)) list.add(dial)
        }
        return dial
    }

    /** 停掉所有服务并断开所有链路。 */
    fun shutdown() {
        val dials = synchronized(lock) {
            val list = dialsByAddress.values.flatten()
            dialsByAddress.clear()
            dialsByHandle.clear()
            list
        }
        for (dial in dials) dial.closeConnection()
        val all = synchronized(lock) {
            val list = (services.values + connectedServices.values).distinct()
            services.clear()
            connectedServices.clear()
            list
        }
        for (endpoint in all) endpoint.stopQuietly()
        val handles = synchronized(lock) {
            val list = links.keys.toList()
            links.clear()
            list
        }
        for (handle in handles) controller.send(Hci.command(Hci.DISCONNECT, Hci.disconnect(handle)), 500)
        sdp.clear()
    }

    // ---------------------------------------------------------------- HCI 事件

    private fun onHciEvent(event: Hci.Event) {
        when (event.code) {
            Hci.EVT_CONNECTION_REQUEST -> {
                val request = Hci.connectionRequest(event) ?: return
                // 只接经典蓝牙（链路类型 1）；SCO 之类的一律不理。
                if (request.linkType != 1) {
                    log("收到链路类型 ${request.linkType} 的建链请求，拒绝")
                    controller.post(Hci.command(Hci.REJECT_CONNECTION_REQUEST, Hci.rejectConnectionRequest(addressBytes(request.address), 0x0E)))
                    return
                }
                log("手机来连：${request.address}（设备类 0x${request.classOfDevice.toString(16)}）")
                val bytes = addressBytes(request.address)
                val ok = controller.post(Hci.command(Hci.ACCEPT_CONNECTION_REQUEST, Hci.acceptConnectionRequest(bytes, 1)))
                if (ok) log("已放行建链：${request.address}") else log("放行建链失败：命令没写进控制器")
            }

            Hci.EVT_CONNECTION_COMPLETE -> {
                val complete = Hci.connectionComplete(event) ?: return
                val pending = pendingDial(complete.address.uppercase())
                if (complete.status != 0) {
                    log("建链失败：状态 0x${complete.status.toString(16)}，对端 ${complete.address}")
                    pending?.fail("建链失败（0x${complete.status.toString(16)}），手机可能不在附近或没开机")
                    return
                }
                synchronized(lock) {
                    val link = links.getOrPut(complete.handle) { LinkState(complete.handle) }
                    link.address = complete.address.uppercase()
                    // 没有正在拨的它 = 这条链路是手机自己连上来的。
                    link.inbound = pending == null
                }
                // 链路建起来了，控制器不再挂着建链请求：撤掉标记，免得收尾时误发取消。
                pending?.onLinkEstablished()
                log("链路已建立：句柄 ${complete.handle}，对端 ${complete.address}（${if (pending == null) "手机连上来的" else "车机拨的"}）")
                // 手机主动连上来的：系统那条路上这对应 ACTION_ACL_CONNECTED 广播，
                // 外置 dongle 系统不会发，所以由这里报上去（「手机连上就自动连接」靠它触发）。
                if (pending == null) {
                    linkEvents?.onPhoneConnected(complete.address)
                }
                pending?.attach(complete.handle, owns = true)
            }

            Hci.EVT_LE_META -> {
                val le = Hci.leMeta(event) ?: return
                if (le.status != 0) {
                    log("LE 建链失败：状态 0x${le.status.toString(16)}")
                    return
                }
                controller.registerLeHandle(le.handle, le.peerAddress)
                log("LE 连接建立：句柄 ${le.handle}，对端 ${le.peerAddress}（角色 ${le.role}，ATT/GATT 服务端接手）")
                att.onConnected(le.handle, le.peerAddress)
                // 广播已被控制器自动停掉；手机 GATT 交换完通常接着连经典蓝牙，把 page scan 放回来。
                controller.restoreScanEnable()
            }

            Hci.EVT_COMMAND_STATUS -> {
                val status = Hci.commandStatus(event) ?: return
                // 建链请求被控制器**直接拒了**（Command Status 非 0，比如 0x09 已经有连接、
                // 0x0C 命令不允许）：这种情况下不会再有 Connection Complete 事件，
                // 得在这儿把拨号收掉，不然要干等到 30 秒的总超时。
                //
                // 正常情况下 Create Connection 的 Command Status 是 0（已受理），
                // 结果由 Connection Complete 报 —— 见 [Dial.start] 的说明。
                if (status.opcode == Hci.CREATE_CONNECTION && status.status != 0) {
                    log("建链请求被控制器拒了：状态 0x${status.status.toString(16)}")
                    linkingDial()?.fail("建链请求被控制器拒绝：状态 0x${status.status.toString(16)}")
                }
            }

            Hci.EVT_DISCONNECTION_COMPLETE -> {
                val complete = Hci.disconnectionComplete(event) ?: return
                val lePeer = controller.clearLeHandle(complete.handle)
                if (lePeer != null) {
                    // LE 链路：GATT 客户端走了。beacon 还在等手机的话把广播再挂回去。
                    log("LE 链路断开：句柄 ${complete.handle}，对端 $lePeer")
                    att.onDisconnected(complete.handle, lePeer)
                    controller.restartAdvertisingIfWanted()
                    return
                }
                log("链路断开：句柄 ${complete.handle}，原因 0x${complete.reason.toString(16)}")
                // 记下这条链路是不是手机主动连上来的，移除之前先问清楚：
                // 只有 inbound 的那条才是「手机连上了又断开了」，车机自己拨出去的不算。
                val dropped = synchronized(lock) { links.remove(complete.handle) }
                val inboundPeer = dropped?.takeIf { it.inbound }?.address
                // 密钥对不上：把这台手机的链路密钥标成不可信，下次重新配对（见 [untrustedKeys]）。
                // 控制器不会为 0x05/0x16 发 Authentication Complete，不在这儿标就没人触发重新配对。
                val peerAddress = dropped?.address
                if (peerAddress != null &&
                    (complete.reason == DISCONNECT_REASON_AUTH_FAILURE || complete.reason == DISCONNECT_REASON_KEY_MISSING)
                ) {
                    synchronized(lock) { untrustedKeys.add(peerAddress) }
                    log("链路密钥和 $peerAddress 对不上（原因 0x${complete.reason.toString(16)}），下次重新配对")
                }
                if (inboundPeer != null) {
                    linkEvents?.onPhoneDisconnected(inboundPeer)
                }
                l2cap.onLinkClosed(complete.handle)
                rfcomm.onLinkClosed(complete.handle)
                // 通道关完把服务恢复成「等连接」状态，下一次还能接。
                for (endpoint in synchronized(lock) { services.values.toList() }) endpoint.detach(complete.handle)
            }

            Hci.EVT_IO_CAPABILITY_REQUEST -> {
                val address = Hci.ioCapabilityRequest(event) ?: return
                // 车机屏幕上没人点：报「无输入无输出」，手机按 Just Works 走完。
                controller.post(
                    Hci.command(
                        Hci.IO_CAPABILITY_REQUEST_REPLY,
                        Hci.ioCapabilityRequestReply(addressBytes(address), ioCapability = 3),
                    ),
                )
                log("配对：对端 ${address} 要 IO 能力，回 Just Works")
            }

            Hci.EVT_USER_CONFIRMATION_REQUEST -> {
                val request = Hci.userConfirmationRequest(event) ?: return
                log("配对：数字比对 ${request.numericValue}，自动确认")
                controller.post(Hci.command(
                    Hci.USER_CONFIRMATION_REQUEST_REPLY,
                    Hci.userConfirmationRequestReply(addressBytes(request.address)),
                ))
            }

            Hci.EVT_PIN_CODE_REQUEST -> {
                val address = Hci.pinCodeRequest(event) ?: return
                log("配对：对端 ${address} 要 PIN（老配对），回 0000")
                controller.post(Hci.command(Hci.PIN_CODE_REQUEST_REPLY, Hci.pinCodeRequestReply(addressBytes(address), "0000")))
            }

            Hci.EVT_LINK_KEY_REQUEST -> {
                val address = Hci.linkKeyRequest(event)?.uppercase() ?: return
                // 这条请求属于哪次拨号：拨号中的那一台（手机当 master 认证车机时向车机要 key）。
                val dial = pendingDial(address)
                // 已经证实这把 key 对不上：回 Negative Reply 让控制器启动重新配对，
                // 而不是继续用那把废 key 反复试（每次都是 0x05）。
                if (dial?.linkKeyUntrusted == true) {
                    controller.post(Hci.command(Hci.LINK_KEY_REQUEST_NEGATIVE_REPLY, Hci.linkKeyRequestNegativeReply(addressBytes(address))))
                    log("回连：存的链路密钥对不上，回 Negative Reply 让双方重新配对")
                    return
                }
                // 这台手机的链路密钥上一轮已经确认对不上（以 0x05 / 0x16 断的链）：
                // 回 Negative Reply 触发重新配对，别再拿那把废 key 试一遍。
                val knownBad = synchronized(lock) { untrustedKeys.remove(address) }
                if (knownBad) {
                    controller.post(Hci.command(Hci.LINK_KEY_REQUEST_NEGATIVE_REPLY, Hci.linkKeyRequestNegativeReply(addressBytes(address))))
                    log("回连：$address 的链路密钥已确认失效，回 Negative Reply 让双方重新配对")
                    return
                }
                // 手机主动连上来的链路（车机是 slave）：控制器 bond 表里那把是旧的、和手机对不上，
                // 回 Reply 只会让控制器拿废 key 算 SRES → 手机对不上 → 直接断链（实测原因 0x13，连认证失败都不给）。
                // 12-04 能成的那次日志里是走了重新配对的 —— 所以这里必须回 Negative Reply 强制重新配对。
                val inbound = synchronized(lock) {
                    links.entries.firstOrNull {
                        it.value.address.equals(address, ignoreCase = true)
                    }?.value?.inbound == true
                }
                if (inbound && dial == null) {
                    controller.post(Hci.command(Hci.LINK_KEY_REQUEST_NEGATIVE_REPLY, Hci.linkKeyRequestNegativeReply(addressBytes(address))))
                    log("回连：手机连上来的链路，控制器那把密钥是旧的，回 Negative Reply 让双方重新配对")
                    return
                }
                val key = synchronized(lock) { linkKeys[address] }
                if (key != null) {
                    controller.post(Hci.command(Hci.LINK_KEY_REQUEST_REPLY, Hci.linkKeyRequestReply(addressBytes(address), key)))
                    log("回连：把存的链路密钥还给 $address")
                } else {
                    controller.post(Hci.command(Hci.LINK_KEY_REQUEST_NEGATIVE_REPLY, Hci.linkKeyRequestNegativeReply(addressBytes(address))))
                    log("回连：$address 没有存过密钥，让它重新配对")
                }
            }

            Hci.EVT_LINK_KEY_NOTIFICATION -> {
                val notification = Hci.linkKeyNotification(event) ?: return
                val address = notification.address.uppercase()
                synchronized(lock) { linkKeys[address] = notification.key }
                keyStore.save(address, notification.key)
                val keyTypeName = linkKeyTypeName(notification.keyType)
                log("配对完成：存下 $address 的链路密钥（$keyTypeName，密钥已写入设置，重启后还能回连）")
            }

            Hci.EVT_SIMPLE_PAIRING_COMPLETE -> {
                val complete = Hci.simplePairingComplete(event) ?: return
                log("SSP 结束：${complete.address}，状态 0x${complete.status.toString(16)}")
            }

            Hci.EVT_AUTHENTICATION_COMPLETE -> {
                val complete = Hci.authenticationComplete(event) ?: return
                if (complete.status != 0) log("认证失败：句柄 ${complete.handle}，状态 0x${complete.status.toString(16)}")
                else synchronized(lock) { links[complete.handle]?.authenticated = true }
                val dial = pendingDial(complete.handle)
                dial?.onAuthentication(complete.status)
            }

            Hci.EVT_ENCRYPTION_CHANGE -> {
                val change = Hci.encryptionChange(event) ?: return
                log("链路加密变化：句柄 ${change.handle}，开启 ${change.enable}，状态 0x${change.status.toString(16)}")
                if (change.status == 0 && change.enable == 1) {
                    synchronized(lock) { links[change.handle]?.encrypted = true }
                }
                val dial = pendingDial(change.handle)
                dial?.onEncryption(change.status, change.enable)
            }

            Hci.EVT_REMOTE_NAME_REQUEST_COMPLETE -> {
                val remote = Hci.remoteNameRequestComplete(event) ?: return
                log("远端名字（${remote.address}）：「${remote.name}」，状态 0x${remote.status.toString(16)}")
            }

            Hci.EVT_COMMAND_STATUS -> {
                val status = Hci.commandStatus(event) ?: return
                if (status.status != 0) {
                    log("命令 0x${status.opcode.toString(16)} 被控制器拒绝：0x${status.status.toString(16)}")
                }
            }

            else -> {
                // 没处理的事件一律打出来：手机在配对/连接阶段等某个应答等不到，
                // 表现就是「转圈几秒后失败」，日志里必须有痕迹才查得到。
                log("没处理的事件 0x${event.code.toString(16)}（${event.params.size} 字节）：${Hci.hex(event.params.copyOf(minOf(event.params.size, 24)))}")
            }
        }
    }

    private fun addressBytes(text: String): ByteArray =
        Hci.parseBdAddress(text) ?: ByteArray(6)

    private fun hasLinkKey(address: String): Boolean =
        synchronized(lock) { linkKeys[address.uppercase()] != null }

    // ---------------------------------------------------------------- 主动连一台手机

    /**
     * 一次主动回连。状态由 HCI / L2CAP / RFCOMM 三层的事件推着往前走，
     * 任何一步失败都走 [fail]，只报一次（`closed` 挡住后续事件）。
     */
    private inner class Dial(
        val address: String,
        private val uuid: Sdp.Uuid,
        var channel: Int,
        private val secure: Boolean,
        private val events: DialEvents,
    ) : RfcommEndpoint {

        private val tag = "回连 $address"

        private var started = false

        @Volatile
        private var closed = false

        @Volatile
        private var connected = false

        /** 这条链路的 HCI 句柄；还没建起来是 -1。 */
        @Volatile
        var handle = -1
            private set

        /** 这次是自己建的链路（收尾时要断开），还是复用了已有的。 */
        private var ownsLink = false

        /** 建链请求已发给控制器、还在等回应 —— 放弃时要发 Create Connection Cancel 撤掉。 */
        private var createConnectionPending = false

        /**
         * 认证重试次数（指数退避用）。
         *
         * 认证失败时**不放弃链路**，在同一条链路上退避重试认证（1s → 2s → 4s…最多 10s）。
         * 依据：CarUp `scheduleAuthRetry`（"link #289 kept; retrying authentication on the same link"）。
         * 原因：手机作为 bond 的持有方也会发起认证，两边角色切换有竞态，
         * 第一次认证失败不代表配对记录失效 —— 直接放弃就再也连不上了。
         */
        private var authAttempts = 0

        /** 认证重试的定时器；到点后重新发 AUTHENTICATION_REQUESTED。 */
        private var authRetryTimer: java.util.Timer? = null

        /**
         * 这次拨号用的链路密钥已经被证实对不上（认证失败过）。
         *
         * 为什么会不对：手机主动连上来重新配对时车机是 slave，手机生成 LTK 给车机；
         * 车机存下了，但 CSR 控制器自己 bond 表里那把可能还是旧的。
         * 之后车机拨号时控制器用自己那把算 SRES，手机用新那把算，对不上 → 0x05。
         *
         * 这时不能再回 Link Key Request Reply（那把 key 已经是废的），
         * 要回 **Negative Reply** —— 控制器会据此启动 Simple Pairing 重新配对，
         * 双方重新协商出一致的 LTK。这条路和「手机主动连上来重新配对」是同一条，已验证能成。
         */
        @Volatile
        internal var linkKeyUntrusted = false

        @Volatile
        var sdpCid = 0
            private set

        /** SDP 查询的事务号：续查时要用同一条。 */
        @Volatile
        private var sdpTransaction = 0

        /** SDP 查询发出的时刻；用来判断手机是不是不打算回（超时就改按通道号挨个试）。 */
        @Volatile
        private var sdpRequestedAt = 0L

        /** SDP 应答的前几包已经解析出的记录（续查时攒着，最后合起来挑）。 */
        private val sdpRecords = ArrayList<SdpClient.Record>()

        @Volatile
        var rfcommCid = 0
            private set

        /**
         * 这条 RFCOMM 通道是不是我们自己开的 L2CAP 通道。
         *
         * 复用已有通道时是 false：那条 L2CAP 是控制通道的，收尾时不能连它一起关掉。
         */
        @Volatile
        private var ownsRfcommCid = true

        @Volatile
        var rfcommChannel = 0
            private set

        /** 会话走到哪一步了（见 [PHASE_*]）。 */
        @Volatile
        var phase = PHASE_LINKING
            private set

        /** 已经连上了（RFCOMM 通道通了）。 */
        val isConnected: Boolean get() = connected

        /** 已经收尾了。 */
        val isClosed: Boolean get() = closed

        /** 这个会话是不是在等这个 L2CAP 通道（cid）打开。 */
        fun awaitsCid(cid: Int): Boolean = sdpCid == cid || rfcommCid == cid

        override fun start() {
            synchronized(lock) {
                check(!started) { "start 只能调用一次" }
                started = true
            }
            events.onNote("开始连 $address")
            // 这台手机的链路已经在了，得看是谁建的：
            // - 车机自己拨出来的：可以复用（同一条链路上继续走 SDP / RFCOMM）。
            // - 手机自己连上来的（扫码）：**不能复用，也不能在上面拨号**。
            //   手机正在这条链路上等车机当 RFCOMM 服务端，车机要是也在这条链路上当客户端
            //   （发 DLCI 0 的 SABM 想当 mux 发起方），两边角色撞车，手机那边收不到 UA，
            //   链路几秒后断开 —— 表现为「第一次扫码能连、第二次连不上」。
            //   这时直接放弃拨号：手机那条链路留着给服务端用，和内置蓝牙的行为一致。
            val (existing, inbound) = synchronized(lock) {
                val found = links.entries.firstOrNull {
                    it.value.address.equals(address, ignoreCase = true)
                }
                val inboundLink = found?.value?.inbound == true
                val reusable = found?.key?.takeIf { !inboundLink }
                reusable to inboundLink
            }
            if (inbound) {
                log("手机已经自己连上来了，不在它那条链路上拨号（等它走服务端那条路）")
                fail("手机已经连上来了，不用车机再拨")
                return
            }
            if (existing != null) {
                log("复用已有链路 $existing 连 $address（车机自己拨的，直接在这条链路上拨号）")
                attach(existing, owns = false)
                return
            }
            // 建链请求**不等控制器的 Command Status**。
            //
            // HCI 里 Create Connection 的结果在 Connection Complete 事件里，那才是我们要的；
            // Command Status 只是「命令被接受了」的回执。可 CSR8510 在忙于 LE 广播/经典扫描切换时
            // 会把这个回执拖到 2 秒以后（实测 2.03 秒），而通用命令超时正好也是 2 秒 ——
            // 于是每回都误判成「建链被控制器拒绝」，整轮拨号白费。
            // 实测连中三次：2026-12-04 14:50、2026-12-05 11:58、2026-12-05 13:07。
            //
            // 不等它就不会被回执迟到带偏：真失败会有 Connection Complete 来报
            // （见 EVT_CONNECTION_COMPLETE 分支），控制器拒收也会在控制器那边留下
            // 「命令 0x405 被拒」的日志。
            //
            // 记下「建链请求已发给控制器」：控制器会把这个请求挂着直到 Page Timeout（5 秒），
            // 期间所有新的连接请求都被拒。放弃时必须发 Create Connection Cancel 撤掉它，
            // 不然手机这时来连车机就会被拒 —— 表现为「要扫好几次才连上」。
            createConnectionPending = true
            val sent = controller.post(
                Hci.command(Hci.CREATE_CONNECTION, Hci.createConnection(addressBytes(address))),
            )
            if (!sent) {
                createConnectionPending = false
                fail("建链请求没写进控制器")
                return
            }
            log("$tag：建链请求已发给控制器，等 Connection Complete")
            startWatchdog()
        }

        /** 链路建起来了：控制器不再挂着建链请求。 */
        fun onLinkEstablished() {
            createConnectionPending = false
        }

        /** 链路建好了（或复用了一条），接着认证。 */
        fun attach(linkHandle: Int, owns: Boolean) {
            if (closed) {
                if (owns) controller.send(Hci.command(Hci.DISCONNECT, Hci.disconnect(linkHandle)), 500)
                return
            }
            handle = linkHandle
            ownsLink = owns
            phase = PHASE_AUTH
            synchronized(lock) {
                val list = dialsByHandle.getOrPut(linkHandle) { mutableListOf() }
                if (!list.contains(this)) list.add(this)
            }
            // 复用一条已经认证并加密过的链路（例如扫描通道号时挨个试）：控制器会拒绝重复认证
            // （状态 0x2），必须直接进入下一步，别再发 Authentication Requested。
            val alreadySecure = synchronized(lock) {
                links[linkHandle]?.authenticated == true && links[linkHandle]?.encrypted == true
            }
            if (alreadySecure) {
                log("$tag：复用已认证加密的链路 $linkHandle，不重复认证")
                afterAuth()
                return
            }
            if (!hasLinkKey(address)) {
                log("$tag：没有这个手机的链路密钥，跳过认证（手机可能拒绝）")
                afterAuth()
                return
            }
            val status = controller.sendStatus(
                Hci.command(Hci.AUTHENTICATION_REQUESTED, Hci.authenticationRequested(linkHandle)),
            )
            if (status != 0) {
                fail("发起认证失败：状态 0x${status.toString(16)}")
                return
            }
            log("$tag：发起认证（用存下的链路密钥）")
        }

        fun onAuthentication(status: Int) {
            if (closed) return
            if (status != 0) {
                // 认证失败不放弃链路：退避后在同一条链路上重试（CarUp 的做法）。
                // 手机那边可能刚重新配过对，角色切换有竞态 —— 一次失败就断链会让这次回连彻底没戏。
                if (scheduleAuthRetry(status)) return
                fail("认证失败（0x${status.toString(16)}）：手机那边可能删掉了配对记录，请在手机上删掉这台车机重新扫码配对")
                return
            }
            authAttempts = 0
            log("$tag：认证通过")
            afterAuth()
        }

        /**
         * 安排一次认证重试。返回 true 表示已经排上了（这次不算失败）。
         *
         * 第一次失败后就把这把 key 标成不可信：之后控制器来要 key 时我们回 **Negative Reply**，
         * 控制器会据此启动 Simple Pairing 重新配对，双方重新协商出一致的 LTK。
         * （这正是「手机主动连上来重新配对」走通的那条路；实测重新配对后 3 秒就能投屏。）
         *
         * 时序：**第一次失败后很快（200 毫秒）就重试** —— 目的是让控制器早点来要 key，
         * 我们早点回 Negative Reply 触发重新配对。退避到秒级是浪费主人的时间：
         * 实测按 1s/2s/4s/8s 退避重试，两分钟才等到一次重新配对。
         */
        private fun scheduleAuthRetry(status: Int): Boolean {
            // 第一次失败：把这把 key 标成不可信 —— 控制器 bond 表里那把和手机的已经不一致了。
            // 之后的重试会回 Negative Reply，让控制器启动重新配对，双方重新协商出一样的 LTK。
            val firstFailure = !linkKeyUntrusted
            if (firstFailure) {
                linkKeyUntrusted = true
                log("$tag：存的链路密钥和手机对不上（状态 0x${status.toString(16)}），改成重新配对")
            }
            if (authAttempts >= MAX_AUTH_RETRIES) {
                log("$tag：认证重试 $authAttempts 次都失败（最后一次状态 0x${status.toString(16)}），放弃")
                return false
            }
            val delay = if (firstFailure) AUTH_RETRY_FIRST_DELAY_MS else minOf(1000L shl minOf(authAttempts, 4), 10_000L)
            authAttempts++
            log("$tag：认证失败（状态 0x${status.toString(16)}），保留链路，${delay} 毫秒后重试（第 $authAttempts 次）")
            val timer = java.util.Timer("usbbt-auth-retry", true)
            authRetryTimer = timer
            timer.schedule(object : java.util.TimerTask() {
                override fun run() {
                    if (closed) return
                    val linkHandle = handle
                    if (linkHandle < 0) return
                    // 再发起一次认证：控制器会来要 key，这次我们回 Negative Reply → 触发重新配对。
                    val st = controller.sendStatus(
                        Hci.command(Hci.AUTHENTICATION_REQUESTED, Hci.authenticationRequested(linkHandle)),
                    )
                    if (st != 0) {
                        log("$tag：重试发起认证失败：状态 0x${st.toString(16)}")
                        return
                    }
                    log("$tag：重试发起认证（第 $authAttempts 次）")
                }
            }, delay)
            return true
        }

        private fun afterAuth() {
            if (closed) return
            // 链路已经是加密状态时不要再发 SET_CONNECTION_ENCRYPTION：
            // 控制器对「重复开加密」直接回 0x12，拨号会在这里整个断掉。
            // 后面挨个扫通道号（复用同一条链路）时每一次都会撞上这一条，等于把整轮扫描卡死。
            val alreadyEncrypted = synchronized(lock) { links[handle]?.encrypted == true }
            if (alreadyEncrypted) {
                log("$tag：链路已经是加密状态，跳过开加密，直接往下走")
                connectSdpOrRfcomm()
                return
            }
            if (!secure) {
                connectSdpOrRfcomm()
                return
            }
            val status = controller.sendStatus(
                Hci.command(Hci.SET_CONNECTION_ENCRYPTION, Hci.setConnectionEncryption(handle, 1)),
            )
            if (status != 0) {
                fail("要求链路加密失败：状态 0x${status.toString(16)}")
                return
            }
            log("$tag：要求链路加密，等控制器回报")
        }

        fun onEncryption(status: Int, enable: Int) {
            if (closed) return
            if (status != 0 || enable != 1) {
                fail("链路加密没有开起来（状态 0x${status.toString(16)}）")
                return
            }
            log("$tag：链路已加密")
            connectSdpOrRfcomm()
        }

        private fun connectSdpOrRfcomm() {
            if (closed) return
            val linkHandle = handle
            if (linkHandle < 0) {
                fail("链路已经断了")
                return
            }
            if (phase == PHASE_CONNECTING) {
                // 认证/加密的回报可能来两次（迟到的回报），别再开一遍通道。
                return
            }
            phase = PHASE_CONNECTING
            if (channel in 1..30) {
                rfcommChannel = channel
                // 这条链路上已经有开着的 RFCOMM 多路复用通道（控制通道那条）时，**复用它**：
                // 认证子通道只是再开一条 DLCI，不该再建第二条 L2CAP 通道。
                //
                // 手机那边就是这么干的：一条 L2CAP 上跑多个 RFCOMM 通道
                // （扫码方向实测：L2CAP CID 0x0042 上同时有 DLCI 2（控制）和 DLCI 4（认证））。
                // 我们再建一条 L2CAP，手机的多路复用会话对不上号，手机的 RFCOMM 会直接把它拆掉：
                // 手机日志 `RFCOMM_ConnectInd: p_mcb == nullptr` + `LCID: 0x0057 … UPPER_LAYER_DISCONNECT_REQ`，
                // 表现就是「车机拨认证子通道，9 秒后报没连上」。
                val reused = l2cap.findOpenChannel(linkHandle, L2capLayer.PSM_RFCOMM)
                if (reused != null) {
                    rfcommCid = reused
                    ownsRfcommCid = false
                    log("$tag：复用已打开的 RFCOMM 通道（CID $reused），在这条多路复用会话上再开一条通道")
                    rfcomm.openChannel(linkHandle, channel)
                    return
                }
                val cid = l2cap.connect(linkHandle, L2capLayer.PSM_RFCOMM)
                if (cid == null) {
                    fail("L2CAP 通道号用尽")
                    return
                }
                rfcommCid = cid
                log("$tag：直接连 RFCOMM 通道 $channel")
            } else {
                val cid = l2cap.connect(linkHandle, L2capLayer.PSM_SDP)
                if (cid == null) {
                    fail("L2CAP 通道号用尽")
                    return
                }
                sdpCid = cid
                sdpRecords.clear()
                sdpRequestedAt = 0L
                log("$tag：先查 SDP 找 ${uuid.text} 的通道")
            }
        }

        fun onL2capOpen(cid: Int, psm: Int) {
            if (closed) return
            when {
                psm == L2capLayer.PSM_SDP && cid == sdpCid -> {
                    val transaction = SdpClient.nextTransaction()
                    sdpTransaction = transaction
                    sdpRequestedAt = System.currentTimeMillis()
                    l2cap.send(handle, cid, SdpClient.request(uuid, transaction = transaction))
                    log("$tag：SDP 查询已发出")
                }

                psm == L2capLayer.PSM_RFCOMM && cid == rfcommCid -> {
                    rfcomm.openChannel(handle, rfcommChannel)
                }
            }
        }

        fun onL2capFailed(cid: Int, reason: String) {
            if (closed) return
            if (cid == sdpCid || cid == rfcommCid) fail("L2CAP 通道没建成：$reason")
        }

        fun onSdpReply(data: ByteArray) {
            if (closed) return
            // 原始应答要留底：手机到底登记了哪几个服务、各自挂在哪个通道，只能从这里看。
            log("$tag：SDP 应答 ${data.size} 字节：${Hci.hex(data)}")
            val parsed = SdpClient.parseResponse(data)
            // 应答装不下时手机会切成多包：这一包后面还跟着 ContinuationState 就继续拉，
            // 别把后面的记录整段丢掉 —— 手机的 nearby 服务排在中间的话，恰恰是它被丢掉，
            // 表现是「SDP 里查不到服务 FE35」，白等一轮。
            val more = parsed.continuation
            if (more != null) {
                sdpRecords.addAll(parsed.records)
                log("$tag：SDP 应答还有后续（状态 ${more.size} 字节），继续拉")
                val cid = sdpCid
                if (cid == 0) {
                    fail("SDP 通道已经关了")
                    return
                }
                l2cap.send(handle, cid, SdpClient.continueRequest(more, sdpTransaction))
                return
            }
            val records = if (sdpRecords.isEmpty()) parsed.records else sdpRecords + parsed.records
            sdpRecords.clear()
            if (records.isEmpty()) {
                fail("SDP 里查不到服务 ${uuid.text}（手机没在监听？）")
                return
            }
            for (record in records) {
                val names = record.uuids.joinToString { "0x%04X".format(it) }.ifEmpty { "无 UUID" }
                log("$tag：SDP 记录：服务 $names，RFCOMM 通道 ${record.channel}")
            }
            // 按我们查的那个 UUID 挑记录；挑不到就退回第一条带合法通道的。
            //
            // 挑错的后果非常隐蔽：通道能开（UA 有应答）、手机也真的收到了数据，
            // 但那个通道上跑的不是 HiCar 的服务，手机就一个字都不回（实车踩过：
            // 拨到了 0x0041 那种 OBEX 服务上，等满 5 秒握手超时）。
            val picked = records.firstOrNull { SdpClient.containsService(it, uuid) && it.channel in 1..30 }
                ?: records.firstOrNull { it.channel in 1..30 }
            val found = picked?.channel
            if (found == null) {
                fail("SDP 里查不到服务 ${uuid.text}（手机没在监听？）")
                return
            }
            channel = found
            log("$tag：SDP 查到通道 $found")
            val sdp = sdpCid
            sdpCid = 0
            if (sdp != 0) l2cap.close(handle, sdp)
            rfcommChannel = found
            // 和上面一样：这条链路上已经有开着的 RFCOMM 通道就复用，别再建第二条 L2CAP。
            val reused = l2cap.findOpenChannel(handle, L2capLayer.PSM_RFCOMM)
            if (reused != null) {
                rfcommCid = reused
                ownsRfcommCid = false
                log("$tag：复用已打开的 RFCOMM 通道（CID $reused）")
                rfcomm.openChannel(handle, found)
                return
            }
            val cid = l2cap.connect(handle, L2capLayer.PSM_RFCOMM)
            if (cid == null) {
                fail("L2CAP 通道号用尽")
                return
            }
            rfcommCid = cid
        }

        fun onRfcommOpened() {
            if (closed) return
            connected = true
            log("$tag：RFCOMM 通道 $rfcommChannel 已连上")
            events.onConnected()
        }

        fun onRfcommData(data: ByteArray) {
            if (closed) return
            events.onData(data)
        }

        fun onRfcommClosed(reason: String) {
            if (closed) return
            if (connected) {
                closed = true
                connected = false
                cleanup()
                log("$tag：连接关闭（$reason）")
                events.onClosed()
            } else {
                fail("手机没有接受通道 $rfcommChannel（$reason）")
            }
        }

        fun onLinkLost() {
            if (closed) return
            if (connected) {
                closed = true
                connected = false
                cleanup()
                events.onConnectionError("链路断开")
            } else {
                fail("链路在连上之前就断了")
            }
        }

        fun fail(message: String) {
            if (closed) return
            closed = true
            log("$tag：$message")
            cleanup()
            events.onConnectFailed(message)
        }

        private fun startWatchdog() {
            val thread = Thread({
                val deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
                while (System.currentTimeMillis() < deadline) {
                    if (connected || closed) return@Thread
                    // SDP 查询发出后手机一直没回：别干等到 30 秒的总超时，
                    // 早点放弃，好让上层改按通道号挨个试（见 WirelessReceiverSession.sweepControlChannel）。
                    val asked = sdpRequestedAt
                    if (asked > 0 && System.currentTimeMillis() - asked > SDP_TIMEOUT_MS) {
                        fail("SDP 查询超时（${SDP_TIMEOUT_MS / 1000} 秒手机没应答）")
                        return@Thread
                    }
                    try {
                        Thread.sleep(250)
                    } catch (e: InterruptedException) {
                        return@Thread
                    }
                }
                if (!connected && !closed) fail("连接超时（${CONNECT_TIMEOUT_MS / 1000} 秒没连上）")
            }, "openhc-usbbt-dial")
            thread.isDaemon = true
            thread.start()
        }

        private fun cleanup() {
            val linkHandle = handle
            handle = -1
            authRetryTimer?.cancel()
            authRetryTimer = null
            synchronized(lock) {
                dialsByAddress[address]?.let { list ->
                    list.remove(this)
                    if (list.isEmpty()) dialsByAddress.remove(address)
                }
                if (linkHandle >= 0) {
                    dialsByHandle[linkHandle]?.let { list ->
                        list.remove(this)
                        if (list.isEmpty()) dialsByHandle.remove(linkHandle)
                    }
                }
            }
            // 建链请求还挂在控制器里：撤掉它，否则控制器会一直占着这个请求到 Page Timeout（5 秒），
            // 这期间手机想连车机（扫码）会被拒（Create Connection 状态 0x-1）。
            if (createConnectionPending) {
                createConnectionPending = false
                val cancel = Hci.command(Hci.CREATE_CONNECTION_CANCEL, addressBytes(address))
                controller.post(cancel)
                log("$tag：撤掉挂起的建链请求，别占着控制器")
            }
            if (linkHandle >= 0) {
                if (rfcommChannel > 0) rfcomm.closeLocal(linkHandle, rfcommChannel)
                if (sdpCid != 0) l2cap.close(linkHandle, sdpCid)
                // 复用来的 L2CAP 通道是控制通道的，收尾时不能连它一起关 ——
                // 关了控制通道也跟着断。只关自己开的那条。
                if (rfcommCid != 0 && ownsRfcommCid) l2cap.close(linkHandle, rfcommCid)
                if (ownsLink) controller.send(Hci.command(Hci.DISCONNECT, Hci.disconnect(linkHandle)), 500)
            }
            sdpCid = 0
            rfcommCid = 0
        }

        override fun write(bytes: ByteArray) {
            if (!connected || closed || bytes.isEmpty()) return
            val linkHandle = handle
            if (linkHandle < 0) return
            if (!rfcomm.write(linkHandle, rfcommChannel, bytes)) {
                events.onConnectionError("写失败：通道 $rfcommChannel 未打开")
            }
        }

        /** 主动连没有监听可关：收尾时调到这里，安静地放弃，别再报一次「连不上」。 */
        override fun closeListener() {
            if (connected || closed) return
            closed = true
            cleanup()
        }

        override fun closeConnection() {
            if (closed && !connected) return
            closed = true
            connected = false
            cleanup()
        }
    }

    // ---------------------------------------------------------------- 一个服务

    private inner class Endpoint(
        private val serviceName: String,
        private val uuid: UUID,
        private val channel: Int,
        val events: RfcommEvents,
    ) : RfcommEndpoint {

        private var started = false

        @Volatile
        private var listening = false

        @Volatile
        private var connectedHandle = -1

        private var recordHandle = -1

        private var connectionClosed = false

        val isListening: Boolean get() = listening

        override fun start() {
            synchronized(lock) {
                // 幂等：认证子通道连上后会关掉控制通道的监听（SDP 记录随之注销），
                // 这一轮投屏结束再扫码时要能把服务重新登记回去 —— 否则手机扫完码查不到
                // FE35 服务，连不上（表现为「第一次能连、第二次扫码连不上」）。
                if (started && listening) return
                started = true
            }
            val sdpUuid = Sdp.Uuid.parse(uuid.toString()) ?: Sdp.Uuid.of16(0xFE35)
            recordHandle = sdp.registerRfcomm(serviceName, sdpUuid, channel)
            listening = true
            events.onListening(channel)
            log("RFCOMM 服务「$serviceName」就绪：UUID $uuid，通道 $channel")
        }

        override fun write(bytes: ByteArray) {
            if (connectionClosed || bytes.isEmpty()) return
            val handle = connectedHandle
            if (handle < 0) return
            if (!rfcomm.write(handle, channel, bytes)) {
                if (connectedHandle >= 0) events.onConnectionError("写失败：通道 $channel 未打开")
            }
        }

        override fun closeListener() {
            if (!listening) return
            listening = false
            if (recordHandle >= 0) sdp.unregister(recordHandle)
            recordHandle = -1
            synchronized(lock) { services.remove(channel) }
            log("RFCOMM 服务「$serviceName」停掉（通道 $channel 不再接受连接）")
        }

        override fun closeConnection() {
            connectionClosed = true
            val handle = connectedHandle
            connectedHandle = -1
            if (handle >= 0) rfcomm.closeLocal(handle, channel)
        }

        fun attach(handle: Int) {
            connectedHandle = handle
            connectionClosed = false
        }

        fun detach(handle: Int): Boolean {
            if (connectedHandle != handle) return false
            connectedHandle = -1
            return true
        }

        fun stopQuietly() {
            listening = false
            closeConnection()
        }
    }

    private companion object {
        /** 可用的 RFCOMM 通道号范围，和系统栈一致。 */
        val RfcommChannelRange = 1..30

        /** 断链原因 0x05：认证失败。链路密钥和手机那边对不上。 */
        const val DISCONNECT_REASON_AUTH_FAILURE = 0x05

        /** 断链原因 0x16：PIN or Key Missing。链路密钥失效。 */
        const val DISCONNECT_REASON_KEY_MISSING = 0x16

        /** 拨号会话的阶段：刚建链、还在等认证/加密回报。 */
        const val PHASE_LINKING = 0

        /** 已经进到认证/加密这一步。 */
        const val PHASE_AUTH = 1

        /** 认证加密都过了，正在开 RFCOMM 通道。 */
        const val PHASE_CONNECTING = 2

        /** 链路密钥类型（LINK_KEY_NOTIFICATION 的最后一个字节）。参考 BTstack `link_key_type_t`。 */
        fun linkKeyTypeName(type: Int): String = when (type) {
            0x01 -> "Unit Key"
            0x04 -> "Combination Key"
            0x05 -> "Unauthenticated Combination Key"
            0x08 -> "Authenticated Combination Key"
            0x09 -> "Changed Combination Key"
            else -> "类型 0x${type.toString(16)}"
        }

        /** 主动回连的整体超时：建链 + 认证 + SDP + RFCOMM 走完的耐心上限。 */
        const val CONNECT_TIMEOUT_MS = 30_000L

        /** SDP 查询的时限：超了就放弃，改按通道号挨个试。 */
        const val SDP_TIMEOUT_MS = 6_000L

        /** 认证失败时在同一条链路上重试认证的次数上限（CarUp 也是这么退避重试的）。 */
        const val MAX_AUTH_RETRIES = 3

        /** 第一次认证失败后的重试间隔：越快触发重新配对，主人等得越短。 */
        const val AUTH_RETRY_FIRST_DELAY_MS = 200L
    }
}
