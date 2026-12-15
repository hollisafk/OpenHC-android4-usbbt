package io.github.gcbond.openhc.platform.net.tcp

import io.github.gcbond.openhc.platform.net.InternetChecksum
import io.github.gcbond.openhc.platform.net.Ipv4
import io.github.gcbond.openhc.platform.net.putU16be
import io.github.gcbond.openhc.platform.net.u8
import io.github.gcbond.openhc.platform.net.u16be

/**
 * TCP 段头（RFC 793，大端）：
 * ```
 * 源端口 2 | 目的端口 2 | 序号 4 | 确认号 4
 * 数据偏移 4 位(×4) | 保留 3 位 | NS 1 | CWR ECE URG ACK PSH RST SYN FIN 各 1 位
 * 窗口 2 | 校验和 2 | 紧急指针 2 | 选项 …
 * ```
 * 本类只做解析和写出，不保存连接状态。
 */
class TcpHeader private constructor(
    val sourcePort: Int,
    val destinationPort: Int,
    val seq: Int,
    val ack: Int,
    val flags: Int,
    /** 声明的窗口大小（未按窗口缩放因子放大）。 */
    val window: Int,
    val urgentPointer: Int,
    /** 头长度（含选项），字节。 */
    val headerLength: Int,
    /** 选项里的 MSS（没写时为 null）。 */
    val mss: Int?,
    /** 选项里的窗口缩放因子（没写时为 null）。 */
    val windowScale: Int?,
    /** 选项里的 SACK 允许（存在这个选项即为 true）。 */
    val sackPermitted: Boolean,
) {

    val fin: Boolean get() = flags and FLAG_FIN != 0
    val syn: Boolean get() = flags and FLAG_SYN != 0
    val rst: Boolean get() = flags and FLAG_RST != 0
    val psh: Boolean get() = flags and FLAG_PSH != 0
    val ackFlag: Boolean get() = flags and FLAG_ACK != 0
    val urg: Boolean get() = flags and FLAG_URG != 0

    /** 序号占用的长度：SYN 和 FIN 各占一个序号。 */
    val sequenceLength: Int get() = (if (syn) 1 else 0) + (if (fin) 1 else 0)

    /** 这组标志的简短文字，日志用。 */
    fun flagsText(): String {
        val parts = ArrayList<String>(6)
        if (syn) parts.add("SYN")
        if (ackFlag) parts.add("ACK")
        if (fin) parts.add("FIN")
        if (rst) parts.add("RST")
        if (psh) parts.add("PSH")
        if (urg) parts.add("URG")
        return if (parts.isEmpty()) "-" else parts.joinToString("+")
    }

    override fun toString(): String =
        "Tcp($sourcePort→$destinationPort ${flagsText()} seq=${Seq.format(seq)} ack=${Seq.format(ack)} " +
            "win=$window len=$headerLength)"

    companion object {
        const val MIN_HEADER_LENGTH = 20

        const val FLAG_FIN = 0x01
        const val FLAG_SYN = 0x02
        const val FLAG_RST = 0x04
        const val FLAG_PSH = 0x08
        const val FLAG_ACK = 0x10
        const val FLAG_URG = 0x20

        const val OPTION_END = 0
        const val OPTION_NOP = 1
        const val OPTION_MSS = 2
        const val OPTION_WINDOW_SCALE = 3
        const val OPTION_SACK_PERMITTED = 4

        /**
         * 解析一个 TCP 头。`packet[offset, offset + available)` 是传输层那一段（不含 IPv4 头）。
         * 头长、选项格式不对时返回 null（调用方按非法段丢弃，不该回 RST 去放大问题）。
         */
        fun parse(packet: ByteArray, offset: Int, available: Int): TcpHeader? {
            if (available < MIN_HEADER_LENGTH) return null
            val headerLength = (packet.u8(offset + 12) ushr 4) * 4
            if (headerLength < MIN_HEADER_LENGTH || headerLength > available) return null

            var mss: Int? = null
            var windowScale: Int? = null
            var sackPermitted = false

            // 解析选项：类型 1 是单字节 NOP，类型 0 是结束，其余是「类型 1 字节 + 长度 1 字节 + 数据」。
            var at = offset + MIN_HEADER_LENGTH
            val end = offset + headerLength
            while (at < end) {
                val kind = packet.u8(at)
                if (kind == OPTION_END) break
                if (kind == OPTION_NOP) {
                    at++
                    continue
                }
                if (at + 1 >= end) return null
                val length = packet.u8(at + 1)
                if (length < 2 || at + length > end) return null
                when (kind) {
                    OPTION_MSS -> if (length == 4) mss = packet.u16be(at + 2)
                    OPTION_WINDOW_SCALE -> if (length == 3) windowScale = packet.u8(at + 2)
                    OPTION_SACK_PERMITTED -> if (length == 2) sackPermitted = true
                    else -> Unit
                }
                at += length
            }

            return TcpHeader(
                sourcePort = packet.u16be(offset),
                destinationPort = packet.u16be(offset + 2),
                seq = readU32(packet, offset + 4),
                ack = readU32(packet, offset + 8),
                flags = packet.u8(offset + 13),
                window = packet.u16be(offset + 14),
                urgentPointer = packet.u16be(offset + 18),
                headerLength = headerLength,
                mss = mss,
                windowScale = windowScale,
                sackPermitted = sackPermitted,
            )
        }

        /**
         * 写一个 TCP 头到 `out[offset]`，返回头长度。
         *
         * [options] 为 true 时带上 MSS 和窗口缩放选项（只在 SYN 里带）。
         */
        fun write(
            out: ByteArray,
            offset: Int,
            sourcePort: Int,
            destinationPort: Int,
            seq: Int,
            ack: Int,
            flags: Int,
            window: Int,
            mss: Int = 0,
            windowScale: Int = -1,
        ): Int {
            var headerLength = MIN_HEADER_LENGTH
            // 选项：MSS(4) + NOP + 窗口缩放(3) = 8 字节，正好凑成 4 的倍数。
            val withOptions = mss > 0 && windowScale >= 0
            if (withOptions) headerLength += 8

            out.putU16be(offset, sourcePort)
            out.putU16be(offset + 2, destinationPort)
            putU32(out, offset + 4, seq)
            putU32(out, offset + 8, ack)
            out[offset + 12] = ((headerLength / 4) shl 4).toByte()
            out[offset + 13] = flags.toByte()
            out.putU16be(offset + 14, window)
            // 校验和由调用方在伪首部算完后填。
            out.putU16be(offset + 16, 0)
            out.putU16be(offset + 18, 0)

            if (withOptions) {
                var at = offset + MIN_HEADER_LENGTH
                out[at] = OPTION_MSS.toByte()
                out[at + 1] = 4
                out.putU16be(at + 2, mss)
                out[at + 4] = OPTION_NOP.toByte()
                out[at + 5] = OPTION_WINDOW_SCALE.toByte()
                out[at + 6] = 3
                out[at + 7] = windowScale.toByte()
            }
            return headerLength
        }

        /** 读大端 32 位到 Int（按位保存，不做无符号转换）。 */
        fun readU32(data: ByteArray, offset: Int): Int =
            (data.u8(offset) shl 24) or (data.u8(offset + 1) shl 16) or (data.u8(offset + 2) shl 8) or data.u8(offset + 3)

        /** 写大端 32 位。 */
        fun putU32(data: ByteArray, offset: Int, value: Int) {
            data[offset] = (value ushr 24).toByte()
            data[offset + 1] = (value ushr 16).toByte()
            data[offset + 2] = (value ushr 8).toByte()
            data[offset + 3] = value.toByte()
        }

        /**
         * 算并写入 TCP 校验和（含伪首部）。
         *
         * `packet` 里 IPv4 头在 [ipOffset]，TCP 段紧跟其后。伪首部用 IPv4 头里的源/目的地址。
         * 算之前校验和字段必须是 0（[write] 已经填 0）。
         */
        fun writeChecksum(packet: ByteArray, ipOffset: Int, tcpLength: Int) {
            val tcpOffset = ipOffset + Ipv4.MIN_HEADER_LENGTH
            val checksum = InternetChecksum.transport(packet, ipOffset)
            packet.putU16be(tcpOffset + 16, checksum)
        }
    }
}
