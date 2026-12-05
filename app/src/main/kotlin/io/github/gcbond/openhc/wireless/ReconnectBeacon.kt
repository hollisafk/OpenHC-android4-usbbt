package io.github.gcbond.openhc.wireless

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.os.Handler
import io.github.gcbond.openhc.core.common.identity.HostIdentity
import io.github.gcbond.openhc.core.nearby.BleAdvertisement
import io.github.gcbond.openhc.platform.bluetooth.BeaconGattServer
import io.github.gcbond.openhc.platform.bluetooth.BleBeacon
import io.github.gcbond.openhc.wireless.ReconnectBeaconMachine.Action

/**
 * 一次无线连接里的 BLE 广播和 GATT 服务端：按 [ReconnectBeaconMachine] 给出的动作开关平台对象
 * （[BleBeacon]、[BeaconGattServer]、定时），平台的结果交回状态机。
 *
 * 线程：全部方法都在调度线程（[handler]）上调用；平台回调在系统线程上，先投回 [handler]，
 * 并且只认当前那个平台对象的回调（换过的、关掉的不再理）。
 *
 * 用法：会话的蓝牙控制监听开好后 [onListenerReady]；手机经蓝牙连上、会话结束、兜底收尾时 [stop]（可重复）。
 */
internal class ReconnectBeacon(
    context: Context,
    /**
     * 系统蓝牙适配器。外置模式（[dongle] 不为 null）广播走 dongle，用不到它，可能为 null。
     */
    private val adapter: BluetoothAdapter?,
    private val host: HostIdentity,
    private val options: Options,
    private val sequence: () -> Int,
    private val handler: Handler,
    private val onStatus: (BeaconStatus) -> Unit,
    private val log: (String) -> Unit,
    private val dongle: DongleAdvertising? = null,
) {
    /** 进入这次连接时的设置快照。 */
    class Options(
        val gatt: Boolean,
        val republishMillis: Long,
    )

    /**
     * 外置蓝牙（USB dongle）的 BLE 广播接口：给 `UsbBluetooth` 实现，HCI 命令直发。
     * 外置模式下广播地址 = dongle 公共地址 = FE35 服务地址，手机连回来落在同一块芯片上；
     * 系统蓝牙那条 [BleBeacon] 路径只在 [dongle] 为 null（内置模式）时走。
     */
    interface DongleAdvertising {
        /**
         * 启动广播（阻塞式 HCI 命令，别在主线程上调）。
         * @param advData 空口数据（`BleAdvertisement.legacyAdvertisingData` 拼的 Flags + 16 位 UUID 列表 + Service Data，
         * 与系统蓝牙栈那条路发出的完全一致）。
         * @return true = 广播已开。
         */
        fun start(advData: ByteArray): Boolean

        /** 停止广播。重复调用无害。 */
        fun stop()
    }

    private val app = context.applicationContext ?: context
    private val machine = ReconnectBeaconMachine(ReconnectBeaconMachine.Config(options.gatt, options.republishMillis), sequence)
    private var beacon: BleBeacon? = null
    private var gatt: BeaconGattServer? = null
    private val timer = Runnable { run(machine.onTimer()) }

    /** dongle 广播的代次号：每次启动/停止加 1，作废还在后台跑的旧动作，结果投回时只认最新代次。只在调度线程上改。 */
    private var dongleRun = 0

    /**
     * dongle 操作的单工作线程：HCI 命令是阻塞的，丢到这里跑；队列 FIFO 保证「停→启」按序执行
     * （republish 先 Stop 再 Start，两个裸线程并发会乱序，广播最后停在关着的状态）。
     * 守护线程，随会话消亡；一整个会话只有几次广播动作，不为它做生命周期管理。
     */
    private val dongleQueue = java.util.concurrent.LinkedBlockingQueue<Runnable>()
    private val dongleWorker = Thread {
        while (true) {
            try {
                dongleQueue.take().run()
            } catch (e: InterruptedException) {
                return@Thread
            } catch (e: RuntimeException) {
                // 单个动作失败不拖垮队列。
            }
        }
    }.apply {
        isDaemon = true
        start()
    }

    /** 把一个 dongle 动作排进串行队列。 */
    private fun onDongleThread(job: () -> Unit) {
        dongleQueue.put(Runnable(job))
    }

    /** 全部关掉了（广播、GATT、定时都不在了）。 */
    val isClean: Boolean get() = machine.isClean && beacon == null && gatt == null

    fun onListenerReady() = run(machine.onListenerReady())

    /** 马上换序列号重新发布（手机的经典蓝牙刚连上时）。 */
    fun republishNow(reason: String) {
        val actions = machine.republishNow()
        if (actions.isEmpty()) return
        log("马上重新发布：$reason")
        run(actions)
    }

    fun stop(reason: String) {
        if (machine.isStopped) return
        log("停广播：$reason")
        run(machine.stop())
    }

    private fun run(actions: List<Action>) {
        for (action in actions) execute(action)
    }

    private fun execute(action: Action) {
        when (action) {
            Action.OpenGatt -> openGatt()
            Action.CloseGatt -> {
                gatt?.close()
                gatt = null
            }
            is Action.StartAdvertising -> startAdvertising(action.sequence)
            Action.StopAdvertising -> {
                dongleRun++ // 作废还在路上的 dongle 启动回调
                beacon?.stop()
                beacon = null
                dongle?.let { d -> onDongleThread { d.stop() } }
            }
            is Action.StartTimer -> {
                handler.removeCallbacks(timer)
                handler.postDelayed(timer, action.delayMillis)
            }
            Action.CancelTimer -> handler.removeCallbacks(timer)
            is Action.Status -> onStatus(action.status)
        }
    }

    private fun openGatt() {
        val server = arrayOfNulls<BeaconGattServer>(1)
        val events = object : BeaconGattServer.Events {
            override fun onReady() = post(server) { run(machine.onGattReady()) }

            override fun onFailed(message: String) = post(server) {
                log("GATT 服务开不了（$message），只发广播")
                gatt = null
                run(machine.onGattFailed())
            }

            override fun onClientConnected(address: String) = post(server) { run(machine.onGattClientConnected()) }
        }
        val created = BeaconGattServer(app, events, log)
        server[0] = created
        gatt = created
        created.open()
    }

    private fun startAdvertising(seq: Int) {
        val payload = BleAdvertisement.payload(host, seq)
        // 外置模式：dongle 自己发广播（HCI 命令），不走系统蓝牙 —— 系统 `BleBeacon` 在这台设备
        // 拿不到 advertiser（蓝牙半开），而且就算发出来地址也是系统蓝牙的，和 dongle 服务对不上。
        // HCI 命令是阻塞的，丢到后台线程跑；结果投回调度线程，用 dongleRun 只认最新一次。
        if (dongle != null) {
            val advData = BleAdvertisement.legacyAdvertisingData(payload)
            val token = ++dongleRun
            log("广播（dongle）：序列号 $seq，载荷 ${payload.size} 字节")
            onDongleThread {
                val ok = dongle.start(advData)
                handler.post {
                    if (token != dongleRun) return@post
                    if (ok) {
                        log("广播已开始（dongle）：序列号 $seq")
                        run(machine.onAdvertisingStarted())
                    } else {
                        log("广播没发出去（dongle）：HCI 命令失败")
                        run(machine.onAdvertisingFailed("dongle 广播命令失败", false))
                    }
                }
            }
            return
        }
        val systemAdapter = adapter ?: run {
            // 内置模式但系统适配器没了：发不了广播，交给状态机按「失败」处理。
            log("广播没发出去：系统蓝牙适配器不可用")
            run(machine.onAdvertisingFailed("系统蓝牙适配器不可用", false))
            return
        }
        val holder = arrayOfNulls<BleBeacon>(1)
        val events = object : BleBeacon.Events {
            override fun onStarted() = postBeacon(holder) {
                log("广播已开始：序列号 $seq，载荷 ${payload.size} 字节")
                run(machine.onAdvertisingStarted())
            }

            override fun onFailed(message: String, permanent: Boolean) = postBeacon(holder) {
                log("广播没发出去：$message${if (permanent) "（这台车机发不了）" else ""}")
                beacon = null
                run(machine.onAdvertisingFailed(message, permanent))
            }
        }
        val created = BleBeacon(systemAdapter, BleAdvertisement.SERVICE_DATA_UUID, payload, events)
        holder[0] = created
        beacon = created
        created.start()
    }

    /** 平台回调投回调度线程，只认还是当前对象的那个。 */
    private fun post(owner: Array<BeaconGattServer?>, block: () -> Unit) {
        handler.post { if (owner[0] != null && owner[0] === gatt) block() }
    }

    private fun postBeacon(owner: Array<BleBeacon?>, block: () -> Unit) {
        handler.post { if (owner[0] != null && owner[0] === beacon) block() }
    }
}
