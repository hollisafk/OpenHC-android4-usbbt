package io.github.gcbond.openhc.platform.usbbt

/**
 * RFCOMM（TS 07.10 的蓝牙版本）：跑在 L2CAP PSM `0x0003` 上的多路复用器。
 *
 * 手机连进来之后做的事，全都在这层：
 * ```
 * SABM(DLCI 0) → UA            建立多路复用会话
 * PN(帧类型/MTU/信用)           参数协商（每次开通道来一轮）
 * MSC(V.24 信号)                调制解调器状态
 * SABM(DLCI n) → UA            打开真正的数据通道
 * UIH(DLCI n)                   数据
 * DISC / DM                     关通道 / 拒绝
 * ```
 *
 * 只做服务端（等着手机来连）需要的那部分，**但两个方向都能收发**：主动回连时车机也会当发起方，
 * 所以 [Link.isInitiator] 是可变的，C/R 位和 DLCI 的奇偶跟着它走。
 *
 * ## 空口帧格式（TS 07.10 5.4）
 * ```
 * Address(1) | Type(1) | Length(1或2) | [Credit(1)] | Info(n) | FCS(1)
 * ```
 * - Address = EA(bit0=1) | C/R(bit1) | DLCI(bits2-7)
 * - Type = 帧类型 | P/F(bit4)。SABME/UA/DISC 的 P/F 必须是 1，否则对端按 "Bad UA" 丢帧
 * - Length 只算 Info，**不含信用字节**；两字节形式时第二字节 = len>>7（不带 EA 位）
 * - Credit 夹在长度字段和 Info 之间，不计入长度；只有 UIH 且 DLCI!=0 且 P/F=1 时才有
 * - **FCS 是最后一个字节**：控制帧覆盖前 3 字节（地址+类型+长度），UIH 只覆盖前 2 字节（地址+类型）
 *
 * 纯 Kotlin，不引用安卓类。
 */
class RfcommLayer(
    private val send: (handle: Int, frame: ByteArray) -> Boolean,
    private val events: Events,
    private val log: (String) -> Unit,
) {

    interface Events {
        /** 对端要打开 [channel]（PN/SABM 阶段）。返回 true 接受。 */
        fun onChannelRequested(handle: Int, channel: Int): Boolean

        /** 通道打开，可以收发了。 */
        fun onChannelOpened(handle: Int, channel: Int)

        /** 收到数据。 */
        fun onData(handle: Int, channel: Int, data: ByteArray)

        /** 通道关了（对端 DISC、链路断开、或本机 close）。[reason] 只用于日志。 */
        fun onChannelClosed(handle: Int, channel: Int, reason: String)
    }

    private class Channel(val number: Int) {
        var opened = false

        /** 我方发起时走到哪一步了（见 [STATE_*]）；对端发起的通道一直是 [STATE_OPEN]。 */
        var state = STATE_OPEN

        /** 这条通道线上实际用的 DLCI。 */
        var dlci = -1

        /** 对端能收的最大帧长（PN 里它给的 MaxFrameSize）。 */
        var remoteMtu = DEFAULT_MTU

        /** 我们声明能收的最大帧长。 */
        var localMtu = DEFAULT_MTU

        /** PN 协商成带信用流控（TS 07.10 5.5.3 的 CL=14/15）。 */
        var creditBased = true

        /** 我们还能发多少帧（对方在 PN 和信用字节里授予的）。 */
        var txCredits = INITIAL_CREDITS

        /** 对方还能发我们多少帧（我们在 PN 里承诺的，之后靠信用字节续上）。 */
        var rxCredits = INITIAL_CREDITS

        /** 对端已经用 PN 请求开过这条通道（等它的 SABM）。 */
        var negotiated = false

        /**
         * 我们已经主动发过 MSC 命令。
         *
         * AOSP 手机端要收到「MSC 命令」和「MSC 响应」两样才让端口可发数据
         * （PORT_CTRL_IND_RECEIVED / PORT_CTRL_REQ_CONFIRMED）。
         * 缺哪一样，手机那边都是把应答**入队**而不是发出去。
         */
        var mscSent = false

        /** 我们已经主动补过 MSC 响应（车机主动拨手机时手机不会主动发命令，响应得我们给）。 */
        var mscResponded = false

        val pending = ArrayDeque<ByteArray>()
    }

    private class Link(val handle: Int) {
        /** 我们是多路复用会话的发起方（车机主动回连）。默认不是：手机连上来时它是发起方。 */
        var isInitiator = false

        /** 多路复用会话已建立（DLCI 0 的 SABM 换过 UA）。 */
        var muxOpen = false

        /** 我方发了 DLCI 0 的 SABM，正等对方的 UA。 */
        var muxPending = false

        val channels = LinkedHashMap<Int, Channel>()
    }

    private val lock = Any()
    private val links = HashMap<Int, Link>()

    // ---------------------------------------------------------------- 收帧

    /** 收到一帧（一个 L2CAP SDU 的内容）。 */
    fun onFrame(handle: Int, data: ByteArray) {
        if (data.size < 4) {
            log("RFCOMM 帧太短（${data.size} 字节），丢弃")
            return
        }
        log("RFCOMM 收：${Hci.hex(data)}")
        var p = 0
        val address = data[p++].toInt() and 0xFF
        if (address and 0x01 == 0) {
            // EA=0：DLCI 跨两个字节（很少见，但规范允许）
            if (data.size < 5) {
                log("RFCOMM 地址不完整，丢弃")
                return
            }
        }
        val cr = (address ushr 1) and 0x01
        var dlci = address ushr 2
        if (address and 0x01 == 0) {
            dlci = dlci or ((data[p++].toInt() and 0xFF) shl 6)
        }
        val typeByte = data[p++].toInt() and 0xFF
        val type = typeByte and TYPE_MASK
        val pf = (typeByte and PF_BIT) != 0

        if (p >= data.size) {
            log("RFCOMM 帧不完整，丢弃")
            return
        }
        val lenByte = data[p++].toInt() and 0xFF
        val infoLen: Int
        if (lenByte and 0x01 == 1) {
            infoLen = lenByte ushr 1
        } else {
            if (p >= data.size) {
                log("RFCOMM 长度字段不完整，丢弃")
                return
            }
            // 两字节长度：第二字节是 len>>7，不带 EA 位
            infoLen = (lenByte ushr 1) or ((data[p++].toInt() and 0xFF) shl 7)
        }

        // FCS 是帧的最后一个字节
        val fcsByte = data[data.size - 1].toInt() and 0xFF
        val body = data.size - p - 1
        if (body < 0) {
            log("RFCOMM 帧不完整，丢弃")
            return
        }

        // 信用字节：UIH、DLCI!=0、P/F=1 时才有，且不计入长度字段
        var credit = -1
        var infoStart = p
        if (type == CTRL_UIH && dlci != 0 && pf && body == infoLen + 1) {
            credit = data[p].toInt() and 0xFF
            infoStart = p + 1
        } else if (body != infoLen) {
            log("RFCOMM 帧长度不符（声明 $infoLen，实到 $body），丢弃：${Hci.hex(data)}")
            return
        }
        val info = data.copyOfRange(infoStart, infoStart + infoLen)

        // FCS 校验：控制帧覆盖前 3 字节，UIH 只覆盖前 2 字节
        val cover = if (type == CTRL_UIH) 2 else 3
        if (!checkFcs(data, cover, fcsByte)) {
            log("RFCOMM FCS 校验失败（应为 0x${fcs(data, cover).toString(16)}，实为 0x${fcsByte.toString(16)}），丢弃：${Hci.hex(data)}")
            return
        }

        when {
            dlci == 0 -> onMultiplexer(handle, type, cr, info)
            else -> onDataFrame(handle, dlci, type, credit, info)
        }
    }

    // ---------------------------------------------------------------- 多路复用控制（DLCI 0）

    private fun onMultiplexer(handle: Int, type: Int, cr: Int, info: ByteArray) {
        when (type) {
            CTRL_SABM -> {
                val collision = synchronized(lock) {
                    val link = link(handle)
                    val value = link.muxPending
                    link.muxOpen = true
                    link.muxPending = false
                    value
                }
                if (collision) log("RFCOMM 双方同时发起多路复用会话，按对端为准")
                log("RFCOMM 多路复用会话建立（对端发起）")
                sendControl(handle, 0, CTRL_UA, response = true)
                advanceWaitingChannels(handle)
            }

            CTRL_DISC -> {
                log("RFCOMM 对端要关多路复用会话")
                sendControl(handle, 0, CTRL_UA, response = true)
                closeLink(handle, "对端关了多路复用会话")
            }

            CTRL_UA -> {
                val opened = synchronized(lock) {
                    val link = links[handle]
                    if (link != null && link.muxPending) {
                        link.muxPending = false
                        link.muxOpen = true
                        true
                    } else {
                        false
                    }
                }
                if (opened) {
                    log("RFCOMM 多路复用会话建立（我方发起）")
                    advanceWaitingChannels(handle)
                } else {
                    log("RFCOMM 收到 UA（DLCI 0）")
                }
            }

            CTRL_DM -> {
                log("RFCOMM 对端拒绝多路复用会话（DM）")
                closeLink(handle, "对端拒绝")
            }

            // DLCI 0 上的 UIH 里装的是多路复用器控制消息（MX）：PN / MSC / RLS / TEST …
            CTRL_UIH -> onMx(handle, info)

            else -> {
                log("RFCOMM 不认识的控制帧 0x${type.toString(16)}（DLCI 0），回 NSC")
                sendMx(handle, MX_NSC, isCommand = false, byteArrayOf(type.toByte()))
            }
        }
    }

    /** 解析多路复用器控制消息（MX）。 */
    private fun onMx(handle: Int, info: ByteArray) {
        if (info.size < 2) {
            log("RFCOMM MX 太短（${info.size} 字节），丢弃")
            return
        }
        val header = info[0].toInt() and 0xFF
        if (header and 0x01 == 0) {
            log("RFCOMM MX 头 EA 位不对，丢弃：${Hci.hex(info)}")
            return
        }
        // MX 头的 C/R 位：1 = 命令，0 = 应答
        val isCommand = (header ushr 1) and 0x01 == 1
        val mxType = header and MX_TYPE_MASK
        val lenByte = info[1].toInt() and 0xFF
        val valueLen: Int
        val valueStart: Int
        if (lenByte and 0x01 == 1) {
            valueLen = lenByte ushr 1
            valueStart = 2
        } else {
            if (info.size < 3) {
                log("RFCOMM MX 长度字段不完整，丢弃")
                return
            }
            valueLen = (lenByte ushr 1) or ((info[2].toInt() and 0xFF) shl 7)
            valueStart = 3
        }
        if (valueStart + valueLen != info.size) {
            log("RFCOMM MX 长度不符（声明 $valueLen，实到 ${info.size - valueStart}），丢弃：${Hci.hex(info)}")
            return
        }
        val value = info.copyOfRange(valueStart, info.size)

        when (mxType) {
            MX_PN -> onParameterNegotiation(handle, isCommand, value)
            MX_MSC -> onModemStatus(handle, isCommand, value)
            MX_RLS -> {
                if (isCommand) sendMx(handle, MX_RLS, isCommand = false, value)
            }
            MX_TEST -> {
                if (isCommand) sendMx(handle, MX_TEST, isCommand = false, value)
            }
            MX_FCON -> log("RFCOMM 对端说可以发了（FCON）")
            MX_FCOFF -> log("RFCOMM 对端说先别发（FCOFF）")
            MX_NSC -> log("RFCOMM 对端说它不支持某个功能（NSC）")
            else -> {
                log("RFCOMM 不认识的 MX 类型 0x${mxType.toString(16)}，回 NSC")
                sendMx(handle, MX_NSC, isCommand = false, byteArrayOf(mxType.toByte()))
            }
        }
    }

    /**
     * PN：参数协商。
     *
     * 载荷严格 8 字节：`dlci | frameType|CL | priority | T1 | MTU_lo | MTU_hi | N2 | K`。
     *
     * - MTU 是**小端**放在第 4、5 字节
     * - K 在第 7 字节（只有低 3 位有效，上限 7）
     * - CL 在第 1 字节的高 4 位：**发起方发请求用 15(0xF0)，应答方回响应用 14(0xE0)**，
     *   对方用 0 表示不要信用流控（TS 07.10 5.5.3）
     * - 收到的 K = 对方允许我们发多少帧 → 记进 [Channel.txCredits]
     * - 我们回的 K = 我们允许对方发多少帧 → 记进 [Channel.rxCredits]
     */
    private fun onParameterNegotiation(handle: Int, isCommand: Boolean, value: ByteArray) {
        if (value.size != 8) {
            log("RFCOMM PN 载荷长度应为 8（实到 ${value.size}），忽略")
            return
        }
        val peerDlci = value[0].toInt() and 0x3F
        val cl = value[1].toInt() and 0xF0
        val priority = value[2].toInt() and 0x3F
        var mtu = (value[4].toInt() and 0xFF) or ((value[5].toInt() and 0xFF) shl 8)
        val k = value[7].toInt() and 0x07
        if (peerDlci == 0 || peerDlci > MAX_DLCI) {
            log("RFCOMM PN 的 DLCI $peerDlci 不合法，忽略")
            return
        }
        if (mtu < MIN_MTU) mtu = MIN_MTU
        if (mtu > MAX_MTU) mtu = MAX_MTU
        val channel = peerDlci ushr 1

        if (isCommand) {
            // 对端要开这条通道：先问上层有没有服务在听
            if (!events.onChannelRequested(handle, channel)) {
                log("RFCOMM 通道 $channel 没有服务在听，回 DM")
                sendControl(handle, peerDlci, CTRL_DM, response = true, pf = false)
                return
            }
            val creditBased = cl != 0
            val negotiated = synchronized(lock) {
                val ch = link(handle).channels.getOrPut(channel) { Channel(channel) }
                ch.dlci = peerDlci
                ch.remoteMtu = mtu
                ch.creditBased = creditBased
                // 对方给的 K = 它允许我们发多少帧
                ch.txCredits = if (creditBased) k else MAX_CREDITS
                // 我们回的 K = 我们允许它发多少帧
                ch.rxCredits = if (creditBased) INITIAL_CREDITS else MAX_CREDITS
                ch.negotiated = true
                minOf(ch.localMtu, mtu)
            }
            // 回 PN 响应：对端要信用流控（CL=15）我们才给 14，否则原样回 0
            val ourCl = if (cl == 0) 0 else CL_CBFC_R
            val ourK = if (cl == 0) 0 else INITIAL_CREDITS
            val reply = ByteArray(8)
            reply[0] = peerDlci.toByte()
            reply[1] = ourCl.toByte()
            reply[2] = priority.toByte()
            reply[3] = 0
            reply[4] = (negotiated and 0xFF).toByte()
            reply[5] = ((negotiated ushr 8) and 0xFF).toByte()
            reply[6] = 0
            reply[7] = ourK.toByte()
            sendMx(handle, MX_PN, isCommand = false, reply)
            log("RFCOMM PN 协商：通道 $channel（DLCI $peerDlci），对端 MTU $mtu，我们 MTU $negotiated，信用流控 ${if (creditBased) "开" else "关"}")
            return
        }

        // 对端回应我们的 PN 请求
        val waiting = synchronized(lock) {
            val link = links[handle]
            val ch = link?.channels?.get(channel)
            if (link != null && link.isInitiator && ch != null && ch.state == STATE_WAITING_PN) ch else null
        }
        if (waiting == null) {
            log("RFCOMM 收到没人等的 PN 响应（通道 $channel），忽略")
            return
        }
        val creditBased = cl == CL_CBFC_R
        val ourDlci = waiting.dlci
        synchronized(lock) {
            waiting.remoteMtu = mtu
            waiting.creditBased = creditBased
            // 对方回的 K = 它允许我们发多少帧
            waiting.txCredits = if (creditBased) k else MAX_CREDITS
            waiting.rxCredits = if (creditBased) INITIAL_CREDITS else MAX_CREDITS
            waiting.state = STATE_WAITING_UA
        }
        log("RFCOMM PN 应答：通道 $channel，对端 MTU $mtu，信用流控 ${if (creditBased) "开" else "关"}")
        // PN 谈完才开通道
        sendControl(handle, ourDlci, CTRL_SABM, response = false)
    }

    /** MSC：调制解调器状态。回一条一样的表示收到了。 */
    private fun onModemStatus(handle: Int, isCommand: Boolean, value: ByteArray) {
        if (value.size < 2) {
            log("RFCOMM MSC 载荷只有 ${value.size} 字节，忽略")
            return
        }
        if (!isCommand) {
            log("RFCOMM 收到 MSC 响应")
            return
        }
        // MSC 载荷第 1 字节：EA|C/R|DLCI>>2
        val dlci = (value[0].toInt() and 0xFF) ushr 2
        log("RFCOMM 收到 MSC（通道 ${dlci ushr 1}），回 MSC 响应")
        sendMx(handle, MX_MSC, isCommand = false, value)
    }

    /**
     * 主动发一次 MSC（调制解调器状态）**命令**。
     *
     * 为什么非发不可：AOSP 的手机端在收到 MSC 之前不让 RFCOMM 端口发数据。
     * 手机日志里的表现是 `PORT_Write : Data is enqued. … ctrl_state 0` ——
     * 握手应答被**入队**而不是发出去，通道看着「连上了、对方也收到了」，
     * 但空口上一个字节都回不来。
     *
     * 两个方向都要发：
     * - 手机连上来（我们回 UA）：TS 07.10 里服务端在回 UA 后主动发 MSC。
     * - 车机主动拨手机（我们收到 UA）：我方是客户端，同样要主动发；
     *   AOSP 的服务端自己不会发命令，不发手机的 ctrl_state 就一直是 0。
     *
     * 必须在通知上层之前发：上层一收到通道打开就会立刻写握手帧。
     */
    private fun sendModemStatusCommand(handle: Int, channel: Int, dlci: Int) {
        val target = synchronized(lock) {
            val ch = link(handle).channels[channel]
            if (ch == null || ch.mscSent) return
            ch.mscSent = true
            if (ch.dlci >= 0) ch.dlci else dlci
        }
        // value = EA|C/R|DLCI + 状态字节；CarUp 用 {(dlci<<2)|3, 0x8d}。
        val value = byteArrayOf(((target shl 2) or 0x03).toByte(), 0x8D.toByte())
        log("RFCOMM 主动发 MSC 命令（通道 $channel，DLCI $target）")
        sendMx(handle, MX_MSC, isCommand = true, value)
    }

    /**
     * 主动补一条 MSC **响应**。
     *
     * 手机（AOSP 客户端）那边要拿到「命令」和「响应」两样才让端口可发数据：
     * 它作为客户端会自己发命令、也会回我们的命令；可它作为服务端时两样都不主动发，
     * 只等对端给。所以车机主动拨手机时，命令和响应都得我们这边主动补上，
     * 否则手机的 ctrl_state 缺一半，握手应答就一直入队发不出去。
     */
    private fun sendModemStatusResponse(handle: Int, channel: Int, dlci: Int) {
        val target = synchronized(lock) {
            val ch = link(handle).channels[channel]
            if (ch == null || ch.mscResponded) return
            ch.mscResponded = true
            if (ch.dlci >= 0) ch.dlci else dlci
        }
        // 载荷与命令一致（MCC 头的 C/R 位区分命令和响应，CarUp 回包时也是原样回显载荷）。
        val value = byteArrayOf(((target shl 2) or 0x03).toByte(), 0x8D.toByte())
        log("RFCOMM 主动发 MSC 响应（通道 $channel，DLCI $target）")
        sendMx(handle, MX_MSC, isCommand = false, value)
    }

    // ---------------------------------------------------------------- 数据通道（DLCI n）

    private fun onDataFrame(handle: Int, rawDlci: Int, type: Int, credit: Int, info: ByteArray) {
        val channel = rawDlci ushr 1
        when (type) {
            CTRL_SABM -> {
                val known = synchronized(lock) { links[handle]?.channels?.containsKey(channel) == true }
                if (!known && !events.onChannelRequested(handle, channel)) {
                    log("RFCOMM 通道 $channel 的 SABM：没有服务在听，回 DM")
                    sendControl(handle, rawDlci, CTRL_DM, response = true, pf = false)
                    return
                }
                val alreadyOpen = synchronized(lock) {
                    val ch = link(handle).channels.getOrPut(channel) { Channel(channel) }
                    ch.dlci = rawDlci
                    val was = ch.opened
                    ch.opened = true
                    ch.state = STATE_OPEN
                    was
                }
                sendControl(handle, rawDlci, CTRL_UA, response = true)
                // 服务端主动发 MSC 命令（详见 [sendModemStatusCommand]）。
                // 必须在通知上层（onChannelOpened 会立刻发 connectId）之前发出去。
                sendModemStatusCommand(handle, channel, rawDlci)
                if (!alreadyOpen) {
                    log("RFCOMM 通道 $channel 打开（DLCI $rawDlci）")
                    events.onChannelOpened(handle, channel)
                }
            }

            CTRL_DISC -> {
                sendControl(handle, rawDlci, CTRL_UA, response = true)
                closeChannel(handle, channel, "对端 DISC")
            }

            CTRL_DM -> {
                val pending = synchronized(lock) {
                    val ch = links[handle]?.channels?.get(channel)
                    ch != null && !ch.opened && ch.state != STATE_OPEN
                }
                if (pending) {
                    val used = synchronized(lock) { links[handle]?.channels?.get(channel)?.dlci }
                    // 对端明确拒绝这个 DLCI：手机那边没有开这个 SCN 的 RFCOMM 服务。
                    // （DLCI 奇偶不是原因：手机按 SCN = DLCI >> 1 匹配服务，奇偶都试过，
                    //  奇偶不影响能不能命中。）
                    log("RFCOMM 通道 $channel 被对端拒绝（DM）：我们发的是 DLCI $used，手机那边没开这个 SCN 的服务，换通道号再试")
                }
                closeChannel(handle, channel, "对端 DM")
            }

            // 我方发起时，对端用 UA 表示通道开了（它不会再发 SABM）。
            CTRL_UA -> {
                val opened = synchronized(lock) {
                    val ch = links[handle]?.channels?.get(channel) ?: return
                    if (ch.state != STATE_WAITING_UA || ch.opened) return
                    ch.opened = true
                    ch.state = STATE_OPEN
                    true
                }
                if (opened) {
                    log("RFCOMM 通道 $channel 打开（我方发起）")
                    // 车机主动拨手机时也必须走一遍 MSC（详见 [sendModemStatusCommand]）：
                    // 手机是 AOSP 的服务端，它自己不会发 MSC 命令，不主动给的话
                    // 手机那边 ctrl_state 一直是 0，握手应答只入队不发（实测手机日志
                    // `PORT_Write : Data is enqued … ctrl_state 0`），空口上一个字节都收不到。
                    val dlci = synchronized(lock) { links[handle]?.channels?.get(channel)?.dlci } ?: rawDlci
                    sendModemStatusCommand(handle, channel, dlci)
                    sendModemStatusResponse(handle, channel, dlci)
                    events.onChannelOpened(handle, channel)
                }
            }

            CTRL_UIH -> {
                val ch = synchronized(lock) { links[handle]?.channels?.get(channel) }
                if (ch == null) {
                    log("RFCOMM 通道 $channel 收到数据但它没打开，丢弃 ${info.size} 字节")
                    return
                }
                if (credit >= 0) {
                    // 对端在告诉我们「你还能再发多少帧」
                    synchronized(lock) {
                        if (ch.creditBased) {
                            ch.txCredits = (ch.txCredits + credit).coerceAtMost(MAX_CREDITS)
                        }
                    }
                    drain(handle, ch)
                }
                if (info.isNotEmpty()) {
                    log("RFCOMM 通道 $channel 送数据给上层：${info.size} 字节，前 8 字节 ${Hci.hex(info.copyOf(minOf(8, info.size)))}")
                    events.onData(handle, channel, info)
                }
                // 对方用掉了我们给的窗口，快没了就补一条信用
                synchronized(lock) {
                    if (ch.creditBased) {
                        ch.rxCredits = (ch.rxCredits - 1).coerceAtLeast(0)
                    }
                }
                topUpCredit(handle, ch)
            }

            else -> log("RFCOMM 通道 $channel 收到不认识的帧 0x${type.toString(16)}")
        }
    }

    // ---------------------------------------------------------------- 对外接口

    /**
     * 我方发起一条通道：车机主动回连手机上的服务。[channel] 由 SDP 查出来（见 [SdpClient]）。
     *
     * 顺序：`SABM(0) → UA → PN → PN 响应 → SABM(n) → UA → 可以收发`。
     * 失败（对端 DM、链路断）走 [Events.onChannelClosed]，这时一条数据都收不到；
     * 通道开成功才回调 [Events.onChannelOpened]。
     */
    fun openChannel(handle: Int, channel: Int, mtu: Int = DEFAULT_MTU) {
        require(channel in 1..30) { "RFCOMM 通道号 1～30" }
        var created: Channel? = null
        var needMux = false
        synchronized(lock) {
            val link = links.getOrPut(handle) { Link(handle) }
            needMux = !link.muxOpen
            // 会话还没建起来时由我方发 SABM(DLCI 0)，那我就是这个多路复用会话的发起方。
            // 会话已经建好时不要动这个标志：那时发起方是手机，我方只是接受方。
            if (needMux) link.isInitiator = true
            val ch = link.channels.getOrPut(channel) { Channel(channel) }
            ch.localMtu = mtu.coerceAtMost(MAX_MTU)
            needMux = !link.muxOpen
            ch.state = if (needMux) STATE_WAITING_MUX else STATE_WAITING_PN
            if (needMux) link.muxPending = true
            created = ch
        }
        val ch = created ?: return
        if (needMux) {
            log("RFCOMM 发起多路复用会话（DLCI 0 的 SABM）")
            sendControl(handle, 0, CTRL_SABM, response = false)
        } else {
            negotiate(handle, ch)
        }
    }

    /** 多路复用会话刚建立：把排队等它的通道推到 PN 阶段。 */
    private fun advanceWaitingChannels(handle: Int) {
        val waiting = synchronized(lock) {
            links[handle]?.channels?.values?.filter { it.state == STATE_WAITING_MUX }.orEmpty()
        }
        for (ch in waiting) negotiate(handle, ch)
    }

    /**
     * 发起方给出的 PN：帧类型 UIH(0)，CL=15(0xF0)，K = 我们允许对方发多少帧。
     *
     * DLCI 的奇偶按 TS 07.10 5.1：**多路复用会话的发起方用偶数**（服务通道号 << 1），
     * 接受方用奇数（服务通道号 << 1 | 1）。
     * 依据：AOSP `rfc_mx_swap_directions`（本地 port 在 initiator 状态是偶数 DLCI，
     * 变成 acceptor 才移到奇数）+ CarUp 实测 `targetDlci = (scn & 31) << 1`。
     */
    private fun negotiate(handle: Int, ch: Channel) {
        val dlci = synchronized(lock) {
            val link = links[handle]
            val initiator = link?.isInitiator == true
            val parity = if (initiator) INITIATOR_DLCI_BIT else 1
            val value = (ch.number shl 1) or parity
            log("RFCOMM 组 DLCI：通道 ${ch.number}，我方${if (initiator) "发起" else "接受"}方，奇偶位 $parity → DLCI $value")
            ch.dlci = value
            ch.state = STATE_WAITING_PN
            value
        }
        val pn = ByteArray(8)
        pn[0] = dlci.toByte()
        pn[1] = CL_CBFC_I.toByte()
        pn[2] = 0
        pn[3] = 0
        pn[4] = (ch.localMtu and 0xFF).toByte()
        pn[5] = ((ch.localMtu ushr 8) and 0xFF).toByte()
        pn[6] = 0
        pn[7] = INITIAL_CREDITS.toByte()
        log("RFCOMM 发起通道 ${ch.number}（DLCI $dlci）：PN 协商")
        sendMx(handle, MX_PN, isCommand = true, pn)
    }

    /** 发数据。返回 false 表示通道没开或写失败。 */
    fun write(handle: Int, channel: Int, data: ByteArray): Boolean {
        if (data.isEmpty()) return true
        val ch = synchronized(lock) { links[handle]?.channels?.get(channel) } ?: return false
        if (!ch.opened) return false
        synchronized(lock) {
            if (ch.creditBased && ch.txCredits <= 0) {
                // 对端还没给信用：先排着，等它的 UIH 带信用来时补发。
                ch.pending.addLast(data)
                return true
            }
            if (ch.creditBased) ch.txCredits -= 1
        }
        return writeUiH(handle, ch, data)
    }

    /** 对端关了通道，或本机主动关。 */
    fun closeChannel(handle: Int, channel: Int, reason: String) {
        var notify = false
        synchronized(lock) {
            val ch = links[handle]?.channels?.remove(channel) ?: return
            // 我方发起但还停在 PN/SABM 阶段的也要报：上层靠它把「没连上」判出来。
            notify = ch.opened || ch.state != STATE_OPEN
        }
        if (notify) events.onChannelClosed(handle, channel, reason)
    }

    /** 本机主动关通道：先发 DISC 告诉对端，再作废。 */
    fun closeLocal(handle: Int, channel: Int, reason: String = "本机关闭") {
        val dlci = synchronized(lock) { links[handle]?.channels?.get(channel)?.dlci }
        if (dlci != null && dlci >= 0) {
            sendControl(handle, dlci, CTRL_DISC, response = false)
        }
        closeChannel(handle, channel, reason)
    }

    /** 链路断了（HCI 断开或 L2CAP 通道关闭）：这条链路上所有通道作废。 */
    fun onLinkClosed(handle: Int) = closeLink(handle, "链路断开")

    private fun closeLink(handle: Int, reason: String) {
        val closed = synchronized(lock) {
            val link = links.remove(handle) ?: return
            // 还在 PN/SABM 阶段的也一起报：发起方要能靠这个把「没连上」判出来，不然只能等超时。
            link.channels.keys.toList()
        }
        for (channel in closed) events.onChannelClosed(handle, channel, reason)
    }

    /** 是不是已经建立起多路复用会话（日志用）。 */
    fun isMuxOpen(handle: Int): Boolean = synchronized(lock) { links[handle]?.muxOpen == true }

    // ---------------------------------------------------------------- 发送

    private fun drain(handle: Int, ch: Channel) {
        while (true) {
            val next: ByteArray
            synchronized(lock) {
                if (ch.pending.isEmpty()) return
                if (ch.creditBased && ch.txCredits <= 0) return
                next = ch.pending.removeFirst()
                if (ch.creditBased) ch.txCredits -= 1
            }
            writeUiH(handle, ch, next)
        }
    }

    private fun writeUiH(handle: Int, ch: Channel, data: ByteArray): Boolean {
        var credit = -1
        synchronized(lock) {
            if (ch.creditBased && ch.rxCredits <= CREDIT_LOW) {
                val grant = INITIAL_CREDITS - ch.rxCredits
                if (grant > 0) {
                    ch.rxCredits += grant
                    credit = grant
                }
            }
        }
        return sendFrame(handle, ch.dlci, CTRL_UIH, uihCr(handle), pf = credit >= 0, info = data, credit = credit)
    }

    /** 对方的窗口快用完了，补一条只带信用字节的 UIH。 */
    private fun topUpCredit(handle: Int, ch: Channel) {
        var grant = -1
        synchronized(lock) {
            if (!ch.creditBased) return
            if (ch.rxCredits > CREDIT_LOW) return
            grant = INITIAL_CREDITS - ch.rxCredits
            if (grant <= 0) return
            ch.rxCredits += grant
        }
        sendFrame(handle, ch.dlci, CTRL_UIH, uihCr(handle), pf = true, info = ByteArray(0), credit = grant)
    }

    /**
     * 组一帧发出去。
     *
     * @param cr 地址字节里的 C/R 位
     * @param pf 类型字节里的 P/F 位
     * @param credit 信用字节（只给 UIH 且 DLCI!=0 用；-1 表示不带）
     */
    private fun sendFrame(
        handle: Int,
        dlci: Int,
        type: Int,
        cr: Int,
        pf: Boolean,
        info: ByteArray,
        credit: Int = -1,
    ): Boolean {
        val address = 0x01 or (cr shl 1) or ((dlci and 0x3F) shl 2)
        val typeByte = type or (if (pf) PF_BIT else 0)
        val lenBytes: ByteArray
        if (info.size <= 127) {
            lenBytes = byteArrayOf(((info.size shl 1) or 0x01).toByte())
        } else {
            lenBytes = byteArrayOf(
                (((info.size and 0x7F) shl 1) and 0xFF).toByte(),
                ((info.size ushr 7) and 0xFF).toByte(),
            )
        }
        val body = if (credit >= 0) byteArrayOf(credit.toByte()) + info else info
        val frame = byteArrayOf(address.toByte(), typeByte.toByte()) + lenBytes + body
        // FCS 是最后一个字节：控制帧覆盖前 3 字节，UIH 只覆盖前 2 字节
        val cover = if (type == CTRL_UIH) 2 else 3
        val out = frame + byteArrayOf(fcs(frame, cover).toByte())
        log("RFCOMM 发（DLCI $dlci，类型 0x${typeByte.toString(16)}，信用 $credit）：${Hci.hex(out)}")
        return send(handle, out)
    }

    /**
     * 控制帧（SABM/UA/DM/DISC）。
     *
     * C/R 位按 TS 07.10：发起方的命令是 1、接受方的命令是 0；应答与对应命令相反。
     * SABM/UA/DISC 的 P/F 必须是 1，DM 一般为 0。
     */
    private fun sendControl(handle: Int, dlci: Int, type: Int, response: Boolean, pf: Boolean = true): Boolean {
        val initiator = synchronized(lock) { links[handle]?.isInitiator == true }
        val cr = if (response) (if (initiator) 0 else 1) else (if (initiator) 1 else 0)
        return sendFrame(handle, dlci, type, cr, pf = pf, info = ByteArray(0))
    }

    /** 多路复用器控制消息（MX），装在 DLCI 0 的 UIH 帧里。 */
    private fun sendMx(handle: Int, mxType: Int, isCommand: Boolean, value: ByteArray): Boolean {
        val header = 0x01 or (if (isCommand) 0x02 else 0x00) or mxType
        val lenBytes: ByteArray
        if (value.size <= 127) {
            lenBytes = byteArrayOf(((value.size shl 1) or 0x01).toByte())
        } else {
            lenBytes = byteArrayOf(
                (((value.size and 0x7F) shl 1) and 0xFF).toByte(),
                ((value.size ushr 7) and 0xFF).toByte(),
            )
        }
        val info = byteArrayOf(header.toByte()) + lenBytes + value
        return sendFrame(handle, 0, CTRL_UIH, uihCr(handle), pf = false, info = info)
    }

    /** UIH 帧地址字节的 C/R 位：我方是发起方就是 1。 */
    private fun uihCr(handle: Int): Int =
        if (synchronized(lock) { links[handle]?.isInitiator == true }) 1 else 0

    private fun link(handle: Int): Link = links.getOrPut(handle) { Link(handle) }

    // ---------------------------------------------------------------- FCS

    /**
     * RFCOMM 的 FCS：CRC-8，反射多项式 0xE0，初值 0xFF，结果取补码。
     *
     * AOSP 的 `rfc_crctable`、CarUp 的 `CRC_TABLE` 都是这张表；校验时
     * `crctable[raw xor 收到的字节] == 0xCF`。
     */
    private fun fcs(data: ByteArray, count: Int): Int {
        var c = 0xFF
        for (i in 0 until count) {
            c = CRC_TABLE[c xor (data[i].toInt() and 0xFF)]
        }
        return 0xFF - c
    }

    private fun checkFcs(data: ByteArray, count: Int, received: Int): Boolean {
        var c = 0xFF
        for (i in 0 until count) {
            c = CRC_TABLE[c xor (data[i].toInt() and 0xFF)]
        }
        return CRC_TABLE[c xor received] == 0xCF
    }

    companion object {
        const val PSM = 0x0003

        /** 我们自己能收的最大帧。手机那边通常是 990。 */
        const val MAX_MTU = 990

        /** 没协商出结果时的默认帧长。 */
        const val DEFAULT_MTU = 990

        /** TS 07.10 规定的最小 MTU。 */
        const val MIN_MTU = 23

        /** 规范允许的最大 DLCI。 */
        const val MAX_DLCI = 61

        /**
         * 我方当 mux 发起方时 DLCI 的奇偶位：0=偶数（TS 07.10 5.1 的常规做法），1=奇数。
         *
         * 固定 0：实测手机按 `SCN = DLCI >> 1` 匹配服务，奇偶两种都试过，不是问题。
         * 扫码方向（手机连车机）不受影响：那方向手机自己是发起方，走会话接受方的奇数规则。
         */
        const val INITIATOR_DLCI_BIT = 0

        /** 信用窗口大小（PN 里的 K 只有 3 位，上限 7）。 */
        const val INITIAL_CREDITS = 7

        /** 窗口剩到这么多就补信用。 */
        const val CREDIT_LOW = 3

        const val MAX_CREDITS = 0xFF

        // 通道状态（只有我方发起的通道会走过中间几步；对端发起的一开就是 STATE_OPEN）
        const val STATE_OPEN = 0
        const val STATE_WAITING_MUX = 1
        const val STATE_WAITING_PN = 2
        const val STATE_WAITING_UA = 3
        const val STATE_FAILED = 4

        // 控制帧类型（已抹掉 P/F 位）
        const val CTRL_SABM = 0x2F
        const val CTRL_DISC = 0x43
        const val CTRL_UA = 0x63
        const val CTRL_DM = 0x0F
        const val CTRL_UIH = 0xEF

        /** 类型字节里的 P/F 位。 */
        const val PF_BIT = 0x10

        /** 抹掉 P/F 位后拿帧类型。 */
        const val TYPE_MASK = 0xEF

        // MX（多路复用器控制）类型，值已经落在头部字节的 bit2 起
        const val MX_PN = 0x80
        const val MX_MSC = 0xE0
        const val MX_TEST = 0x20
        const val MX_FCON = 0xA0
        const val MX_FCOFF = 0x60
        const val MX_NSC = 0x10
        const val MX_RPN = 0x90
        const val MX_RLS = 0x50
        const val MX_CLD = 0xC0

        /** MX 头字节里类型占用的位。 */
        const val MX_TYPE_MASK = 0xFC

        // PN 里的收敛层（CL）：发起方请求用 15，应答方应答用 14，0 表示不用信用流控
        const val CL_CBFC_I = 0xF0
        const val CL_CBFC_R = 0xE0

        /** CRC-8 表（反射多项式 0xE0），和 AOSP 的 rfc_crctable 一致。 */
        private val CRC_TABLE = IntArray(256) { i ->
            var c = i
            repeat(8) {
                val bit = c and 1
                c = c ushr 1
                if (bit != 0) c = c xor 0xE0
            }
            c
        }
    }
}
