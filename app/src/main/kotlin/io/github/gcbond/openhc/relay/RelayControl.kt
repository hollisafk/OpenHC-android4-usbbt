package io.github.gcbond.openhc.relay

import java.io.DataInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket

/** 中转端当前无线状态（供接收端首页镜像显示）。title/detail/notice 是中转端连接页当前显示的文字，接收端原样镜像。 */
class ControlState(
    val phaseOrdinal: Int,
    val qr: String?,
    val homeSeq: Int = 0,
    val title: String? = null,
    val detail: String? = null,
    val notice: String? = null,
)

/**
 * 「点了车机图标、接收端要回桌面」的通知序号：中转端每次触发 +1，接收端每秒轮询到序号变化就回桌面。
 * 用序号而不是一次性 TCP 帧，避免连接关闭/丢帧时接收端卡在最后一帧。
 */
object RelayHomeSignal {
    @Volatile private var seq = 0
    fun bump() { synchronized(this) { seq++ } }
    fun current(): Int = seq
}

object RelayControlConst {
    const val PORT = 39102
    const val CMD_STATUS = 2
    const val CMD_START = 3
    const val CMD_QUICK = 4
    /** 接收端从桌面回来：让中转端重启一次连接（手机暂停投屏后只能靠重新连接恢复画面）。 */
    const val CMD_RESTART = 5
    const val TYPE_REPLY = 0x21
}

/**
 * 中转端控制服务（端口 39102）：接收端首页连进来，查询/驱动中转端的无线连接，并把二维码回传给它。
 * onCommand 返回给接收端的状态；START/QUICK/STOP 由中转端执行。
 */
class RelayControlServer(
    private val onCommand: (Int) -> ControlState?,
    private val log: (String) -> Unit = {},
) {
    @Volatile private var running = false
    private var server: ServerSocket? = null

    fun start() {
        if (running) return
        running = true
        Thread({ loop() }, "RelayCtrl-${RelayControlConst.PORT}").apply { isDaemon = true }.start()
    }

    private fun loop() {
        try {
            val ss = ServerSocket(RelayControlConst.PORT)
            server = ss
            log("中转控制服务已监听 ${RelayControlConst.PORT}")
            while (running) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                Thread({ handle(s) }, "RelayCtrl-conn").apply { isDaemon = true }.start()
            }
        } catch (e: Exception) {
            if (running) log("控制服务异常：${e.message}")
        }
    }

    private fun handle(socket: Socket) {
        try {
            val input = DataInputStream(socket.getInputStream().buffered())
            val out = socket.getOutputStream()
            while (running) {
                val frame = RelayProtocol.readFrame(input) ?: break
                if (frame.type == RelayProtocol.TYPE_CTRL) {
                    val cmd = frame.payload.firstOrNull()?.toInt()?.and(0xFF) ?: continue
                    val st = try { onCommand(cmd) } catch (e: Exception) { log("执行控制失败：${e.message}"); null }
                    if (st != null) writeReply(out, st)
                }
            }
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        server = null
    }

    companion object {
        fun writeReply(out: OutputStream, st: ControlState) {
            val strings = arrayOf(st.qr, st.title, st.detail, st.notice)
            val bytes = strings.map { it?.toByteArray(Charsets.UTF_8) ?: ByteArray(0) }
            var size = 1 + 4
            for (b in bytes) size += 4 + b.size
            val p = ByteArray(size)
            var o = 0
            p[o++] = st.phaseOrdinal.toByte()
            o = putInt(p, o, st.homeSeq)
            for (b in bytes) {
                o = putInt(p, o, b.size)
                System.arraycopy(b, 0, p, o, b.size)
                o += b.size
            }
            RelayProtocol.writeFrame(out, RelayControlConst.TYPE_REPLY, p)
        }

        private fun putInt(p: ByteArray, o: Int, v: Int): Int {
            p[o] = (v ushr 24).toByte(); p[o + 1] = (v ushr 16).toByte()
            p[o + 2] = (v ushr 8).toByte(); p[o + 3] = v.toByte()
            return o + 4
        }

        fun parseReply(p: ByteArray): ControlState? {
            if (p.size < 5) return null
            var o = 1
            fun readInt(): Int? {
                if (o + 4 > p.size) return null
                val v = ((p[o].toInt() and 0xFF) shl 24) or ((p[o + 1].toInt() and 0xFF) shl 16) or
                    ((p[o + 2].toInt() and 0xFF) shl 8) or (p[o + 3].toInt() and 0xFF)
                o += 4
                return v
            }
            fun readString(): String? {
                val n = readInt() ?: return null
                if (n < 0 || o + n > p.size) return null
                val s = if (n > 0) String(p, o, n, Charsets.UTF_8) else null
                o += n
                return s
            }
            val homeSeq = readInt() ?: return null
            val qr = readString()
            val title = readString()
            val detail = readString()
            val notice = readString()
            return ControlState(p[0].toInt() and 0xFF, qr, homeSeq, title, detail, notice)
        }
    }
}

/**
 * 接收端首页的控制客户端：连中转端 39102，每秒轮询一次状态/二维码，并把用户点击的
 * START/QUICK/STOP 发过去（实际操作在中转端执行）。
 */
class RelayControlClient(
    private val host: String,
    private val onState: (phaseOrdinal: Int, qr: String?, homeSeq: Int, title: String?, detail: String?, notice: String?) -> Unit,
    /** 与中转端控制长连接是否已建立（连接上就显示「已连接」，断开显示「未连接」）。 */
    private val onConnected: (Boolean) -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    @Volatile private var running = false
    @Volatile private var out: OutputStream? = null
    private var thread: Thread? = null
    private val cmdQueue = java.util.concurrent.LinkedBlockingQueue<Int>(64)

    fun start() {
        if (running || host.isEmpty()) return
        running = true
        thread = Thread({ loop() }, "RelayCtrlClient").apply { isDaemon = true }
        thread?.start()
    }

    private fun loop() {
        while (running) {
            try {
                Socket(host, RelayControlConst.PORT).use { s ->
                    val o = s.getOutputStream()
                    out = o
                    val input = DataInputStream(s.getInputStream().buffered())
                    log("已连上中转控制服务 $host:${RelayControlConst.PORT}")
                    onConnected(true)
                    while (running) {
                        var cmd = cmdQueue.poll()
                        while (cmd != null) {
                            RelayProtocol.writeFrame(o, RelayProtocol.TYPE_CTRL, byteArrayOf(cmd.toByte()))
                            cmd = cmdQueue.poll()
                        }
                        RelayProtocol.writeFrame(o, RelayProtocol.TYPE_CTRL, byteArrayOf(RelayControlConst.CMD_STATUS.toByte()))
                        val frame = RelayProtocol.readFrame(input) ?: break
                        if (frame.type == RelayControlConst.TYPE_REPLY) {
                            RelayControlServer.parseReply(frame.payload)?.let { onState(it.phaseOrdinal, it.qr, it.homeSeq, it.title, it.detail, it.notice) }
                        }
                        Thread.sleep(1000)
                    }
                }
            } catch (e: Exception) {
                if (running) log("控制通道异常，2 秒后重连：${e.message}")
            } finally {
                out = null
                onConnected(false)
            }
            if (running) try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
        }
    }

    fun sendCommand(cmd: Int) { cmdQueue.offer(cmd) }

    fun close() {
        running = false
        out = null
        try { thread?.interrupt() } catch (_: Exception) {}
    }
}