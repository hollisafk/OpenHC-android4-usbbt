package io.github.gcbond.openhc.platform.usbbt

/**
 * SDP 客户端：主动回连时用来问手机「FE35 在哪个 RFCOMM 通道」。
 *
 * 和 [SdpServer] 相反的方向：手机是服务端、我们是客户端。只做一件事——按 UUID 查
 * `ProtocolDescriptorList`（属性 0x0004），从里面取出 RFCOMM 通道号：
 * ```
 * SEQUENCE {
 *   SEQUENCE { UUID 0x0100 (L2CAP), UINT16 0x0003 }
 *   SEQUENCE { UUID 0x0003 (RFCOMM), UINT8  通道号 }   ← 要的就是这个
 * }
 * ```
 * 用 `ServiceSearchAttributeRequest`（0x06）一步查完，省一次往返；不分包（请求只要一个属性，响应几百字节）。
 *
 * 纯 Kotlin，不引用安卓类。
 */
object SdpClient {

    /** 生成一条 `ServiceSearchAttributeRequest`：按 [uuid] 查服务，要协议描述表和服务类列表。 */
    fun request(uuid: Sdp.Uuid, maxAttributeBytes: Int = 0xFFFF, transaction: Int = nextTransaction()): ByteArray {
        val pattern = Sdp.sequence(uuid.element())
        // 必须连 0x0001（ServiceClassIDList）一起查。
        //
        // 只查 0x0004（ProtocolDescriptorList）的话，手机回的几条记录长得几乎一模一样
        // （{L2CAP} {RFCOMM, PSN}），光看协议描述表分不出哪条才是自己要的那个服务。
        // 实车就栽在这里：按 FE35 查回来的应答里没有 FE35 的服务 UUID，代码只好退回
        // 「第一条带合法通道的记录」，拨到了 0x0041（手机上的 OBEX 类服务）上 ——
        // 通道能开、手机也收到了数据，但那个服务根本不理我们的帧，车机等 5 秒超时。
        // 把 0x0001 一起要回来，就能按服务 UUID 精确挑记录。
        val ids = Sdp.sequence(
            Sdp.uint16(ATTR_SERVICE_CLASS_ID_LIST) + Sdp.uint16(ATTR_PROTOCOL_DESCRIPTOR_LIST),
        )
        val body = java.io.ByteArrayOutputStream().apply {
            write(pattern)
            write(be16(maxAttributeBytes))
            write(ids)
            write(0) // ContinuationState：不要后续包
        }.toByteArray()
        return pdu(PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST, transaction, body)
    }

    /**
     * 一条应答解析出来的结果：记录 + 续查状态。
     *
     * @param records 这一包里解析出来的服务记录。
     * @param continuation 还要继续拉的包（ContinuationState）；null 表示已经查完。
     */
    class Response(
        val records: List<Record>,
        val continuation: ByteArray?,
    )

    /**
     * 续查请求：参数里只带 ContinuationState，事务号沿用原来那条。
     *
     * SDP 的应答装不下时会切成多包，第一包尾部带一个非全零的 ContinuationState，
     * 客户端拿它再发一条同事务号的请求（参数只放这个状态）就能把剩下的记录取回来。
     */
    fun continueRequest(continuation: ByteArray, transaction: Int): ByteArray =
        pdu(PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST, transaction, continuation.copyOf())

    /** 一条服务记录里读出来的东西：服务 UUID（0x0001）和 RFCOMM 通道号（0x0004 里那层）。 */
    data class Record(
        val uuids: List<Int>,
        val channel: Int?,
        /**
         * 这条记录的服务 UUID 的各种字节序读法（大端、小端各算一份）。
         * [uuids] 是给日志看的大端口径，[uuidCandidates] 用来做匹配 —— 不同手机写 SDP 的
         * 字节序不一样，只认一种会漏掉真正要找的那条记录。
         */
        val uuidCandidates: List<Int> = emptyList(),
    )

    /**
     * 这条记录里有没有我们要找的那个服务。
     *
     * 字节序两种都认：安卓系手机（华为）把 16 位 UUID 按**大端**写在 SDP 里
     * （RFCOMM 写成 `00 03`、L2CAP 写成 `01 00`），而标准的 128 位 UUID 形态是**小端**
     * （FE35 是 `35 fe 00 00 10 00 …`）。谁对谁错取决于手机，所以两种读法都试。
     */
    fun containsService(record: Record, wanted: Sdp.Uuid): Boolean {
        val target = wanted.short
        if (target < 0) return false
        return record.uuidCandidates.any { it == target }
    }

    /**
     * 把响应里的**每一条**记录都解析出来，并给出续查状态。
     *
     * 只取「第一条带通道的记录」是不够的：手机可能返回好几条（自己的 FE35、别人的、
     * 浏览组里的），取错了就拨到一个没人监听的通道上去 —— 表现是 PN 有应答、SABM 没人理。
     * 所以这里把每条记录的服务 UUID 和通道号都交出去，由调用方按 UUID 挑
     * （见 [containsService]）。
     *
     * 应答装不下时手机会切成多包（尾部带非全零的 ContinuationState），
     * 只读第一包会把后面的记录整段丢掉 —— 手机的 nearby 服务排在中间的话，
     * 恰恰就是它被丢掉，表现是「SDP 里查不到服务」。
     */
    fun parseResponse(response: ByteArray): Response {
        if (response.size < 5) return Response(emptyList(), null)
        val id = response[0].toInt() and 0xFF
        if (id == SdpServer.PDU_ERROR_RESPONSE) return Response(emptyList(), null)
        if (id != PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE) return Response(emptyList(), null)
        // PDU 头是大端：长度高位在前。
        val length = ((response[3].toInt() and 0xFF) shl 8) or (response[4].toInt() and 0xFF)
        if (length < 0 || response.size < 5 + length) return Response(emptyList(), null)
        val params = response.copyOfRange(5, 5 + length)
        if (params.size < 2) return Response(emptyList(), null)
        // AttributeListByteCount：大端
        val count = ((params[0].toInt() and 0xFF) shl 8) or (params[1].toInt() and 0xFF)
        if (count <= 0 || params.size < 2 + count) return Response(emptyList(), null)
        val list = params.copyOfRange(2, 2 + count)
        // 续查状态：参数区里 AttributeLists 之后剩下的字节就是它
        // （长度 = 参数总长 - 2 - AttributeListsByteCount）。全零表示后面没有了。
        val rest = params.copyOfRange(2 + count, params.size)
        val continuation = if (rest.isEmpty() || rest.all { it.toInt() == 0 }) null else rest
        // 外层是一个 SEQUENCE，里面每个记录各是一个 SEQUENCE。
        val outer = Sdp.Cursor(list).readElement() ?: return Response(emptyList(), continuation)
        if (outer.type != TYPE_SEQUENCE) return Response(emptyList(), continuation)
        val records = Sdp.Cursor(outer.body)
        val out = ArrayList<Record>(4)
        while (true) {
            val record = records.readElement() ?: break
            if (record.type != TYPE_SEQUENCE) continue
            val services = recordServiceUuids(record.body)
            out.add(
                Record(
                    services.map { it.first },
                    findProtocolDescriptorChannel(record.body),
                    services.flatMap { it.second },
                ),
            )
        }
        return Response(out, continuation)
    }

    /**
     * 读一条记录里的服务类 UUID 列表（属性 0x0001）。
     *
     * 返回两样东西：给日志看的大端读法，和用于匹配的所有字节序读法。
     */
    private fun recordServiceUuids(record: ByteArray): List<Pair<Int, List<Int>>> {
        val entries = Sdp.Cursor(record)
        val out = ArrayList<Pair<Int, List<Int>>>(2)
        while (true) {
            val idElement = entries.readElement() ?: break
            if (idElement.type != TYPE_UINT) break
            val value = entries.readElement() ?: break
            if (attributeId(idElement.body) != ATTR_SERVICE_CLASS_ID_LIST) continue
            if (value.type != TYPE_SEQUENCE) continue
            val items = Sdp.Cursor(value.body)
            while (true) {
                val item = items.readElement() ?: break
                if (item.type != TYPE_UUID) continue
                val candidates = uuidCandidates(item.body)
                if (candidates.isEmpty()) continue
                out.add(candidates.first() to candidates)
            }
        }
        return out
    }

    /** 在一条记录的属性列表里找协议描述表，取出 RFCOMM 通道号。 */
    private fun findProtocolDescriptorChannel(record: ByteArray): Int? {
        val entries = Sdp.Cursor(record)
        while (true) {
            val idElement = entries.readElement() ?: break
            if (idElement.type != TYPE_UINT) break
            val value = entries.readElement() ?: break
            if (attributeId(idElement.body) != ATTR_PROTOCOL_DESCRIPTOR_LIST) continue
            if (value.type != TYPE_SEQUENCE) continue
            val channel = rfcommChannel(value.body)
            if (channel != null) return channel
        }
        return null
    }

    /** 在协议描述表里找 RFCOMM 那一层，取它后面的通道号。 */
    private fun rfcommChannel(descriptor: ByteArray): Int? {
        val layers = Sdp.Cursor(descriptor)
        while (true) {
            val layer = layers.readElement() ?: break
            if (layer.type != TYPE_SEQUENCE) break
            val cursor = Sdp.Cursor(layer.body)
            val uuidElement = cursor.readElement() ?: break
            if (uuidElement.type != TYPE_UUID) continue
            val value = cursor.readElement() ?: continue
            // 参数可能是 UINT8/UINT16（每层只有一个值）；多值的话看第一个就够。
            if (value.type != TYPE_UINT || value.body.isEmpty()) continue
            // RFCOMM（0x0003）那一层的后面就是通道号（PSN）。
            if (UUID_RFCOMM !in uuidCandidates(uuidElement.body)) continue
            // 通道号是 1 字节；万一手机写成 2 字节（大端），取低字节。
            return value.body[value.body.size - 1].toInt() and 0xFF
        }
        return null
    }

    // ---------------------------------------------------------------- 小工具

    private fun attributeId(body: ByteArray): Int = when (body.size) {
        1 -> body[0].toInt() and 0xFF
        2 -> ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
        4 -> ((body[2].toInt() and 0xFF) shl 8) or (body[3].toInt() and 0xFF)
        else -> -1
    }

    /**
     * 16 / 32 / 128 位 UUID 的所有 16 位读法；不是蓝牙基址派生的返回空表。
     *
     * 第一项是大端口径（给日志看），后面是别的字节序读法（给匹配用）。
     */
    private fun uuidCandidates(body: ByteArray): List<Int> {
        return when (body.size) {
            2 -> {
                val be = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                val le = ((body[1].toInt() and 0xFF) shl 8) or (body[0].toInt() and 0xFF)
                listOf(be, le)
            }

            4 -> {
                if (!isBluetoothBase4(body)) emptyList()
                else {
                    val be = ((body[2].toInt() and 0xFF) shl 8) or (body[3].toInt() and 0xFF)
                    val le = ((body[3].toInt() and 0xFF) shl 8) or (body[2].toInt() and 0xFF)
                    listOf(be, le)
                }
            }

            16 -> {
                if (!isBluetoothBase16(body)) emptyList()
                else {
                    // 128 位里的 16 位部分在哪：安卓把 16 位 UUID 展开成 `00 00 XX XX 00 00 …`（大端），
                    // 标准的 128 位形态是 `XX XX 00 00 10 00 …`（小端）。两种都列出来。
                    val be = ((body[2].toInt() and 0xFF) shl 8) or (body[3].toInt() and 0xFF)
                    val le = ((body[3].toInt() and 0xFF) shl 8) or (body[2].toInt() and 0xFF)
                    listOf(be, le)
                }
            }

            else -> emptyList()
        }
    }

    /** 32 位 UUID：后 8 字节是不是蓝牙基址 `00001000-8000-00805F9B34FB`。 */
    private fun isBluetoothBase4(body: ByteArray): Boolean =
        body.size == 4 &&
            body[0] == 0x00.toByte() && body[1] == 0x00.toByte() &&
            body[2] == 0x10.toByte() && body[3] == 0x00.toByte()

    /** 128 位 UUID：后 12 字节是不是蓝牙基址。 */
    private fun isBluetoothBase16(body: ByteArray): Boolean =
        body.size == 16 &&
            body[4] == 0x00.toByte() && body[5] == 0x00.toByte() &&
            body[6] == 0x10.toByte() && body[7] == 0x00.toByte() &&
            body[8] == 0x80.toByte() && body[9] == 0x00.toByte() &&
            body[10] == 0x00.toByte() && body[11] == 0x80.toByte() &&
            body[12] == 0x5F.toByte() && body[13] == 0x9B.toByte() &&
            body[14] == 0x34.toByte() && body[15] == 0xFB.toByte()

    private fun be16(value: Int): ByteArray =
        byteArrayOf(((value ushr 8) and 0xFF).toByte(), (value and 0xFF).toByte())

    /** PDU 头是**大端**（事务号、长度都是高位在前），和参数里的整数一致。 */
    private fun pdu(id: Int, transaction: Int, body: ByteArray): ByteArray {
        val out = ByteArray(5 + body.size)
        out[0] = id.toByte()
        out[1] = ((transaction ushr 8) and 0xFF).toByte()
        out[2] = (transaction and 0xFF).toByte()
        out[3] = ((body.size ushr 8) and 0xFF).toByte()
        out[4] = (body.size and 0xFF).toByte()
        body.copyInto(out, 5)
        return out
    }

    private val counter = java.util.concurrent.atomic.AtomicInteger(1)

    /** SDP 的 TransactionID 只要每条请求不同就行。 */
    fun nextTransaction(): Int = counter.getAndIncrement() and 0xFFFF

    const val PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST = 0x06
    const val PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE = 0x07

    /** 属性 0x0004 ProtocolDescriptorList：通道号在它里面。 */
    const val ATTR_PROTOCOL_DESCRIPTOR_LIST = 0x0004

    /** 属性 0x0001 ServiceClassIDList：这条记录是哪个服务。 */
    const val ATTR_SERVICE_CLASS_ID_LIST = 0x0001

    private const val UUID_RFCOMM = 0x0003
    private const val TYPE_UINT = 1
    private const val TYPE_UUID = 3
    private const val TYPE_SEQUENCE = 6
}
