package io.github.gcbond.openhc.platform.usbbt

import io.github.gcbond.openhc.core.nearby.NearbyGatt
import io.github.gcbond.openhc.core.nearby.NearbyGattResponder

/**
 * dongle 的 ATT/GATT 服务端：外置蓝牙模式下，手机扫到广播会连上来做服务发现（也可能读特征），
 * 内置蓝牙这条路是系统栈挂的服务端，dongle 这里照着同一份布局（[NearbyGatt]）用裸 ATT 实现。
 *
 * 属性表按系统栈的挂法补了 GAP（设备名，值用 dongle 本机名）和 GATT 两个系统服务，再加上 nearby 的
 * 两个主服务；取值语义全部走 [NearbyGattResponder]（046C 回 busy、别的特征不允许读、写按规则回应）。
 *
 * 传输假设：LE ACL 缓冲 27 字节（LE_READ_BUFFER_SIZE 实测），ATT MTU 固定 23（4 字节 L2CAP 头 + 23 = 27
 * 正好一包）。对端要更大 MTU 也回应 23，写大块数据走 prepared write。
 *
 * 线程：[AttGattServer.onAcl] 在 USB 读线程上回调，回应只走 ACL 写（不等回执、不碰命令等待），可以在
 * 读线程就地回。所有状态都在 [AttGattServer.lock] 里。
 */
private const val ATT_CHANNEL = 0x0004
private const val ATT_MTU = 23

private const val SERVICE_TYPE = 0x2800
private const val CHAR_DECL_TYPE = 0x2803

private const val OP_ERROR = 0x01
private const val OP_MTU_REQ = 0x02
private const val OP_MTU_RSP = 0x03
private const val OP_FIND_INFO_REQ = 0x04
private const val OP_FIND_INFO_RSP = 0x05
private const val OP_READ_BY_TYPE_REQ = 0x08
private const val OP_READ_BY_TYPE_RSP = 0x09
private const val OP_READ_REQ = 0x0A
private const val OP_READ_RSP = 0x0B
private const val OP_READ_BLOB_REQ = 0x0C
private const val OP_READ_BLOB_RSP = 0x0D
private const val OP_READ_BY_GROUP_REQ = 0x10
private const val OP_READ_BY_GROUP_RSP = 0x11
private const val OP_WRITE_REQ = 0x12
private const val OP_WRITE_RSP = 0x13
private const val OP_PREPARE_WRITE_REQ = 0x16
private const val OP_PREPARE_WRITE_RSP = 0x17
private const val OP_EXECUTE_WRITE_REQ = 0x18
private const val OP_EXECUTE_WRITE_RSP = 0x19
private const val OP_WRITE_CMD = 0x52

private const val ERR_INVALID_HANDLE = 0x01
private const val ERR_READ_NOT_PERMITTED = 0x02
private const val ERR_WRITE_NOT_PERMITTED = 0x03
private const val ERR_INVALID_OFFSET = 0x07
private const val ERR_ATTRIBUTE_NOT_FOUND = 0x0A
private const val ERR_UNSUPPORTED_GROUP_TYPE = 0x10

private fun u16(data: ByteArray, offset: Int): Int =
    (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

private fun hex(data: ByteArray): String = data.joinToString(" ") { String.format("%02X", it) }

/** 16 位 UUID 的短值（FDEE → 0xFDEE）；不是基础 UUID 展开的返回 0。 */
private fun short16(uuid: java.util.UUID): Int {
    val short = (uuid.mostSignificantBits ushr 32).toInt() and 0xFFFF
    return if (uuid == NearbyGatt.uuid16(short)) short else 0
}

private class ByteWriter(size: Int) {
    private val out = ByteArray(size)
    private var pos = 0

    fun u8(v: Int): ByteWriter {
        out[pos++] = v.toByte()
        return this
    }

    fun u16(v: Int): ByteWriter {
        out[pos++] = (v and 0xFF).toByte()
        out[pos++] = ((v ushr 8) and 0xFF).toByte()
        return this
    }

    fun bytes(data: ByteArray): ByteWriter {
        data.copyInto(out, pos)
        pos += data.size
        return this
    }

    fun toByteArray(): ByteArray = out
}

private fun opCode(op: Int): ByteWriter = ByteWriter(1).u8(op)

class AttGattServer(
    /** GAP 设备名特征里的值（dongle 本机名）。 */
    deviceName: String,
    private val log: (String) -> Unit,
) {
    private val responder = NearbyGattResponder()

    /** 回 ATT PDU：调用方负责包 L2CAP 头（固定通道 4）再写 ACL。 */
    var sender: ((handle: Int, attPdu: ByteArray) -> Unit)? = null

    private val lock = Object()

    /** 当前 LE 连接：句柄 + 客户端标识（对端地址）。GATT 一次一个客户端，多个连接也能各自记。 */
    private class Client(val handle: Int, val address: String) {
        var mtu: Int = ATT_MTU
    }

    private val clients = HashMap<Int, Client>()

    // ── 属性表

    private enum class Kind { SERVICE, CHAR_DECL, VALUE, CCCD }

    private class Attr(
        val handle: Int,
        val kind: Kind,
        /** 属性自己的类型 UUID（0x2800 / 0x2803 / 0x2902 / 特征值 UUID）。 */
        val type16: Int,
        val serviceUuid16: Int = 0,
        val charUuid16: Int = 0,
        val props: Int = 0,
        val valueHandle: Int = 0,
        val nameBytes: ByteArray? = null,
    )

    private val attrs: List<Attr>

    init {
        val table = ArrayList<Attr>()
        var h = 1
        fun attr(kind: Kind, type16: Int, serviceUuid16: Int = 0, charUuid16: Int = 0, props: Int = 0, valueHandle: Int = 0, nameBytes: ByteArray? = null): Attr {
            val a = Attr(h, kind, type16, serviceUuid16, charUuid16, props, valueHandle, nameBytes)
            h += 1
            table += a
            return a
        }
        // 系统栈会自动挂 GAP / GATT：手机做服务发现时看到的是熟悉的形状。
        attr(Kind.SERVICE, SERVICE_TYPE, serviceUuid16 = 0x1800)
        attr(Kind.CHAR_DECL, CHAR_DECL_TYPE, charUuid16 = 0x2A00, props = NearbyGatt.PROPERTY_READ, valueHandle = h + 1)
        attr(Kind.VALUE, 0x2A00, nameBytes = deviceName.toByteArray(Charsets.UTF_8))
        attr(Kind.SERVICE, SERVICE_TYPE, serviceUuid16 = 0x1801)
        for (service in NearbyGatt.SERVICES) {
            attr(Kind.SERVICE, SERVICE_TYPE, serviceUuid16 = short16(service.uuid))
            for (ch in service.characteristics) {
                attr(Kind.CHAR_DECL, CHAR_DECL_TYPE, charUuid16 = short16(ch.uuid), props = ch.properties, valueHandle = h + 1)
                attr(Kind.VALUE, short16(ch.uuid), charUuid16 = short16(ch.uuid))
                if (ch.hasClientConfig) attr(Kind.CCCD, short16(NearbyGatt.CLIENT_CONFIG), charUuid16 = short16(ch.uuid))
            }
        }
        attrs = table
    }

    private fun byHandle(handle: Int): Attr? = attrs.firstOrNull { it.handle == handle }

    // ── 入口

    fun onConnected(handle: Int, peerAddress: String) {
        synchronized(lock) {
            clients[handle] = Client(handle, peerAddress)
            responder.connected(peerAddress)
        }
        log("ATT：对端 $peerAddress 连上（句柄 $handle），GATT 服务端就绪")
    }

    fun onDisconnected(handle: Int, peerAddress: String) {
        synchronized(lock) {
            clients.remove(handle)
            responder.disconnected(peerAddress)
        }
        log("ATT：对端 $peerAddress 断开（句柄 $handle）")
    }

    /** LE ACL 到了：payload = L2CAP 头（4 字节）+ ATT PDU，固定通道 4。 */
    fun onAcl(handle: Int, payload: ByteArray) {
        if (payload.size < 5) return
        val cid = (payload[2].toInt() and 0xFF) or ((payload[3].toInt() and 0xFF) shl 8)
        if (cid != ATT_CHANNEL) return
        val client = synchronized(lock) { clients[handle] } ?: return
        val pdu = payload.copyOfRange(4, payload.size)
        val response = synchronized(lock) { respond(client, pdu) } ?: return
        send(handle, response)
    }

    private fun send(handle: Int, attPdu: ByteArray) {
        sender?.invoke(handle, attPdu)
    }

    // ── ATT 状态机（在 lock 里调用）

    private fun respond(client: Client, pdu: ByteArray): ByteArray? {
        if (pdu.isEmpty()) return null
        val op = pdu[0].toInt() and 0xFF
        return when (op) {
            OP_MTU_REQ -> {
                client.mtu = ((pdu[1].toInt() and 0xFF) or ((pdu[2].toInt() and 0xFF) shl 8)).coerceAtLeast(ATT_MTU)
                log("ATT：对端 ${client.address} 要 MTU ${client.mtu}，回 $ATT_MTU")
                ByteWriter(3).u8(OP_MTU_RSP).u16(ATT_MTU).toByteArray()
            }

            OP_FIND_INFO_REQ -> findInformation(pdu)
            OP_READ_BY_GROUP_REQ -> readByGroupType(pdu)
            OP_READ_BY_TYPE_REQ -> readByType(client, pdu)
            OP_READ_REQ -> read(client, pdu)
            OP_READ_BLOB_REQ -> readBlob(client, pdu)
            OP_WRITE_REQ -> write(client, pdu, expectReply = true)
            OP_WRITE_CMD -> {
                write(client, pdu, expectReply = false)
                null
            }

            OP_PREPARE_WRITE_REQ -> prepareWrite(client, pdu)
            OP_EXECUTE_WRITE_REQ -> executeWrite(client, pdu)
            else -> {
                log("ATT：对端 ${client.address} 发来不认识的 opcode 0x${op.toString(16)}，忽略")
                null
            }
        }
    }

    private fun findInformation(pdu: ByteArray): ByteArray {
        if (pdu.size < 5) return error(OP_FIND_INFO_REQ, 0, ERR_INVALID_HANDLE)
        val start = u16(pdu, 1)
        val end = u16(pdu, 3)
        val found = attrs.filter { it.handle in start..end }
        if (found.isEmpty()) return error(OP_FIND_INFO_REQ, end, ERR_ATTRIBUTE_NOT_FOUND)
        // 本表全是 16 位 UUID，格式 1。
        val out = ByteWriter(2 + found.size * 4)
        out.u8(OP_FIND_INFO_RSP).u8(0x01)
        for (a in found) {
            out.u16(a.handle).u16(a.type16)
        }
        return out.toByteArray()
    }

    private fun readByGroupType(pdu: ByteArray): ByteArray {
        if (pdu.size < 7) return error(OP_READ_BY_GROUP_REQ, 0, ERR_INVALID_HANDLE)
        val start = u16(pdu, 1)
        val end = u16(pdu, 3)
        val type = u16(pdu, 5)
        if (type != SERVICE_TYPE) return error(OP_READ_BY_GROUP_REQ, end, ERR_UNSUPPORTED_GROUP_TYPE)
        val services = attrs.filter { it.kind == Kind.SERVICE && it.handle in start..end }
        if (services.isEmpty()) return error(OP_READ_BY_GROUP_REQ, end, ERR_ATTRIBUTE_NOT_FOUND)
        val out = ByteWriter(2 + services.size * 4)
        out.u8(OP_READ_BY_GROUP_RSP).u8(4)
        for (s in services) {
            out.u16(s.handle).u16(s.serviceUuid16)
        }
        return out.toByteArray()
    }

    private fun readByType(client: Client, pdu: ByteArray): ByteArray {
        if (pdu.size < 7) return error(OP_READ_BY_TYPE_REQ, 0, ERR_INVALID_HANDLE)
        val start = u16(pdu, 1)
        val end = u16(pdu, 3)
        val type = u16(pdu, 5)
        val inRange = attrs.filter { it.handle in start..end }
        if (type == CHAR_DECL_TYPE) {
            val decls = inRange.filter { it.kind == Kind.CHAR_DECL }
            if (decls.isEmpty()) return error(OP_READ_BY_TYPE_REQ, end, ERR_ATTRIBUTE_NOT_FOUND)
            val out = ByteWriter(2 + decls.size * 7)
            out.u8(OP_READ_BY_TYPE_RSP).u8(7)
            for (d in decls) {
                out.u16(d.handle).u8(d.props).u16(d.valueHandle).u16(d.charUuid16)
            }
            return out.toByteArray()
        }
        // 特征值 / CCCD 的读。只回可读的（值长度一致才能拼一个响应）。
        val matches = inRange.filter { it.type16 == type && it.kind == Kind.VALUE || it.type16 == type && it.kind == Kind.CCCD }
        val values = ArrayList<Pair<Attr, ByteArray>>()
        for (a in matches) {
            val value = readValue(client, a) ?: continue
            values += a to value
        }
        if (values.isEmpty()) return error(OP_READ_BY_TYPE_REQ, end, ERR_ATTRIBUTE_NOT_FOUND)
        val itemLen = 2 + values.first().second.size
        if (values.any { 2 + it.second.size != itemLen }) {
            return error(OP_READ_BY_TYPE_REQ, end, ERR_ATTRIBUTE_NOT_FOUND)
        }
        val out = ByteWriter(2 + values.size * itemLen)
        out.u8(OP_READ_BY_TYPE_RSP).u8(itemLen)
        for ((a, value) in values) {
            out.u16(a.handle).bytes(value)
        }
        return out.toByteArray()
    }

    /** 读单个属性值；不可读返回 null（调用方转成错误响应）。 */
    private fun readValue(client: Client, a: Attr): ByteArray? {
        val name = a.nameBytes
        if (name != null) return name // GAP 设备名
        return when (a.kind) {
            Kind.VALUE -> {
                val reply = responder.readCharacteristic(client.address, NearbyGatt.uuid16(a.charUuid16), 0)
                if (reply.status != NearbyGattResponder.STATUS_SUCCESS) null else reply.value ?: ByteArray(0)
            }

            Kind.CCCD -> {
                val reply = responder.readDescriptor(client.address, NearbyGatt.uuid16(a.charUuid16), NearbyGatt.CLIENT_CONFIG, 0)
                if (reply.status != NearbyGattResponder.STATUS_SUCCESS) null else reply.value
            }

            Kind.CHAR_DECL -> null
            Kind.SERVICE -> null
        }
    }

    private fun read(client: Client, pdu: ByteArray): ByteArray {
        if (pdu.size < 3) return error(OP_READ_REQ, 0, ERR_INVALID_HANDLE)
        val handle = u16(pdu, 1)
        val attr = byHandle(handle) ?: return error(OP_READ_REQ, handle, ERR_INVALID_HANDLE)
        val value = when (attr.kind) {
            Kind.VALUE, Kind.CCCD -> readValue(client, attr) ?: return error(OP_READ_REQ, handle, ERR_READ_NOT_PERMITTED)
            Kind.CHAR_DECL -> ByteWriter(5).u8(attr.props).u16(attr.valueHandle).u16(attr.charUuid16).toByteArray()
            Kind.SERVICE -> ByteWriter(2).u16(attr.serviceUuid16).toByteArray()
        }
        return ByteWriter(1 + value.size).u8(OP_READ_RSP).bytes(value).toByteArray()
    }

    private fun readBlob(client: Client, pdu: ByteArray): ByteArray {
        if (pdu.size < 5) return error(OP_READ_BLOB_REQ, 0, ERR_INVALID_HANDLE)
        val handle = u16(pdu, 1)
        val offset = u16(pdu, 3)
        val attr = byHandle(handle) ?: return error(OP_READ_BLOB_REQ, handle, ERR_INVALID_HANDLE)
        if (attr.kind != Kind.VALUE) return error(OP_READ_BLOB_REQ, handle, ERR_READ_NOT_PERMITTED)
        val full = if (attr.nameBytes != null) {
            attr.nameBytes
        } else {
            val reply = responder.readCharacteristic(client.address, NearbyGatt.uuid16(attr.charUuid16), offset)
            if (reply.status != NearbyGattResponder.STATUS_SUCCESS) {
                return error(OP_READ_BLOB_REQ, handle, reply.status)
            }
            reply.value ?: ByteArray(0)
        }
        if (offset >= full.size) return error(OP_READ_BLOB_REQ, handle, ERR_INVALID_OFFSET)
        return ByteWriter(1 + (full.size - offset)).u8(OP_READ_BLOB_RSP).bytes(full.copyOfRange(offset, full.size)).toByteArray()
    }

    private fun write(client: Client, pdu: ByteArray, expectReply: Boolean): ByteArray? {
        if (pdu.size < 3) return if (expectReply) error(OP_WRITE_REQ, 0, ERR_INVALID_HANDLE) else null
        val handle = u16(pdu, 1)
        val value = pdu.copyOfRange(3, pdu.size)
        val attr = byHandle(handle) ?: return if (expectReply) error(OP_WRITE_REQ, handle, ERR_INVALID_HANDLE) else null
        val result: Int = when (attr.kind) {
            Kind.VALUE -> {
                if (attr.nameBytes != null) {
                    NearbyGattResponder.STATUS_WRITE_NOT_PERMITTED
                } else {
                    val uuid = NearbyGatt.uuid16(attr.charUuid16)
                    val w = responder.writeCharacteristic(client.address, uuid, prepared = false, offset = 0, value = value)
                    val received = w.received
                    if (w.reply.status == NearbyGattResponder.STATUS_SUCCESS && received != null) {
                        log("ATT：对端 ${client.address} 写 ${NearbyGatt.short(uuid)}：${NearbyGattResponder.describe(received)}")
                    }
                    w.reply.status
                }
            }

            Kind.CCCD -> {
                val charUuid = NearbyGatt.uuid16(attr.charUuid16)
                val reply = responder.writeDescriptor(client.address, charUuid, NearbyGatt.CLIENT_CONFIG, 0, value)
                if (reply.status == NearbyGattResponder.STATUS_SUCCESS) {
                    log("ATT：对端 ${client.address} 设 ${NearbyGatt.short(charUuid)} 的通知开关 ${hex(value)}")
                }
                reply.status
            }

            Kind.CHAR_DECL, Kind.SERVICE -> NearbyGattResponder.STATUS_WRITE_NOT_PERMITTED
        }
        if (result != NearbyGattResponder.STATUS_SUCCESS) {
            return if (expectReply) error(OP_WRITE_REQ, handle, result) else null
        }
        return if (expectReply) ByteWriter(1).u8(OP_WRITE_RSP).toByteArray() else null
    }

    private fun prepareWrite(client: Client, pdu: ByteArray): ByteArray {
        if (pdu.size < 5) return error(OP_PREPARE_WRITE_REQ, 0, ERR_INVALID_HANDLE)
        val handle = u16(pdu, 1)
        val offset = u16(pdu, 3)
        val value = pdu.copyOfRange(5, pdu.size)
        val attr = byHandle(handle) ?: return error(OP_PREPARE_WRITE_REQ, handle, ERR_INVALID_HANDLE)
        if (attr.kind != Kind.VALUE) return error(OP_PREPARE_WRITE_REQ, handle, ERR_WRITE_NOT_PERMITTED)
        val uuid = NearbyGatt.uuid16(attr.charUuid16)
        val w = responder.writeCharacteristic(client.address, uuid, prepared = true, offset = offset, value = value)
        if (w.reply.status != NearbyGattResponder.STATUS_SUCCESS) {
            return error(OP_PREPARE_WRITE_REQ, handle, w.reply.status)
        }
        return ByteWriter(5).u8(OP_PREPARE_WRITE_RSP).u16(handle).u16(offset).toByteArray()
    }

    private fun executeWrite(client: Client, pdu: ByteArray): ByteArray {
        if (pdu.size < 2) return error(OP_EXECUTE_WRITE_REQ, 0, ERR_INVALID_HANDLE)
        val execute = (pdu[1].toInt() and 0xFF) == 0x01
        val w = responder.executeWrite(client.address, execute)
        val characteristic = w.characteristic
        val received = w.received
        if (characteristic != null && received != null) {
            log("ATT：对端 ${client.address} 执行分段写 ${NearbyGatt.short(characteristic)}：${NearbyGattResponder.describe(received)}")
        }
        return ByteWriter(1).u8(OP_EXECUTE_WRITE_RSP).toByteArray()
    }

    private fun error(requestOpcode: Int, handle: Int, code: Int): ByteArray =
        ByteWriter(5).u8(OP_ERROR).u8(requestOpcode).u16(handle).u8(code).toByteArray()
}
