package io.github.gcbond.openhc.relay

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 接收端发现协议（保留现有数据方向：接收端连中转）。
 *
 * 接收端（接收模式）在固定端口 [PORT] 上开一个很小的发现服务：
 * - 收到 [CMD_PING]：回 [CMD_INFO] + 设备信息（名字、宽、高、帧率、清晰度）。
 * - 收到 [CMD_CONNECT]：后跟中转 IPv4 字符串，回调 [onConnect] 让接收端去连中转的 39100/39101。
 *
 * 中转端（中转模式）用 [scan] 扫描同网段各 IP 的 [PORT]，收到 [CMD_INFO] 的才算有效接收设备。
 */
object RelayDiscovery {
    /** 固定发现/识别端口（不常用，避免撞常用服务）。 */
    const val PORT = 39199

    const val CMD_PING = 1
    const val CMD_CONNECT = 2
    const val CMD_INFO = 10
    const val CMD_OK = 11

    /** 接收设备信息：名字 + 显示分辨率 + 帧率 + 清晰度档位。 */
    class ReceiverInfo(
        val ip: String,
        val name: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        val clarity: Int,
        val dpi: Int = 90,
        val density: Double = 1.0,
    )

    fun writeInfo(out: DataOutputStream, ip: String, info: ReceiverInfo) {
        out.writeByte(CMD_INFO)
        out.writeUTF(ip)
        out.writeUTF(info.name)
        out.writeInt(info.width)
        out.writeInt(info.height)
        out.writeInt(info.fps)
        out.writeInt(info.clarity)
        out.writeInt(info.dpi)
        out.writeDouble(info.density)
        out.flush()
    }

    private fun readInfo(input: DataInputStream, ip: String): ReceiverInfo? {
        if (input.readUnsignedByte() != CMD_INFO) return null
        val rIp = input.readUTF()
        val name = input.readUTF()
        val w = input.readInt()
        val h = input.readInt()
        val fps = input.readInt()
        val clarity = input.readInt()
        val dpi = input.readInt()
        val density = input.readDouble()
        return ReceiverInfo(if (rIp.isNotEmpty()) rIp else ip, name, w, h, fps, clarity, dpi, density)
    }

    /** 扫描同网段所有 IP 的 [PORT]，返回有效接收设备列表（阻塞，请放后台线程）。 */
    fun scan(timeoutMs: Int = 250): List<ReceiverInfo> {
        val found = java.util.concurrent.CopyOnWriteArrayList<ReceiverInfo>()
        val subnets = localSubnets()
        if (subnets.isEmpty()) return found
        val pool = Executors.newFixedThreadPool(32)
        try {
            for ((prefix, selfLast) in subnets) {
                for (last in 1..254) {
                    if (last == selfLast) continue
                    val ip = "$prefix.$last"
                    pool.execute {
                        val info = probe(ip, timeoutMs) ?: return@execute
                        found.add(info)
                    }
                }
            }
            pool.shutdown()
            // 254 个 IP、32 线程、每个最多 timeout，最坏约 2 秒；给足上限，避免没扫完就返回空结果（之前按网段数估算太短）。
            pool.awaitTermination(20, TimeUnit.SECONDS)
        } catch (_: Exception) {
        } finally {
            try { pool.shutdownNow() } catch (_: Exception) {}
        }
        return found.toList()
    }

    /** 探测单个 IP 是否为有效接收设备。 */
    fun probe(ip: String, timeoutMs: Int = 250): ReceiverInfo? {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, PORT), timeoutMs)
                s.soTimeout = timeoutMs
                val out = DataOutputStream(s.getOutputStream())
                out.writeByte(CMD_PING)
                out.flush()
                readInfo(DataInputStream(s.getInputStream()), ip)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** 通知指定接收设备连到我（中转）的 IP。 */
    fun requestConnect(receiverIp: String, relayIp: String, timeoutMs: Int = 400): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(receiverIp, PORT), timeoutMs)
                s.soTimeout = timeoutMs
                val out = DataOutputStream(s.getOutputStream())
                out.writeByte(CMD_CONNECT)
                out.writeUTF(relayIp)
                out.flush()
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 本机在局域网里的 IPv4 地址（给接收端回连中转用）。
     * 传 [remoteIp] 时优先选与它同 /24 网段的本地地址——中转端可能同时有 WiFi 热点和有线网卡，
     * 必须把接收端所在网段的那个 IP 告诉它，否则它会去连另一个网段（有线场景表现为「没反应」）。
     */
    fun localIpv4(remoteIp: String? = null): String? {
        val subnets = localSubnets()
        if (remoteIp != null) {
            val prefix = remoteIp.substringBeforeLast('.', "")
            subnets.firstOrNull { it.first == prefix }?.let { return "${it.first}.${it.second}" }
        }
        return subnets.firstOrNull()?.let { (prefix, last) -> "$prefix.$last" }
    }

    /** 本机有线接口（usb0/eth0 等，排除 WiFi/热点/蜂窝）的 IPv4；USB 直连时用于确认/显示网段。 */
    fun localWiredIps(): List<String> {
        val result = ArrayList<String>()
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("p2p") ||
                    name.startsWith("rmnet") || name.startsWith("dummy") || name.startsWith("tun") ||
                    name.startsWith("sit") || name.startsWith("lo")
                ) continue
                for (addr in nif.inetAddresses) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val b = addr.address
                    if (b.size != 4) continue
                    if ((b[0].toInt() and 0xFF) == 169 && (b[1].toInt() and 0xFF) == 254) continue
                    result.add(addr.hostAddress ?: continue)
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    /** 本机 IPv4 网段的 `前缀.last`（仅 /24，够局域网用）。 */
    fun localSubnets(): List<Pair<String, Int>> {
        val result = LinkedHashSet<Pair<String, Int>>()
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val b = addr.address
                    if (b.size != 4) continue
                    // 跳过 APIPA 169.254
                    if ((b[0].toInt() and 0xFF) == 169 && (b[1].toInt() and 0xFF) == 254) continue
                    val prefix = "${b[0].toInt() and 0xFF}.${b[1].toInt() and 0xFF}.${b[2].toInt() and 0xFF}"
                    val last = b[3].toInt() and 0xFF
                    result.add(prefix to last)
                }
            }
        } catch (_: Exception) {
        }
        return result.toList()
    }
}

/**
 * 接收端（接收模式）开的发现服务：响应中转的探测、接收「请连接」指令。
 * 参数 [infoProvider] 每次探测时现取（保证用的是接收端当前分辨率/帧率/清晰度）。
 */
class RelayDiscoveryServer(
    private val infoProvider: () -> RelayDiscovery.ReceiverInfo,
    private val onConnect: (relayIp: String) -> Unit,
    private val log: (String) -> Unit = {},
) {
    @Volatile private var running = false
    private var server: ServerSocket? = null

    fun start() {
        if (running) return
        running = true
        Thread({ loop() }, "RelayDiscovery-${RelayDiscovery.PORT}").apply { isDaemon = true }.start()
    }

    private fun loop() {
        try {
            val ss = ServerSocket(RelayDiscovery.PORT)
            server = ss
            log("接收端发现服务已监听 ${RelayDiscovery.PORT}")
            while (running) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                Thread({ handle(s) }, "RelayDiscovery-conn").apply { isDaemon = true }.start()
            }
        } catch (e: Exception) {
            if (running) log("发现服务异常：${e.message}")
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 800
            val input = DataInputStream(socket.getInputStream())
            val out = DataOutputStream(socket.getOutputStream())
            when (input.readUnsignedByte()) {
                RelayDiscovery.CMD_PING -> {
                    val info = infoProvider()
                    val ip = socket.localAddress?.hostAddress ?: ""
                    RelayDiscovery.writeInfo(out, ip, info)
                }
                RelayDiscovery.CMD_CONNECT -> {
                    val relayIp = input.readUTF()
                    out.writeByte(RelayDiscovery.CMD_OK)
                    out.flush()
                    onConnect(relayIp)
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
}