package io.github.gcbond.openhc.platform.usbbt

/**
 * SDP 服务端：手机连上来先查服务，问「FE35 在哪个通道」，答对了才能继续 RFCOMM。
 *
 * 只实现 HiCar 用得到的三个请求：
 * - `ServiceSearchRequest`（0x02）：按 UUID 找记录，回记录句柄；
 * - `ServiceAttributeRequest`（0x04）：按句柄取属性；
 * - `ServiceSearchAttributeRequest`（0x06）：一步到位（安卓手机常用这个）。
 *
 * 不实现 `ServiceSearchAttributeRequest` 的续包：车机这边的记录只有几百字节，一次就放得下，
 * 回包里 ContinuationState 一律是 0（没有后续）。
 *
 * 纯 Kotlin，不引用安卓类，可在 `platform/src/test` 里直接跑单元测试。
 */
class SdpServer(private val log: (String) -> Unit = {}) {

    /** 一条服务记录。属性值已经是编码好的数据元素（DE），原样回给对端。 */
    class Record(
        val handle: Int,
        val uuids: List<Sdp.Uuid>,
        val attributes: Map<Int, ByteArray>,
    )

    private val lock = Any()
    private val records = LinkedHashMap<Int, Record>()
    private var nextHandle = 0x00010000

    /** 登记一条记录，返回句柄。句柄从 0x00010000 起，和系统栈的习惯一致。 */
    fun register(record: Record): Int = synchronized(lock) {
        records[record.handle] = record
        record.handle
    }

    /** 按 UUID 建一条 RFCOMM 服务记录并登记。返回记录句柄。 */
    fun registerRfcomm(
        serviceName: String,
        uuid: Sdp.Uuid,
        channel: Int,
        profileVersion: Int = 0x0100,
    ): Int = synchronized(lock) {
        val handle = nextHandle
        nextHandle += 1
        val attributes = Sdp.rfcommRecord(handle, serviceName, uuid, channel, profileVersion)
        val record = Record(handle, listOf(uuid), attributes)
        records[handle] = record
        log("SDP 登记记录 0x${handle.toString(16)}：$serviceName，UUID ${uuid.text}，通道 $channel")
        handle
    }

    fun unregister(handle: Int) {
        synchronized(lock) { records.remove(handle) }
        log("SDP 注销记录 0x${handle.toString(16)}")
    }

    fun clear() {
        synchronized(lock) { records.clear() }
    }

    /**
     * 处理一个完整的 SDP PDU，返回要写回去的 PDU；返回 null 表示这包不合法、直接丢。
     *
     * 入参是 L2CAP 送来的 SDU（已去掉 L2CAP 头），出参同样不含 L2CAP 头。
     */
    fun onPdu(data: ByteArray): ByteArray? {
        if (data.size < 5) {
            log("SDP 包太短（${data.size} 字节），丢弃")
            return null
        }
        val pduId = data[0].toInt() and 0xFF
        // PDU 头也是大端：事务号和长度都是「高位在前」。
        // 按小端读会把 `00 0f` 读成 0x0F00，看起来像「长度不对」，请求就被无声丢掉。
        val transaction = be16At(data, 1)
        val length = be16At(data, 3)
        if (length < 0 || data.size < 5 + length) {
            log("SDP 声明长度 $length，实到 ${data.size - 5}，丢弃")
            return null
        }
        val params = data.copyOfRange(5, 5 + length)
        return try {
            when (pduId) {
                PDU_SERVICE_SEARCH_REQUEST -> onServiceSearch(transaction, params)
                PDU_SERVICE_ATTRIBUTE_REQUEST -> onServiceAttribute(transaction, params)
                PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST -> onServiceSearchAttribute(transaction, params)
                else -> {
                    log("SDP 不支持的请求 0x${pduId.toString(16)}")
                    errorResponse(transaction, ERROR_UNSUPPORTED)
                }
            }
        } catch (e: RuntimeException) {
            log("SDP 请求解析失败：${e.javaClass.simpleName} ${e.message}")
            errorResponse(transaction, ERROR_INVALID_SYNTAX)
        }
    }

    // ---------------------------------------------------------------- 三个请求

    private fun onServiceSearch(transaction: Int, params: ByteArray): ByteArray {
        val cursor = Sdp.Cursor(params)
        val pattern = cursor.readUuidSequence() ?: return errorResponse(transaction, ERROR_INVALID_SYNTAX)
        val maxRecords = cursor.readU16()
        val all = match(pattern)
        // MaximumServiceRecordCount 是上限，不是要求；超了就只回前面这些。
        val matched = if (maxRecords in 1 until all.size) all.subList(0, maxRecords) else all
        log("SDP 查服务 ${pattern.joinToString { it.text }}：命中 ${matched.size} 条")
        val body = java.io.ByteArrayOutputStream()
        body.write(be16(matched.size))
        body.write(be16(matched.size))
        for (record in matched) body.write(be32(record.handle))
        body.write(0) // ContinuationState：没有后续
        return pdu(PDU_SERVICE_SEARCH_RESPONSE, transaction, body.toByteArray())
    }

    private fun onServiceAttribute(transaction: Int, params: ByteArray): ByteArray {
        val cursor = Sdp.Cursor(params)
        val handle = cursor.readU32()
        cursor.readU16() // MaximumAttributeByteCount：记录都很小，不分包
        val wanted = cursor.readAttributeIdList() ?: return errorResponse(transaction, ERROR_INVALID_SYNTAX)
        val record = synchronized(lock) { records[handle] }
            ?: return errorResponse(transaction, ERROR_INVALID_HANDLE)
        val list = Sdp.attributeList(record.attributes, wanted)
        val body = java.io.ByteArrayOutputStream()
        body.write(be16(list.size))
        body.write(list)
        body.write(0)
        return pdu(PDU_SERVICE_ATTRIBUTE_RESPONSE, transaction, body.toByteArray())
    }

    private fun onServiceSearchAttribute(transaction: Int, params: ByteArray): ByteArray {
        val cursor = Sdp.Cursor(params)
        val pattern = cursor.readUuidSequence() ?: return errorResponse(transaction, ERROR_INVALID_SYNTAX)
        cursor.readU16() // MaximumAttributeByteCount
        val wanted = cursor.readAttributeIdList() ?: return errorResponse(transaction, ERROR_INVALID_SYNTAX)
        val matched = match(pattern)
        log("SDP 查服务+属性 ${pattern.joinToString { it.text }}：命中 ${matched.size} 条")
        val lists = java.io.ByteArrayOutputStream()
        for (record in matched) lists.write(Sdp.attributeList(record.attributes, wanted))
        // AttributeLists 外面**必须再包一层 SEQUENCE**。
        //
        // AOSP 客户端解析 0x07 响应时是这样做的（sdp_discovery.cc）：
        //   type = *p++;
        //   if ((type >> 3) != DATA_ELE_SEQ_DESC_TYPE) → SDP_ILLEGAL_PARAMETER，直接断开
        //   p = sdpu_get_len_from_type(...);
        //   if ((p + seq_len) != p_end) → SDP_INVALID_CONT_STATE，直接断开
        // 也就是说外层 SEQUENCE 的长度必须**精确覆盖**后面所有的字节，一条不多一条不少。
        // 少了这层包装，手机看到的就是「属性列表不是 SEQUENCE」，当场断链 —— 表现就是扫码后一直转圈。
        val encoded = Sdp.sequence(lists.toByteArray())
        val body = java.io.ByteArrayOutputStream()
        // AttributeListsByteCount：外层 SEQUENCE **包含自身头**的总字节数。
        body.write(be16(encoded.size))
        body.write(encoded)
        body.write(0) // ContinuationState：没有后续
        return pdu(PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE, transaction, body.toByteArray())
    }

    /** 按 UUID 集合找记录：请求里的 UUID 必须全在这条记录里（SDP 的匹配语义）。 */
    private fun match(pattern: List<Sdp.Uuid>): List<Record> = synchronized(lock) {
        if (pattern.isEmpty()) return emptyList()
        records.values.filter { record ->
            pattern.all { wanted -> record.uuids.any { it.sameAs(wanted) } }
        }
    }

    private fun errorResponse(transaction: Int, error: Int): ByteArray =
        pdu(PDU_ERROR_RESPONSE, transaction, be16(error))

    /**
     * SDP 参数里的整数是**大端**（和 PDU 头相反，头是小端）。写反了对方会读成天文数字，
     * 表现为「查到了很多条服务」然后连不上。
     */
    private fun be16(value: Int): ByteArray =
        byteArrayOf(((value ushr 8) and 0xFF).toByte(), (value and 0xFF).toByte())

    /** 读大端 16 位整数。 */
    private fun be16At(bytes: ByteArray, offset: Int): Int =
        if (offset + 1 >= bytes.size) {
            -1
        } else {
            ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
        }

    private fun be32(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte(),
    )

    private fun pdu(id: Int, transaction: Int, body: ByteArray): ByteArray {
        val out = ByteArray(5 + body.size)
        out[0] = id.toByte()
        // 事务号与长度都是大端（高位在前）。
        out[1] = ((transaction ushr 8) and 0xFF).toByte()
        out[2] = (transaction and 0xFF).toByte()
        out[3] = ((body.size ushr 8) and 0xFF).toByte()
        out[4] = (body.size and 0xFF).toByte()
        body.copyInto(out, 5)
        return out
    }

    companion object {
        const val PDU_ERROR_RESPONSE = 0x01
        const val PDU_SERVICE_SEARCH_REQUEST = 0x02
        const val PDU_SERVICE_SEARCH_RESPONSE = 0x03
        const val PDU_SERVICE_ATTRIBUTE_REQUEST = 0x04
        const val PDU_SERVICE_ATTRIBUTE_RESPONSE = 0x05
        const val PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST = 0x06
        const val PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE = 0x07

        /** 错误码（SDP 规范 §4.4.1）。 */
        const val ERROR_INVALID_SYNTAX = 0x0003
        const val ERROR_INVALID_HANDLE = 0x0002
        const val ERROR_UNSUPPORTED = 0x0005
    }
}
