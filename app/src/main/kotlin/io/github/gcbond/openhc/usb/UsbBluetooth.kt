package io.github.gcbond.openhc.usb

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.gcbond.openhc.platform.usbbt.UsbBtController
import io.github.gcbond.openhc.platform.usbbt.UsbBtDongle
import io.github.gcbond.openhc.platform.usbbt.UsbBtDongles
import io.github.gcbond.openhc.platform.usbbt.UsbBtHost
import io.github.gcbond.openhc.platform.usbbt.UsbBtPermission
import io.github.gcbond.openhc.settings.AppSettings

/**
 * 外置 USB 蓝牙的进程级入口：拉起来之后，无线连接就改走这条自建的协议栈，不再碰系统的蓝牙服务。
 *
 * 为什么要它：这台车机的系统蓝牙是厂商私有的，应用层开不了 RFCOMM 监听（B 层不通）。
 * 插一个 USB 蓝牙 dongle，我们自己当蓝牙主机，服务记录、RFCOMM 通道号全在自己手里。
 *
 * 谁来拉起它：设置页「连接方式 → 使用外置蓝牙」的开关（[enable]），以及 [ExternalBluetoothBootstrap]
 * 在开机 / 插上 dongle 时的自动重连。界面只是调用方——栈起来之后一直活着，关掉设置页也不影响。
 *
 * 线程：[start] 会阻塞（HCI 初始化要逐条等回执），**不要在主线程调用**；[enable] 自己会切线程。
 */
object UsbBluetooth {

    private const val TAG = "OpenHC-UsbBt"

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var controller: UsbBtController? = null

    @Volatile
    private var host: UsbBtHost? = null

    /**
     * 给人看的状态：没起来时说明卡在哪一步。
     * 设置页直接显示这句，所以写的是车主能看懂的话，不是异常类名。
     */
    @Volatile
    var status: String = STATUS_IDLE
        private set

    /** 正在找设备 / 等权限 / 跑初始化。界面据此把按钮置灰、显示「初始化中」。 */
    @Volatile
    var busy: Boolean = false
        private set

    /** 读到的 dongle 地址（二维码里要用的那个）。 */
    @Volatile
    var bdAddress: String? = null
        private set

    /** 正在用的 dongle：`VID:PID 接口#0 端点…`。没起来为 null。 */
    @Volatile
    var dongleText: String? = null
        private set

    /** 初始化完读回来的控制器信息（HCI 版本、厂商、ACL MTU）。 */
    @Volatile
    var info: UsbBtController.Info? = null
        private set

    /** 已就绪的宿主；没起来返回 null。 */
    fun ready(): UsbBtHost? = host

    /**
     * 这台手机是不是已经和 dongle 建好链路（手机主动扫上来的那种）。
     * 用来决定「手机已经连着了就别再拨它」—— 同一条链路上车机再当一次 mux 发起方会和手机撞车。
     */
    fun hasLinkTo(address: String): Boolean = host?.hasLinkTo(address) == true

    /** dongle 就绪时通知一次（主线程）；给无线调度刷新空闲说明用，谁注册谁收。 */
    @Volatile
    var readyListener: (() -> Unit)? = null

    /**
     * 手机连上 / 断开 dongle 的事件出口。
     *
     * 外置模式下系统不会发 `ACTION_ACL_CONNECTED`（手机连的是 dongle，不是车机自带蓝牙），
     * 所以「手机蓝牙连上就自动连接」这条链路靠这里驱动。谁关心谁注册。
     */
    @Volatile
    var linkListener: LinkListener? = null

    /** 手机连上 / 断开 dongle 的事件。 */
    interface LinkListener {
        fun onPhoneConnected(address: String)

        fun onPhoneDisconnected(address: String)
    }

    fun isReady(): Boolean = host != null

    /**
     * 设置页那个开关打开时走这里：找设备 → 要 USB 权限 → 后台跑 HCI 初始化 → 回主线程报结果。
     *
     * 权限对话框需要界面上下文，所以要在主线程调用（[onDone] 也在主线程回调）。
     * 找不到 dongle 时不卡住，直接回 false 并把原因写进 [status]。
     */
    fun enable(context: Context, onDone: (Boolean) -> Unit = {}) {
        if (isReady()) {
            onDone(true)
            return
        }
        if (busy) {
            onDone(false)
            return
        }
        val app = context.applicationContext
        val dongle = UsbBtDongles.find(app)
        if (dongle == null) {
            status = STATUS_NO_DONGLE
            onDone(false)
            return
        }
        // 先置忙再判断权限：已经有权限时回调是同步的，否则界面会闪一下「未启用」。
        busy = true
        status = STATUS_ASKING
        UsbBtPermission.request(context, dongle.device) { granted ->
            if (!granted) {
                busy = false
                status = STATUS_NO_PERMISSION
                onDone(false)
                return@request
            }
            status = STATUS_STARTING
            Thread({
                val ok = start(app, dongle)
                main.post {
                    busy = false
                    onDone(ok)
                }
            }, "usbbt-enable").start()
        }
    }

    /**
     * 不带界面的自动重连：只在**已经有 USB 权限**时才起栈（不弹框）。
     * 给开机、插上 dongle 这两种没人点屏幕的场合用；返回 true 表示已经开始在后台跑了。
     */
    fun autoStart(context: Context): Boolean {
        if (isReady() || busy) return false
        val app = context.applicationContext
        val dongle = UsbBtDongles.find(app) ?: run {
            status = STATUS_NO_DONGLE
            return false
        }
        if (!UsbBtPermission.has(app, dongle.device)) {
            status = STATUS_NEED_PERMISSION
            return false
        }
        busy = true
        status = STATUS_STARTING
        Thread({
            var ok = start(app, dongle)
            // 接口被系统蓝牙服务占着时，它可能过一会儿才放手（dongle 重新插拔后最常见）：
            // 这时候隔几秒再试一次，别让车主「拔一次插一次」才能用。
            var attempt = 0
            while (!ok && attempt < CLAIM_RETRY_TIMES && !isReady()) {
                if (!status.contains("打开失败")) break
                attempt++
                val wait = CLAIM_RETRY_INTERVAL_MS * attempt
                Log.i(TAG, "dongle 没抢到（$status），${wait / 1000} 秒后重试（第 $attempt 次）")
                Thread.sleep(wait)
                if (isReady() || status != STATUS_STARTING) break
                ok = start(app, dongle)
            }
            if (!ok) Log.w(TAG, "自动启用失败：$status")
            main.post {
                busy = false
                if (ok) readyListener?.invoke()
            }
        }, "usbbt-autostart").start()
        return true
    }

    /** 拉起协议栈。调用前要确保 [dongle] 的 USB 权限已经拿到（见 UsbBtPermission）。阻塞。 */
    fun start(context: Context, dongle: UsbBtDongle): Boolean {
        // 同一进程里反复初始化会让接收器不停地 Reset，那段时间空口上是不可见的。
        // 把调用方记下来，出现「一会儿就重来一次」时能直接看出是谁在拉。
        Log.i(
            TAG,
            "拉起协议栈，调用方：" + Throwable().stackTrace.drop(2).take(4)
                .joinToString(" ← ") { "${it.className.substringAfterLast('.')}.${it.methodName}" },
        )
        stop()
        val app = context.applicationContext
        val ctrl = UsbBtController(app) { line -> Log.i(TAG, line) }
        val settings = AppSettings(app)
        return when (val result = ctrl.start(dongle, settings.usbBluetoothName, settings.usbBluetoothDiscoverable)) {
            is UsbBtController.StartResult.Started -> {
                controller = ctrl
                val created = UsbBtHost(ctrl, { line -> Log.i(TAG, line) }, UsbBtLinkKeys(app))
                // 手机连上 / 断开车机的事件出口。
                // 系统蓝牙那条路靠系统的 ACTION_ACL_CONNECTED 广播；手机连的是 dongle，系统不发那个广播，
                // 所以这里自己接一份，转给无线调度（和外置模式下「系统广播永远不触发」这件事配成一对）。
                created.linkEvents = object : UsbBtHost.LinkEvents {
                    override fun onPhoneConnected(address: String) {
                        Log.i(TAG, "手机连上 dongle：$address")
                        linkListener?.onPhoneConnected(address)
                    }

                    override fun onPhoneDisconnected(address: String) {
                        Log.i(TAG, "手机断开 dongle：$address")
                        linkListener?.onPhoneDisconnected(address)
                    }
                }
                host = created
                bdAddress = result.info.bdAddress
                dongleText = result.dongle
                info = result.info
                status = STATUS_RUNNING
                Log.i(TAG, "外置蓝牙就绪：${result.dongle}，地址 ${result.info.bdAddress}")
                // 把芯片/协议/MTU 这些关键参数一次性记下来：换 dongle 或排障时不用再翻源码。
                Log.i(
                    TAG,
                    "外置蓝牙详情：型号 ${result.dongle}，HCI 版本 ${hciVersionText(result.info.hciVersion)}" +
                        "（修订 ${result.info.hciRevision}），固件 LMP 版本 ${result.info.lmpVersion}，" +
                        "厂商 ${manufacturerText(result.info.manufacturer)}，" +
                        "ACL MTU ${result.info.aclMtu}（最多 ${result.info.aclMaxPackets} 包），" +
                        "SCO MTU ${result.info.scoMtu}（最多 ${result.info.scoMaxPackets} 包）",
                )
                main.post { readyListener?.invoke() }
                true
            }

            else -> {
                status = describe(result)
                Log.w(TAG, "外置蓝牙没起来：$status")
                dongleText = dongle.describe()
                ctrl.stop()
                false
            }
        }
    }

    fun stop() {
        host?.shutdown()
        host = null
        controller?.stop()
        controller = null
        bdAddress = null
        dongleText = null
        info = null
        busy = false
        status = STATUS_STOPPED
    }

    /**
     * 现在该当成「车机蓝牙地址」的那个值：开关开着并且栈已经跑起来时就是 dongle 的地址，否则 null。
     *
     * 首页的地址检查、二维码、设置页显示都走这个，免得一处用 dongle 地址、另一处还在用系统那个读不到的值。
     */
    fun addressInUse(context: Context): String? {
        if (host == null) return null
        if (!AppSettings(context.applicationContext).externalBluetooth) return null
        return bdAddress
    }

    /** dongle 被拔掉：栈已停，状态要说明是「没设备」而不是「用户停掉的」。 */
    fun markDongleGone() {
        status = STATUS_NO_DONGLE
    }

    /**
     * 切换「使用外置蓝牙」开关时清掉旧通道保存的连接信息。
     *
     * 内置蓝牙和外置 dongle 是两颗不同的控制器：地址不同、配对关系（链路密钥）也不同。
     * 这两样是**通道相关**的，不清理的话切过去之后「连成功过的手机」「手填地址」「配对过的链路密钥」
     * 还都是旧通道的，自动回连会照着旧地址拨、认证会拿旧密钥，结果是连不上还反复失败。
     *
     * 但**信任库要留着**：信任记的是这台手机的身份（认证服务的 deviceId），和走哪条蓝牙通道无关。
     * 清掉的后果是：手机那边还记得这台车机（照旧走「信任模式」免密），车机这边却不认它 →
     * 握手被判 NotTrusted 直接断开 —— 表现为「第一次能连、第二次连不上」，而且没法自愈。
     * 换了手机不受影响：新手机的 deviceId 不同，本来就要重新配对。
     *
     * 只清连接记录，不动其它设置（画面、声音、外置蓝牙自己的名称 / 可被发现等）。
     */
    fun forgetSavedConnections(context: Context) {
        val app = context.applicationContext
        io.github.gcbond.openhc.settings.WirelessPreferences(app).forgetKnownPhones()
        io.github.gcbond.openhc.settings.AppSettings(app).manualBluetoothAddress = null
        UsbBtLinkKeys(app).clear()
        android.util.Log.i(TAG, "切换蓝牙通道：已清掉旧通道保存的连接信息（信任库按手机身份留着，不清）")
    }

    /**
     * 和这颗 dongle 配对过（存下链路密钥）的手机地址。
     *
     * 系统的「已配对设备」列表里不会有它们——配对是 dongle 自己做的，只记在我们这边的设置里。
     * 设置页的回连列表、以及判断「这台手机能不能直接回连」都用这个。
     */
    fun pairedAddresses(context: Context): List<String> =
        UsbBtLinkKeys(context.applicationContext).load().keys.sorted()

    /** 车主改接收器名字：立即下发给控制器；栈没跑起来返回 false（存进设置，下次启动生效）。 */
    fun rename(name: String): Boolean = controller?.renameAndRemember(name) ?: false

    /** 开 / 关「可被发现」。 */
    fun setDiscoverable(on: Boolean): Boolean = controller?.setDiscoverable(on) ?: false

    /**
     * 在 dongle 上启动 BLE 广播（外置模式的广播唤醒）：广播地址 = dongle 公共地址 = FE35 服务地址，
     * 手机按广播地址连回来正好落在跑服务的那块芯片上。
     *
     * @param advData `BleAdvertisement.legacyAdvertisingData` 拼出的空口数据（Flags + 16 位 UUID 列表 + Service Data，
     * 与系统蓝牙栈真机发出的完全一致）。
     * @return 四条 HCI 命令全部成功为 true；栈没跑或任一步失败为 false。
     */
    fun startAdvertising(advData: ByteArray): Boolean = controller?.startLeAdvertising(advData) ?: false

    /** 停掉 dongle 的 BLE 广播。重复调用无害。 */
    fun stopAdvertising(): Boolean = controller?.stopLeAdvertising() ?: false

    /**
     * 忘掉这台手机的配对：删掉存下的链路密钥。手机那边还留着记录，所以下次连会重新配对一次。
     */
    fun unpair(context: Context, address: String) {
        UsbBtLinkKeys(context.applicationContext).remove(address)
    }

    private fun describe(result: UsbBtController.StartResult): String = when (result) {
        is UsbBtController.StartResult.Started -> STATUS_RUNNING
        UsbBtController.StartResult.NoDongle -> STATUS_NO_DONGLE
        UsbBtController.StartResult.NoUsbHost -> "这台车机没有 USB host"
        is UsbBtController.StartResult.NoPermission -> STATUS_NO_PERMISSION
        is UsbBtController.StartResult.ClaimFailed ->
            "打开失败：${result.reason}。多半是系统蓝牙占着这个接收器，关掉系统蓝牙或拔插一次接收器即可"
        is UsbBtController.StartResult.InitFailed -> "初始化卡在「${result.step}」，状态码 ${result.status}"
    }

    /** HCI 版本号 → 车主认得的蓝牙版本。 */
    fun hciVersionText(code: Int): String = when (code) {
        0 -> "1.0b"
        1 -> "1.1"
        2 -> "1.2"
        3 -> "2.0"
        4 -> "2.1"
        5 -> "3.0"
        6 -> "4.0"
        7 -> "4.1"
        8 -> "4.2"
        9 -> "5.0"
        10 -> "5.1"
        11 -> "5.2"
        12 -> "5.3"
        else -> "未知（$code）"
    }

    /** 厂商号 → 常见芯片厂；认不出的只显示编号。 */
    fun manufacturerText(code: Int): String {
        val name = when (code) {
            0 -> "爱立信"
            2 -> "Intel"
            10 -> "CSR"
            13 -> "德州仪器"
            15 -> "博通"
            29 -> "高通"
            93 -> "瑞昱"
            305 -> "联发科"
            else -> null
        }
        val hex = "0x" + code.toString(16).uppercase().padStart(4, '0')
        return if (name == null) hex else "$name（$hex）"
    }

    const val STATUS_IDLE = "未启用"
    const val STATUS_STOPPED = "已停止"
    const val STATUS_ASKING = "等待 USB 授权…"
    const val STATUS_STARTING = "正在初始化，最多十几秒…"
    const val STATUS_RUNNING = "运行中"
    const val STATUS_NO_DONGLE = "USB 上没有找到蓝牙接收器"
    const val STATUS_NO_PERMISSION = "没有拿到 USB 权限"
    const val STATUS_NEED_PERMISSION = "需要授权：到设置里点一次「启用」"

    /** 接口被系统蓝牙服务占着时的重试次数与间隔（ dongle 重新插拔后它常常过一会儿才放手）。 */
    const val CLAIM_RETRY_TIMES = 4
    const val CLAIM_RETRY_INTERVAL_MS = 2000L
}
