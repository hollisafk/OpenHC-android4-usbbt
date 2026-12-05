package io.github.gcbond.openhc.platform.usbbt

/**
 * HCI 协议的最小组件：常量、命令包构造、事件包解析、字节与地址的小工具。
 *
 * 纯 Kotlin，不引用安卓类，`platform/src/test` 里能直接跑单元测试。命令取值按蓝牙核心规范；
 * 初始化序列与 CarUp 4.0 的 usbbt 栈对齐（反编译核对过，见《OpenHC-外置蓝牙移植方案评估》第八节）。
 *
 * 包格式（USB 传输）：命令 `[0x01][opcode 2][plen 1][params]`，事件 `[0x04][code 1][plen 1][params]`，
 * ACL `[0x02][handle+flags 2][dlen 2][data]`。
 */
object Hci {

    /** HCI 四种包的指示字节。 */
    const val PACKET_COMMAND = 0x01
    const val PACKET_ACL = 0x02
    const val PACKET_SCO = 0x03
    const val PACKET_EVENT = 0x04

    private const val OGF_LINK_CONTROL = 0x01
    private const val OGF_LINK_POLICY = 0x02
    private const val OGF_CONTROLLER_BASEBAND = 0x03
    private const val OGF_INFO = 0x04
    private const val OGF_LE = 0x08

    /** 组 opcode：高 6 位 OGF，低 10 位 OCF。 */
    fun opcode(ogf: Int, ocf: Int): Int = (ogf shl 10) or ocf

    // ── 链路控制（OGF 0x01）
    val INQUIRY = opcode(OGF_LINK_CONTROL, 0x01)
    val INQUIRY_CANCEL = opcode(OGF_LINK_CONTROL, 0x02)
    val CREATE_CONNECTION = opcode(OGF_LINK_CONTROL, 0x05)
    val DISCONNECT = opcode(OGF_LINK_CONTROL, 0x06)

    /** 撤掉挂起的建链请求（OGF 0x01 / OCF 0x08，参数是对方地址）。 */
    val CREATE_CONNECTION_CANCEL = opcode(OGF_LINK_CONTROL, 0x08)
    val ACCEPT_CONNECTION_REQUEST = opcode(OGF_LINK_CONTROL, 0x09)
    val REJECT_CONNECTION_REQUEST = opcode(OGF_LINK_CONTROL, 0x0A)
    val LINK_KEY_REQUEST_REPLY = opcode(OGF_LINK_CONTROL, 0x0B)
    val LINK_KEY_REQUEST_NEGATIVE_REPLY = opcode(OGF_LINK_CONTROL, 0x0C)
    val PIN_CODE_REQUEST_REPLY = opcode(OGF_LINK_CONTROL, 0x0D)
    val PIN_CODE_REQUEST_NEGATIVE_REPLY = opcode(OGF_LINK_CONTROL, 0x0E)
    val AUTHENTICATION_REQUESTED = opcode(OGF_LINK_CONTROL, 0x11)
    val SET_CONNECTION_ENCRYPTION = opcode(OGF_LINK_CONTROL, 0x13)
    val REMOTE_NAME_REQUEST = opcode(OGF_LINK_CONTROL, 0x19)
    val READ_REMOTE_SUPPORTED_FEATURES = opcode(OGF_LINK_CONTROL, 0x1B)
    val READ_REMOTE_VERSION = opcode(OGF_LINK_CONTROL, 0x1D)
    val IO_CAPABILITY_REQUEST_REPLY = opcode(OGF_LINK_CONTROL, 0x2B)
    val USER_CONFIRMATION_REQUEST_REPLY = opcode(OGF_LINK_CONTROL, 0x2C)
    val USER_CONFIRMATION_REQUEST_NEGATIVE_REPLY = opcode(OGF_LINK_CONTROL, 0x2D)
    val USER_PASSKEY_REQUEST_REPLY = opcode(OGF_LINK_CONTROL, 0x2E)
    val USER_PASSKEY_REQUEST_NEGATIVE_REPLY = opcode(OGF_LINK_CONTROL, 0x2F)
    val IO_CAPABILITY_REQUEST_NEGATIVE_REPLY = opcode(OGF_LINK_CONTROL, 0x34)

    // ── 链路策略（OGF 0x02）
    val WRITE_DEFAULT_LINK_POLICY_SETTINGS = opcode(OGF_LINK_POLICY, 0x0F)
    val WRITE_LINK_POLICY_SETTINGS = opcode(OGF_LINK_POLICY, 0x0D)

    // ── 控制器与基带（OGF 0x03）
    val SET_EVENT_MASK = opcode(OGF_CONTROLLER_BASEBAND, 0x01)
    val RESET = opcode(OGF_CONTROLLER_BASEBAND, 0x03)
    val WRITE_LOCAL_NAME = opcode(OGF_CONTROLLER_BASEBAND, 0x13)
    val WRITE_SCAN_ENABLE = opcode(OGF_CONTROLLER_BASEBAND, 0x1A)
    val WRITE_CLASS_OF_DEVICE = opcode(OGF_CONTROLLER_BASEBAND, 0x24)
    val WRITE_INQUIRY_SCAN_TYPE = opcode(OGF_CONTROLLER_BASEBAND, 0x43)
    val WRITE_INQUIRY_MODE = opcode(OGF_CONTROLLER_BASEBAND, 0x45)
    val WRITE_PAGE_SCAN_TYPE = opcode(OGF_CONTROLLER_BASEBAND, 0x47)
    val WRITE_EXTENDED_INQUIRY_RESPONSE = opcode(OGF_CONTROLLER_BASEBAND, 0x52)
    val WRITE_SIMPLE_PAIRING_MODE = opcode(OGF_CONTROLLER_BASEBAND, 0x56)
    val READ_INQUIRY_RESPONSE_TX_POWER = opcode(OGF_CONTROLLER_BASEBAND, 0x58)

    /** 写翻页扫描的活动参数（interval / window，单位 0.625ms）。默认窗口只有 11ms，太窄容易漏寻呼。 */
    val WRITE_PAGE_SCAN_ACTIVITY = opcode(OGF_CONTROLLER_BASEBAND, 0x1C)

    /** 把用掉的 ACL 缓冲额度还给控制器。不收这条命令，控制器发几个包就停住。 */
    val HOST_NUMBER_OF_COMPLETED_PACKETS = opcode(OGF_CONTROLLER_BASEBAND, 0x35)

    /** 读回「扫描使能」：确认「可被发现 / 可被连接」真的写进去了。 */
    val READ_SCAN_ENABLE = opcode(OGF_CONTROLLER_BASEBAND, 0x19)

    /** 读回本机名：确认手机列表里看到的是我们写的那个名字。 */
    val READ_LOCAL_NAME = opcode(OGF_CONTROLLER_BASEBAND, 0x14)

    // ── 信息（OGF 0x04）
    val READ_LOCAL_VERSION = opcode(OGF_INFO, 0x01)
    val READ_LOCAL_SUPPORTED_FEATURES = opcode(OGF_INFO, 0x03)
    val READ_BUFFER_SIZE = opcode(OGF_INFO, 0x05)
    val READ_BD_ADDR = opcode(OGF_INFO, 0x09)

    // ── LE 传统广播（外置模式下 dongle 自己发 FDEE 广播；实测 CSR8510 支持）。
    /** LE Set Advertising Parameters：15 字节参数，见 [leAdvertisingParameters]。 */
    val LE_SET_ADVERTISING_PARAMETERS = opcode(OGF_LE, 0x06)
    /** LE Set Advertising Data：1 字节长度 + 最多 31 字节数据，见 [leAdvertisingData]。 */
    val LE_SET_ADVERTISING_DATA = opcode(OGF_LE, 0x08)
    /** LE Set Scan Response Data：我们的广播扫描响应为空，发一条长度 0 的占位。 */
    val LE_SET_SCAN_RESPONSE_DATA = opcode(OGF_LE, 0x09)
    /** LE Set Advertise Enable：1 字节 0/1。 */
    val LE_SET_ADVERTISE_ENABLE = opcode(OGF_LE, 0x0A)

    // ── 事件码
    const val EVT_INQUIRY_COMPLETE = 0x01
    const val EVT_CONNECTION_COMPLETE = 0x03
    const val EVT_CONNECTION_REQUEST = 0x04
    const val EVT_DISCONNECTION_COMPLETE = 0x05
    const val EVT_AUTHENTICATION_COMPLETE = 0x06
    const val EVT_REMOTE_NAME_REQUEST_COMPLETE = 0x07
    const val EVT_ENCRYPTION_CHANGE = 0x08
    const val EVT_COMMAND_COMPLETE = 0x0E
    const val EVT_COMMAND_STATUS = 0x0F
    const val EVT_HARDWARE_ERROR = 0x10
    const val EVT_NUMBER_OF_COMPLETED_PACKETS = 0x13
    const val EVT_PIN_CODE_REQUEST = 0x16
    const val EVT_LINK_KEY_REQUEST = 0x17
    const val EVT_LINK_KEY_NOTIFICATION = 0x18
    const val EVT_IO_CAPABILITY_REQUEST = 0x31
    const val EVT_IO_CAPABILITY_RESPONSE = 0x32
    const val EVT_USER_CONFIRMATION_REQUEST = 0x33
    const val EVT_USER_PASSKEY_REQUEST = 0x34
    const val EVT_SIMPLE_PAIRING_COMPLETE = 0x36
    const val EVT_LE_META = 0x3E

    /**
     * 要打开的事件。按「事件码 - 1」置位，共 8 字节。
     *
     * 经典蓝牙主机该开的那一套。**故意不含 0x3E（LE Meta）**：外置路线只用经典蓝牙，开了只是多一路噪声。
     * 其中 0x0E（Command Complete）、0x0F（Command Status）、0x13（Number Of Completed Packets）必须有，
     * 漏了就会出现「命令发出去永远等不到回执」——初始化直接卡死。
     */
    val EVENT_MASK_CODES = intArrayOf(
        0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C,
        0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18,
        0x19, 0x1A, 0x1B, 0x1C, 0x1D, 0x1F, 0x20, 0x21, 0x22, 0x23,
        0x2C, 0x2D, 0x2E, 0x2F, 0x30, 0x31, 0x32, 0x33, 0x34, 0x35, 0x36,
        0x38, 0x39, 0x3B, 0x3C, 0x3D,
    )

    /** 扫描使能：bit0 可被查询，bit1 可被连接。3 = 既能被发现也能被连。 */
    const val SCAN_ENABLE_BOTH = 3

    /** 扫描使能：只有 page scan（可被连接），不被查询。 */
    const val SCAN_ENABLE_PAGE = 2

    /** 查询模式：2 = 带 RSSI 的扩展查询回应（EIR）。 */
    const val INQUIRY_MODE_RSSI_EIR = 2

    /** EIR 里最多放多少字节的名字。 */
    const val EIR_NAME_MAX_BYTES = 238

    private val EMPTY = ByteArray(0)

    /**
     * 组一个命令包：opcode（小端）+ 参数总长 + 参数，可直接交给 USB 的 controlTransfer。
     *
     * **不带 0x01 包指示字节**。那是 UART（H4）那条传输层的东西；USB 上「是不是命令包」由
     * `bmRequestType = 0x20 / bRequest = 0x00` 这组参数说明，数据里再加一个 0x01 会让控制器
     * 从错误的偏移读 opcode，结果是命令发出去、一条回执都没有（初始化第一步 Reset 就卡死）。
     */
    fun command(opcode: Int, params: ByteArray = EMPTY): ByteArray {
        require(opcode in 0..0xFFFF) { "opcode 越界：$opcode" }
        require(params.size <= 255) { "HCI 命令参数最多 255 字节" }
        val out = ByteArray(3 + params.size)
        out[0] = (opcode and 0xFF).toByte()
        out[1] = ((opcode ushr 8) and 0xFF).toByte()
        out[2] = params.size.toByte()
        params.copyInto(out, 3)
        return out
    }

    /** 命令包（或回执里）的 opcode。命令包本身没有指示字节，所以从 0 开始读。 */
    fun opcodeOf(packet: ByteArray): Int = u16(packet, 0)

    /** SET_EVENT_MASK 的参数：事件码按位展开成 8 字节。 */
    fun eventMask(codes: IntArray = EVENT_MASK_CODES): ByteArray {
        val bits = ByteArray(8)
        for (code in codes) {
            require(code in 1..64) { "事件码越界：$code" }
            val index = (code - 1) / 8
            val bit = (code - 1) % 8
            bits[index] = (bits[index].toInt() or (1 shl bit)).toByte()
        }
        return bits
    }

    /**
     * WRITE_LOCAL_NAME 的参数：248 字节定长。
     *
     * 按**码点**边界截断，不切半个汉字——切坏了车机和手机的蓝牙列表里会出现乱码方块。
     */
    fun localName(name: String): ByteArray {
        val out = ByteArray(248)
        var offset = 0
        var index = 0
        while (index < name.length) {
            val codePoint = name.codePointAt(index)
            val bytes = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
            if (offset + bytes.size > out.size) break
            bytes.copyInto(out, offset)
            offset += bytes.size
            index += Character.charCount(codePoint)
        }
        return out
    }

    /** WRITE_CLASS_OF_DEVICE 的参数：3 字节小端。 */
    fun classOfDevice(cod: Int): ByteArray = byteArrayOf(
        (cod and 0xFF).toByte(),
        ((cod ushr 8) and 0xFF).toByte(),
        ((cod ushr 16) and 0xFF).toByte(),
    )

    /** 16 位小端。 */
    fun le16(value: Int): ByteArray =
        byteArrayOf((value and 0xFF).toByte(), ((value ushr 8) and 0xFF).toByte())

    /**
     * WRITE_EXTENDED_INQUIRY_RESPONSE 的参数：FEC 1 字节 + 240 字节 EIR，不足补 0。
     * 超过 240 字节直接拒绝，避免控制器悄悄截断。
     */
    fun extendedInquiryResponse(eir: ByteArray): ByteArray {
        require(eir.size <= 240) { "EIR 最多 240 字节（收到 ${eir.size}）" }
        val out = ByteArray(241)
        out[0] = 1
        eir.copyInto(out, 1)
        return out
    }

    /**
     * EIR 载荷：设备名 + 16 位服务 UUID 列表（FE35）。
     *
     * AD 结构是「长度字节 + 类型字节 + 数据」，长度字节的值是它后面跟的字节数（不含自己）。
     * 16 位 UUID 在空口上是小端：FE35 → 35 FE。
     */
    fun eirPayload(name: String): ByteArray {
        val nameBytes = name.trim().toByteArray(Charsets.UTF_8)
        val nameLen = minOf(nameBytes.size, EIR_NAME_MAX_BYTES)
        val out = ByteArray(3 + nameLen + 4)
        // 完整设备名
        out[0] = (nameLen + 1).toByte()
        out[1] = 0x09.toByte() // AD type 0x09 = Complete Local Name
        nameBytes.copyInto(out, 2, 0, nameLen)
        // 16 位服务 UUID 列表：0xFE35
        val uuidListAt = 2 + nameLen
        out[uuidListAt] = 3
        out[uuidListAt + 1] = 0x03.toByte() // AD type 0x03 = Complete List of 16-bit Service UUIDs
        out[uuidListAt + 2] = 0x35.toByte() // 0xFE35 小端
        out[uuidListAt + 3] = 0xFE.toByte()
        return out
    }

    /**
     * WRITE_PAGE_SCAN_ACTIVITY 的参数：interval 与 window，单位 0.625ms，window 不得大于 interval。
     *
     * 默认窗口 0x0012（约 11ms）只占 1.28s 的 0.9%，手机寻呼时经常正好错过。车机插着电，
     * 把窗口拉到半个周期，被寻呼到的概率就从「碰运气」变成「几乎必中」。
     */
    fun pageScanActivity(interval: Int, window: Int): ByteArray {
        require(interval in 0x0012..0x1000) { "翻页扫描周期越界：$interval" }
        require(window in 0x0011..interval) { "翻页扫描窗口越界：$window（周期 $interval）" }
        return le16(interval) + le16(window)
    }

    /**
     * LE_SET_ADVERTISING_PARAMETERS 的参数（15 字节）：
     * 最小/最大广播间隔（单位 0.625ms）、广播类型 0x00（ADV_IND，可连接不定向）、
     * 本机地址类型 0x00（公共地址 —— 就是 READ_BD_ADDR 读到的那个，和 FE35 服务同地址）、
     * 定向地址（类型 0 + 6 字节 0，不定向用不到）、通道位图 0x07（37/38/39 全开）、过滤策略 0x00（不过滤）。
     *
     * @param interval 广播间隔，单位 0.625ms；系统蓝牙的「低延迟档」是 160（约 100ms），照它来。
     */
    fun leAdvertisingParameters(interval: Int): ByteArray {
        require(interval in 0x0020..0x4000) { "广播间隔越界：$interval" }
        val out = ByteArray(15)
        le16(interval).copyInto(out, 0)
        le16(interval).copyInto(out, 2)
        out[4] = 0x00 // ADV_IND：可连接、可扫描、不定向（与系统蓝牙 startAdvertising 的低延迟档一致）
        out[5] = 0x00 // 本机地址类型：公共地址
        out[6] = 0x00 // 定向地址类型：公共
        // out[7..12] 定向地址全 0（不定向用不到）
        out[13] = 0x07 // 三个广播通道全开
        out[14] = 0x00 // 不按白名单过滤
        return out
    }

    /**
     * LE_SET_ADVERTISING_DATA / LE_SET_SCAN_RESPONSE_DATA 的参数：1 字节长度 + 数据。
     * 传统广播数据上限 31 字节；[BleAdvertisement.legacyAdvertisingData] 拼出的空口数据正好喂进来。
     */
    fun leAdvertisingData(data: ByteArray): ByteArray {
        require(data.size <= 31) { "广播数据 ${data.size} 字节，超出传统广播的 31 字节" }
        return byteArrayOf(data.size.toByte()) + data
    }

    /**
     * HOST_NUMBER_OF_COMPLETED_PACKETS 的参数：条目数 + 每个链路「句柄(2) + 包数(2)」。
     *
     * 控制器每发完一包就扣一个缓冲额度，扣完就停；主机必须把额度还回去，链路才继续流动。
     */
    fun hostNumberOfCompletedPackets(counts: List<Pair<Int, Int>>): ByteArray {
        val size = counts.size.coerceAtMost(255)
        val out = ByteArray(1 + size * 4)
        out[0] = size.toByte()
        for (i in 0 until size) {
            val handle = counts[i].first and 0x0FFF
            val count = counts[i].second and 0xFFFF
            out[1 + i * 4] = (handle and 0xFF).toByte()
            out[2 + i * 4] = ((handle ushr 8) and 0xFF).toByte()
            out[3 + i * 4] = (count and 0xFF).toByte()
            out[4 + i * 4] = ((count ushr 8) and 0xFF).toByte()
        }
        return out
    }

    /** EIR 里的一段：长度字节（含类型字节）+ 类型 + 内容。 */
    fun eirField(type: Int, value: ByteArray): ByteArray {        require(value.size + 1 <= 255) { "EIR 单段最多 255 字节" }
        val out = ByteArray(2 + value.size)
        out[0] = (value.size + 1).toByte()
        out[1] = type.toByte()
        value.copyInto(out, 2)
        return out
    }

    /**
     * ACL 的 USB 侧整包：0x02 包指示字节 + 句柄（12 位）/PB·BC 标志（4 位）+ 长度（小端）+ 负载。
     *
     * 批量端点上的 ACL 包**要**带 0x02（和命令包相反）：控制器靠它区分 ACL 与 SCO。
     * 少了它控制器会把句柄的前两个字节当成指示字节，整包丢弃。
     */
    fun aclPacket(handle: Int, packetBoundary: Int, payload: ByteArray): ByteArray {
        require(payload.size <= 0xFFFF) { "ACL 负载过长：${payload.size}" }
        val flags = (handle and 0x0FFF) or ((packetBoundary and 0x3) shl 12)
        // 也不带 0x02 指示字节：USB 上 ACL 走的是独立的批量端点，包类型由端点决定。
        // 多一个字节会让控制器把 0x02 和句柄低字节拼成「句柄 0x0002、起始位 0」，整包丢掉——
        // 表现就是「发得出去（bulkTransfer 不报错）、手机一条也收不到」。抓包对照读侧才看得出来：
        // 手机发来的 L2CAP 头是 16 00 01 00…，我们发出去的是 02 80 20 1a 00 16 00 01 00…。
        val out = ByteArray(4 + payload.size)
        out[0] = (flags and 0xFF).toByte()
        out[1] = ((flags ushr 8) and 0xFF).toByte()
        out[2] = (payload.size and 0xFF).toByte()
        out[3] = ((payload.size ushr 8) and 0xFF).toByte()
        payload.copyInto(out, 4)
        return out
    }

    /** 一条事件：事件码 + 参数（不含包类型与长度字节）。 */
    class Event(val code: Int, val params: ByteArray)

    /** 解析一条完整事件包；不像事件包或长度不足时返回 null。 */
    fun parseEvent(packet: ByteArray): Event? {
        if (packet.size < 3) return null
        if ((packet[0].toInt() and 0xFF) != PACKET_EVENT) return null
        val code = packet[1].toInt() and 0xFF
        val length = packet[2].toInt() and 0xFF
        if (packet.size < 3 + length) return null
        return Event(code, packet.copyOfRange(3, 3 + length))
    }

    /** 命令完成的回执：本次带回几条命令、哪个 opcode、状态码、返回参数。 */
    class CommandComplete(
        val numCommandPackets: Int,
        val opcode: Int,
        val status: Int,
        val returns: ByteArray,
    )

    /** 从 Command Complete 事件里取回执；不是该事件或参数不足时返回 null。 */
    fun commandComplete(event: Event): CommandComplete? {
        if (event.code != EVT_COMMAND_COMPLETE) return null
        if (event.params.size < 3) return null
        val num = event.params[0].toInt() and 0xFF
        val opcode = u16(event.params, 1)
        val returns = if (event.params.size > 3) event.params.copyOfRange(3, event.params.size) else EMPTY
        val status = if (returns.isNotEmpty()) returns[0].toInt() and 0xFF else 0xFF
        return CommandComplete(num, opcode, status, returns)
    }

    /** 命令状态事件：控制器先回执「收到了，正在做」，真正的结果在别的事件里。 */
    class CommandStatus(val status: Int, val numCommandPackets: Int, val opcode: Int)

    fun commandStatus(event: Event): CommandStatus? {
        if (event.code != EVT_COMMAND_STATUS) return null
        if (event.params.size < 4) return null
        return CommandStatus(
            status = event.params[0].toInt() and 0xFF,
            numCommandPackets = event.params[1].toInt() and 0xFF,
            opcode = u16(event.params, 2),
        )
    }

    /** 连接完成事件：状态、句柄、对端地址、链路类型。 */
    class ConnectionComplete(
        val status: Int,
        val handle: Int,
        val address: String,
        val linkType: Int,
    )

    fun connectionComplete(event: Event): ConnectionComplete? {
        if (event.code != EVT_CONNECTION_COMPLETE) return null
        if (event.params.size < 11) return null
        return ConnectionComplete(
            status = event.params[0].toInt() and 0xFF,
            handle = u16(event.params, 1) and 0x0FFF,
            address = bdAddress(event.params, 3),
            linkType = event.params[9].toInt() and 0xFF,
        )
    }

    /** 对端请求建链：地址 + 设备类 + 链路类型。 */
    class ConnectionRequest(val address: String, val classOfDevice: Int, val linkType: Int)

    fun connectionRequest(event: Event): ConnectionRequest? {
        if (event.code != EVT_CONNECTION_REQUEST) return null
        if (event.params.size < 10) return null
        return ConnectionRequest(
            address = bdAddress(event.params, 0),
            classOfDevice = u24(event.params, 6),
            linkType = event.params[9].toInt() and 0xFF,
        )
    }

    /** 断开完成：状态、句柄、原因。 */
    class DisconnectionComplete(val status: Int, val handle: Int, val reason: Int)

    fun disconnectionComplete(event: Event): DisconnectionComplete? {
        if (event.code != EVT_DISCONNECTION_COMPLETE) return null
        if (event.params.size < 4) return null
        return DisconnectionComplete(
            status = event.params[0].toInt() and 0xFF,
            handle = u16(event.params, 1) and 0x0FFF,
            reason = event.params[3].toInt() and 0xFF,
        )
    }

    /** LE 元事件（0x3E）里的「连接完成」（子事件 0x01）。 */
    class LeConnectionComplete(val status: Int, val handle: Int, val role: Int, val peerAddress: String)

    /**
     * 解 LE 连接完成：params = 子事件(1) 状态(1) 句柄(2) 角色(1) 对端地址类型(1) 对端地址(6 LE)
     * 间隔(2) 时延(2) 监视超时(2) 主钟精度(1)，至少 19 字节。不是连接完成子事件返回 null。
     */
    fun leMeta(event: Event): LeConnectionComplete? {
        if (event.code != EVT_LE_META) return null
        val p = event.params
        if (p.size < 19 || (p[0].toInt() and 0xFF) != 0x01) return null
        return LeConnectionComplete(
            status = p[1].toInt() and 0xFF,
            handle = u16(p, 2) and 0x0FFF,
            role = p[4].toInt() and 0xFF,
            peerAddress = bdAddress(p, 6),
        )
    }

    // ── 链路控制命令的参数构造

    /** 通用查询 LAP（GIAC 0x9E8B33 的字节序）。 */
    private val GIAC_LAP = byteArrayOf(0x33, 0x8B.toByte(), 0x9E.toByte())

    /**
     * INQUIRY：找手机。
     * [length] 单位 1.28 秒；[maxResponses] 为 0 表示不限制（控制器自己会截）。
     */
    fun inquiry(length: Int = 0x08, maxResponses: Int = 0): ByteArray {
        val out = ByteArray(5)
        GIAC_LAP.copyInto(out, 0)
        out[3] = length.toByte()
        out[4] = maxResponses.toByte()
        return out
    }

    /**
     * CREATE_CONNECTION：主动连对端。
     *
     * [packetType] 默认 0xCC18 = DM1|DH1|DM3|DH3|DM5|DH5，兼容性最好的一档。
     * [allowRoleSwitch] 给 0：我们自己留在主设备位，省得后面被换角色打乱时序。
     */
    fun createConnection(
        address: ByteArray,
        packetType: Int = 0xCC18,
        clockOffset: Int = 0,
        allowRoleSwitch: Int = 0,
    ): ByteArray {
        require(address.size == 6) { "蓝牙地址要 6 字节" }
        val out = ByteArray(13)
        address.copyInto(out, 0)
        out[6] = (packetType and 0xFF).toByte()
        out[7] = ((packetType ushr 8) and 0xFF).toByte()
        out[8] = (clockOffset and 0xFF).toByte()
        out[9] = ((clockOffset ushr 8) and 0xFF).toByte()
        out[10] = allowRoleSwitch.toByte()
        return out
    }

    /** DISCONNECT：断链。原因默认 0x13（对端结束连接）。 */
    fun disconnect(handle: Int, reason: Int = 0x13): ByteArray =
        byteArrayOf((handle and 0xFF).toByte(), ((handle ushr 8) and 0xFF).toByte(), reason.toByte())

    /** ACCEPT_CONNECTION_REQUEST：放行对端的建链请求。[role] 1 = 留在主设备位。 */
    fun acceptConnectionRequest(address: ByteArray, role: Int = 1): ByteArray {
        require(address.size == 6) { "蓝牙地址要 6 字节" }
        val out = ByteArray(7)
        address.copyInto(out, 0)
        out[6] = role.toByte()
        return out
    }

    /** REJECT_CONNECTION_REQUEST：拒绝对端建链（资源不足 0x0D、安全原因 0x0E、不认识的设备 0x0F）。 */
    fun rejectConnectionRequest(address: ByteArray, reason: Int = 0x0F): ByteArray {
        require(address.size == 6) { "蓝牙地址要 6 字节" }
        val out = ByteArray(7)
        address.copyInto(out, 0)
        out[6] = reason.toByte()
        return out
    }

    /** LINK_KEY_REQUEST_REPLY：把之前存下的链路密钥还回去。 */
    fun linkKeyRequestReply(address: ByteArray, key: ByteArray): ByteArray {
        require(address.size == 6) { "蓝牙地址要 6 字节" }
        require(key.size == 16) { "链路密钥 16 字节" }
        val out = ByteArray(22)
        address.copyInto(out, 0)
        key.copyInto(out, 6)
        return out
    }

    fun linkKeyRequestNegativeReply(address: ByteArray): ByteArray {
        require(address.size == 6) { "蓝牙地址要 6 字节" }
        return address.copyOf()
    }

    /** PIN_CODE_REQUEST_REPLY：老配对（无 SSP）时用的 PIN。 */
    fun pinCodeRequestReply(address: ByteArray, pin: String): ByteArray {
        require(address.size == 6) { "蓝牙地址要 6 字节" }
        val bytes = pin.toByteArray(Charsets.US_ASCII)
        require(bytes.size in 1..16) { "PIN 长度 1～16" }
        val out = ByteArray(8 + bytes.size)
        address.copyInto(out, 0)
        out[6] = bytes.size.toByte()
        bytes.copyInto(out, 7)
        return out
    }

    /**
     * IO_CAPABILITY_REQUEST_REPLY。
     * [ioCapability]：0 只看不显示、1 只能显示、2 能显示能点是/否、3 无输入无输出（Just Works）、4 只能输数字。
     * 车机取 3：屏幕上不弹任何东西，手机侧按 Just Works 走完。
     */
    fun ioCapabilityRequestReply(
        address: ByteArray,
        ioCapability: Int = 3,
        oobDataPresent: Int = 0,
        authenticationRequirements: Int = 0x01,
    ): ByteArray {
        require(address.size == 6) { "蓝牙地址要 6 字节" }
        val out = ByteArray(9)
        address.copyInto(out, 0)
        out[6] = ioCapability.toByte()
        out[7] = oobDataPresent.toByte()
        out[8] = authenticationRequirements.toByte()
        return out
    }

    /** USER_CONFIRMATION_REQUEST_REPLY：数字比对的「是」。 */
    fun userConfirmationRequestReply(address: ByteArray): ByteArray {
        require(address.size == 6) { "蓝牙地址要 6 字节" }
        return address.copyOf()
    }

    /** SET_CONNECTION_ENCRYPTION。 */
    fun setConnectionEncryption(handle: Int, enable: Int): ByteArray =
        byteArrayOf((handle and 0xFF).toByte(), ((handle ushr 8) and 0xFF).toByte(), enable.toByte())

    /**
     * AUTHENTICATION_REQUESTED：让控制器用存下的链路密钥去认证这条链路。
     *
     * 主动回连时必做：刚建好的链路是「未认证」的，手机这边的 RFCOMM 服务一般只接受认证过的链路，
     * 不认证就会连得上 ACL、却连不进 L2CAP（对端回 `Connection Refused - Security Block`）。
     */
    fun authenticationRequested(handle: Int): ByteArray =
        byteArrayOf((handle and 0xFF).toByte(), ((handle ushr 8) and 0xFF).toByte())

    /** READ_REMOTE_NAME_REQUEST：只给地址和时钟偏移，时钟偏移猜 0 也能用。 */
    fun remoteNameRequest(address: ByteArray, clockOffset: Int = 0): ByteArray {
        require(address.size == 6) { "蓝牙地址要 6 字节" }
        val out = ByteArray(10)
        address.copyInto(out, 0)
        out[6] = (clockOffset and 0xFF).toByte()
        out[7] = ((clockOffset ushr 8) and 0xFF).toByte()
        return out
    }

    /** 32 位小端。 */
    fun le32(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
    )

    // ── 链路控制事件

    /** 对端要配对：SSP 的能力交换。 */
    fun ioCapabilityRequest(event: Event): String? {
        if (event.code != EVT_IO_CAPABILITY_REQUEST) return null
        if (event.params.size < 6) return null
        return bdAddress(event.params, 0)
    }

    /** 数字比对：手机和车机屏幕上要显示同一个 6 位数。车机没人点，直接回「是」。 */
    class UserConfirmationRequest(val address: String, val numericValue: Long)

    fun userConfirmationRequest(event: Event): UserConfirmationRequest? {
        if (event.code != EVT_USER_CONFIRMATION_REQUEST) return null
        if (event.params.size < 10) return null
        // 地址 6 字节 + 数字 4 字节（小端）
        val value = (params32(event.params, 6))
        return UserConfirmationRequest(bdAddress(event.params, 0), value)
    }

    /** SSP 结束：状态 0 表示成功，[address] 是配上的对端。 */
    class SimplePairingComplete(val status: Int, val address: String)

    fun simplePairingComplete(event: Event): SimplePairingComplete? {
        if (event.code != EVT_SIMPLE_PAIRING_COMPLETE) return null
        if (event.params.size < 7) return null
        return SimplePairingComplete(event.params[0].toInt() and 0xFF, bdAddress(event.params, 1))
    }

    /** 对端要链路密钥（回连时）。 */
    fun linkKeyRequest(event: Event): String? {
        if (event.code != EVT_LINK_KEY_REQUEST) return null
        if (event.params.size < 6) return null
        return bdAddress(event.params, 0)
    }

    /** 新算出的链路密钥，存下来下次回连用。 */
    class LinkKeyNotification(val address: String, val key: ByteArray, val keyType: Int)

    fun linkKeyNotification(event: Event): LinkKeyNotification? {
        if (event.code != EVT_LINK_KEY_NOTIFICATION) return null
        if (event.params.size < 23) return null
        // 参数：BD_ADDR(6) + Link_Key(16) + Key_Type(1)。
        // Key_Type：0x01=Unit Key、0x04=Combination Key(SSP 生成，有 MITM 保护)、
        // 0x05=Unauthenticated Combination Key、0x08=Authenticated Combination Key。
        // 参考 BTstack `btstack_hci.c`：link key 按类型对应不同安全级别，类型不对就别拿来加密。
        return LinkKeyNotification(
            bdAddress(event.params, 0),
            event.params.copyOfRange(6, 22),
            event.params[22].toInt() and 0xFF,
        )
    }

    /** 老配对要 PIN。 */
    fun pinCodeRequest(event: Event): String? {
        if (event.code != EVT_PIN_CODE_REQUEST) return null
        if (event.params.size < 6) return null
        return bdAddress(event.params, 0)
    }

    /** 认证完成。 */
    class AuthenticationComplete(val status: Int, val handle: Int)

    fun authenticationComplete(event: Event): AuthenticationComplete? {
        if (event.code != EVT_AUTHENTICATION_COMPLETE) return null
        if (event.params.size < 3) return null
        return AuthenticationComplete(event.params[0].toInt() and 0xFF, u16(event.params, 1) and 0x0FFF)
    }

    /** 加密状态变化：[enable] 1 表示这条链路已经加密。 */
    class EncryptionChange(val status: Int, val handle: Int, val enable: Int)

    fun encryptionChange(event: Event): EncryptionChange? {
        if (event.code != EVT_ENCRYPTION_CHANGE) return null
        if (event.params.size < 4) return null
        return EncryptionChange(
            status = event.params[0].toInt() and 0xFF,
            handle = u16(event.params, 1) and 0x0FFF,
            enable = event.params[3].toInt() and 0xFF,
        )
    }

    /** 对端名字查回来了。 */
    class RemoteName(val status: Int, val address: String, val name: String)

    fun remoteNameRequestComplete(event: Event): RemoteName? {
        if (event.code != EVT_REMOTE_NAME_REQUEST_COMPLETE) return null
        if (event.params.size < 255) return null
        val name = event.params.copyOfRange(7, 255)
        return RemoteName(
            status = event.params[0].toInt() and 0xFF,
            address = bdAddress(event.params, 1),
            name = String(name, Charsets.UTF_8).trimEnd('\u0000'),
        )
    }

    /** 一条链路用掉了多少个 ACL 包（流控用）。 */
    fun numberOfCompletedPackets(event: Event): List<Pair<Int, Int>> {
        if (event.code != EVT_NUMBER_OF_COMPLETED_PACKETS) return emptyList()
        if (event.params.isEmpty()) return emptyList()
        val count = event.params[0].toInt() and 0xFF
        val out = ArrayList<Pair<Int, Int>>(count)
        var offset = 1
        while (out.size < count && offset + 3 <= event.params.size) {
            out.add((u16(event.params, offset) and 0x0FFF) to (u16(event.params, offset + 2) and 0xFFFF))
            offset += 4
        }
        return out
    }

    private fun params32(bytes: ByteArray, offset: Int): Long {
        if (offset < 0 || offset + 3 >= bytes.size) return -1
        return (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }

    /** 8 位无符号。 */
    fun u8(bytes: ByteArray, offset: Int): Int =
        if (offset in bytes.indices) bytes[offset].toInt() and 0xFF else -1

    /** 16 位小端无符号。 */
    fun u16(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 1 >= bytes.size) return -1
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    /** 24 位小端无符号（设备类用）。 */
    fun u24(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 2 >= bytes.size) return -1
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)
    }

    /** 6 字节小端的蓝牙地址转成 `AA:BB:CC:DD:EE:FF`（大写）。 */
    fun bdAddress(bytes: ByteArray, offset: Int): String {
        if (offset < 0 || offset + 5 >= bytes.size) return "00:00:00:00:00:00"
        val parts = ArrayList<String>(6)
        for (i in 5 downTo 0) {
            parts.add(((bytes[offset + i].toInt() and 0xFF) or 0x100).toString(16).substring(1).uppercase())
        }
        return parts.joinToString(":")
    }

    /** `AA:BB:CC:DD:EE:FF` 转 6 字节小端；格式不对返回 null。 */
    fun parseBdAddress(text: String): ByteArray? {
        val parts = text.trim().split(':')
        if (parts.size != 6) return null
        val out = ByteArray(6)
        for (i in 0..5) {
            val value = parts[5 - i].toIntOrNull(16) ?: return null
            if (value !in 0..0xFF) return null
            out[i] = value.toByte()
        }
        return out
    }

    /** 日志用的十六进制。 */
    fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 3)
        for ((index, byte) in bytes.withIndex()) {
            if (index > 0) sb.append(' ')
            sb.append(((byte.toInt() and 0xFF) or 0x100).toString(16).substring(1))
        }
        return sb.toString()
    }
}
