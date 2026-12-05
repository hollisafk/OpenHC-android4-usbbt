package io.github.gcbond.openhc.platform.usbbt

import android.hardware.usb.UsbDeviceConnection
import android.util.Log

/**
 * HCI over USB 的传输层：把命令写进控制端点、把 ACL 写进批量出端点，两条线程读事件与 ACL。
 *
 * 为什么自己写：安卓的 `BluetoothAdapter` 只跟系统蓝牙服务说话，车机把服务做成厂商私有，
 * 第三方应用既开不了 RFCOMM 服务端也拿不到真实地址；直接驱动 dongle 是唯一绕开的路。
 *
 * 与内核驱动的竞争：`btusb` 一旦绑上这个 dongle，应用就 claim 不到接口。先试 `force = true`（会把内核驱动摘掉），
 * 不行再试普通 claim，都不行就明确报「被内核占用」——这种情况要么换 dongle，要么在车机上 `rmmod btusb`。
 */
class UsbHciTransport(
    private val connection: UsbDeviceConnection,
    private val dongle: UsbBtDongle,
    private val listener: Listener,
    private val log: (String) -> Unit,
) {

    interface Listener {
        /** 一条完整的事件。在事件线程上回调，不要在这里做阻塞操作。 */
        fun onEvent(event: Hci.Event)

        /** 一包 ACL 数据（已拆掉 USB 侧包头）。 */
        fun onAcl(handle: Int, packetBoundary: Int, payload: ByteArray)

        /** 传输层自己停了（设备被拔、反复读失败）。 */
        fun onTransportClosed(reason: String)
    }

    private val writeLock = Any()
    private val aclLock = Any()

    @Volatile
    private var running = false

    @Volatile
    private var closed = false

    private var eventThread: Thread? = null
    private var aclThread: Thread? = null

    /**
     * 连续读「立刻失败」多少次算掉线。
     *
     * `bulkTransfer` 超时和真掉线都返回 -1，只有耗时能分开：等满了超时才有结果的是「端点空着」，
     * 拔线、掉电、USB 复位则是几毫秒内就返回。两者混在一起数，结果是**空闲一分钟就误判断线**，
     * 二维码还亮着、手机扫上来却没人应答。所以超时一律不计，只数立刻失败的那一类。
     */
    private val failureLimit = 20

    /** 认领接口并开两条读线程。返回 false 时 [reason] 写明原因。 */
    var reason: String = ""
        private set

    fun start(): Boolean {
        if (running) return true
        if (!claim()) return false
        running = true
        eventThread = daemon("openhc-usbbt-events") { readEvents() }
        aclThread = daemon("openhc-usbbt-acl") { readAcl() }
        return true
    }

    private fun claim(): Boolean {
        val iface = dongle.usbInterface
        val forced = try {
            connection.claimInterface(iface, true)
        } catch (e: RuntimeException) {
            log("强夺接口抛异常：${e.javaClass.simpleName}")
            false
        }
        if (!forced) {
            val plain = try {
                connection.claimInterface(iface, false)
            } catch (e: RuntimeException) {
                false
            }
            if (!plain) {
                reason = "接口被内核驱动占用（btusb 之类），应用抢不过来"
                return false
            }
            log("强夺失败，普通 claim 成功：内核可能没绑这个设备")
        }
        // 有些 dongle 要显式切到 altsetting 0 才会开始出数据；失败不影响后续。
        try {
            connection.setInterface(iface)
        } catch (e: RuntimeException) {
            log("setInterface 失败（不影响）：${e.javaClass.simpleName}")
        }
        return true
    }

    /** 写一条命令。包要带 0x01 指示字节（见 [Hci.command]）。 */
    fun writeCommand(packet: ByteArray): Boolean {
        if (closed) return false
        synchronized(writeLock) {
            val sent = try {
                connection.controlTransfer(
                    REQUEST_TYPE_CLASS_OUT,
                    REQUEST_HCI_COMMAND,
                    0,
                    0,
                    packet,
                    packet.size,
                    TIMEOUT_MS,
                )
            } catch (e: RuntimeException) {
                -1
            }
            if (sent < 0) {
                log("命令写失败：opcode=0x${Integer.toHexString(Hci.opcodeOf(packet))}")
                return false
            }
            if (sent != packet.size) {
                log("命令只写进 $sent/${packet.size} 字节：${Hci.hex(packet)}")
            }
            return true
        }
    }

    /** 写一包 ACL。`packetBoundary`：1 = 起始包（或完整包），0 = 续包。 */
    fun writeAcl(handle: Int, packetBoundary: Int, payload: ByteArray): Boolean {
        if (closed) return false
        val packet = Hci.aclPacket(handle, packetBoundary, payload)
        synchronized(aclLock) {
            val sent = try {
                connection.bulkTransfer(dongle.aclOut, packet, packet.size, TIMEOUT_MS)
            } catch (e: RuntimeException) {
                -1
            }
            if (sent < 0) {
                log("ACL 写失败：句柄 $handle，${payload.size} 字节")
                return false
            }
            if (aclWrites < ACL_TRACE) {
                log("ACL 写 #${aclWrites}：句柄 $handle pb=$packetBoundary ${payload.size} 字节 ${Hci.hex(packet.copyOf(minOf(packet.size, 48)))}")
                aclWrites++
            }
            return true
        }
    }

    /**
     * 读事件端点。
     *
     * 一个 bulkTransfer 拿到的字节数**不保证**正好是一条事件的边界：可能两三条挤在一起，也可能
     * 半条被切开。所以这里把上一次的余数接在这一次前面，按「指示字节 + 事件码 + 长度」自己切，
     * 切出来的才往上报，剩下的留到下一轮。以前是「读到多少就当一条事件解析」，一旦被切开就整包丢掉，
     * 表现是命令发出去了却永远等不到回执。
     */
    private fun readEvents() {
        val buffer = ByteArray(EVENT_BUFFER_BYTES)
        var carry = ByteArray(0)
        var failures = 0
        var seen = 0
        var eventsSeen = 0
        while (running) {
            val beganAt = System.nanoTime()
            val read = try {
                connection.bulkTransfer(dongle.events, buffer, buffer.size, READ_TIMEOUT_MS)
            } catch (e: RuntimeException) {
                -1
            }
            if (!running) return
            if (read <= 0) {
                if (outputWaitedEnough(beganAt)) {
                    // 等满了超时才有「没数据」这个结果：车机在等手机来连，等多久都正常。
                    failures = 0
                } else {
                    failures++
                    if (failures >= failureLimit && running) {
                        stop("事件端点连续读失败（连接断了或供电不足）")
                    }
                }
                continue
            }
            failures = 0
            val chunk = buffer.copyOf(read)
            if (seen < 8) {
                log("事件端点读到 $read 字节：${Hci.hex(chunk.copyOf(minOf(read, 24)))}")
                seen++
            }
            carry = if (carry.isEmpty()) chunk else carry + chunk
            var offset = 0
            while (offset + 2 <= carry.size) {
                // 事件包是「事件码 + 长度 + 参数」三段的裸包，**没有 0x04 指示字节**：
                // USB 上包类型由端点决定，指示字节只在 UART（H4）那条链路上存在。
                //
                // 这里以前写过一个「首字节是 0x04 就当指示字节」的兼容分支，看着很稳，实际是灾难：
                // Connection Request 的事件码正好是 0x04，于是手机来连的第一个包被当成指示字节吃掉，
                // 后面的地址首字节被读成事件码、第二个字节被读成长度，从此整条事件流错位。
                // 表现就是——手机寻呼得到（系统侧报 Connection Accept Timeout），车里却一条
                // 「手机来连」都没有，因为那个包永远卡在 carry 里等一个永远不会到来的长度。
                val code = carry[offset].toInt() and 0xFF
                val length = carry[offset + 1].toInt() and 0xFF
                val end = offset + 2 + length
                if (carry.size < end) break
                val event = Hci.Event(code, carry.copyOfRange(offset + 2, end))
                offset = end
                // 调试期全量打印，但跳过 0x13（完成包数）——传输大流量时它一秒几十条，会把有用的事件淹掉。
                // 0x13（完成包数）平时太吵，但它是「控制器到底有没有把 ACL 发出去」的唯一凭据，
                // 排查数据发不出去时先看它。只放前若干条。
                if (code == 0x13 && aclCompletions < ACL_TRACE) {
                    aclCompletions++
                    log("事件 0x13（完成包）：${Hci.hex(event.params.copyOf(minOf(length, 24)))}")
                }
                if (code != 0x13 && (eventsSeen < EVENT_LOG_LIMIT || code in INTERESTING_EVENTS)) {
                    log("事件 0x${Integer.toHexString(code)}（$length 字节）：${Hci.hex(event.params.copyOf(minOf(length, 24)))}")
                    eventsSeen++
                }
                try {
                    listener.onEvent(event)
                } catch (e: RuntimeException) {
                    log("处理事件 ${event.code} 抛异常：${e.javaClass.simpleName}")
                }
            }
            carry = if (offset >= carry.size) ByteArray(0) else carry.copyOfRange(offset, carry.size)
            if (carry.size > MAX_CARRY_BYTES) {
                log("事件流里 ${carry.size} 字节切不出完整包，丢掉重置：${Hci.hex(carry.copyOf(16))}…")
                carry = ByteArray(0)
            }
        }
    }

    private var aclCompletions = 0
    private var aclWrites = 0
    private var aclReads = 0

    private fun readAcl() {
        val buffer = ByteArray(ACL_BUFFER_BYTES)
        var failures = 0
        while (running) {
            val beganAt = System.nanoTime()
            val read = try {
                connection.bulkTransfer(dongle.aclIn, buffer, buffer.size, READ_TIMEOUT_MS)
            } catch (e: RuntimeException) {
                -1
            }
            if (!running) return
            if (read <= 0) {
                if (outputWaitedEnough(beganAt)) {
                    // 同上：没建链的时候 ACL 端点本来就一直是空的。
                    failures = 0
                } else {
                    failures++
                    if (failures >= failureLimit && running) {
                        stop("ACL 端点连续读失败（连接断了或供电不足）")
                    }
                }
                continue
            }
            failures = 0
            // 一次 bulkTransfer 常常带回好几个 ACL 包（手机查 SDP 那阵子尤其密）。以前只取第一个，
            // 后面的连同下一包的句柄一起丢掉，L2CAP 那边就永远等不到补发的那半截。
            var offset = 0
            while (offset + 4 <= read) {
                // 同样是裸包：句柄（12 位）+ 标志（4 位）+ 长度，前面没有 0x02 指示字节。
                // 用「首字节是不是 0x02」猜指示字节是错的：低字节为 0x02 的句柄会把整包读歪。
                val base = offset
                if (base + 4 > read) break
                val flags = Hci.u16(buffer, base)
                val handle = flags and 0x0FFF
                val boundary = (flags ushr 12) and 0x3
                val length = Hci.u16(buffer, base + 2)
                if (length < 0 || base + 4 + length > read) {
                    log("ACL 包长度不对：声明 $length，实到 ${read - base - 4}")
                    break
                }
                val payload = buffer.copyOfRange(base + 4, base + 4 + length)
                offset = base + 4 + length
                if (aclReads < ACL_TRACE) {
                    log("ACL 读 #${aclReads}：句柄 $handle pb=$boundary ${payload.size} 字节 ${Hci.hex(payload.copyOf(minOf(payload.size, 48)))}")
                    aclReads++
                }
                try {
                    listener.onAcl(handle, boundary, payload)
                } catch (e: RuntimeException) {
                    log("处理 ACL 抛异常：${e.javaClass.simpleName}")
                }
            }
        }
    }

    /**
     * 这次 `bulkTransfer` 返回 -1 是不是「等满了超时」。
     *
     * 是：端点这会儿本来就没数据（没手机连、没有命令回执），属于正常空转，不该当掉线。
     * 否：几毫秒就返回失败，说明端点真的出问题了。
     */
    private fun outputWaitedEnough(beganAt: Long): Boolean =
        (System.nanoTime() - beganAt) / 1_000_000 >= READ_TIMEOUT_MS / 2

    private fun stop(reason: String) {
        if (closed) return
        this.reason = reason
        close()
        listener.onTransportClosed(reason)
    }

    /** 关传输层：停线程、放开接口、关连接。可重复调用。 */
    fun close() {
        if (closed) return
        closed = true
        running = false
        val current = Thread.currentThread()
        eventThread?.let { if (it !== current) it.join(JOIN_MS) }
        aclThread?.let { if (it !== current) it.join(JOIN_MS) }
        try {
            connection.releaseInterface(dongle.usbInterface)
        } catch (e: RuntimeException) {
            log("releaseInterface 失败：${e.javaClass.simpleName}")
        }
        try {
            connection.close()
        } catch (e: RuntimeException) {
        }
    }

    private fun daemon(name: String, body: () -> Unit): Thread {
        val thread = Thread(body, name)
        thread.isDaemon = true
        thread.start()
        return thread
    }

    companion object {
        private const val TAG = "OpenHC-UsbBt"

        /** bmRequestType：class、out、device。HCI 命令一律走这条。 */
        private const val REQUEST_TYPE_CLASS_OUT = 0x20

        /** bRequest：0 = 发 HCI 命令。 */
        private const val REQUEST_HCI_COMMAND = 0x00

        private const val TIMEOUT_MS = 1000
        private const val READ_TIMEOUT_MS = 500
        private const val JOIN_MS = 1200L
        private const val EVENT_BUFFER_BYTES = 512

        /** 前多少个 ACL 包记详细日志（排查"发出去没人回"这类问题用）。 */
        private const val ACL_TRACE = 200

        /** 调试期事件日志上限；超过之后只保留 [INTERESTING_EVENTS] 里的关键事件。 */
        private const val EVENT_LOG_LIMIT = 400

        /** 配对链路的关键事件：建链请求/完成/断开、鉴权、加密、IO 能力、链路密钥、SSP 结束。 */
        private val INTERESTING_EVENTS = setOf(
            0x03, 0x04, 0x05, 0x06, 0x08,
            0x17, 0x18, 0x2D, 0x2E, 0x2F, 0x30, 0x32, 0x3D,
        )
        private const val ACL_BUFFER_BYTES = 4096

        /** 攒着切不出完整包的上限；HCI 事件本身不会超过 260 字节，攒到这么多只能是错位。 */
        private const val MAX_CARRY_BYTES = 1024
    }
}
