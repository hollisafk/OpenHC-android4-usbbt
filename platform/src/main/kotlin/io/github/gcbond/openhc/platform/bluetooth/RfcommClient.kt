package io.github.gcbond.openhc.platform.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue

/**
 * 经典蓝牙 RFCOMM 客户端：主动连手机的 RFCOMM 服务（不加密、不要求认证），用于车机主动回连，和 [RfcommServer] 相对。
 *
 * 怎么连：[channel] 为 null 时按 [uuid] 查手机的 SDP 记录再连（例如手机的蓝牙控制服务 FE35）。
 * 不为 null 时先按这个通道号直连（手机在应答里给的认证子通道；原厂也这么连，用的是系统的隐藏接口），
 * 拿不到这个接口时退回按 [uuid] 查 SDP（手机给这个通道也登记了 SDP 记录）。走的是哪条路经 [Events.onNote] 报出来。
 * 连之前先停掉本机的蓝牙扫描（扫描会拖慢连接）。
 *
 * 线程：[start] 之后一个线程「取设备 → 建 socket → connect → onConnected → 读」；写在另一个线程上排队。回调按
 * `onConnected` → `onData`… → `onClosed` / `onConnectionError` 的顺序发生；连不上是 `onConnectFailed`。
 * 读写循环、排队写、关闭逻辑和 [RfcommServer] 一致。本机关掉之后不再回调。
 *
 * 安卓 12 起连接要「附近的设备」权限（BLUETOOTH_CONNECT），没有时报 onConnectFailed。
 */
class RfcommClient(
    private val adapter: BluetoothAdapter,
    private val remoteAddress: String,
    private val uuid: UUID,
    private val events: Events,
    private val threadName: String = "OpenHC-RfcommClient",
    private val channel: Int? = null,
    /**
     * 要加密链路（链路层加密 + 认证）。默认不加密：安卓 5.1 车机上手机接受的是不加密链路。
     * 安卓 4.4 车机上出现过「连得上、手机一个字节不回」，怀疑手机那边要求加密，这时用 [secure] = true 再试。
     */
    private val secure: Boolean = false,
) : RfcommEndpoint {

    /** 主动连接的事件，在连接线程上按顺序回调，回调里不要阻塞。 */
    interface Events {
        /** 连上了。 */
        fun onConnected()

        /** 没连上（地址不对、对端没在听、没权限、SDP 查不到服务等）。 */
        fun onConnectFailed(message: String)

        /** 收到的数据，新数组，归调用方。 */
        fun onData(data: ByteArray)

        /** 对端关闭了连接。 */
        fun onClosed()

        /** 连接上读写出错（不是本机关的）。 */
        fun onConnectionError(message: String)

        /** 只用于诊断的说明（走的是哪条路之类），可以直接写日志，不含设备地址。 */
        fun onNote(message: String) {}
    }

    private val lock = Any()
    private var started = false
    private var socket: BluetoothSocket? = null
    private var closed = false

    private val writes = LinkedBlockingQueue<Any>()

    @Volatile
    private var lastWriteAt = 0L

    /** 开始：取设备、连接。只能调一次。 */
    override fun start() {
        synchronized(lock) {
            check(!started) { "start 只能调用一次" }
            started = true
        }
        daemon(threadName) { run() }
    }

    /** 把 [bytes] 按顺序写到连接上；已关闭时丢掉，还没连上时排队等连上再写。 */
    override fun write(bytes: ByteArray) {
        if (isClosed()) return
        writes.add(bytes)
    }

    /** 客户端没有监听，什么都不做。 */
    override fun closeListener() = Unit

    /** 关连接：先把排着的写发完（有上限），再关。还没连上时，连上后也直接关掉。 */
    override fun closeConnection() = close()

    fun close() {
        val client = synchronized(lock) {
            if (closed) return
            closed = true
            socket
        } ?: return
        writes.add(CLOSE)
        daemon("$threadName-close") {
            sleepQuietly(FLUSH_LIMIT_MS)
            closeQuietly(client)
        }
    }

    // 权限由调用方在开始前确认；没有时系统抛 SecurityException，按连接失败上报。
    @SuppressLint("MissingPermission")
    private fun run() {
        val device = try {
            adapter.getRemoteDevice(remoteAddress)
        } catch (e: IllegalArgumentException) {
            return failConnect("蓝牙地址不对：${describe(e)}")
        }
        try {
            adapter.cancelDiscovery()
        } catch (e: SecurityException) {
            // 安卓 12 起停扫描要扫描权限；没有就不停，只是连得慢些。
        }
        val dialed = connect(device) ?: return
        val client = dialed.socket
        val keep = synchronized(lock) {
            if (!closed) socket = client
            !closed
        }
        if (!keep) return closeQuietly(client)
        daemon("$threadName-write") { writeLoop(client) }
        if (isClosed()) return closeQuietly(client)
        events.onConnected()
        readLoop(client)
    }

    /**
     * 建 socket 并连上；最终失败在这里上报并返回 null。
     *
     * 给了 [channel] 就只按这个通道号直连（不查 SDP）：有的车机蓝牙栈（实测 Smartisan TNT go，安卓 9 深度定制）
     * 按 SDP 连是坏的——SDP 查询成功、应答里明明带着通道号（抓包可见），但栈拿到通道号之后不发 RFCOMM 建链，
     * 直接失败成 `read failed, socket might closed or timeout, read ret: -1`。等多久都没用。
     * 所以这类车机改由上层按通道号逐个试（连上后握手不成就算这个通道不对，换下一个），
     * 这里只负责「按指定通道连上」这一件事，不做任何试探——试探会把手机的蓝牙状态搅乱。
     *
     * 没给 [channel] 就按 [uuid] 查 SDP 连，这是正常车机的路。
     */
    private fun connect(device: BluetoothDevice): Dialed? {
        if (channel != null) {
            val client = try {
                openByChannel(device)
            } catch (e: IOException) {
                failConnect("建 socket 失败：${describe(e)}")
                return null
            } catch (e: SecurityException) {
                failConnect("没有蓝牙权限：${describe(e)}")
                return null
            }
            if (client == null) {
                failConnect("按通道号 $channel 直连的系统接口用不了")
                return null
            }
            try {
                client.connect()
                return Dialed(client)
            } catch (e: IOException) {
                closeQuietly(client)
                failConnect("按通道号 $channel 连不上手机：${describe(e)}")
                return null
            } catch (e: SecurityException) {
                closeQuietly(client)
                failConnect("没有蓝牙权限：${describe(e)}")
                return null
            }
        }
        val sdpClient = try {
            openBySdp(device)
        } catch (e: IOException) {
            failConnect("建 socket 失败：${describe(e)}")
            return null
        } catch (e: SecurityException) {
            failConnect("没有蓝牙权限（安卓 12 起要「附近的设备」权限）：${describe(e)}")
            return null
        }
        try {
            sdpClient.connect()
            return Dialed(sdpClient)
        } catch (e: IOException) {
            closeQuietly(sdpClient)
            failConnect("连接失败：${describe(e)}")
            return null
        } catch (e: SecurityException) {
            closeQuietly(sdpClient)
            failConnect("没有蓝牙权限：${describe(e)}")
            return null
        }
    }

    /** 连上的 socket。 */
    private class Dialed(val socket: BluetoothSocket)

    /** 按 [channel] 直连用的 socket；没给通道号或拿不到系统接口时返回 null。 */
    private fun openByChannel(device: BluetoothDevice): BluetoothSocket? {
        val ch = channel ?: return null
        return try {
            val method = BluetoothDevice::class.java.getMethod(METHOD_BY_CHANNEL, Int::class.javaPrimitiveType)
            (method.invoke(device, ch) as BluetoothSocket).also { note("按通道号 $ch 直连${linkText()}") }
        } catch (e: Exception) {
            note("按通道号直连的系统接口用不了（${describe(e)}）")
            null
        } catch (e: SecurityException) {
            note("按通道号直连被系统拦了（${describe(e)}）")
            null
        }
    }

    /**
     * 按 [uuid] 查手机的 SDP 记录再连。
     *
     * 加密和不加密是两条不同的路：不加密的 `createInsecureRfcommSocketToServiceRecord` 不会要求链路加密，
     * 手机上如果只接受加密链路，就会出现「连得上但一个字节不回」。
     */
    private fun openBySdp(device: BluetoothDevice): BluetoothSocket =
        if (secure) {
            note("按 SDP 查 $uuid，走加密链路")
            device.createRfcommSocketToServiceRecord(uuid)
        } else {
            device.createInsecureRfcommSocketToServiceRecord(uuid)
        }

    private fun linkText() = if (secure) "（加密链路）" else ""

    private fun readLoop(client: BluetoothSocket) {
        val buffer = ByteArray(READ_BUFFER_BYTES)
        try {
            val input = client.inputStream
            while (true) {
                val n = input.read(buffer)
                if (n < 0) {
                    if (!isClosed()) events.onClosed()
                    return
                }
                if (n > 0 && !isClosed()) events.onData(buffer.copyOf(n))
            }
        } catch (e: IOException) {
            if (isClosed()) return
            if (e.message?.contains(PEER_CLOSED_TEXT) == true) events.onClosed() else events.onConnectionError("读失败：${describe(e)}")
        }
    }

    private fun writeLoop(client: BluetoothSocket) {
        try {
            val output = client.outputStream
            while (true) {
                val item = writes.take()
                if (item === CLOSE) break
                output.write(item as ByteArray)
                output.flush()
                lastWriteAt = SystemClock.elapsedRealtime()
            }
            val sinceWrite = SystemClock.elapsedRealtime() - lastWriteAt
            if (lastWriteAt != 0L && sinceWrite < LINGER_MS) sleepQuietly(LINGER_MS - sinceWrite)
        } catch (e: IOException) {
            if (!isClosed()) events.onConnectionError("写失败：${describe(e)}")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        closeQuietly(client)
    }

    private fun failConnect(message: String) {
        if (!isClosed()) events.onConnectFailed(message)
    }

    private fun note(message: String) {
        if (!isClosed()) events.onNote(message)
    }

    private fun isClosed() = synchronized(lock) { closed }

    private companion object {
        val CLOSE = Any()
        const val FLUSH_LIMIT_MS = 1_500L
        const val LINGER_MS = 200L
        const val READ_BUFFER_BYTES = 4096
        const val PEER_CLOSED_TEXT = "read return: -1"

        /** 按通道号直连的隐藏接口。安卓 4.4 起一直是这个名字；安卓 12 换成 createRfcommSocket(int)。 */
        const val METHOD_BY_CHANNEL = "createInsecureRfcommSocket"

        fun daemon(name: String, body: () -> Unit) {
            val t = Thread(body, name)
            t.isDaemon = true
            t.start()
        }

        fun sleepQuietly(millis: Long) {
            try {
                Thread.sleep(millis)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        fun closeQuietly(closeable: Closeable) {
            try {
                closeable.close()
            } catch (e: IOException) {
                // 关闭时的错误没有意义。
            }
        }

        fun describe(e: Throwable): String = e.javaClass.simpleName + (e.message?.let { "：$it" } ?: "")
    }
}
