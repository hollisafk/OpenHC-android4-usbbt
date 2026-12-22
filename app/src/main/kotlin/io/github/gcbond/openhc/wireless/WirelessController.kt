package io.github.gcbond.openhc.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import io.github.gcbond.openhc.settings.AppLog
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.startup.BootStartPolicy
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.audio.AudioOutput
import io.github.gcbond.openhc.audio.MicInput
import io.github.gcbond.openhc.audio.MicPermission
import io.github.gcbond.openhc.connection.BluetoothAddressPolicy
import io.github.gcbond.openhc.connection.BluetoothChannel
import io.github.gcbond.openhc.connection.BluetoothChoice
import io.github.gcbond.openhc.connection.CarHome
import io.github.gcbond.openhc.connection.BluetoothSource
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.DisplayPlan
import io.github.gcbond.openhc.connection.VideoClarity
import io.github.gcbond.openhc.connection.withClarity
import io.github.gcbond.openhc.core.session.DisplaySettings
import io.github.gcbond.openhc.core.common.identity.HostIdentity
import io.github.gcbond.openhc.core.hisight.AccessUnit
import io.github.gcbond.openhc.core.hisight.AccessUnitSink
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.core.nearby.BleAdvertisement
import io.github.gcbond.openhc.core.session.SessionEvent
import io.github.gcbond.openhc.core.session.SessionLayer
import io.github.gcbond.openhc.core.session.SocketRunner
import io.github.gcbond.openhc.core.session.VideoParameters
import io.github.gcbond.openhc.core.session.WirelessEndReason
import io.github.gcbond.openhc.core.session.WirelessEvent
import io.github.gcbond.openhc.core.session.WirelessOutput
import io.github.gcbond.openhc.core.session.WirelessReceiverConfig
import io.github.gcbond.openhc.core.session.WirelessReceiverSession
import io.github.gcbond.openhc.core.session.WirelessRunnerBridge
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.input.MediaKeys
import io.github.gcbond.openhc.relay.RelayServer
import io.github.gcbond.openhc.relay.RemoteAudioSink
import io.github.gcbond.openhc.relay.RemoteVideoSink
import io.github.gcbond.openhc.settings.RelayPreferences
import io.github.gcbond.openhc.platform.bluetooth.BleBeacon
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.platform.bluetooth.RfcommClient
import io.github.gcbond.openhc.platform.bluetooth.RfcommListeners
import io.github.gcbond.openhc.platform.bluetooth.RfcommServer
import io.github.gcbond.openhc.platform.usbbt.UsbBtHost
import io.github.gcbond.openhc.usb.UsbBluetooth
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.platform.wifi.LocalHotspotOwner
import io.github.gcbond.openhc.platform.wifi.CarHotspot
import io.github.gcbond.openhc.platform.wifi.CarHotspotSettings
import io.github.gcbond.openhc.platform.wifi.MacText
import io.github.gcbond.openhc.platform.wifi.WifiDirectGroupOwner
import io.github.gcbond.openhc.platform.wifi.WifiStatus
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.AutoConnectMode
import io.github.gcbond.openhc.settings.ClarityPreferences
import io.github.gcbond.openhc.settings.DiagnosticLog
import io.github.gcbond.openhc.settings.MediaKeyPreferences
import io.github.gcbond.openhc.settings.VideoPreferences
import io.github.gcbond.openhc.settings.WirelessNetworkPreferences
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.trust.FileTrustStore
import io.github.gcbond.openhc.trust.TrustStoreCorruptException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * 无线投屏（扫码 → 蓝牙 → 车机开热点 → 投屏）的总调度。进程内唯一（应用对象持有），有连接期间由前台服务
 * [WirelessService] 保活。和有线的 [io.github.gcbond.openhc.connection.ConnectionController] 互斥：同时只能有一种连接。
 *
 * 一次连接的接线：
 * 1. 检查条件（系统能开本地热点、身份资产、车机真实蓝牙地址、蓝牙开着、运行时权限、信任库、画布），
 *    建 [WirelessReceiverConfig]（声明接受触摸、声音按设置）；
 * 2. 起前台服务；[SocketRunner] 经 [WirelessRunnerBridge] 跑 [WirelessReceiverSession]：TCP 部分由执行器做，蓝牙、WiFi 动作
 *    交给 [WirelessPlatformExecutor] 接到平台层；
 * 3. 会话事件、无线事件归并成 [state]：PairingReady 时显示二维码和连接码；VideoNegotiated 时在协议线程上建 [VideoDecoder]，
 *    之后每帧同步送进解码器；声音沿用有线的 [AudioOutput]。
 *
 * 收尾：会话结束（WirelessEvent.Ended）或用户停止 → 执行器 close（会话按顺序发 TEARDOWN、关蓝牙、关热点）→ 声音、解码器关掉
 * → 平台资源兜底关闭 → 回到空闲，显示原因。和有线不同，没有「拔线重插」：结束后点开始就能再来一次（会出新的二维码）。
 *
 * 自动连接手机（设置「自动连接手机」，默认开；规则在 [ReconnectPolicy]、[ReconnectTriggers]）：只拨用无线连成功过的手机，
 * 由车机主动拨（车机当蓝牙客户端发起，[startReconnect][io.github.gcbond.openhc.core.session.WirelessReceiverSession.startReconnect]），
 * 手机热点关着时手机不弹框直接连。两个触发点：
 * - 手机的经典蓝牙连上车机（[onPhoneBluetooth]，系统广播经 [BluetoothConnectionReceiver] 转来，本应用没在运行时由系统拉起）；
 * - 界面回到前台（[onAppForeground]，含开机自动打开）：拨最近连成功的那台。一次蓝牙连接只拨一次，用户点了停止也不重拨。
 * 界面不在前台时先把它带到前台再拨（[surfaceUi]）：车主要看到投屏；而且安卓 10 起定位权限只在界面在前台时算数，否则开不了热点。
 * 有线在等插线时，认识的手机蓝牙连上就请有线停下、改走无线。拨号没成就回到空闲，界面上一行说明，不再等。
 * 用户点「开始无线连接」是扫码连接（新手机配对，配对过的手机扫码免输码）。被动等手机回连（「等已配对的手机回连」、BLE 广播）
 * 已不再自动进入，相关代码待删。
 *
 * WiFi（规则在 [WirelessNetworkPlan]）：车机开本地热点（[LocalHotspotOwner]，安卓 8.0 起才有，更早的车机用不了无线）。
 * 有连接在进行时就先把热点开好留着（车机主动回连要等车机连上手机的蓝牙控制通道之后才开，手机不在时不碰车机 WiFi），
 * 手机认证通过后直接用；连接结束就关（[syncHotspotStandby]），这期间车机自己的 WiFi 会被热点顶掉。
 * 「退出后恢复车机 WiFi」开着时，热点关掉后由 [wifiRestore] 把车机 WiFi 开回来（安卓 10 起改为提示车主）。
 *
 * 另一个设置：「只用数据线连接」开着时完全不做无线（不拨手机、开始不了，手机还没连上的扫码等待立刻停）。
 *
 * 线程：调度在自己的 [HandlerThread] 上串行执行，公开方法可以在任意线程调用（[sendInput] 在主线程，直接投到协议线程）。
 * 日志标签 `OpenHC-Wireless`。
 */
class WirelessController(
    context: Context,
    private val wiredActive: () -> Boolean,
    /** 有线只是在等插线（手机还没插上）。 */
    private val wiredWaitingForPhone: () -> Boolean = { false },
    /** 请有线停下等插线（认识的手机蓝牙连上、要改走无线时）。 */
    private val stopWiredWaiting: () -> Unit = {},
    /** 让有线回到等插线（为无线让路之后，无线没拨成或连接结束时）。 */
    private val resumeWiredWaiting: () -> Unit = {},
    /**
     * 车机上插着能走有线的手机。插线会拉起有线，但有线的开始请求生效前有一小段时间状态还没变（[wiredActive] 为假），
     * 自动拨手机看这一项，免得和刚开始的有线同时进行。
     */
    private val phoneOnCable: () -> Boolean = { false },
) {

    /** 前台服务监听：要不要留在前台、通知内容要不要更新。在主线程上回调。 */
    fun interface HostListener {
        fun onControllerChanged()
    }

    private val app: Context = context.applicationContext ?: context
    private val settings = AppSettings(app)
    private val worker = HandlerThread("OpenHC-Wireless").also { it.start() }
    private val handler = Handler(worker.looper)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val trustDir by lazy { io.github.gcbond.openhc.compat.Compat.noBackupDir(app, TRUST_DIR) }

    private val mutableState = MutableStateFlow(WirelessUiState())

    /** 无线连接页看的状态。 */
    val state: StateFlow<WirelessUiState> = mutableState.asStateFlow()

    private val mutableDecoder = MutableStateFlow<VideoDecoder?>(null)

    /** 当前连接的解码器（协商出投屏参数后才有），投屏页把画面接到它上面。 */
    val decoder: StateFlow<VideoDecoder?> = mutableDecoder.asStateFlow()

    private val mutableTouchResets = MutableStateFlow(0)

    /** 每次加一，投屏视图就清一次本地触摸状态（回控刚就绪、或发送端报告状态对不上时）。 */
    val touchResets: StateFlow<Int> = mutableTouchResets.asStateFlow()

    /** 前台服务应该在前台：有连接期间为 true。 */
    @Volatile
    var wantsForeground: Boolean = false
        private set

    /** 前台服务真的进了前台（服务自己报）。开机静默连接据此判断后台等待建立起来没有。 */
    @Volatile
    var serviceInForeground: Boolean = false
        internal set

    /** 有一次无线连接在进行（含等已配对的手机回连）。 */
    val isActive: Boolean get() = state.value.active

    /** 有线要不要因为无线而不开始：扫码等待里手机还没连上时不挡（有线来了就让出）。 */
    val blocksWired: Boolean get() = ReconnectPolicy.blocksWired(state.value)

    /** 手机已经经蓝牙连上无线（正在连、投屏中）：这时插线不算数（多半是在充电），无线照常用。 */
    val phoneOnWireless: Boolean get() = ReconnectPolicy.phoneOnWireless(state.value)

    /** 自动回连排着下一次等待（两次等待之间）：前台服务的通知据此显示「正在等已配对的手机回连」。 */
    @Volatile
    var autoRetryPending: Boolean = false
        private set

    private val hostListeners = CopyOnWriteArrayList<HostListener>()
    private val wirelessPrefs = WirelessPreferences(app)
    private val networkPrefs = WirelessNetworkPreferences(app)

    /** 「退出后恢复车机 WiFi」：连接结束后复查车机 WiFi，安卓 10 起打不开时 [WifiRestorer.needsUser] 给无线页显示提示。 */
    internal val wifiRestore = WifiRestorer(app, handler, { networkPrefs.restoreWifiOnExit }) { AppLog.i(TAG, it) }

    // ---------------------------------------------------------------- 以下只在调度线程上访问

    private var attempt: Attempt? = null
    private var attemptCounter = 0
    /** 车机主动回连什么时候拨、拨谁（冷却、一次蓝牙连接只拨一次）。 */
    private val triggers = ReconnectTriggers(RECONNECT_COOLDOWN_MS)

    /** 有线在等插线时来了要拨的手机：先请有线停下，等它停好再拨（[onWiredChanged]）。 */
    private var pendingAfterWired: PendingReconnect? = null

    /** 用户点了停止：空闲说明显示「手机蓝牙重新连上时再自动连」，下次开始连接时清掉。 */
    private var userStopped = false

    /** 正在等界面带到前台再拨（那 1.5 秒里别的入口不拨，免得拨成另一台）。 */
    private var waitingForUi = false
    private var autoRetry: Runnable? = null
    private var lastWiredActive = false

    /**
     * 热点提前开好：认证通过才申请时正赶上手机关掉自己的热点、车机 WiFi 刚断，实测安卓 10 车机上系统一直不回话。
     * 什么时候开、什么时候关见 [syncHotspotStandby]。
     */
    private var hotspotStandby = false

    /** 最近一次无线停下是不是用户点了停止（给「退出后恢复车机 WiFi」）。 */
    private var lastEndByUser = false

    /** 广播序列号：进程起来时随机取初值，每发布一次加 1。 */
    private var beaconSequence = SecureRandom().nextInt(SEQUENCE_RANGE)

    init {
        // 蓝牙打开时看看要不要进入等待（车机开机时蓝牙常常比应用晚就绪）。这是只有系统能发的广播，导出也无妨。
        val bluetoothState = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val on = intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) == BluetoothAdapter.STATE_ON
                if (on) post { refreshIdleStatus("蓝牙打开了") }
            }
        }
        try {
            ContextCompat.registerReceiver(
                app, bluetoothState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED,
            )
        } catch (e: RuntimeException) {
            AppLog.w(TAG, "注册不了蓝牙开关的广播：${e.message}")
        }
        // 清单里「手机蓝牙连上」的入口按设置启停（安装后第一次启动、设置在别处被改过时对齐）。
        handler.post { syncBluetoothReceiver() }
    }

    /** 发触摸用，主线程读。 */
    @Volatile
    private var inputTarget: Attempt? = null

    // ---------------------------------------------------------------- 对外操作（任意线程）

    /**
     * 「开始无线连接」：亮二维码等扫码；最近连成功的那台手机蓝牙正连着车机时，同时由车机去拨它，谁先连上走谁
     * （手机自己回连在断开后一段时间内不会来，车机拨号不受这个限制）。运行时权限由界面先申请好（见 [WirelessStartFlow]）。
     */
    fun start() = post {
        if (attempt != null) {
            // 上一次连接还占着位子。老代码这里直接 return@post —— 界面看着像「点了没反应」，
            // 日志里一条痕迹都没有，排查起来只能靠猜。先记一句，再把已经死掉的收掉。
            AppLog.i(TAG, "开始连接：上一次连接（第 ${attempt?.id} 次）还占着位子，先看能不能收掉")
            reclaimStaleAttempt()
            if (attempt != null) {
                AppLog.w(TAG, "开始连接：上一次连接（第 ${attempt?.id} 次）还在进行，这次不开始")
                return@post
            }
        }
        cancelAutoRetry()
        begin(Kind.MANUAL, dial = manualDialTarget())
    }

    /**
     * 收掉「执行器已经结束、却还占着 attempt 位置」的僵死连接。
     *
     * attempt 只在 [maybeFinish] 里清空，而 maybeFinish 要求执行器确实结束了。
     * 万一收尾那条路没走到（异常、强制关闭后线程没退出），attempt 就永远占着位子，
     * 「开始连接」从此按下去毫无反应。先把确定已经结束的那个收掉，再让新的开始。
     */
    private fun reclaimStaleAttempt() {
        val current = attempt ?: return
        if (!current.runner.isTerminated) return
        if (!current.finished) {
            AppLog.w(TAG, "第 ${current.id} 次连接的执行器已经结束却没收尾，现在强行收尾")
            current.finished = true
            current.tearingDown = true
            current.beacon?.stop("强行收尾")
            apply(WirelessSignal.AttemptFinished(current.causes.result()))
            afterAttempt(current)
        }
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
    }

    /**
     * 点「开始」时顺带拨的手机：最近连成功的那台、蓝牙正连着车机、读得到设备名才拨。是用户点的，不看「自动连接手机」开关、
     * 冷却和「一次蓝牙连接只拨一次」。
     */
    private fun manualDialTarget(): ReconnectTarget? {
        val last = wirelessPrefs.lastPhone ?: return null
        // 外置蓝牙：手机连的是 dongle，不是车机自带蓝牙，所以「手机是不是已经连着」要看 dongle 的链路表。
        // 手机已经扫上来连上了就别再拨它：同一条链路上车机再当一次 mux 发起方（发 DLCI 0 的 SABM），
        // 会和手机想当客户端的角色撞车 —— 手机那边收不到 UA，链路几秒后断开，表现就是
        // 「第一次扫码能连、第二次连不上」。
        if (settings.externalBluetooth) {
            if (UsbBluetooth.hasLinkTo(last)) {
                AppLog.i(TAG, "手机 $last 已经和 dongle 连着了，这次不拨它（避免 mux 角色撞车）")
                return null
            }
            // 「连成功过的手机」里混进了车机自己的地址（外置模式下二维码里的地址就是 dongle 的）：
            // 拨自己会一直 Page Timeout，还占着 dongle 的连接资源，把手机的连接请求挤掉。
            val self = externalBluetoothAddress()
            if (self != null && self.equals(last, ignoreCase = true)) {
                AppLog.w(TAG, "「连成功过的手机」记的是车机自己的地址（$last），不拨它")
                return null
            }
        } else {
            val adapter = BluetoothStatus.adapter(app)
            if (adapter == null || BluetoothChannel.phoneConnected(app, last) != true) {
                return null
            }
        }
        val name = BluetoothChannel.phoneName(app, last) ?: fallbackPhoneName(last)
        return ReconnectTarget(last, name)
    }

    /** 「停止」：按顺序收尾。之后这次蓝牙连接里不再自动拨（手机蓝牙重新连上车机时再拨）。 */
    fun stop() = post {
        val current = attempt
        apply(WirelessSignal.StopRequested)
        if (current == null) {
            releaseForeground()
            return@post
        }
        AppLog.i(TAG, "用户停止第 ${current.id} 次无线连接")
        userStopped = true
        current.stopReason = StopReason.USER
        current.causes.onUserStop()
        teardown(current)
    }

    /** 界面回到前台（含开机自动打开）：按「自动连接手机」的模式自动来一次（一次蓝牙连接只拨一次）。 */
    fun onAppForeground() = post {
        autoConnectFromUi("界面回到前台")
        // 在后台申请热点会被系统拒绝：回到前台时补一次（已经开着或在申请时什么都不做）。
        if (hotspotStandby) warmHotspot()
    }

    /**
     * 开机静默连接（开机广播接收器转来，没有界面）：不拨手机（没有界面开不了热点），只把「自动连接手机」现在能不能起作用
     * 记在 [WirelessUiState.autoHold]，开机那边据此决定待命（等手机蓝牙连上时系统把本应用叫起来）还是改为打开界面。
     */
    fun onSilentBoot() = post {
        refreshIdleStatus("开机静默连接")
    }

    /** 有线的状态变了（主线程回调转来）：有线开始时让出扫码等待；有线停下后接着拨等着的手机，或更新空闲说明。 */
    fun onWiredChanged() = post {
        val active = wiredActive()
        if (active == lastWiredActive) return@post
        lastWiredActive = active
        if (active) {
            yieldWaiting("有线连接开始了")
            if (attempt == null) {
                setAutoHold(AutoHold.WIRED_ACTIVE)
                releaseForeground()
            }
        } else {
            val pending = pendingAfterWired
            if (pending != null) {
                pendingAfterWired = null
                AppLog.i(TAG, "有线已经停下，接着拨手机（${pending.why}）")
                beginReconnect(pending.address, pending.why, preemptWired = false, resumeWiredAfter = true)
                return@post
            }
            refreshIdleStatus("有线连接结束了")
        }
    }

    /** 有线马上要开始：手机还没连上的等待先让出；有线没真的开始（例如没给授权）时过一会儿回到等待。 */
    fun yieldToWired(plugged: Boolean = false) = post {
        yieldWaiting(if (plugged) "插上了手机" else "有线要开始", anyKind = plugged)
    }

    /** 从设置页回来：设置可能改了（例如刚打开「自动连接手机」），照界面回到前台一样按模式来一次。 */
    fun onSettingsClosed() = post {
        if (attempt == null) autoConnectFromUi("从设置页回来")
    }

    /** 设置里切了「只用数据线连接」：开 → 手机还没连上的无线（等扫码、在拨）立刻停，之后不做无线；关 → 刷新空闲说明。 */
    fun onWiredOnlyChanged() = post {
        syncBluetoothReceiver()
        cancelAutoRetry()
        if (!wirelessPrefs.wiredOnly) {
            refreshIdleStatus("关掉了只用数据线连接")
            return@post
        }
        val current = attempt
        if (current != null && isWaiting(current)) {
            AppLog.i(TAG, "打开了只用数据线连接，停止第 ${current.id} 次无线连接（手机还没连上）")
            current.stopReason = StopReason.AUTO_OFF
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else if (current == null) {
            setAutoHold(AutoHold.WIRED_ONLY)
            releaseForeground()
        }
        // 手机已经连上的无线连接照常进行到结束，之后不再做无线。
    }

    /** 设置里切了「自动连接手机」的模式。 */
    fun onAutoConnectChanged() = post {
        syncBluetoothReceiver()
        refreshIdleStatus("切了自动连接手机的模式")
        val mode = effectiveAutoConnectMode()
        val current = attempt
        // 正在等手机回连（BLE 广播模式）：改了模式就停掉这次等待，按新模式重新来一次。
        if (current != null && current.kind == Kind.AUTO && isWaiting(current)) {
            AppLog.i(TAG, "改了自动连接手机的模式（$mode），停止第 ${current.id} 次等待")
            current.stopReason = StopReason.AUTO_OFF
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
            if (mode != AutoConnectMode.OFF) {
                handler.post { if (attempt == null) autoConnectFromUi("切了自动连接手机的模式") }
            }
            return@post
        }
        // 切成「关闭」：之后的自动触发都不再开始。
        if (mode == AutoConnectMode.OFF) return@post
        // 改成「BLE 广播」或「车机客户端模式」：立刻按新模式来一次，不用等下次回到前台。
        if (attempt == null && !waitingForUi) autoConnectFromUi("切了自动连接手机的模式")
    }

    /**
     * 手机的经典蓝牙连上 / 断开了车机（任意线程，[BluetoothConnectionReceiver] 转来，只报蓝牙设备类是手机的）。
     * 只在「自动连接手机」开着、没开「只用数据线连接」时有用：连上是一次新的蓝牙连接，认识的手机就拨（[ReconnectTriggers]）；
     * 断开清掉「这次蓝牙连接里拨过」。
     *
     * 外置蓝牙模式下也走这里：手机连的是 dongle，系统广播不触发，改由 dongle 自己报事件
     * （见 [io.github.gcbond.openhc.usb.UsbBluetooth.linkListener]）—— 两条路殊途同归，都汇到这个入口。
     */
    fun onPhoneBluetooth(connected: Boolean, address: String) = post {
        if (!BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly)) return@post
        if (connected) onPhoneBluetoothConnected(address) else onPhoneBluetoothDisconnected(address)
    }

    /** 界面那边就开始不了（例如权限被拒）。 */
    fun reportBlocked(notice: WirelessNotice) = post {
        if (attempt == null) block(notice)
    }

    /** 用户确认清除损坏的配对记录：把文件改名留存，然后重新开始。 */
    fun resetTrustStoreAndStart() = post {
        if (attempt != null) {
            AppLog.i(TAG, "清配对记录后重连：上一次连接（第 ${attempt?.id} 次）还占着位子，先看能不能收掉")
            reclaimStaleAttempt()
            if (attempt != null) {
                AppLog.w(TAG, "清配对记录后重连：上一次连接（第 ${attempt?.id} 次）还在进行，这次不开始")
                return@post
            }
        }
        try {
            FileTrustStore.setAside(trustDir, System.currentTimeMillis())?.let {
                AppLog.w(TAG, "损坏的配对记录已改名留存为 ${it.name}，之后手机要重新配对")
            }
        } catch (e: IOException) {
            block(WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName))
            return@post
        }
        cancelAutoRetry()
        begin(Kind.MANUAL)
    }

    /** 投屏视图换算好的触摸（主线程）。回控就绪前不发；发送在协议线程上做，异常就地接住。 */
    fun sendInput(input: HiSightInput) {
        val current = inputTarget ?: return
        if (!current.inputReady) return
        current.runner.submit {
            try {
                current.bridge.sendInput(input)
            } catch (e: IllegalStateException) {
                AppLog.d(TAG, "触摸状态对不上，清掉重来：${e.message}")
                mutableTouchResets.update { it + 1 }
                emptyList()
            } catch (e: IllegalArgumentException) {
                AppLog.w(TAG, "触摸不合法，丢弃：${e.message}")
                emptyList()
            }
        }
    }

    fun addHostListener(listener: HostListener) {
        hostListeners += listener
    }

    fun removeHostListener(listener: HostListener) {
        hostListeners -= listener
    }

    /** 前台服务起不来。自动进入的等待安静放弃，等界面回到前台再试。 */
    fun onServiceStartFailed(message: String) = post {
        wantsForeground = false
        // 两次等待之间、或自动进入的等待：都是自动回连这边的，安静放弃。
        val automatic = autoRetry != null || state.value.autoReconnect
        cancelAutoRetry()
        val current = attempt
        if (current == null) {
            if (automatic) setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE) else block(WirelessNotice.StartFailed(message))
        } else if (current.kind == Kind.AUTO) {
            AppLog.w(TAG, "前台服务起不来（$message），放弃这次等待，界面回到前台时再试")
            current.stopReason = StopReason.SERVICE_GONE
            current.causes.onUserStop()
            apply(WirelessSignal.StopRequested)
            teardown(current)
        } else {
            current.causes.onFailure(message)
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /** 前台服务不是自己要退出、却被销毁了：没有保活，停掉连接（自动回连等界面回到前台再试）。 */
    fun onServiceDestroyed() = post {
        if (!wantsForeground) return@post
        AppLog.w(TAG, "前台服务被系统结束，停止无线连接")
        wantsForeground = false
        cancelAutoRetry()
        val current = attempt ?: return@post
        apply(WirelessSignal.StopRequested)
        current.stopReason = StopReason.SERVICE_GONE
        current.causes.onUserStop()
        teardown(current)
    }

    // ---------------------------------------------------------------- 开始

    /**
     * 开一次连接。[kind] 是 [Kind.AUTO]（自动进入的等待）时开始不了只记日志、界面上一行说明（[AutoHold]），不报错。
     */
    private fun begin(
        kind: Kind,
        bluetoothTrigger: String? = null,
        reconnect: ReconnectTarget? = null,
        resumeWiredAfter: Boolean = false,
        dial: ReconnectTarget? = null,
    ) {
        if (attempt != null) return
        userStopped = false
        if (wirelessPrefs.wiredOnly) return blocked(kind, WirelessNotice.WiredOnly, AutoHold.WIRED_ONLY)
        if (wiredActive()) return blocked(kind, WirelessNotice.WiredActive, AutoHold.WIRED_ACTIVE)
        // 热点接口：安卓 8.0 起用系统的本地热点，更早的用隐藏的 setWifiApEnabled（见 WirelessNetworkPlan）。
        // 不要求车机 WiFi 开着：开热点时单射频车机自己的 WiFi 本来就会断。
        if (!WirelessNetworkPlan.hotspotSupported(Build.VERSION.SDK_INT)) {
            return blocked(kind, WirelessNotice.HotspotUnsupported, AutoHold.HOTSPOT_UNSUPPORTED)
        }
        val identity = when (val loaded = IdentityLoader.load(app)) {
            is IdentityLoader.Result.Loaded -> loaded.assets
            IdentityLoader.Result.Missing -> return blocked(kind, WirelessNotice.IdentityMissing, AutoHold.IDENTITY_MISSING)
            is IdentityLoader.Result.Invalid ->
                return blocked(kind, WirelessNotice.IdentityInvalid(loaded.reason), AutoHold.IDENTITY_MISSING)
        }
        // 二维码、握手、认证里的车机身份都由它推出，必须是真实地址。
        // 外置蓝牙就绪时车机身份就是这颗 dongle 的地址——手机要连的就是它。手填地址是给内置蓝牙那条路兜底的，
        // 外置这条路一律忽略：填错一个地址，手机就去连一台不存在的设备，车机这边只停在「等扫码」还不报错。
        val bluetooth = BluetoothChannel.choice(app)
        val address = bluetooth.address ?: if (settings.externalBluetooth) {
            // 外置模式：dongle 还没就绪时分两种，别一律当暂态等下去。
            val status = UsbBluetooth.status
            if (status == UsbBluetooth.STATUS_STARTING || status == UsbBluetooth.STATUS_ASKING ||
                status == UsbBluetooth.STATUS_IDLE
            ) {
                // 应用刚启动、USB 栈还在初始化：地址马上会自动来，提示里说清不用填地址。
                return blocked(kind, WirelessNotice.ExternalBluetoothStarting, AutoHold.EXTERNAL_BT_STARTING)
            }
            // 真的起不来了（dongle 没插、被系统蓝牙占着、没授权）：带上人话原因，
            // 不然车主点下去只会看到「没反应」，只能瞎猜。
            val reason = UsbBluetooth.status
            return blocked(kind, WirelessNotice.ExternalBluetoothFailed(reason), AutoHold.EXTERNAL_BT_STARTING)
        } else {
            return blocked(kind, WirelessNotice.BluetoothAddressMissing, AutoHold.BLUETOOTH_ADDRESS_MISSING)
        }
        // 二维码、握手、认证里用的就是这个地址，手机照它去 page。写错了车机这边连建链请求都收不到，
        // 界面上却还是在「等扫码」，所以每次开始都把它和出处记清楚。
        AppLog.i(TAG, "二维码里的车机蓝牙地址 $address（${
            when {
                settings.externalBluetooth -> "外置 dongle"
                bluetooth.source == BluetoothSource.MANUAL -> "车主手填"
                else -> "车机系统"
            }
        }）")
        val addressMismatch = bluetooth.source == BluetoothSource.MANUAL && BluetoothAddressPolicy.isLocallyAdministered(address)
        if (addressMismatch) {
            AppLog.w(TAG, "用的是手填的蓝牙地址；它像是编出来的地址，不是车机真实地址时扫码后不会有反应")
        }
        // 外置蓝牙在跑的时候，车机自己的蓝牙开没开与这条链路无关：dongle 是另一个控制器，
        // 手机的 RFCOMM 连的是它。但下面的 Attempt 还要收着一份系统 adapter，
        // 所以只在系统那条路上要求它「开」；关着也照样拿到对象（getDefaultAdapter 不等开关）。
        val adapter = BluetoothStatus.adapter(app)
        // 这条链路走的是哪套蓝牙，由通道抽象说了算（见 [BluetoothChannel]）：
        // 外置 = dongle，系统 = 系统蓝牙。系统蓝牙的状态只在这条路上才作数。
        if (!BluetoothChannel.systemBluetoothUsable(app)) {
            return blocked(kind, WirelessNotice.BluetoothOff, AutoHold.BLUETOOTH_OFF)
        }
        // 拿不到 adapter 说明这台机器根本没有蓝牙硬件：外置 dongle 也替不了它（广播、监听都要走它）。
        if (adapter == null && !settings.externalBluetooth) {
            return blocked(kind, WirelessNotice.BluetoothOff, AutoHold.BLUETOOTH_OFF)
        }
        val wifi = WifiStatus.read(app)
        val missing = WirelessPermissions.missing(Build.VERSION.SDK_INT) { granted(it) }
        if (missing.isNotEmpty()) {
            return blocked(kind, WirelessNotice.PermissionsDenied(missing, permanently = false), AutoHold.PERMISSIONS_MISSING)
        }
        val trustStore = try {
            FileTrustStore.open(trustDir)
        } catch (e: TrustStoreCorruptException) {
            return blocked(kind, WirelessNotice.TrustStoreCorrupt(e.message ?: ""), AutoHold.START_FAILED)
        } catch (e: IOException) {
            return blocked(kind, WirelessNotice.TrustStoreUnavailable(e.message ?: e.javaClass.simpleName), AutoHold.START_FAILED)
        }
        // 只有「等已配对的手机回连」（Kind.AUTO）才要求信任库里有手机：它连的就是已经认证过的手机。
        // 车机主动回连（Kind.RECONNECT）不看这个：车主在设置页手点一台手机来拨时，这台手机多半从没连成功过
        // （信任库只在投屏开始时才记下手机），拦住就等于永远拨不了——被禁了蓝牙服务端的车机上也就永远连不上。
        if (kind == Kind.AUTO && trustStore.peerCount == 0) {
            return blocked(kind, WirelessNotice.StartFailed("没有配对过的手机"), AutoHold.NO_PAIRED_PHONE)
        }
        val fullScreen = settings.fullScreen
        val videoPrefs = VideoPreferences(app)
        val display = try {
            DisplayPlan.resolve(
                io.github.gcbond.openhc.connection.DisplayArea.screenFor(app, fullScreen),
                io.github.gcbond.openhc.connection.ResolutionChoice.Auto,
                settings.fps,
                settings.uiScalePercent,
                softwareDecode = videoPrefs.softwareDecode,
                decoderMaxFps = DisplayPlan.decoderMaxFps(
                    io.github.gcbond.openhc.connection.DisplayArea.screenFor(app, fullScreen),
                    videoPrefs.softwareDecode,
                ),
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("屏幕参数不对：${e.message}"), AutoHold.START_FAILED)
        }
        io.github.gcbond.openhc.connection.DisplayArea.activeFullScreen = fullScreen
        AppLog.i(
            TAG,
            "画布 ${display.width}x${display.height}（全屏${if (fullScreen) "开" else "关"}，界面大小 ${settings.uiScalePercent}%，" +
                "声明 ${display.fps} 帧，${if (videoPrefs.softwareDecode) "软件解码" else "硬件优先"}）",
        )
        val clarity = ClarityPreferences(app).clarity
        // 中转模式：改用「接收端」上报的分辨率/帧率，而不是本机屏幕的（接收端才是真正显示的一方）。
        val baseDisplay = display.withClarity(clarity)
        val relayPrefs = io.github.gcbond.openhc.settings.RelayPreferences(app)
        val finalDisplay = if (relayPrefs.isRelay && relayPrefs.recvWidth > 0 && relayPrefs.recvHeight > 0) {
            // 用「接收端(真车机)」上报名画布参数（宽高 + dpi + density + 帧率），使布局/卡片比例与接收端车机模式一致。
            DisplaySettings(
                width = relayPrefs.recvWidth,
                height = relayPrefs.recvHeight,
                fps = if (relayPrefs.recvFps > 0) relayPrefs.recvFps else baseDisplay.fps,
                dpi = if (relayPrefs.recvDpi > 0) relayPrefs.recvDpi else baseDisplay.dpi,
                density = if (relayPrefs.recvDensity > 0f) relayPrefs.recvDensity.toDouble() else baseDisplay.density,
                gop = baseDisplay.gop,
                bitrate = baseDisplay.bitrate,
            )
        } else {
            baseDisplay
        }
        val audio = AudioPreferences(app).toSettings()
        val mic = AudioPreferences(app).micSettings(MicPermission.granted(app))
        // 外置 dongle：快速连接（车机拨手机）手机端不配合拨入（PN 应答后 SABME 静默），
        // 所以这条路径也得发广播，让手机自己连回来走服务端那条已验证可用的路。
        // 内置蓝牙保持原样（beaconPlan 自己定：扫码不发、快速回连发）。
        val beacon = beaconPlan(kind, adapter)
        if (kind == Kind.AUTO && beacon == null) {
            return blocked(kind, WirelessNotice.StartFailed("发不了 BLE 广播"), AutoHold.ADVERTISING_UNSUPPORTED)
        }
        val config = try {
            WirelessReceiverConfig(
                identity = identity,
                bluetoothAddress = address,
                display = finalDisplay,
                trustStore = trustStore,
                supportsUsb = true,
                touchInput = true,
                mediaKeyInput = MediaKeyPreferences(app).enabled,
                timeouts = WirelessNetworkPlan.timeouts(),
                audio = audio,
                mic = mic,
            )
        } catch (e: IllegalArgumentException) {
            return blocked(kind, WirelessNotice.StartFailed("配置不合法：${e.message}"), AutoHold.START_FAILED)
        }
        if (!requestForeground()) {
            return blocked(kind, WirelessNotice.StartFailed(FOREGROUND_FAILED), AutoHold.FOREGROUND_UNAVAILABLE)
        }

        val carHotspot = wirelessPrefs.carHotspotSettings()
        if (wirelessPrefs.carHotspot && carHotspot == null) {
            return blocked(kind, WirelessNotice.StartFailed(CAR_HOTSPOT_MISSING), AutoHold.START_FAILED)
        }
        cancelAutoRetry()
        // 直连和车机自带热点二选一：选了车机自带热点就不建直连组。
        val directGroup = carHotspot == null && wirelessPrefs.usesWifiDirect
        val current = Attempt(
            ++attemptCounter, kind, config, adapter, identity.host, beacon,
            bluetoothTrigger, reconnect, resumeWiredAfter, dial,
            directGroup, carHotspot,
        )
        attempt = current
        // 车机主动回连（外置 dongle）：手机端不配合被拨，这条路靠广播唤醒 —— 广播得自己起，
        // 因为启动广播的 onListenerReady 是扫码流程（PairingReady）才触发的，这里没有那个事件。
        if (kind == Kind.RECONNECT && current.beacon != null) {
            current.beacon.onListenerReady()
            AppLog.i(TAG, "[${current.id}] 车机主动回连：广播已挂上，等手机自己连回来")
        }
        // 点「开始」顺带拨的也记进拨号规则：自动拨号不再叠着拨这台手机。
        (reconnect ?: dial)?.let { triggers.commitDial(it.address, SystemClock.elapsedRealtime()) }
        inputTarget = current
        DiagnosticLog.log(
            TAG,
            "第 ${current.id} 次无线连接（${when (kind) { Kind.AUTO -> "等已配对的手机回连"; Kind.RECONNECT -> "车机主动回连"; Kind.MANUAL -> "用户开始" }}）：" +
                "蓝牙地址来源 ${bluetooth.source}，deviceId ${config.deviceId.take(4)}…，" +
                "画布 ${display.width}x${display.height}@${display.fps} dpi ${display.dpi}，系统 ${Build.VERSION.SDK_INT}，$wifi，" +
                "已配对手机 ${trustStore.peerCount} 台，声音 ${audio ?: "关"}，" +
                "手机加入的网络 ${when {
                    carHotspot != null -> "车机自带热点（$carHotspot）"
                    directGroup -> "WiFi 直连组"
                    else -> "本地热点"
                }}，" +
                "广播 ${beacon?.let { "开（重新发布 ${it.republishMillis / 1000} 秒，GATT ${if (it.gatt) "开" else "关"}）" } ?: "不发"}",
        )
        DiagnosticLog.log(TAG, "第 ${current.id} 次无线连接的清晰度：${clarity.key}，声明码率 ${VideoClarity.describe(config.display.bitrate)}")
        // 蓝牙的现状一起记下来：开监听失败时（安卓 4.4 上只报「Error: -1」）要靠这几项判断是权限、多用户还是协议栈不支持。
        DiagnosticLog.log(TAG, "第 ${current.id} 次无线连接的蓝牙现状：${RfcommListeners.environment(adapter)}")
        setAutoHold(null)
        apply(
            WirelessSignal.AttemptStarted(
                current.id,
                addressMismatch,
                autoReconnect = kind == Kind.AUTO,
                direct = directGroup,
                bluetoothAddress = address,
                bluetoothSource = bluetooth.source,
            ),
        )
        current.runner.start()
        current.relayServer?.start()
        if (current.relayEnabled) {
            // 通知选中的接收端连过来（带上本机在「接收端所在网段」的 IP），接收端收到后自动连本机 relay。
            val recvIp = io.github.gcbond.openhc.settings.RelayPreferences(app).selectedIp
            val relayIp = io.github.gcbond.openhc.relay.RelayDiscovery.localIpv4(recvIp)
            if (relayIp != null && recvIp.isNotEmpty()) {
                Thread({ io.github.gcbond.openhc.relay.RelayDiscovery.requestConnect(recvIp, relayIp) }, "RelayNotify").start()
            }
        }
        watchTermination(current)
    }

    private fun granted(permission: String) = WirelessPermissionCheck.granted(app, permission)

    /** 开始不了：回到空闲，显示原因。 */
    private fun block(notice: WirelessNotice) {
        AppLog.w(TAG, "无线连接不能开始：$notice")
        apply(WirelessSignal.Blocked(notice))
        releaseForeground()
    }

    /** 开始不了：用户开始的显示原因；自动进入的只记日志、界面上一行说明。 */
    private fun blocked(kind: Kind, notice: WirelessNotice, hold: AutoHold) {
        if (kind == Kind.MANUAL) return block(notice)
        AppLog.i(TAG, "自动回连这次不进入等待：$hold（$notice）")
        setAutoHold(hold)
        releaseForeground()
    }

    /**
     * 这次连接发不发广播、怎么发：车机主动拨号（[Kind.RECONNECT]）不发（那条路只靠拨）；
     * 等手机回连（[Kind.AUTO]）和扫码起始（[Kind.MANUAL]，含首页「快速连接」）都发 ——
     * 二维码照出，同时把 FDEE 广播挂上，手机在附近看到就会自己连回来。还要有广播权限、车机支持。
     * 不发返回 null。
     */
    /**
     * 这次连接发不发广播、怎么发。
     *
     * [adapter] 是系统蓝牙适配器，外置模式下用不到它（广播由 dongle 发），可能为 null。
     */
    private fun beaconPlan(kind: Kind, adapter: BluetoothAdapter?): ReconnectBeacon.Options? {
        // 「开始连接」是扫码流程，**不发广播**（2026-12-05 主人定的口径）。
        //
        // 理由不是「省电」：手机扫完二维码就拿到了车机的蓝牙地址、连接码、车型编号
        // （hicar://car/connect?...&mac=00:1A:7D:DA:71:13&pin=…），它会直接按这个地址发经典连接，
        // 根本不需要「在附近发现车机」这一步。而外置 dongle 上开 LE 广播必须动扫描状态
        // （CSR8510 不能同时做经典扫描和 LE 广播），一动就可能把车机变成不可被连接 ——
        // 2026-12-05 实测：广播期间 scan_enable 被写成 0x0，page scan 一起没了，
        // 手机侧 bt_btm 报 `status:Page Timeout`，7 秒后 HiCar 报「QR code connect fail」，
        // 车机这边一个连接请求都没收到。扫码这条路不发广播，就不碰扫描状态，手机必然连得上。
        //
        // 广播留给「快速连接」（Kind.RECONNECT，车机拨手机）：那条路手机端不配合拨入，
        // 得靠手机看到广播主动连回来，走服务端那条已经验证可用的路。
        AppLog.i(TAG, "beaconPlan: kind=$kind external=${settings.externalBluetooth}")
        if (kind == Kind.MANUAL) {
            AppLog.i(TAG, "beaconPlan: 扫码（开始连接）不发广播，手机按二维码里的地址直接连")
            return null
        }
        if (kind == Kind.RECONNECT && !settings.externalBluetooth) return null
        val missing = WirelessPermissions.advertise(Build.VERSION.SDK_INT).filterNot { granted(it) }
        AppLog.i(TAG, "beaconPlan: missing=$missing")
        if (missing.isNotEmpty()) {
            AppLog.i(TAG, "没有蓝牙广播权限，这次不发广播（${if (kind == Kind.AUTO) "不进入等待" else "只能扫码"}）")
            return null
        }
        // 外置蓝牙：广播由 USB dongle 自己发（实测 CSR8510 支持 LE 广播，HCI 命令直发）。
        // 广播地址 = dongle 公共地址 = FE35 服务地址，手机按广播地址连回来落在同一块芯片上 ——
        // 不存在系统蓝牙那条路径「广播地址和服务地址对不上」的死结。dongle 没有 GATT 服务端，
        // gatt 置 false：状态机只管广播。系统蓝牙的半开状态、BleBeacon.support 全都不再看。
        if (settings.externalBluetooth) {
            AppLog.i(TAG, "外置蓝牙模式：广播由 dongle 发（地址与 FE35 服务同一块芯片），不开系统 GATT")
            return ReconnectBeacon.Options(
                gatt = false,
                republishMillis = wirelessPrefs.republishSeconds * 1000L,
            )
        }
        val support = BleBeacon.support(adapter ?: return null)
        if (support !is BleBeacon.Support.Available) {
            // 内置蓝牙：support 说不支持就不发（历史行为不变）。
            AppLog.w(TAG, "这台车机发不了 BLE 广播：$support，已配对的手机不能自动回连，只能扫码")
            return null
        }
        return ReconnectBeacon.Options(
            gatt = wirelessPrefs.gattServer,
            republishMillis = wirelessPrefs.republishSeconds * 1000L,
        )
    }

    // ---------------------------------------------------------------- 自动连接手机

    /** dongle 就绪了：把启动期留下的暂态提示清掉、空闲说明重算（界面刷新之外唯一会在这时触发的钩子）。 */
    fun onExternalBluetoothReady() = post { refreshIdleStatus("外置蓝牙就绪") }

    /** 更新空闲时的一行说明（「自动连接手机」能不能起作用）；没有连接时退出前台。 */
    private fun refreshIdleStatus(why: String) {
        // 外置蓝牙后来就绪了：把 dongle 未就绪时留下的过期提示清掉（「去填写蓝牙地址」在外置模式下不该出现）。
        val notice = state.value.notice
        if (settings.externalBluetooth && externalBluetoothAddress() != null &&
            (notice is WirelessNotice.BluetoothAddressMissing || notice is WirelessNotice.ExternalBluetoothStarting)
        ) {
            AppLog.i(TAG, "外置蓝牙已就绪（$why），清掉过期的蓝牙地址提示")
            apply(WirelessSignal.NoticeCleared)
        }
        if (attempt != null) return
        lastWiredActive = wiredActive()
        var hold = ReconnectPolicy.hold(reconnectConditions())
        if (hold == AutoHold.READY && userStopped) hold = AutoHold.PAUSED_BY_USER
        if (hold != state.value.autoHold) AppLog.i(TAG, "自动连接手机（$why）：$hold")
        setAutoHold(hold)
        releaseForeground()
    }

    /**
     * 界面在前台时按「自动连接手机」的模式自动来一次：
     * - 车机客户端模式（[AutoConnectMode.CLIENT]）：拨最近连成功的那台（[dialFromUi]）；
     * - BLE 广播（[AutoConnectMode.BEACON]）：进入等待，发广播等已配对的手机自己连上来（[begin] 的 Kind.AUTO）；
     * - 关闭：什么都不做。
     */
    private fun autoConnectFromUi(why: String) {
        refreshIdleStatus(why)
        if (attempt != null || waitingForUi || wirelessPrefs.wiredOnly) return
        when (effectiveAutoConnectMode()) {
            AutoConnectMode.CLIENT -> dialFromUi(why)
            AutoConnectMode.BEACON -> waitForBeacon(why)
            AutoConnectMode.OFF, AutoConnectMode.AUTO -> Unit
        }
    }

    /**
     * BLE 广播模式：进入等待，发广播、开蓝牙监听，等已配对的手机自己连上来。用户点过停止就不再自动进（和拨手机一致），
     * 手机蓝牙重新连上车机时由 [onPhoneBluetooth] 那条路恢复。
     */
    private fun waitForBeacon(why: String) {
        if (userStopped) {
            AppLog.i(TAG, "点过停止，回到界面不自动进入等待（$why）")
            return
        }
        if (wirelessPrefs.knownPhones.isEmpty()) {
            AppLog.i(TAG, "还没有用无线连成功过的手机，不进入等待（$why）")
            return
        }
        if (wiredActive()) {
            AppLog.i(TAG, "有线连接在进行，不进入等待（$why）")
            return
        }
        AppLog.i(TAG, "按 BLE 广播模式进入等待（$why）")
        begin(Kind.AUTO)
    }

    /**
     * 真正要走的自动连接模式：设置里选了「自动」时按车机能不能发 BLE 广播分流（支持就发广播，不支持就走车机客户端模式）。
     */
    private fun effectiveAutoConnectMode(): AutoConnectMode {
        val mode = wirelessPrefs.autoConnectMode
        if (mode != AutoConnectMode.AUTO) return mode
        val adapter = BluetoothStatus.adapter(app)
        val supported = BleBeacon.support(adapter) is BleBeacon.Support.Available
        val resolved = AutoConnectMode.resolve(mode, supported)
        if (resolved == AutoConnectMode.CLIENT) {
            AppLog.i(TAG, "自动连接手机选的是「自动」：这台车机发不了 BLE 广播，改走车机客户端模式")
        }
        return resolved
    }

    /**
     * 车机客户端模式：拨最近连成功的那台。应用启动、回到前台就拨（这是「自动连接手机」的主触发点，不看手机蓝牙连没连着车机：
     * 车机拨号本身就会建蓝牙链路，手机不在旁边就只是连不上）。手机蓝牙查得到没连着、而且有线正在用时让给有线。
     */
    private fun dialFromUi(why: String) {
        refreshIdleStatus(why)
        if (attempt != null || waitingForUi || !wirelessPrefs.connectOnBluetooth || wirelessPrefs.wiredOnly) return
        if (userStopped) {
            AppLog.i(TAG, "点过停止，回到界面不自动拨；手机蓝牙重新连上车机时再拨（$why）")
            return
        }
        val last = wirelessPrefs.lastPhone ?: return
        // 外置蓝牙：手机连的是 dongle，内置蓝牙的 isConnected 不作为拨号条件，按外置地址直接拨。
        val connected = if (settings.externalBluetooth) true
        else BluetoothStatus.adapter(app)?.let { phoneConnected(it, last) }
        if (connected == null && wiredActive()) {
            AppLog.i(TAG, "查不到手机蓝牙连没连着、有线在进行：不拨（$why）")
            return
        }
        if (connected == false) {
            // 手机蓝牙没连着车机也照拨：车主刚上车时手机可能还没连上蓝牙，先拨就能抢在前面连好。
            AppLog.i(TAG, "最近那台手机的蓝牙没连着车机，仍按设置去拨（$why）")
        }
        when (val decision = triggers.onUiShown(last, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
            is ReconnectTriggers.Decision.Dial ->
                beginReconnect(decision.address, "$why（手机蓝牙${if (connected == true) "连着" else "连没连着查不到"}）", preemptWired = connected == true)
            is ReconnectTriggers.Decision.Skip -> AppLog.i(TAG, "不自动拨（$why）：${decision.reason}")
        }
    }

    private fun onPhoneBluetoothConnected(address: String) {
        AppLog.i(TAG, "手机蓝牙连上了车机（${MacText.mask(address)}）")
        // 车机客户端模式（默认）：车机主动拨这台手机。BLE 广播模式：不发拨号，等手机按广播自己连上来。
        if (effectiveAutoConnectMode() == AutoConnectMode.BEACON) {
            AppLog.i(TAG, "BLE 广播模式：不拨号，等手机按广播自己连上来")
            if (attempt == null && !waitingForUi) waitForBeacon("手机蓝牙连上了")
            return
        }
        when (val decision = triggers.onBluetoothConnected(address, wirelessPrefs.knownPhones, SystemClock.elapsedRealtime())) {
            is ReconnectTriggers.Decision.Dial -> beginReconnect(decision.address, "手机蓝牙连上了", preemptWired = true)
            is ReconnectTriggers.Decision.Skip -> AppLog.i(TAG, "手机蓝牙连上了，不拨：${decision.reason}")
        }
    }

    private fun onPhoneBluetoothDisconnected(address: String) {
        triggers.onBluetoothDisconnected(address)
        // 认识的手机蓝牙断开：点过的停止只管到这次蓝牙连接为止。
        if (userStopped && wirelessPrefs.knownPhones.any { it.equals(address, ignoreCase = true) }) {
            userStopped = false
            refreshIdleStatus("手机蓝牙断开了")
        }
    }

    /**
     * 车机主动回连（任意线程）：马上拨蓝牙地址为 [address] 的手机，不看「自动连接手机」开关和记录。给调试入口用；
     * 真的拨出去了同样计入冷却和这次蓝牙连接（[ReconnectTriggers.commitDial]，在 [begin] 里记）。
     */
    fun reconnectPhone(address: String, why: String) = post {
        beginReconnect(address, why, preemptWired = true)
    }

    /**
     * 拨 [address]：先判前置条件（不满足只在界面上一行说明，不弹界面），有线在等插线时按 [preemptWired] 请它让出，
     * 界面不在前台先带到前台、等 [SURFACE_WAIT_MS] 后确认界面真出来了再拨（出不来就不拨：开不了热点，拨了也白拨、手机还会记一次失败）。
     * [resumeWiredAfter]：有线是为这次让出来的，这次没拨成、或连接结束后让有线回到等插线。
     * 真的开始拨了才记进拨号规则（[begin] 里 [ReconnectTriggers.commitDial]），没拨成不占名额。
     */
    private fun beginReconnect(address: String, why: String, preemptWired: Boolean, resumeWiredAfter: Boolean = false) {
        fun giveUp() {
            if (resumeWiredAfter) {
                AppLog.i(TAG, "这次没拨成，让有线回到等插线")
                resumeWiredWaiting()
            }
        }
        if (attempt != null || waitingForUi) {
            AppLog.i(TAG, "已经有连接在进行或在等界面，不拨手机（$why）")
            return
        }
        val hold = ReconnectPolicy.hold(reconnectConditions(forDial = true)).takeUnless { it == AutoHold.READY }
        if (hold != null) {
            AppLog.i(TAG, "不拨手机（$why）：$hold")
            setAutoHold(hold)
            return giveUp()
        }
        if (wiredActive()) {
            if (preemptWired && wiredWaitingForPhone()) {
                AppLog.i(TAG, "有线在等插线：请它先停下，改为车机主动拨手机（$why）")
                pendingAfterWired = PendingReconnect(address, why)
                stopWiredWaiting()
            } else {
                AppLog.i(TAG, "有线连接在进行，不拨手机（$why）")
                setAutoHold(AutoHold.WIRED_ACTIVE)
            }
            return
        }
        if (phoneOnCable()) {
            AppLog.i(TAG, "手机插着数据线，有线优先，不拨手机（$why）")
            return giveUp()
        }
        val adapter = BluetoothStatus.adapter(app)
        // 外置蓝牙走自己的 dongle，不需要系统的 BluetoothAdapter，也不看它开没开。
        if (adapter == null && !settings.externalBluetooth) {
            AppLog.i(TAG, "车机没有蓝牙，不拨（$why）")
            return giveUp()
        }
        // 读不到手机蓝牙名也照拨：这个名字只是请手机开认证子通道时带的业务标签，空的就按地址编一个。
        // 以前读不到就放弃，在「没配对过、也读不到名字」的车机上等于永远拨不出去（被禁了服务端的车机就彻底连不上）。
        val name = BluetoothChannel.phoneName(app, address) ?: fallbackPhoneName(address)
        cancelAutoRetry()
        val target = ReconnectTarget(address, name)
        if (!surfaceUi(why)) {
            AppLog.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why")
            begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
            if (attempt == null) giveUp()
            return
        }
        AppLog.i(TAG, "车机主动拨手机（${MacText.mask(address)}）：$why；界面带到前台 $SURFACE_WAIT_MS 毫秒后再拨")
        waitingForUi = true
        handler.postDelayed({
            waitingForUi = false
            when {
                attempt != null -> AppLog.i(TAG, "等界面时已经有连接在进行，不拨了")
                !uiVisible() -> {
                    AppLog.i(TAG, "界面没能打开（多半缺悬浮窗权限或被系统拦了），这次不拨：开不了热点")
                    setAutoHold(AutoHold.UI_NOT_SHOWN)
                    giveUp()
                }
                else -> {
                    begin(Kind.RECONNECT, reconnect = target, resumeWiredAfter = resumeWiredAfter)
                    if (attempt == null) giveUp()
                }
            }
            syncHotspotStandby()
        }, SURFACE_WAIT_MS)
    }

    private fun uiVisible(): Boolean = (app as? OpenHcApp)?.uiVisibility?.visible != false

    /**
     * 车机主动回连前把界面带到前台；界面已经在前台返回 false，否则发出打开请求后返回 true。
     *
     * 一是车主要看到投屏；二是安卓 10 起定位权限是「使用期间允许」，只有界面在前台才算数（前台服务不算），
     * 界面不在前台时系统不让开热点（2026-11-22 实车：手机蓝牙连上触发、界面在后台，认证通过后开热点被拒
     * 「does not have Coarse/Fine Location permission」）。安卓 10 起后台打开界面要悬浮窗权限，没有时请求不报错、界面不出来。
     */
    private fun surfaceUi(why: String): Boolean {
        if (uiVisible()) return false
        AppLog.i(
            TAG,
            "车机主动回连：界面不在前台，先带到前台（$why）" + if (overlayGranted()) "" else "；没有悬浮窗权限，多半被系统拦下",
        )
        try {
            app.startActivity(BootStart.surfaceIntent(app))
        } catch (e: RuntimeException) {
            AppLog.w(TAG, "带不到前台：${e.javaClass.simpleName}：${e.message}")
        }
        return true
    }

    private fun overlayGranted(): Boolean = !BootStartPolicy.overlayRequired(Build.VERSION.SDK_INT) || BootStart.canDrawOverlays(app)

    /**
     * 读不到手机蓝牙名时的占位标签：拿地址末两段编一个，同一次连接里稳定、写进日志能对上是哪台手机。
     * 手机那边只把它当业务标签回带（实车只验证过和手机蓝牙名一致的情况），不是空串就行。
     */
    private fun fallbackPhoneName(address: String): String {
        val tail = address.replace(":", "").replace("-", "").takeLast(4).uppercase()
        AppLog.i(TAG, "读不到手机蓝牙名，用占位标签 Phone-$tail（${MacText.mask(address)}）")
        return "Phone-$tail"
    }

    private fun phoneConnected(adapter: BluetoothAdapter, address: String): Boolean? = try {
        val device = adapter.getRemoteDevice(address)
        (android.bluetooth.BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as? Boolean).also {
            AppLog.i(TAG, "手机蓝牙连着车机：$it（${MacText.mask(address)}）")
        }
    } catch (e: Exception) {
        AppLog.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
        null
    } catch (e: RuntimeException) {
        AppLog.i(TAG, "查不到手机蓝牙连没连着（${e.javaClass.simpleName}）")
        null
    }

    /**
     * 清单里「手机蓝牙连上」的入口：开关开着、没开只用数据线连接时启用。
     *
     * 外置蓝牙模式下**不用**这个入口：手机连的是 dongle，系统蓝牙的 ACL 广播和这条链路无关，
     * 开着只会让系统蓝牙上别的连接也来触发自动拨号。改由 dongle 自己报事件
     * （[io.github.gcbond.openhc.usb.UsbBluetooth.linkListener]）。
     */
    private fun syncBluetoothReceiver() {
        val listens = BluetoothTrigger.listens(wirelessPrefs.connectOnBluetooth, wirelessPrefs.wiredOnly)
        BluetoothConnectionReceiver.sync(app, listens && !settings.externalBluetooth)
    }

    /**
     * 判断「自动连接手机」时的条件快照。[forDial]：马上要拨（触发规则已经定了拨谁），不再看开关、记录和悬浮窗（悬浮窗另看界面出没出来），
     * 有线在进行另外处理。
     */
    /**
     * 设置里开了「使用外置蓝牙」、并且这条栈已经就绪时返回它；否则 null（退回系统蓝牙）。
     *
     * 两个条件缺一不可：开关关掉时必须真的把系统蓝牙还回去，不能因为栈还活着就继续用 dongle。
     */
    private fun externalBluetoothHost(): UsbBtHost? =
        if (settings.externalBluetooth) UsbBluetooth.ready() else null

    /** 同上，只要地址：二维码、握手、认证都用 dongle 的地址。 */
    private fun externalBluetoothAddress(): String? =
        externalBluetoothHost()?.let { UsbBluetooth.bdAddress }

    /** 给界面用：现在蓝牙这一段是不是 dongle 在接管。 */
    fun isUsingExternalBluetooth(): Boolean = externalBluetoothHost() != null

    private fun reconnectConditions(forDial: Boolean = false): ReconnectPolicy.Conditions {
        val sdk = Build.VERSION.SDK_INT
        // 车机蓝牙地址和「蓝牙通不通」都由通道抽象给：外置模式问 dongle，系统模式问系统蓝牙。
        val address = BluetoothChannel.address(app)
        return ReconnectPolicy.Conditions(
            enabled = forDial || wirelessPrefs.connectOnBluetooth,
            wiredOnly = wirelessPrefs.wiredOnly,
            wiredActive = !forDial && wiredActive(),
            hotspotSupported = WirelessNetworkPlan.hotspotSupported(sdk),
            identityLoaded = IdentityLoader.load(app) is IdentityLoader.Result.Loaded,
            // 外置模式且 dongle 还没就绪：暂态，显示「外置蓝牙还没就绪」而不是叫车主去填地址。
            externalBluetoothStarting = settings.externalBluetooth && !UsbBluetooth.isReady(),
            bluetoothAddressKnown = address != null,
            // 外置 dongle 接管时，手机连的是它，车机自带蓝牙开不开都不影响——
            // 这里再按系统状态判，会让「快速连接」在系统蓝牙关着时直接被判成 BLUETOOTH_OFF。
            bluetoothOn = BluetoothChannel.systemBluetoothUsable(app),
            permissionsGranted = WirelessPermissions.missing(sdk) { granted(it) }.isEmpty(),
            knownPhones = if (forDial) 1 else wirelessPrefs.knownPhones.size,
            overlayGranted = forDial || overlayGranted(),
        )
    }

    private fun cancelAutoRetry() {
        val retry = autoRetry ?: return
        handler.removeCallbacks(retry)
        autoRetry = null
        autoRetryPending = false
    }

    private fun setAutoHold(hold: AutoHold?) {
        apply(WirelessSignal.AutoHoldChanged(hold))
    }

    /** 这次连接还在等手机经蓝牙连上（没在收尾）。 */
    private fun isWaiting(current: Attempt): Boolean = !current.phoneSeen && !current.tearingDown

    /** 让出还在等手机的无线连接：默认只让自动进入的等回连，[anyKind] 时扫码等待、车机在拨也让；让了返回 true。 */
    private fun yieldWaiting(why: String, anyKind: Boolean = false): Boolean {
        val current = attempt ?: return false
        if (!anyKind && current.kind != Kind.AUTO) return false
        if (!isWaiting(current)) return false
        AppLog.i(TAG, "$why，停止第 ${current.id} 次无线连接（${current.kind}，手机还没连上），让给有线")
        current.stopReason = StopReason.YIELD
        current.causes.onUserStop()
        apply(WirelessSignal.StopRequested)
        teardown(current)
        return true
    }

    /** 下一个广播序列号。 */
    private fun nextBeaconSequence(): Int {
        beaconSequence = BleAdvertisement.nextSequence(beaconSequence)
        return beaconSequence
    }

    // ---------------------------------------------------------------- 一次连接

    /** 这次连接是怎么开始的。 */
    private enum class Kind {
        /** 用户点了开始（或清除配对记录后重新开始）。 */
        MANUAL,

        /** 自动进入的「等已配对的手机回连」。 */
        AUTO,

        /** 车机主动回连：车机去拨已配对的手机（手机蓝牙连上车机时、或调试入口），不发广播、不出二维码。 */
        RECONNECT,
    }

    /** 车机主动回连要拨的手机：蓝牙地址和设备名（请手机开认证子通道时的业务标签）。 */
    private class ReconnectTarget(val address: String, val name: String)

    /** 有线在等插线时来了要拨的手机：等有线停好后再拨。 */
    private class PendingReconnect(val address: String, val why: String)

    /** 本机为什么停掉这次连接（会话自己结束的为 null）。决定之后自动回连多久再来。 */
    private enum class StopReason {
        USER,

        /** 让给有线。 */
        YIELD,

        /** 按新设置重开等待。 */
        RESTART,

        /** 关掉了自动回连。 */
        AUTO_OFF,

        /** 前台服务起不来或被系统结束：等界面回到前台再试。 */
        SERVICE_GONE,
    }

    private inner class Attempt(
        val id: Int,
        val kind: Kind,
        config: WirelessReceiverConfig,
        /**
         * 系统蓝牙适配器。外置模式走 dongle 自建协议栈，用不到它，可能为 null。
         * 只有退回系统蓝牙那条路（[openRfcomm] / [dialRfcomm] 的 else 分支）才用它。
         */
        adapter: BluetoothAdapter?,
        host: HostIdentity,
        beaconOptions: ReconnectBeacon.Options?,
        /** 这次等待是这台手机的经典蓝牙连上才开始的（地址），其他为 null。 */
        val bluetoothTrigger: String?,
        /** 车机主动回连的目标（[Kind.RECONNECT]），其他为 null。 */
        val reconnect: ReconnectTarget?,
        /** 有线是为这次让出来的：结束后让有线回到等插线。 */
        val resumeWiredAfter: Boolean = false,
        /** 扫码等待时同时由车机去拨的手机（[Kind.MANUAL] 点「开始」时），其他为 null。 */
        val dial: ReconnectTarget? = null,
        /** 这次不开本地热点，改建 WiFi 直连组（设置里「无线方式」选了直连）。 */
        val directGroup: Boolean = false,
        /** 这次不开本地热点，用车主已经打开的车机自带热点（设置里选了「车机自带热点」）。 */
        val carHotspot: CarHotspotSettings? = null,
    ) {
        /** 投屏开始过。 */
        var projected = false

        /** 这次连的手机的蓝牙地址：主动回连时是拨的那台，扫码时手机经蓝牙连上来才知道；投屏开始后记进「连成功过的手机」。 */
        var phoneAddress: String? = reconnect?.address

        /** 是否“中转手机”模式：本机不解码/不放音，音视频经 TCP 转发给车机瘦客户端。 */
        val relayEnabled = RelayPreferences(app).isRelay

        /** 中转服务端：车机瘦客户端连进来，收输入、发音视频；非中转模式为 null。 */
        val relayServer: RelayServer? = if (relayEnabled) {
            RelayServer(
                RelayPreferences(app).port,
                onInput = { input -> sendInput(input) },
                onControl = { cmd ->
                    if (cmd == io.github.gcbond.openhc.relay.RelayProtocol.CTRL_STOP) this@WirelessController.stop()
                },
                log = { msg -> AppLog.i(TAG, "[relay] $msg") },
            )
        } else null
        private val remoteVideoSink = relayServer?.let { s -> RemoteVideoSink { bytes, ptsUs -> s.sendVideo(bytes, ptsUs) } }
        private val remoteAudioSink = relayServer?.let { s -> RemoteAudioSink { p -> s.sendAudio(p) } }

        val sink = ForwardingSink().also { if (relayEnabled) it.target = remoteVideoSink }
        val startedAt = SystemClock.elapsedRealtime()

        /** 车机媒体键的去处（[MediaKeys]）：按键在主线程上转进来，投到协议线程上经桥接发给手机。 */
        val keys = MediaKeys.Target("无线 #$id") { key ->
            if (!tearingDown) runner.submit { MediaKeys.sendNow("无线 #$id", key, bridge::sendInput) }
        }
        val mediaKeysDeclared = config.mediaKeyInput

        /** 解码器选项（上屏节拍、解码方式）：建 Attempt 时读一次设置，和有线一致。 */
        val videoOptions: VideoDecoder.Options = VideoPreferences(app).decoderOptions()

        /**
         * 声音出口：音频回调在协议线程上，收尾时在执行器停下之后关。日志里的连接编号加上偏移，和有线的区分开。
         * 车机这边的焦点变化投到协议线程上经桥接发给手机。
         */
        val audio: AudioOutput? = if (relayEnabled) null else AudioOutput(
            app, AUDIO_ID_BASE + id,
            wireless = true,
            mediaFocusChanged = { held -> MediaKeys.mediaFocus(keys, held) },
        ) { change -> runner.submit { bridge.sendAudioFocus(change) } }

        /** 车机麦克风入口：采到的声音投到协议线程上送给手机；收尾时在执行器停下之后关。 */
        val mic: MicInput = MicInput(app, AUDIO_ID_BASE + id)
        private val audioListener: AudioStreamListener = audio ?: remoteAudioSink ?: AudioStreamListener.NONE
        val session: WirelessReceiverSession = WirelessReceiverSession(config, sink, audioListener, mic)

        private val results = RunnerResults()
        val executor = WirelessPlatformExecutor(
            // 设置里开了「使用外置蓝牙」并且 dongle 已经在跑时，走自建协议栈（系统蓝牙是厂商私有的，
            // 应用层开不了监听）；没开 / 没插 / 没起来时退回系统蓝牙，原厂路径不受影响。
            openRfcomm = { name, uuid, events ->
                val usb = externalBluetoothHost()
                if (usb != null) {
                    AppLog.i(TAG, "[$id] 蓝牙监听走外置 USB dongle")
                    usb.openRfcomm(name, uuid, events)
                } else {
                    RfcommServer(requireNotNull(adapter) { "系统蓝牙适配器不可用" }, name, uuid, events, "OpenHC-Rfcomm-$id")
                }
            },
            dialRfcomm = { address, uuid, channel, secure, events ->
                // 调试开关（正式包恒为空）：指定通道号就跳过 SDP 直连，指定加密就走加密链路。
                // 只管控制通道（channel == null 的那次拨号）：认证子通道的通道号是手机在应答里给的，不能被盖掉。
                val dialChannel = if (channel == null) DebugOverrides.forceDialChannel else channel
                var dialSecure = secure || DebugOverrides.forceSecureDial
                val byChannel = dialChannel.takeUnless { DebugOverrides.forceRfcommSdp }
                if (channel != null && byChannel == null) AppLog.i(TAG, "[$id] 调试开关：认证子通道改按 SDP 查")
                if (dialChannel != channel) AppLog.i(TAG, "[$id] 调试开关：按通道 ${dialChannel ?: "SDP"} 拨打手机")
                val usb = externalBluetoothHost()
                if (usb != null) {
                    // 外置 dongle（CSR8510 自建 HCI 栈）必须走加密链路。
                    //
                    // 手机（华为等走 Simple Pairing/SM4 的）在 RFCOMM 服务端收到 SABM 时，会先查这条链路的
                    // 安全状态：authenticated 且 encrypted 才回 UA；没加密就既不回 UA 也不回 DM，
                    // 一直等到超时，最后以「Authentication Failure」拆链（AOSP btm_sec_l2cap_access_req
                    // 的 responder 分支会打印 "peer should have initiated security process by now"）。
                    // 实测：不加密 → 通道始终打不开；加密 → 手机立刻回 UA，RFCOMM 通道正常建立。
                    // 内置蓝牙（系统协议栈）保持原来的口径：先试不加密，握手超时再换加密重试一次。
                    if (!dialSecure) {
                        dialSecure = true
                        AppLog.i(TAG, "[$id] 外置蓝牙：改走加密链路（手机要求 authenticated + encrypted 才回 UA）")
                    }
                }
                if (dialSecure != secure) AppLog.i(TAG, "[$id] 调试开关：走加密链路")
                if (usb != null) {
                    AppLog.i(TAG, "[$id] 主动回连走外置 USB dongle")
                    usb.dialRfcomm(address, uuid, byChannel, dialSecure, object : UsbBtHost.DialEvents {
                        override fun onConnected() = events.onConnected()
                        override fun onConnectFailed(message: String) = events.onConnectFailed(message)
                        override fun onData(data: ByteArray) = events.onData(data)
                        override fun onClosed() = events.onClosed()
                        override fun onConnectionError(message: String) = events.onConnectionError(message)
                        override fun onNote(message: String) = events.onNote(message)
                    })
                } else {
                    RfcommClient(
                        requireNotNull(adapter) { "系统蓝牙适配器不可用" },
                        address, uuid, events, "OpenHC-Wireless-$id-dial", byChannel, dialSecure,
                    )
                }
            },
            // 会话在手机认证通过后才要热点；无线开着时热点已经先开好留着，这里直接接手。之前排的「恢复车机 WiFi」作废。
            startHotspot = { events ->
                val car = carHotspot
                if (car != null) {
                    // 车机自带热点是车主开的：不开本地热点，也不排「恢复车机 WiFi」。
                    CarHotspot(app, car, events) { AppLog.i(TAG, "[$id] 车机热点：$it") }
                } else {
                    // 收尾已经开始（停止之前排着的认证通过才走到这里）：别把收尾马上要排的复查取消掉。
                    if (!tearingDown) wifiRestore.onHotspotRequested()
                    LocalHotspotOwner.get(app).create(events) { AppLog.i(TAG, "[$id] 热点：$it") }
                }
            },
            // 直连：不开热点、不动车机自己的 WiFi，所以也不排「恢复车机 WiFi」。
            directFactory = { events -> WifiDirectGroupOwner(app, events) { AppLog.i(TAG, "[$id] 直连：$it") } },
            useDirect = directGroup,
            results = results,
            onEvent = { event -> onWirelessEvent(this, event) },
            log = { AppLog.i(TAG, "[$id] $it") },
        )
        val bridge: WirelessRunnerBridge = WirelessRunnerBridge(session, startAction()) {
            output -> executor.execute(output)
        }
        val runner: SocketRunner = SocketRunner(
            bridge,
            { event -> onProtocolEvent(this, event) },
            SocketRunner.Options(threadName = "OpenHC-Wireless-$id", log = { AppLog.i(TAG, "[$id] 执行器：$it") }),
        )
        init {
            mic.attach { bytes, done ->
                runner.submit { now ->
                    done()
                    bridge.sendMicAudio(bytes, 0, bytes.size, now)
                }
            }
        }
        val causes = WirelessEndTracker()
        var touchNegotiated = false
        var keyNegotiated = false
        @Volatile
        var tearingDown = false
        var finished = false

        /** 手机经蓝牙连上过。 */
        var phoneSeen = false
        var stopReason: StopReason? = null

        /** BLE 广播和 GATT 服务端；这次不发广播为 null。只在调度线程上用。 */
        val beacon: ReconnectBeacon? = beaconOptions?.let { options ->
            ReconnectBeacon(
                context = app,
                adapter = adapter,
                host = host,
                options = options,
                sequence = { nextBeaconSequence() },
                handler = handler,
                onStatus = { status -> onBeaconStatus(this, status) },
                log = { AppLog.i(TAG, "[$id] 广播：$it") },
                // 外置模式：广播走 dongle 的 HCI 命令；内置模式 null，照走系统蓝牙。
                dongle = if (settings.externalBluetooth) {
                    object : ReconnectBeacon.DongleAdvertising {
                        override fun start(advData: ByteArray): Boolean = UsbBluetooth.startAdvertising(advData)
                        override fun stop() {
                            UsbBluetooth.stopAdvertising()
                        }
                    }
                } else {
                    null
                },
            )
        }

        /** 协议线程建、调度线程收尾时关。 */
        @Volatile
        var videoDecoder: VideoDecoder? = null

        @Volatile
        var inputReady = false

        init {
            results.runner = runner
            results.bridge = bridge
            bridge.attach(runner)
            // 按通道号直连并且握手成了：记住这个通道号，下次回连直接连它，省掉从 30 往下逐个试。
            val settings = AppSettings(app)
            session.onControlChannelWorked = { address, channel -> settings.rememberControlChannel(address, channel) }
        }
    }

    /** 视频回调的转接：解码器要等协商出参数才建，建好前到的帧丢掉（第一帧总在 PLAY 之后）。 */
    /** 这次的启动动作：主动回连（带上次记住的通道号）、边等扫码边拨，或者只等手机连进来。 */
    private fun Attempt.startAction(): (Long) -> List<WirelessOutput> {
        val target = reconnect
        if (target != null) {
            val remembered = AppSettings(app).rememberedControlChannel(target.address)
            return { now -> session.startReconnect(target.address, target.name, now, remembered) }
        }
        val dialTarget = dial
        if (dialTarget != null) {
            return { now -> session.startWithDial(dialTarget.address, dialTarget.name, now) }
        }
        return session::start
    }

    private class ForwardingSink : AccessUnitSink {
        @Volatile
        var target: AccessUnitSink? = null

        override fun onAccessUnit(unit: AccessUnit) {
            target?.onAccessUnit(unit)
        }
    }

    /** 会话事件（TCP 段与认证），在协议线程上。 */
    private fun onProtocolEvent(current: Attempt, event: SessionEvent) {
        if (event is SessionEvent.Diagnostic) {
            AppLog.d(TAG, "[${current.id}] $event")
            // DMSDP 层的诊断（手机回了什么、没认出来的消息、SETUP 应答原文）必须落盘：
            // 车机读不到 logcat，只有写进诊断文件用户才能发出来。其它层的诊断量大、多为过程噪声，
            // 仍旧只进 logcat。
            // 例外是 NEARBY 层（蓝牙控制通道）：安卓 4.4 车机上出现过「连得上、握手一个字节不回」，
            // 这一层的收发明细是唯一能分清原因的现场，量也不大（一条连接几行），一起落盘。
            if (event.layer == SessionLayer.DMSDP || event.layer == SessionLayer.NEARBY) {
                DiagnosticLog.log(TAG, "[${current.id}] $event")
            }
        } else {
            AppLog.i(TAG, "[${current.id}] $event")
            DiagnosticLog.log(TAG, "[${current.id}] $event")
        }
        // 在协议线程上同步建好解码器：之后的帧也在这个线程上送，保证第一帧到时解码器已经接上。
        if (event is SessionEvent.VideoNegotiated) prepareDecoder(current, event.video)
        // 回车机桌面（点「车机」图标）：在协议线程上直接投给界面层，不等调度线程。
        if (event is SessionEvent.DeviceSessionReady) CarHome.onDeviceSessionReady()
        if (event is SessionEvent.ProjectionPaused) {
            // 点「车机」图标：中转模式让接收端回桌面（本机保持中转），本机直接投屏时才自己回桌面。
            if (current.relayEnabled) {
                CarHome.onProjectionPaused("无线 #${current.id}") {
                    // 双通道：即时帧 + 每秒轮询的序号（连接关闭时帧可能丢，序号由接收端轮询兜底）。
                    io.github.gcbond.openhc.relay.RelayHomeSignal.bump()
                    current.relayServer?.sendControl(io.github.gcbond.openhc.relay.RelayProtocol.CMD_REMOTE_HOME)
                }
            } else {
                CarHome.onProjectionPaused("无线 #${current.id}")
            }
        }
        post { onSessionEvent(current, event) }
    }

    /** 无线事件，在协议线程上（经执行器转来）。 */
    private fun onWirelessEvent(current: Attempt, event: WirelessEvent) {
        AppLog.i(TAG, "[${current.id}] $event")
        DiagnosticLog.log(TAG, "[${current.id}] $event")
        // 结束原因按发生的先后记，不等调度线程排到。
        if (event is WirelessEvent.Ended) current.causes.onSessionEnded(event.reason)
        post {
            if (current !== attempt || current.finished) return@post
            when (event) {
                // 蓝牙控制监听开好了，手机连上来有地方接：这时才挂 GATT、发广播。
                is WirelessEvent.PairingReady -> current.beacon?.onListenerReady()
                is WirelessEvent.PhoneBluetoothConnected -> {
                    current.phoneSeen = true
                    current.phoneAddress = event.address
                    current.beacon?.stop("手机经蓝牙连上了")
                }
                is WirelessEvent.RememberedChannelStale -> {
                    // 手机端 App 重启过、通道号变了，或者撞上的是系统服务通道：忘掉，等这次连上后重新记。
                    AppLog.i(TAG, "[${current.id}] 记住的通道 ${event.channel} 已失效，忘掉它")
                    AppSettings(app).forgetControlChannel(event.address)
                }
                is WirelessEvent.Ended -> current.beacon?.stop("连接结束")
                else -> Unit
            }
            apply(WirelessSignal.Wireless(event))
            if (event is WirelessEvent.Ended) {
                if (current.tearingDown) maybeFinish(current) else teardown(current)
            }
        }
    }

    /** 广播的情况（调度线程上，ReconnectBeacon 回调）。 */
    private fun onBeaconStatus(current: Attempt, status: BeaconStatus) {
        if (current !== attempt || current.finished) return
        if (status is BeaconStatus.Failed) AppLog.w(TAG, "[${current.id}] 广播发不了：${status.reason}，已配对的手机不能自动回连，只能扫码")
        apply(WirelessSignal.Beacon(status))
    }

    private fun onSessionEvent(current: Attempt, event: SessionEvent) {
        if (current !== attempt || current.finished) return
        apply(WirelessSignal.Session(event))
        when (event) {
            // 投屏开始了才算连成功：记下这台手机，之后「自动连接手机」就会拨它。
            is SessionEvent.VideoStarted -> {
                current.projected = true
                current.phoneAddress?.let { address ->
                    if (wirelessPrefs.rememberPhone(address)) AppLog.i(TAG, "记下连成功的手机（${MacText.mask(address)}），之后会自动连它")
                }
            }
            is SessionEvent.VideoNegotiated -> {
                current.touchNegotiated = event.video.touchInput
                current.keyNegotiated = event.video.keyInput
                MediaKeys.negotiated(current.keys, current.mediaKeysDeclared, event.video.keyInput)
            }
            // PLAY 只在回控连上后才发：手机接受了 PLAY，回控就绪。
            SessionEvent.PlayAccepted -> {
                current.inputReady = current.touchNegotiated && !current.tearingDown
                if (current.keyNegotiated && !current.tearingDown) MediaKeys.ready(app, current.keys)
            }
            else -> Unit
        }
    }

    private fun prepareDecoder(current: Attempt, video: VideoParameters) {
        // 中转模式：本机不解码，视频帧已在 [ForwardingSink] 旁路给车机，这里什么都不建。
        if (current.relayEnabled) return
        val decoder = current.videoDecoder ?: VideoDecoder(DecoderListener(current.id), current.videoOptions).also {
            current.videoDecoder = it
            current.sink.target = it
            mutableDecoder.value = it
        }
        // 有视频流了：让音频改用薄缓冲。视频解码到上屏只要 13ms，音频厚缓冲却要 1000ms，
        // 差一秒就是音画不同步（实测安卓 9 车机播视频时很明显）。
        current.audio?.onVideoActive(true)
        decoder.prepare(video.width, video.height, video.fps)
    }

    private inner class DecoderListener(private val attemptId: Int) : VideoDecoder.Listener {
        override fun onVideoSizeChanged(width: Int, height: Int) {
            post { if (attempt?.id == attemptId) apply(WirelessSignal.VideoSize(width, height)) }
        }

        override fun onDecoderUnavailable(detail: String) {
            post { if (attempt?.id == attemptId) apply(WirelessSignal.DecoderProblem(detail)) }
        }
    }

    /** 执行器意外退出（不会有 Ended 事件）时也要能收尾：另开一个线程等它结束。 */
    private fun watchTermination(current: Attempt) {
        thread(name = "OpenHC-WirelessWatch-${current.id}", isDaemon = true) {
            try {
                while (!current.runner.awaitTermination(WATCH_SLICE_MS)) {
                    // 一直等到执行器结束。
                }
            } catch (e: InterruptedException) {
                return@thread
            }
            post { onRunnerTerminated(current) }
        }
    }

    private fun onRunnerTerminated(current: Attempt) {
        if (current.finished) return
        current.runner.failure?.let { failure ->
            AppLog.e(TAG, "第 ${current.id} 次无线连接的执行器意外结束", failure)
            current.causes.onFailure("执行器意外结束：${failure.javaClass.simpleName}：${failure.message}")
        }
        if (current.tearingDown) {
            maybeFinish(current)
        } else {
            apply(WirelessSignal.StopRequested)
            teardown(current)
        }
    }

    /** 按顺序收尾，见类注释。可重复调用。 */
    private fun teardown(current: Attempt) {
        if (current.tearingDown) return
        current.tearingDown = true
        current.inputReady = false
        MediaKeys.gone(current.keys)
        // 0. 先停广播：收尾可能要几秒，别让手机这时再按广播连过来。
        current.beacon?.stop("连接收尾")
        // 1. 协议层：会话按顺序收尾（TEARDOWN、关蓝牙、拆 WiFi 网络）；已经结束时立即返回，否则最多阻塞几秒。
        current.runner.close()
        // 2. 声音、解码器：执行器已经停了，不会再有回调。
        current.audio?.close()
        current.mic.close()
        current.relayServer?.stop()
        current.sink.target = null
        current.videoDecoder?.close()
        current.videoDecoder = null
        mutableDecoder.value = null
        // 3. 平台资源兜底：正常收尾时会话已经逐个关过，这里什么都不剩；执行器意外退出时靠这一步撤掉服务记录、拆 WiFi 网络。
        current.executor.closeAll()
        maybeFinish(current)
    }

    private fun maybeFinish(current: Attempt) {
        if (current.finished || !current.tearingDown || !current.runner.isTerminated) return
        current.finished = true
        // 兜底：广播、GATT、定时一样不留。
        current.beacon?.stop("兜底")
        if (current.beacon?.isClean == false) AppLog.e(TAG, "[${current.id}] 广播资源没有收干净")
        if (attempt === current) {
            attempt = null
            inputTarget = null
        }
        val cause = current.causes.result()
        AppLog.i(TAG, "第 ${current.id} 次无线连接已收尾：$cause")
        apply(WirelessSignal.AttemptFinished(cause))
        afterAttempt(current)
    }

    /** 一次连接收尾之后：回到空闲（更新空闲说明、退出前台）。 */
    private fun afterAttempt(current: Attempt) {
        // 热点跟着连接走：连接结束就关、复查车机 WiFi（见 [syncHotspotStandby]）。不再自动回到等待。
        lastEndByUser = current.stopReason == StopReason.USER
        current.phoneAddress?.let { triggers.onSessionEnded(it, current.projected, stoppedByUser = lastEndByUser) }
        if (current.resumeWiredAfter && !wirelessPrefs.wiredOnly && !wiredActive()) {
            AppLog.i(TAG, "无线连接结束，让有线回到等插线（之前为无线让出来的）")
            resumeWiredWaiting()
        }
        if (current.stopReason == StopReason.SERVICE_GONE) {
            setAutoHold(AutoHold.FOREGROUND_UNAVAILABLE)
            releaseForeground()
            return
        }
        // 点「开始」时车机拨通了手机、手机却没跟着连（没确认、要输码……）：再亮一次二维码等扫码，这次不拨，不会来回重复。
        val reason = (current.causes.result() as? WirelessEndCause.Session)?.reason
        if (current.dial != null && current.stopReason == null && !current.projected && reason is WirelessEndReason.ReconnectFailed &&
            !wirelessPrefs.wiredOnly && !wiredActive()
        ) {
            AppLog.i(TAG, "车机拨通了手机但没连成（$reason），改为只等扫码")
            begin(Kind.MANUAL)
            if (attempt != null) return
        }
        refreshIdleStatus("上一次连接结束")
    }

    // ---------------------------------------------------------------- 前台服务

    private fun requestForeground(): Boolean {
        if (wantsForeground) return true
        wantsForeground = true
        return try {
            ContextCompat.startForegroundService(app, Intent(app, WirelessService::class.java))
            true
        } catch (e: RuntimeException) {
            // 例如安卓 12 起应用在后台时不能起前台服务。
            AppLog.e(TAG, "起不了前台服务", e)
            wantsForeground = false
            false
        }
    }

    private fun releaseForeground() {
        if (!wantsForeground) return
        wantsForeground = false
        notifyHost()
    }

    private fun notifyHost() {
        mainHandler.post { for (listener in hostListeners) listener.onControllerChanged() }
    }

    // ---------------------------------------------------------------- 工具

    private fun apply(signal: WirelessSignal) {
        val before = mutableState.value
        val after = WirelessReducer.reduce(before, signal)
        if (after == before) return
        mutableState.value = after
        // 回控刚就绪：清一次本地触摸状态，就绪前按下的手指不会接着发 MOVE。
        if (after.inputReady && !before.inputReady) mutableTouchResets.update { it + 1 }
        if (after.phase != before.phase || after.step != before.step) {
            AppLog.i(TAG, "状态 ${before.phase}/${before.step} → ${after.phase}/${after.step}")
            notifyHost()
        }
    }

    private fun post(block: () -> Unit) {
        handler.post {
            block()
            syncHotspotStandby()
        }
    }

    /**
     * 按现在的情况开着或关掉留着的热点。有连接在进行就开着（车机主动回连要等连上手机的蓝牙控制通道）；连接结束
     * （或切到仅有线、有线接手）就关掉，「退出后恢复车机 WiFi」开着时复查车机 WiFi（下一次又开热点时作废）。
     */
    private fun syncHotspotStandby() {
        val current = attempt
        // 车机主动回连要等车机连上手机的蓝牙控制通道才开：手机不在旁边时不顶掉车机自己的 WiFi。
        // 建直连组的连接不开热点（开热点会停掉车机 WiFi，组就建不起来了）。
        // 用车机自带热点的连接也不开：开本地热点会把车主开的热点挤掉。
        val wanted = WirelessNetworkPlan.keepHotspotWarm(
            connected = current != null,
            directGroup = current?.directGroup == true,
            carHotspot = current?.carHotspot != null,
            reconnect = current?.kind == Kind.RECONNECT,
            phoneSeen = current?.phoneSeen == true,
            wiredOnly = wirelessPrefs.wiredOnly,
            wiredActive = wiredActive(),
        )
        if (wanted == hotspotStandby) return
        hotspotStandby = wanted
        if (wanted) {
            warmHotspot()
        } else {
            LocalHotspotOwner.existing()?.coolDown()
            wifiRestore.onConnectionOver(userStopped = lastEndByUser)
        }
    }

    /** 申请把热点开好留着；之前排的「恢复车机 WiFi」复查作废（WiFi 马上又会被热点顶掉）。 */
    private fun warmHotspot() {
        wifiRestore.onHotspotRequested()
        LocalHotspotOwner.get(app).keepWarm { AppLog.i(TAG, "热点：$it") }
    }

    private companion object {
        const val CAR_HOTSPOT_MISSING = "无线方式选了「车机自带热点」，但还没在设置里填热点名和密码"

        /** 同一台手机两次车机主动回连之间至少隔这么久。 */
        const val RECONNECT_COOLDOWN_MS = 60_000L

        /** 车机主动回连时界面不在前台：带到前台后等这么久再拨（界面一般 1 秒内出来；出不来也照拨）。 */
        const val SURFACE_WAIT_MS = 1_500L

        const val TAG = "OpenHC-Wireless"

        /** 与有线共用同一份配对记录：同一台手机有线、无线配一次就行。 */
        const val TRUST_DIR = "trust"

        /** 声音日志里的连接编号：无线的从 1001 起，和有线的 1、2、3… 分开。 */
        const val AUDIO_ID_BASE = 1000

        /** 广播序列号的取值个数（1 字节）。 */
        const val SEQUENCE_RANGE = 256

        const val WATCH_SLICE_MS = 60_000L
        const val FOREGROUND_FAILED = "前台服务启动失败"
    }
}
