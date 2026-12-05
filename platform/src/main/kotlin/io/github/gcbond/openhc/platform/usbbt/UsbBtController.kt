package io.github.gcbond.openhc.platform.usbbt

import android.content.Context
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.util.Log
import java.util.ArrayDeque

/**
 * 外置蓝牙控制器：把 dongle 拉起来并按顺序做完 HCI 初始化，之后供上层（L2CAP / SDP / RFCOMM）使用。
 *
 * 初始化序列 16 步与 CarUp 4.0 一致（见《OpenHC-外置蓝牙移植方案评估》第八节）：
 * Reset → 读版本 → 读特性 → **读地址** → **读缓冲** → 事件掩码 → SSP → 查询模式 → 默认链路策略
 * → 设备类 → 本机名 → 查询响应功率 → EIR → 查询扫描类型 → 翻页扫描类型 → **扫描使能**。
 *
 * 只走经典蓝牙（BR/EDR）：不发任何 LE 命令，也不开 LE Meta 事件——HiCar 的扫码路径用不到。
 */
class UsbBtController(
    private val context: Context,
    private val log: (String) -> Unit,
) {

    /** 初始化完读回来的控制器信息。 */
    data class Info(
        val bdAddress: String,
        val hciVersion: Int,
        val hciRevision: Int,
        val lmpVersion: Int,
        val manufacturer: Int,
        val aclMtu: Int,
        val aclMaxPackets: Int,
        val scoMtu: Int,
        val scoMaxPackets: Int,
    )

    /** 启动结果。 */
    sealed class StartResult {
        data class Started(val info: Info, val dongle: String) : StartResult()

        object NoDongle : StartResult()

        object NoUsbHost : StartResult()

        data class NoPermission(val device: String) : StartResult()

        data class ClaimFailed(val reason: String) : StartResult()

        data class InitFailed(val step: String, val status: Int) : StartResult()
    }

    /** 异步事件（连接、断开、配对请求等）往这里抛；在事件线程上回调。 */
    @Volatile
    var onEvent: ((Hci.Event) -> Unit)? = null

    /** ACL 数据往这里抛；在 ACL 线程上回调。 */
    @Volatile
    var onAcl: ((handle: Int, packetBoundary: Int, payload: ByteArray) -> Unit)? = null

    /** LE 链路的 ACL 数据（ATT/GATT 走固定通道 4）；在 ACL 线程上回调。 */
    @Volatile
    var onLeAcl: ((handle: Int, packetBoundary: Int, payload: ByteArray) -> Unit)? = null

    // ── LE 连接登记：广播（ADV_IND 可连接）上手机连进来时，控制器自动建链、自动停广播。

    private val leConnLock = Object()
    private val leHandles = HashSet<Int>()
    private val lePeers = HashMap<Int, String>()

    /** 广播挂起标志：LE 连接断开后要不要把广播再挂回去（beacon 还在等手机时是 true）。 */
    @Volatile
    private var advertisingWanted: Boolean = false

    @Volatile
    private var lastAdvData: ByteArray? = null

    fun isLeHandle(handle: Int): Boolean = synchronized(leConnLock) { handle in leHandles }

    fun registerLeHandle(handle: Int, peerAddress: String) {
        synchronized(leConnLock) {
            leHandles += handle
            lePeers[handle] = peerAddress
        }
    }

    /** 清登记，返回对端地址（不是 LE 链路返回 null）。 */
    fun clearLeHandle(handle: Int): String? = synchronized(leConnLock) {
        if (leHandles.remove(handle)) lePeers.remove(handle) else null
    }

    /** LE 链路断开后，beacon 还挂着的话把广播重新开起来（LE 可连接广播在连接建立时被控制器自动停了）。 */
    fun restartAdvertisingIfWanted() {
        if (!advertisingWanted) return
        val data = lastAdvData ?: return
        Thread({ startLeAdvertising(data) }, "usbbt-adv-restart").start()
    }

    @Volatile
    var info: Info? = null
        private set

    @Volatile
    var isReady: Boolean = false
        private set

    private var connection: UsbDeviceConnection? = null
    private var transport: UsbHciTransport? = null
    private var dongle: UsbBtDongle? = null

    /** 报给手机的设备名，初始化时写进控制器；[rename] 之后立即改。 */
    @Volatile
    var localName: String = DEFAULT_NAME
        private set

    /** 开着时手机能在蓝牙列表里搜到这颗接收器。 */
    private var discoverable: Boolean = true

    private val pendingLock = java.lang.Object()

    /**
     * 在飞命令的等待者：按 opcode 分桶，桶内按**发出顺序**排队。
     *
     * HCI 的回执没有序号，但控制器是按顺序处理命令的 —— 第 N 条命令的回执一定先于第 N+1 条。
     * 所以同 opcode 的多条命令也能按发出顺序对上号。
     *
     * 为什么不能按 opcode 存一个槽位（老做法）：上一条命令超时后**迟到**的回执会被下一条
     * 同 opcode 的命令冒领。实测踩过：CREATE_CONNECTION 等满 2 秒放弃，26 毫秒后它的
     * Command Status 才到，被紧接着发出的第二条 CREATE_CONNECTION 认领 —— 第二条于是以为
     * 「自己的命令被控制器接受了」，其实那条回执是第一条的。
     *
     * 现在超时的那条留在桶里标成**孤儿**：它迟到的回执销掉孤儿自己，不会算到别人头上。
     */
    private class Waiter(val opcode: Int) {
        /** 等回执的线程填这里；[UsbBtController.post] 出去的命令没有线程等，直接标 done。 */
        @Volatile
        var complete: Hci.CommandComplete? = null

        @Volatile
        var status: Int? = null

        @Volatile
        var done = false

        /** 超时了，但回执还在路上（孤儿）。它的回执只能销到自己头上。 */
        @Volatile
        var orphan = false

        /** 变成孤儿的时间；用来判断「回执是不是等得太久，干脆放弃这个孤儿」。 */
        @Volatile
        var orphanAt = 0L
    }

    private val waiters = HashMap<Int, ArrayDeque<Waiter>>()

    /**
     * 广播命令的串行锁：republish 时「停」和「启动」会从两个线程同时进来，而 send 的回执
     * 按 opcode 认领 —— 两条 LE_SET_ADVERTISE_ENABLE 同时在飞，一条会把另一条的回执抢走，
     * 被抢的那条等满超时报「没有回执」，广播状态也就乱了。start/stop 全程串行化。
     */
    private val advertisingLock = java.lang.Object()

    /** 找设备 → 申请权限（由调用方负责，见 [UsbBtPermission]）→ 打开 → claim → 初始化。 */
    fun start(device: UsbBtDongle, localName: String = "", discoverable: Boolean = true): StartResult {
        this.localName = localName.trim().ifEmpty { DEFAULT_NAME }
        this.discoverable = discoverable
        this.dongle = device
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return StartResult.NoUsbHost
        if (!manager.hasPermission(device.device)) {
            return StartResult.NoPermission(device.describe())
        }
        val opened = try {
            manager.openDevice(device.device)
        } catch (e: RuntimeException) {
            log("openDevice 失败：${e.javaClass.simpleName}")
            null
        } ?: return StartResult.ClaimFailed("openDevice 返回 null（权限没生效或被系统拦了）")

        connection = opened
        val link = UsbHciTransport(
            connection = opened,
            dongle = device,
            listener = object : UsbHciTransport.Listener {
                override fun onEvent(event: Hci.Event) = handleEvent(event)
                override fun onAcl(handle: Int, packetBoundary: Int, payload: ByteArray) {
                    if (isLeHandle(handle)) onLeAcl?.invoke(handle, packetBoundary, payload)
                    else onAcl?.invoke(handle, packetBoundary, payload)
                }

                override fun onTransportClosed(reason: String) {
                    log("传输层关闭：$reason")
                    isReady = false
                }
            },
            log = log,
        )
        transport = link
        if (!link.start()) {
            closeQuietly()
            return StartResult.ClaimFailed(link.reason.ifEmpty { "claim 失败" })
        }
        val failure = initialise()
        if (failure != null) {
            closeQuietly()
            return failure
        }
        isReady = true
        return StartResult.Started(checkNotNull(info), device.describe())
    }

    /**
     * 发一条初始化命令；只有 Reset 没回执时再试几次。
     *
     * 刚被上一个进程放开、或系统刚枚举完的接收器，第一次 Reset 常常石沉大海：
     * 上一个进程刚放手时控制器还在收尾（或者它自己有个没撤掉的寻呼在跑），
     * 要到 2～3 秒后才回 Reset 的回执。实测 2026-12-05 13:58：Reset 的回执
     * 在第 2.5 秒和第 5 秒各来一次，而通用命令超时是 2 秒 —— 每次都刚好输在起跑线上，
     * 初始化直接判失败（「初始化卡在『Reset（没有回执）』」）。
     * 隔一分钟再拉一次就正常了（68 毫秒跑完 16 步）。
     *
     * 所以初始化这一步要有耐心：Reset 给 5 秒（它把控制器拉回干净状态，重发没有副作用），
     * 再试 3 次；别的命令 3 秒、只试一次（重发可能改变控制器状态）。
     */
    private fun sendWithResetRetry(step: String, packet: ByteArray): Hci.CommandComplete? {
        val isReset = step == "Reset"
        val timeout = if (isReset) INIT_RESET_TIMEOUT_MS else INIT_COMMAND_TIMEOUT_MS
        var result = send(packet, timeout)
        if (result != null || !isReset) return result
        repeat(RESET_RETRY_TIMES) {
            try {
                Thread.sleep(RESET_RETRY_GAP_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return result
            }
            result = send(packet, timeout)
            if (result != null) return result
        }
        return result
    }

    /**
     * 等控制器 ready：发一条最轻的命令探活，拿到回执就算 ready。
     *
     * 从上一个进程手里接过来的控制器，固件要几秒才恢复响应。等它 ready 再发初始化序列，
     * 每条命令的回执就都是毫秒级 —— 比「每条命令都等满超时再重试」快得多，也准得多。
     *
     * 探活用的是 ReadBdAddr：只读，不改任何控制器状态。
     */
    private fun awaitControllerReady(): Boolean {
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        var attempt = 0
        while (System.currentTimeMillis() < deadline) {
            attempt++
            val began = System.currentTimeMillis()
            val probe = send(Hci.command(Hci.READ_BD_ADDR), READY_PROBE_TIMEOUT_MS)
            val spent = System.currentTimeMillis() - began
            if (probe != null) {
                log("控制器就绪：探活第 $attempt 次就拿到回执（等了 $spent 毫秒）")
                return true
            }
            log("控制器还没就绪：探活第 $attempt 次没有回执（等了 $spent 毫秒），再等等")
        }
        return false
    }

    /** 初始化序列。返回 null 表示成功；否则是失败的那一步。 */
    private fun initialise(): StartResult? {
        // 控制器刚从上一个进程交到我们手里（应用重启、APK 重装、USB 刚被 claim）时，
        // CSR 固件要几秒才恢复响应：这段时间里发出去的命令，回执会迟到 5 秒以上。
        //
        // 2026-12-05 实测（14:11 那次）：Reset 的回执在 5.541 秒后才到，而当时的等待上限是 5 秒 ——
        // 差 541 毫秒，三次重试的回执（5.5s / 5.5s / 5.5s）全被判成「没有回执」，初始化直接失败。
        // 而同一个控制器在**已经 ready** 的时候，16 步初始化只要 68 毫秒。
        //
        // 所以先探一次活：拿到回执说明固件 ready 了，后面的命令就都是毫秒级。
        // 探活用 ReadBdAddr（只读，不改任何状态）。
        if (!awaitControllerReady()) {
            log("等控制器就绪超时了，接着往下试初始化序列")
        }
        // 必需项：失败就整体失败。其余（读版本、查询模式、扫描类型等）有些旧控制器不认，失败只记日志。
        val mustSucceed = setOf(
            "Reset", "ReadBdAddr", "ReadBufferSize", "SetEventMask",
            "WriteSimplePairingMode", "WriteClassOfDevice", "WriteLocalName", "WriteScanEnable",
        )
        val order = listOf(
            "Reset" to Hci.command(Hci.RESET),
            "ReadLocalVersion" to Hci.command(Hci.READ_LOCAL_VERSION),
            "ReadLocalFeatures" to Hci.command(Hci.READ_LOCAL_SUPPORTED_FEATURES),
            "ReadBdAddr" to Hci.command(Hci.READ_BD_ADDR),
            "ReadBufferSize" to Hci.command(Hci.READ_BUFFER_SIZE),
            "SetEventMask" to Hci.command(Hci.SET_EVENT_MASK, Hci.eventMask()),
            "WriteSimplePairingMode" to Hci.command(Hci.WRITE_SIMPLE_PAIRING_MODE, byteArrayOf(1)),
            "WriteInquiryMode" to Hci.command(Hci.WRITE_INQUIRY_MODE, byteArrayOf(Hci.INQUIRY_MODE_RSSI_EIR.toByte())),
            "WriteDefaultLinkPolicy" to Hci.command(Hci.WRITE_DEFAULT_LINK_POLICY_SETTINGS, Hci.le16(0x0005)),
            "WriteClassOfDevice" to Hci.command(Hci.WRITE_CLASS_OF_DEVICE, Hci.classOfDevice(DEFAULT_CLASS_OF_DEVICE)),
            "WriteLocalName" to Hci.command(Hci.WRITE_LOCAL_NAME, Hci.localName(localName)),
            // 扩展查询响应（EIR）：设备名 + FE35 服务 UUID。
            // 手机 HiCar 在经典蓝牙发现阶段按 FE35 过滤设备，EIR 里没有这个 UUID 就找不到车机。
            "WriteExtendedInquiryResponse" to Hci.command(Hci.WRITE_EXTENDED_INQUIRY_RESPONSE, Hci.extendedInquiryResponse(Hci.eirPayload(localName))),
            "ReadInquiryResponseTxPower" to Hci.command(Hci.READ_INQUIRY_RESPONSE_TX_POWER),
            "WriteInquiryScanType" to Hci.command(Hci.WRITE_INQUIRY_SCAN_TYPE, byteArrayOf(1)),
            "WritePageScanType" to Hci.command(Hci.WRITE_PAGE_SCAN_TYPE, byteArrayOf(0)),
            // 默认窗口只有 11ms/1.28s，手机寻呼大概率撞不上；拉到半周期，配对才稳。
            "WritePageScanActivity" to Hci.command(Hci.WRITE_PAGE_SCAN_ACTIVITY, Hci.pageScanActivity(PAGE_SCAN_INTERVAL, PAGE_SCAN_WINDOW)),
            // 「可被发现」关掉时也留 page scan（0x2）：已配对的手机要能连进来。
            "WriteScanEnable" to Hci.command(Hci.WRITE_SCAN_ENABLE, byteArrayOf((if (discoverable) Hci.SCAN_ENABLE_BOTH else Hci.SCAN_ENABLE_PAGE).toByte())),
        )
        var bdAddress: String? = null
        var version = 0
        var revision = 0
        var lmpVersion = 0
        var manufacturer = 0
        var aclMtu = 0
        var aclMax = 0
        var scoMtu = 0
        var scoMax = 0

        for ((step, packet) in order) {
            val opcode = Hci.opcodeOf(packet)
            val result = sendWithResetRetry(step, packet)
            if (result == null) {
                if (step in mustSucceed) return StartResult.InitFailed("$step（没有回执）", -1)
                log("初始化 $step：没有回执，跳过（非必需）")
                continue
            }
            if (result.status != 0) {
                if (step in mustSucceed) return StartResult.InitFailed(step, result.status)
                log("初始化 $step：状态 0x${result.status.toString(16)}，跳过（非必需）")
                continue
            }
            when (opcode) {
                Hci.READ_BD_ADDR -> bdAddress = Hci.bdAddress(result.returns, 1)
                Hci.READ_LOCAL_VERSION -> {
                    version = Hci.u8(result.returns, 1)
                    revision = Hci.u16(result.returns, 2)
                    lmpVersion = Hci.u8(result.returns, 4)
                    manufacturer = Hci.u16(result.returns, 5)
                }

                Hci.READ_BUFFER_SIZE -> {
                    aclMtu = Hci.u16(result.returns, 1)
                    scoMtu = Hci.u8(result.returns, 3)
                    aclMax = Hci.u16(result.returns, 4)
                    scoMax = Hci.u16(result.returns, 6)
                }
            }
        }

        if (bdAddress == null) return StartResult.InitFailed("ReadBdAddr（读不到地址）", -1)

        // 读回两个状态：手机搜不到 / 配对不上时，先看这里到底是不是「可被发现」。
        // 写命令回 0 只代表控制器收下了，不代表它真开了扫描。
        val scan = send(Hci.command(Hci.READ_SCAN_ENABLE), COMMAND_TIMEOUT_MS)
        if (scan == null) {
            log("读回扫描使能：没有回执")
        } else if (scan.status != 0) {
            log("读回扫描使能：状态 0x${scan.status.toString(16)}")
        } else {
            val mode = scan.returns.getOrNull(1)?.toInt()?.and(0xFF)
            log("读回扫描使能：0x${mode?.toString(16) ?: "?"}（0=不可见 1=可被查询 2=可被连接 3=两者都开）")
        }
        val readName = send(Hci.command(Hci.READ_LOCAL_NAME), COMMAND_TIMEOUT_MS)
        if (readName != null && readName.status == 0 && readName.returns.size > 2) {
            val text = readName.returns.copyOfRange(1, readName.returns.size)
                .takeWhile { it.toInt() != 0 }
                .toByteArray()
                .toString(Charsets.UTF_8)
            log("读回本机名：「$text」")
        }

        info = Info(
            bdAddress = bdAddress,
            hciVersion = version,
            hciRevision = revision,
            lmpVersion = lmpVersion,
            manufacturer = manufacturer,
            aclMtu = if (aclMtu > 0) aclMtu else 1021,
            aclMaxPackets = if (aclMax > 0) aclMax else 10,
            scoMtu = scoMtu,
            scoMaxPackets = scoMax,
        )
        return null
    }

    /** 改本机名（HiCar 里会显示成车机名）。返回 HCI 状态码，0 表示成功。 */
    fun rename(name: String): Int {
        val status = sendStatus(Hci.command(Hci.WRITE_LOCAL_NAME, Hci.localName(name)))
        if (status == 0) localName = name.trim().ifEmpty { DEFAULT_NAME }
        return status
    }

    /** 写扩展查询响应（EIR）：HiCar 的服务 UUID 放这里。不写就只保留名字。 */
    fun writeExtendedInquiryResponse(eir: ByteArray): Int =
        sendStatus(Hci.command(Hci.WRITE_EXTENDED_INQUIRY_RESPONSE, Hci.extendedInquiryResponse(eir)))

    /**
     * 在 dongle 上启动传统 BLE 广播（外置模式：广播地址 = dongle 公共地址 = FE35 服务地址）。
     *
     * 参数与系统蓝牙 `startAdvertising` 低延迟档一致：ADV_IND 可连接不定向、公共地址、
     * 间隔 160×0.625ms（约 100ms）、三个通道全开。[advData] 用 `BleAdvertisement.legacyAdvertisingData`
     * 拼出的空口数据（Flags + Service Data），系统蓝牙栈平时自己加的 Flags 这里由调用方拼进去。
     *
     * 先停再设再开：广播开着时控制器多半拒绝改参数，而 [stopLeAdvertising] 与这里的重复停是幂等的。
     * 全部命令状态 0 才算成功。
     */
    fun startLeAdvertising(advData: ByteArray): Boolean {
        val steps = listOf(
            "LE 广播参数" to Hci.command(Hci.LE_SET_ADVERTISING_PARAMETERS, Hci.leAdvertisingParameters(160)),
            "LE 扫描响应" to Hci.command(Hci.LE_SET_SCAN_RESPONSE_DATA, Hci.leAdvertisingData(ByteArray(0))),
            "LE 广播数据" to Hci.command(Hci.LE_SET_ADVERTISING_DATA, Hci.leAdvertisingData(advData)),
            "LE 开广播" to Hci.command(Hci.LE_SET_ADVERTISE_ENABLE, byteArrayOf(1)),
        )
        synchronized(advertisingLock) {
            // CSR8510 不能同时做经典扫描和 LE 广播（scan_enable=0x3 时广播发不出去）。
            // 但**只关 inquiry（可被查询），page scan（可被连接）必须留着**：
            //
            // 手机的经典连接请求要车机在 page scan 状态里才会被应答。2026-12-05 实测踩过：
            // 广播期间把 scan_enable 写成 0x0，手机扫码后按二维码里的地址发连接请求，
            // 手机侧 bt_btm 报 `status:Page Timeout`（7 秒后 HiCar 报「QR code connect fail」），
            // 车机这边一个 HCI 事件都没收到 —— 因为控制器压根不在 page scan 状态里，应答不了。
            //
            // 扫码流程里手机是从二维码拿到地址直接 page 的（hicar://car/connect?...&mac=…），
            // 不需要 inquiry 来「搜到」车机，所以关 inquiry 不影响。
            writeScanEnable(Hci.SCAN_ENABLE_PAGE)
            log("LE 广播：经典扫描改成 0x${Hci.SCAN_ENABLE_PAGE}（只关可被查询，保留可被连接），再开 LE 广播")
            log("LE 广播：读回扫描使能 0x${readScanEnableMode()?.toString(16) ?: "?"}")
            // 先停（重复停返回「已在停」也算过）：保证参数能在干净状态下设置。
            val stop = send(Hci.command(Hci.LE_SET_ADVERTISE_ENABLE, byteArrayOf(0)), COMMAND_TIMEOUT_MS)
            if (stop != null && stop.status != 0) {
                log("LE 广播：先停旧广播失败，状态 0x${Integer.toHexString(stop.status)}")
            }
            var failed = false
            for ((step, packet) in steps) {
                val result = send(packet, COMMAND_TIMEOUT_MS)
                if (result == null) {
                    log("LE 广播：$step 没有回执")
                    failed = true
                    break
                }
                if (result.status != 0) {
                    log("LE 广播：$step 状态 0x${Integer.toHexString(result.status)}")
                    failed = true
                    break
                }
            }
            if (failed) {
                restoreScanEnable()
                return false
            }
            advertisingWanted = true
            lastAdvData = advData
        }
        return true
    }

    /** 停掉 dongle 的 BLE 广播。重复调用无害。停完按 discoverable 恢复经典扫描。 */
    fun stopLeAdvertising(): Boolean {
        synchronized(advertisingLock) {
            val result = send(Hci.command(Hci.LE_SET_ADVERTISE_ENABLE, byteArrayOf(0)), COMMAND_TIMEOUT_MS)
            if (result == null) {
                log("LE 广播：停广播没有回执")
                return false
            }
            // 0x0C「命令不允许」通常意味着本来就没在广播，不算失败。
            if (result.status != 0 && result.status != 0x0C) {
                log("LE 广播：停广播状态 0x${Integer.toHexString(result.status)}")
                return false
            }
            advertisingWanted = false
            restoreScanEnable()
        }
        return true
    }

    /**
     * 经典扫描恢复到应用自己维护的状态。
     *
     * 「可被发现」（inquiry）开着时是 0x3；关掉时也要留 0x2（只关可被查询、保留可被连接）：
     * 关掉 page scan 之后**已经配对过的手机也连不上** —— 经典连接的建立要车机在 page scan 状态里
     * 才会被应答，手机侧会等到 Page Timeout。
     */
    fun restoreScanEnable() {
        val mode = if (discoverable) Hci.SCAN_ENABLE_BOTH else Hci.SCAN_ENABLE_PAGE
        writeScanEnable(mode)
        log("LE 广播：恢复经典扫描 0x$mode")
    }

    /** 写设备类。 */
    fun writeClassOfDevice(classOfDevice: Int): Int =
        sendStatus(Hci.command(Hci.WRITE_CLASS_OF_DEVICE, Hci.classOfDevice(classOfDevice)))

    /** 扫描使能：0 不可见、1 可被查询、2 可被连接、3 两者。 */
    fun writeScanEnable(mode: Int): Int =
        sendStatus(Hci.command(Hci.WRITE_SCAN_ENABLE, byteArrayOf(mode.toByte())))

    /**
     * 读回当前扫描使能。读不到返回 null。
     *
     * 写命令回 0 只代表控制器收下了，不代表它真按那个值生效了 —— 扫描状态是这台机子上
     * 最容易「写成功但没生效」的地方，出了问题先读回来看一眼。
     */
    fun readScanEnableMode(): Int? {
        val result = send(Hci.command(Hci.READ_SCAN_ENABLE), COMMAND_TIMEOUT_MS)
        if (result == null || result.status != 0) return null
        return result.returns.getOrNull(1)?.toInt()?.and(0xFF)
    }

    /** 发一条命令并等 Command Complete，只回报状态码；超时返回 -1。 */
    fun sendStatus(packet: ByteArray, timeoutMs: Long = COMMAND_TIMEOUT_MS): Int =
        send(packet, timeoutMs)?.status ?: -1

    /**
     * 只把命令写下去，不等回执。
     *
     * 必须用在「事件线程里回事件」的场合（IO 能力、数字比对、归还缓冲额度……）：
     * 事件线程跑去等回执，而回执正是这条线程读出来的，只会自己把自己锁住两秒，
     * 这期间手机那边早就超时了。
     *
     * 写出去的命令照样登记进回执账本（见 [Waiter]）：控制器会回它的回执，
     * 不登记的话这条回执会被后面同 opcode 的命令冒领。
     */
    fun post(packet: ByteArray): Boolean {
        val link = transport ?: return false
        val waiter = Waiter(Hci.opcodeOf(packet))
        synchronized(pendingLock) {
            waiters.getOrPut(waiter.opcode) { ArrayDeque() }.addLast(waiter)
            // 没人等这条回执：直接标成已了结，回执来的时候销掉就行。
            waiter.done = true
        }
        if (!link.writeCommand(packet)) {
            synchronized(pendingLock) { waiters[waiter.opcode]?.remove(waiter) }
            return false
        }
        return true
    }

    /** 发一条命令并等 Command Complete。超时返回 null。 */
    fun send(packet: ByteArray, timeoutMs: Long = COMMAND_TIMEOUT_MS): Hci.CommandComplete? {
        val link = transport ?: return null
        val waiter = Waiter(Hci.opcodeOf(packet))
        synchronized(pendingLock) {
            waiters.getOrPut(waiter.opcode) { ArrayDeque() }.addLast(waiter)
        }
        if (!link.writeCommand(packet)) {
            synchronized(pendingLock) { waiters[waiter.opcode]?.remove(waiter) }
            return null
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(pendingLock) {
            while (!waiter.done) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                try {
                    pendingLock.wait(left)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        if (!waiter.done) {
            // 超时：把自己标成孤儿**留在桶里** ——
            // 它迟到的回执必须销在自己头上，不能算到后面那条同 opcode 的命令头上。
            synchronized(pendingLock) {
                waiter.orphan = true
                waiter.orphanAt = System.currentTimeMillis()
                pendingLock.notifyAll()
            }
            return null
        }
        waiter.complete?.let { return it }
        return waiter.status?.let { Hci.CommandComplete(1, waiter.opcode, it, ByteArray(0)) }
    }

    /**
     * 把一条回执交给该 opcode 桶里**最早**的那条命令。
     *
     * 桶里排头的可能是孤儿（上一条超时的）：它的回执迟到，销掉孤儿自己就完事，
     * 绝不能算给后面那条。孤儿等太久（超过 [ORPHAN_GRACE_MS]）就当它的回执丢了，
     * 放行给后面那条 —— 别让后面那条无限等下去。
     */
    private fun deliver(opcode: Int, fill: (Waiter) -> Unit) {
        synchronized(pendingLock) {
            val bucket = waiters[opcode] ?: return
            while (true) {
                val head = bucket.peekFirst() ?: return
                if (!head.orphan) {
                    bucket.pollFirst()
                    fill(head)
                    head.done = true
                    pendingLock.notifyAll()
                    return
                }
                if (System.currentTimeMillis() - head.orphanAt < ORPHAN_GRACE_MS) {
                    // 这条回执八成是孤儿的：销掉孤儿，别给后面那条。
                    bucket.pollFirst()
                    pendingLock.notifyAll()
                    return
                }
                // 孤儿等太久了，放弃它，让后面那条接这条回执。
                bucket.pollFirst()
            }
        }
    }

    /** 写一包 ACL。 */
    fun writeAcl(handle: Int, packetBoundary: Int, payload: ByteArray): Boolean =
        transport?.writeAcl(handle, packetBoundary, payload) ?: false

    private fun handleEvent(event: Hci.Event) {
        when (event.code) {
            Hci.EVT_COMMAND_COMPLETE -> {
                val complete = Hci.commandComplete(event) ?: return
                deliver(complete.opcode) { it.complete = complete }
            }

            Hci.EVT_COMMAND_STATUS -> {
                val status = Hci.commandStatus(event) ?: return
                // 建链、断链、接受连接这类命令控制器只回 Command Status，真正的结果在别的事件里。
                deliver(status.opcode) { it.status = status.status }
                if (status.status != 0) {
                    log("命令 0x${status.opcode.toString(16)} 被拒：0x${status.status.toString(16)}")
                }
            }
        }
        onEvent?.invoke(event)
    }

    /**
     * 改报给手机的设备名。栈没跑起来时返回 false —— 名字存在设置里，下次启动会写进去。
     *
     * 手机可能已经把旧名字记进配对记录，改名后那边要重新扫一次才认；不影响配对密钥。
     */
    fun renameAndRemember(newName: String): Boolean {
        if (!isReady) return false
        if (rename(newName) != 0) return false
        localName = newName.trim().ifEmpty { DEFAULT_NAME }
        return true
    }

    /**
     * 开 / 关「可被发现」。关掉只是别人搜不到，已经配对过的手机照样能连。
     *
     * 「照样能连」的前提是 page scan 还开着（0x2）：经典连接的建立要车机在 page scan 状态里
     * 才会被应答，写成 0x0 的话连配对过的手机也只会等到 Page Timeout。
     */
    fun setDiscoverable(on: Boolean): Boolean {
        if (!isReady) return false
        val mode = if (on) Hci.SCAN_ENABLE_BOTH else Hci.SCAN_ENABLE_PAGE
        if (writeScanEnable(mode) != 0) return false
        discoverable = on
        return true
    }

    /** 停掉：关传输层、清状态。 */
    fun stop() {        isReady = false
        closeQuietly()
    }

    private fun closeQuietly() {
        try {
            transport?.close()
        } catch (e: RuntimeException) {
            Log.w(TAG, "关闭传输层失败：${e.javaClass.simpleName}")
        }
        transport = null
        connection = null
        synchronized(pendingLock) {
            waiters.clear()
            pendingLock.notifyAll()
        }
    }

    companion object {
        private const val TAG = "OpenHC-UsbBt"

        /** 常见车载音响的设备类：Audio/Video 大类 + Car audio 次类。手机不按它过滤，留着只为显示正常。 */
        const val DEFAULT_CLASS_OF_DEVICE = 0x240404

        /** 默认本机名。真正投屏前会被 HiCar 侧的命名覆盖。 */
        const val DEFAULT_NAME = "OpenHC"

        private const val COMMAND_TIMEOUT_MS = 2000L

        /** 初始化阶段普通命令的等待上限：控制器刚被换手时比平时慢。 */
        private const val INIT_COMMAND_TIMEOUT_MS = 3000L

        /**
         * 初始化阶段 Reset 的等待上限。
         *
         * 上一个进程刚放手时控制器还在收尾，Reset 的回执要好几秒才来
         * （实测 2026-12-05：13:58 那次第 2.5 秒、第 5 秒各来一次；14:11 那次 5.5 秒一次，
         * 比 5 秒的超时上限还多 541 毫秒，三次重试全被判成「没有回执」）。
         *
         * 现在前面有 [awaitControllerReady] 探活挡着，固件 ready 之后 Reset 是毫秒级回执，
         * 这个上限只是兜底。
         */
        private const val INIT_RESET_TIMEOUT_MS = 6000L

        /** Reset 没回执时重试几次（每次都重新发一遍 Reset）。 */
        private const val RESET_RETRY_TIMES = 2

        /**
         * 等控制器 ready 的总时限。
         *
         * 实测固件从接手到恢复响应要 5～6 秒，给 20 秒余量。
         */
        private const val READY_TIMEOUT_MS = 20_000L

        /** 单次探活等回执的上限：固件没 ready 时回执会迟到 5 秒多，所以要比平常宽。 */
        private const val READY_PROBE_TIMEOUT_MS = 8_000L

        /**
         * 孤儿回执的宽限期：命令超时后，它的回执最多再等这么久就该到了。
         *
         * 超过这个时间还没来，就当这条回执丢了，放行给后面同 opcode 的命令 ——
         * 不然后面那条会被一直卡住。
         */
        private const val ORPHAN_GRACE_MS = 2000L

        /** 翻页扫描：周期 1.28s，窗口 0.64s（单位 0.625ms）。 */
        const val PAGE_SCAN_INTERVAL = 0x0800
        const val PAGE_SCAN_WINDOW = 0x0400

        /** 第一次 Reset 没回执时，隔多久再发一次。 */
        private const val RESET_RETRY_GAP_MS = 500L
    }
}
