package io.github.gcbond.openhc.relay

import io.github.gcbond.openhc.core.hisight.HiSightInput
import java.io.DataInputStream
import java.io.OutputStream
import java.net.Socket

/**
 * 车机瘦客户端：连中转手机的 [RelayServer]，收视频/音频帧、回传输入。
 *
 * 跑在独立守护线程；[sendInput] 可在主线程调用，内部对 out 串行化。
 */
class RelayClient(
    private val host: String,
    private val port: Int,
    private val onVideo: (ByteArray, Long) -> Unit,
    private val onAudioConfig: (route: Int, codec: Int, sampleRate: Int, channels: Int, bits: Int) -> Unit,
    private val onAudio: (route: Int, bytes: ByteArray, tsUs: Long) -> Unit,
    /** 中转端发来的控制指令（[RelayProtocol.CMD_REMOTE_STOP] / [RelayProtocol.CMD_REMOTE_HOME]）。 */
    private val onRemoteControl: (cmd: Int) -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    @Volatile private var socket: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var running = false
    private var writer: Thread? = null
    private val outQueue = java.util.concurrent.LinkedBlockingQueue<Pair<Int, ByteArray>>(256)

    fun start() {
        if (running) return
        running = true
        Thread({ runLoop() }, "RelayClient-read").apply { isDaemon = true }.start()
        Thread({ audioLoop() }, "RelayClient-audio").apply { isDaemon = true }.start()
        writer = Thread({ runWriter() }, "RelayClient-write").apply { isDaemon = true }
        writer?.start()
    }

    /** 音频通道（port+1）：只收音频，和视频分开，避免被大视频帧顶住导致一卡一卡。 */
    private fun audioLoop() {
        while (running) {
            try {
                val s = Socket(host, port + 1)
                val input = DataInputStream(s.getInputStream().buffered())
                log("已连上中转音频通道 $host:${port + 1}")
                while (running) {
                    val frame = RelayProtocol.readFrame(input) ?: break
                    val p = frame.payload
                    when (frame.type) {
                        RelayProtocol.TYPE_AUDIO_CONFIG -> if (p.size >= RelayProtocol.AUDIO_CONFIG_BYTES) {
                            onAudioConfig(p[0].toInt() and 0xFF, p[1].toInt(), readInt(p, 2), p[6].toInt(), p[7].toInt())
                        }
                        RelayProtocol.TYPE_AUDIO -> if (p.size >= RelayProtocol.AUDIO_HEAD_BYTES) {
                            onAudio(p[0].toInt() and 0xFF, p.copyOfRange(RelayProtocol.AUDIO_HEAD_BYTES, p.size), readLong(p, 1))
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) log("音频通道异常，2 秒后重连：${e.message}")
            }
            if (running) {
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
            }
        }
    }

    /** 写线程：把输入帧真正写到 socket（主线程只入队，避免 NetworkOnMainThreadException）。 */
    private fun runWriter() {
        while (running) {
            val payload = try { outQueue.take() } catch (_: InterruptedException) { break }
            val o = out ?: continue
            try { RelayProtocol.writeFrame(o, payload.first, payload.second) }
            catch (e: Exception) { log("发帧失败：" + e) }
        }
    }

    private fun runLoop() {
        while (running) {
            try {
                val s = Socket(host, port)
                socket = s
                out = s.getOutputStream()
                log("已连上中转手机 $host:$port")
                val input = DataInputStream(s.getInputStream().buffered())
                while (running) {
                    val frame = RelayProtocol.readFrame(input) ?: break
                    val p = frame.payload
                    when (frame.type) {
                        RelayProtocol.TYPE_VIDEO -> if (p.size >= 8) onVideo(p.copyOfRange(8, p.size), readLong(p, 0))
                        RelayProtocol.TYPE_CTRL -> p.firstOrNull()?.let { onRemoteControl(it.toInt() and 0xFF) }
                        RelayProtocol.TYPE_AUDIO_CONFIG -> if (p.size >= RelayProtocol.AUDIO_CONFIG_BYTES) {
                            onAudioConfig(p[0].toInt() and 0xFF, p[1].toInt(), readInt(p, 2), p[6].toInt(), p[7].toInt())
                        }
                        RelayProtocol.TYPE_AUDIO -> if (p.size >= RelayProtocol.AUDIO_HEAD_BYTES) {
                            onAudio(p[0].toInt() and 0xFF, p.copyOfRange(RelayProtocol.AUDIO_HEAD_BYTES, p.size), readLong(p, 1))
                        }
                    }
                }
            } catch (e: Exception) {
                if (running) log("中转连接异常，2 秒后重连：${e.message}")
            } finally {
                out = null
                try { socket?.close() } catch (_: Exception) {}
                socket = null
            }
            if (running) {
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
            }
        }
        log("中转客户端已停止")
    }

    fun sendInput(input: HiSightInput) {
        if (out == null) {
            log("发输入但中转连接不在")
            return
        }
        val payload = RelayProtocol.encodeInput(input) // 纯计算，主线程可做
        if (!outQueue.offer(RelayProtocol.TYPE_INPUT to payload)) log("输入队列满，丢弃一帧输入")
    }

    /** 发一条控制指令给中转端（如远程停止）。主线程只入队，由写线程发送。 */
    fun sendControl(cmd: Int) {
        if (out == null) return
        if (!outQueue.offer(RelayProtocol.TYPE_CTRL to byteArrayOf(cmd.toByte()))) log("控制队列满")
    }

    /** 先给中转端发「远程停止」再关闭（真正断掉中转端的 HiCar 连接）。 */
    fun stopRemoteAndClose() {
        Thread({
            val o = out
            if (o != null) {
                try {
                    RelayProtocol.writeFrame(o, RelayProtocol.TYPE_CTRL, byteArrayOf(RelayProtocol.CTRL_STOP.toByte()))
                } catch (_: Exception) {
                }
                try { Thread.sleep(80) } catch (_: InterruptedException) {}
            }
            close()
        }, "RelayStopRemote").apply { isDaemon = true }.start()
    }

    fun close() {
        running = false
        out = null
        try { writer?.interrupt() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    private fun readLong(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
        return v
    }
    private fun readInt(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
}