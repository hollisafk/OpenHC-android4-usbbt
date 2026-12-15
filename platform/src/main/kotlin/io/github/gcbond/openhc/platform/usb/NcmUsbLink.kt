package io.github.gcbond.openhc.platform.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import io.github.gcbond.openhc.core.common.MalformedMessageException
import io.github.gcbond.openhc.platform.net.NtbOutLayout
import io.github.gcbond.openhc.platform.net.NtbPort
import io.github.gcbond.openhc.platform.net.NtbPortError
import java.io.Closeable
import java.io.IOException

/**
 * 抢下手机的 USB 网卡接口，用两个批量端点收发 NTB。
 *
 * 车机内核里如果有 CDC NCM 驱动，手机一切过来它就会先绑上；强占（`claimInterface(…, true)`）会把它踢开，
 * 普通应用就能做到（实测）。关闭后内核驱动可以重新绑上。
 *
 * 关闭前要先停掉所有在用 [receive] / [send] 的线程（见 [io.github.gcbond.openhc.platform.net.NcmDataPath.stop]）。
 */
internal class NcmUsbLink private constructor(
    private val connection: UsbDeviceConnection,
    private val controlInterface: UsbInterface,
    private val dataInterface: UsbInterface,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint,
    override val receiveSize: Int,
    override val outLayout: NtbOutLayout,
    override val maxOutBlockLength: Int,
    override val zlpPacketSize: Int,
    /** 数据口带端点那个备用设置的编号；[reclaim] 之后要重新切回去。 */
    private val dataAlternateSetting: Int = 1,
    /** 手机报的 NTB 参数；取不到时为 null（用了默认值）。 */
    val parameters: NtbParameters?,
) : NtbPort, NtbPortError, Closeable {

    private var closed = false

    /**
     * 最近一次 [receive] 的原始返回值和耗时，排查用。
     *
     * `bulkTransfer` 的失败只有 -1，看不出是「超时」还是「真出错」（设备拔了、接口被内核驱动抢回去）。
     * 耗时能区分（见 [receive]），但查日志时还得知道到底是不是异常抛出来的，所以留一份现场。
     */
    @Volatile
    override var lastError: String? = null
        private set

    override fun receive(buffer: ByteArray, timeoutMs: Int): Int {
        val startedAt = SystemClock.elapsedRealtime()
        val n = try {
            connection.bulkTransfer(bulkIn, buffer, minOf(receiveSize, buffer.size), timeoutMs)
        } catch (e: RuntimeException) {
            lastError = "bulkTransfer 抛异常：${e.javaClass.simpleName}: ${e.message}"
            return -1
        }
        if (n >= 0) {
            lastError = null
            return n
        }
        // bulkTransfer 超时和出错都返回 -1，只能看耗时区分：设备拔掉、权限没了时会立刻返回。
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        return if (elapsed >= timeoutMs / 2) {
            lastError = null
            0
        } else {
            lastError = "bulkTransfer 返回 -1，只用了 ${elapsed}ms（超时是 ${timeoutMs}ms）"
            -1
        }
    }

    override fun send(buffer: ByteArray, length: Int, timeoutMs: Int): Boolean = try {
        connection.bulkTransfer(bulkOut, buffer, length, timeoutMs) == length
    } catch (e: RuntimeException) {
        false
    }

    /**
     * 把接口重新抢回来。
     *
     * 车机上如果装了系统级投屏应用（`sharedUserId=android.uid.system` 那种），它不需要 USB 授权就能
     * 直接操作 usbfs，能在我们收发期间把 NCM 数据口抢走。表现就是 `bulkTransfer` 一直失败，
     * 但设备和权限其实都还在。这里先释放再重新 claim，抢得回来就能接着收发。
     *
     * 不重设 alternate setting：抢回去的通常是数据口本身，备用设置由 USB 栈保持。
     * 失败（返回 false）说明设备真没了或被更强势的进程占着，交给上层当断链处理。
     */
    @Synchronized
    override fun reclaim(): Boolean {
        if (closed) return false
        return try {
            connection.releaseInterface(dataInterface)
            connection.releaseInterface(controlInterface)
            val control = connection.claimInterface(controlInterface, true)
            val data = connection.claimInterface(dataInterface, true)
            if (!control || !data) {
                lastError = "重新抢占 NCM 接口失败（控制口 $control，数据口 $data）"
                false
            } else {
                // 重新 claim 会把接口的备用设置复位到 0，那正是「没有端点」的那个设置，必须再切回去，
                // 否则抢回来也收不到数据（和 open 里那次切换是同一件事）。
                if (!setInterfaceCompat(connection, dataInterface, dataAlternateSetting)) {
                    lastError = "接口抢回来了，但数据口切不回备用 $dataAlternateSetting"
                    return false
                }
                // 端点 HALT 也要清：抢接口时如果对方正在传输，端点会被置成 HALT，
                // 之后每次 bulkTransfer 都立刻返回 -1（0ms），光把接口 claim 回来是不够的。
                // 实测（2026-12-02 日志）reclaim 成功但读仍是 0ms -1，就是这个原因。
                val inCleared = clearHaltCompat(connection, bulkIn.address)
                val outCleared = clearHaltCompat(connection, bulkOut.address)
                if (!inCleared || !outCleared) {
                    lastError = "接口抢回来了，但端点 HALT 清不掉（IN $inCleared，OUT $outCleared）"
                    return false
                }
                lastError = "接口曾被别的进程抢走，已重新抢占并清掉端点 HALT"
                true
            }
        } catch (e: RuntimeException) {
            lastError = "重新抢占接口抛异常：${e.javaClass.simpleName}: ${e.message}"
            false
        }
    }

    /** 释放接口并关闭连接。可重复调用。 */
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            connection.releaseInterface(dataInterface)
            connection.releaseInterface(controlInterface)
        } catch (e: RuntimeException) {
            // 设备已拔出时释放会失败，照样关连接。
        }
        connection.close()
    }

    companion object {
        /** USB 标准请求 SET_INTERFACE：bmRequestType 0x01（标准、接口、出）、bRequest 0x0B。 */
        private const val SET_INTERFACE_REQUEST_TYPE = 0x01
        private const val SET_INTERFACE_REQUEST = 0x0B

        /** USB 标准请求 CLEAR_FEATURE(ENDPOINT_HALT)：bmRequestType 0x02（标准、端点、出）、bRequest 0x01、wValue 0。 */
        private const val CLEAR_FEATURE_REQUEST_TYPE = 0x02
        private const val CLEAR_FEATURE_ENDPOINT_HALT = 0x01
        private const val ENDPOINT_HALT_FEATURE = 0x0000

        /**
         * 清掉端点的 HALT（STALL）状态。
         *
         * 为什么必须有：端点一旦 HALT，之后每一次 `bulkTransfer` 都会**立刻**返回 -1（耗时 0ms，
         * 而不是等满超时）。日志上就是「读返回 -1，只用了 0ms」连刷，怎么重试都没用。
         *
         * 谁会把端点弄 HALT：喵驾这类系统级应用（`sharedUserId=android.uid.system`）不经 USB 授权直接操作
         * usbfs，在我们收发期间抢走接口；如果它抢的时候传输正进行到一半，端点就被置成 HALT。
         * 我们把接口 claim 回来（[reclaim]）时，接口归属恢复了，**但端点状态还是 HALT**——所以光 reclaim 不够。
         *
         * 安卓没有公开的 clearHalt API（`UsbDeviceConnection` 只有 bulkTransfer/controlTransfer），
         * 只能用标准请求 CLEAR_FEATURE 走 controlTransfer。
         */
        private fun clearHaltCompat(connection: UsbDeviceConnection, endpointAddress: Int): Boolean = try {
            connection.controlTransfer(
                CLEAR_FEATURE_REQUEST_TYPE,
                CLEAR_FEATURE_ENDPOINT_HALT,
                ENDPOINT_HALT_FEATURE,
                endpointAddress,
                null,
                0,
                CONTROL_TIMEOUT_MS,
            ) >= 0
        } catch (e: RuntimeException) {
            false
        }
        private const val CONTROL_TIMEOUT_MS = 1000
        private const val NOTIFICATION_TIMEOUT_MS = 300
        private const val DEFAULT_ZLP_PACKET_SIZE = 512

        /**
         * 把接口切到指定备用设置。
         *
         * `UsbDeviceConnection.setInterface` 是 API 21 才有，而且它自己按 `getAlternateSetting` 取号；
         * 安卓 4.1～4.4 上用 USB 规范里的标准请求 `SET_INTERFACE`（bmRequestType=0x01 出、bRequest=0x0B）
         * 走 `controlTransfer`，备用设置号由调用方从描述符里数出来传进来。
         *
         * **不能把备用设置号写死成 0**：NCM 数据口的备用 0 是没有端点的那个设置，切过去之后
         * bulkTransfer 每次都会立刻返回 -1，数据面一帧也收不到（4.2 车机上实测）。
         */
        private fun setInterfaceCompat(
            connection: android.hardware.usb.UsbDeviceConnection,
            iface: android.hardware.usb.UsbInterface,
            alternateSetting: Int,
        ): Boolean {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                return connection.setInterface(iface)
            }
            return try {
                val n = connection.controlTransfer(
                    SET_INTERFACE_REQUEST_TYPE, SET_INTERFACE_REQUEST, alternateSetting, iface.id,
                    null, 0, CONTROL_TIMEOUT_MS,
                )
                n >= 0
            } catch (e: RuntimeException) {
                false
            }
        }


        /**
         * 打开切成 USB 网卡的手机：强占控制口和数据口 → 读 NTB 参数 → 数据口切到备用 0（NCM 功能复位）→
         * 需要时压低手机的 NTB 上限 → 切到带端点的备用设置 → 读掉一条连接通知。
         * 任何一步失败都关掉连接并抛 [IOException]，消息说明是哪一步。
         *
         * @param log 记录过程的回调（不含设备标识）。
         */
        fun open(usbManager: UsbManager, device: UsbDevice, sdkInt: Int, log: (String) -> Unit): NcmUsbLink {
            val selection = NcmInterfaces.select(UsbDescriber.describe(device))
                ?: throw IOException("没找到 NCM 控制口或带批量端点的数据口")
            val control = device.getInterface(selection.control.index)
            val dataActive = device.getInterface(selection.dataActive.index)
            val dataIdle = selection.dataIdle?.let { device.getInterface(it.index) }
            val bulkIn = dataActive.getEndpoint(selection.bulkIn.index)
            val bulkOut = dataActive.getEndpoint(selection.bulkOut.index)
            val notification = selection.notification?.let { control.getEndpoint(it.index) }

            val connection = try {
                usbManager.openDevice(device)
            } catch (e: RuntimeException) {
                null
            } ?: throw IOException("打开设备失败（没有授权或已拔出）")
            try {
                if (!connection.claimInterface(control, true) || !connection.claimInterface(dataActive, true)) {
                    throw IOException("抢占 NCM 接口失败")
                }
                val parameters = readNtbParameters(connection, control.id, log)
                // 备用设置号一律从描述符里拿（见 UsbDescriber.describe）：低版本没有 getAlternateSetting，
                // 早先写死成 0，会把数据口切到没有端点的那个设置，之后读一直是 -1。
                val activeAlternate = selection.dataActive.alternateSetting
                if (dataIdle != null) {
                    val idleAlternate = selection.dataIdle.alternateSetting
                    if (!setInterfaceCompat(connection, dataIdle, idleAlternate)) {
                        log("数据口切到备用 $idleAlternate 失败，继续")
                    }
                }
                val plan = CdcNcm.receivePlan(parameters?.ntbInMaxSize, sdkInt)
                plan.setInputSize?.let { size ->
                    // 规范要求数据口在备用 0 时才能改 NTB 输入上限。
                    val payload = CdcNcm.encodeNtbInputSize(size)
                    val n = connection.controlTransfer(
                        CdcNcm.REQUEST_TYPE_OUT, CdcNcm.SET_NTB_INPUT_SIZE, 0, control.id,
                        payload, payload.size, CONTROL_TIMEOUT_MS,
                    )
                    log(
                        if (n == payload.size) "已把手机的 NTB 上限压到 $size 字节（系统单次传输上限）"
                        else "压低手机 NTB 上限失败（返回 $n），超过 $size 字节的块会被截断丢弃",
                    )
                }
                if (!setInterfaceCompat(connection, dataActive, activeAlternate)) {
                    throw IOException("数据口切到备用 $activeAlternate 失败")
                }
                // 端点可能是 HALT 状态进来的：上一个持有者（喵驾这类系统级应用）被我们踢开时，
                // 如果它正在传输，端点就留在 HALT，之后每次 bulkTransfer 都立刻返回 -1（0ms，不是超时）。
                // 实测日志里「读返回 -1，只用了 1ms」从第 1 次就是这个样子，所以 open 阶段必须清一次。
                val inCleared = clearHaltCompat(connection, bulkIn.address)
                val outCleared = clearHaltCompat(connection, bulkOut.address)
                if (!inCleared || !outCleared) {
                    log("端点 HALT 清不掉（IN $inCleared，OUT $outCleared），继续试")
                }
                notification?.let {
                    // 手机切好后会在通知端点上报连接状态与速率；读掉一条，与实测通过的做法一致。读不到也不要紧。
                    connection.bulkTransfer(it, ByteArray(16), 16, NOTIFICATION_TIMEOUT_MS)
                }
                val layout = parameters
                    ?.takeIf { NtbOutLayout.isValid(it.outDivisor, it.outAlignment) }
                    ?.let { NtbOutLayout.of(it.outDivisor, it.outPayloadRemainder, it.outAlignment) }
                    ?: NtbOutLayout.DEFAULT
                val maxOut = parameters?.ntbOutMaxSize
                    ?.coerceIn(CdcNcm.MIN_NTB_SIZE.toLong(), 0xFFFFL)
                    ?.toInt()
                    ?: CdcNcm.MIN_NTB_SIZE
                val zlp = bulkOut.maxPacketSize.takeIf { it > 0 } ?: DEFAULT_ZLP_PACKET_SIZE
                log(
                    "USB 网卡就绪：每次接收 ${plan.receiveSize} 字节，出向上限 $maxOut 字节，$layout，" +
                        "数据口备用 $activeAlternate，端点包长 IN ${bulkIn.maxPacketSize} / OUT ${bulkOut.maxPacketSize}",
                )
                return NcmUsbLink(
                    connection, control, dataActive, bulkIn, bulkOut,
                    plan.receiveSize, layout, maxOut, zlp, activeAlternate, parameters,
                )
            } catch (e: IOException) {
                closeQuietly(connection, control, dataActive)
                throw e
            } catch (e: RuntimeException) {
                closeQuietly(connection, control, dataActive)
                throw IOException("打开 USB 网卡出错: ${e.javaClass.simpleName}", e)
            }
        }

        private fun readNtbParameters(connection: UsbDeviceConnection, controlId: Int, log: (String) -> Unit): NtbParameters? {
            val buffer = ByteArray(CdcNcm.NTB_PARAMETERS_LENGTH)
            val n = connection.controlTransfer(
                CdcNcm.REQUEST_TYPE_IN, CdcNcm.GET_NTB_PARAMETERS, 0, controlId,
                buffer, buffer.size, CONTROL_TIMEOUT_MS,
            )
            val parameters = try {
                NtbParameters.parse(buffer, maxOf(n, 0))
            } catch (e: MalformedMessageException) {
                log("读 NTB 参数失败（返回 $n），用默认值")
                return null
            }
            log(
                "NTB 参数：格式 0x${Integer.toHexString(parameters.formatsSupported)}，" +
                    "入向上限 ${parameters.ntbInMaxSize}，出向上限 ${parameters.ntbOutMaxSize}，" +
                    "出向对齐 ${parameters.outDivisor}/${parameters.outPayloadRemainder}/${parameters.outAlignment}",
            )
            if (!parameters.supportsNtb16) log("手机说不支持 NTB16，照常按 NTB16 收发")
            return parameters
        }

        private fun closeQuietly(connection: UsbDeviceConnection, vararg interfaces: UsbInterface) {
            try {
                for (iface in interfaces) connection.releaseInterface(iface)
            } catch (e: RuntimeException) {
                // 照样关连接。
            }
            connection.close()
        }
    }
}
