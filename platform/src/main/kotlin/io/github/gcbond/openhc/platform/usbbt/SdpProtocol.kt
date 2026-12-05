package io.github.gcbond.openhc.platform.usbbt

/**
 * SDP 的数据元素编码与解析。
 *
 * 注意字节序：**SDP 是大端**（网络序），而它下面的 L2CAP / HCI 是小端。这个差别是 SDP 实现里最容易错的地方。
 *
 * 数据元素头一个字节：`(类型 << 3) | 长度索引`。长度索引 0～4 表示固定长度 1/2/4/8/16，
 * 5 表示后面跟 1 字节实际长度，6 表示跟 2 字节实际长度。
 *
 * 只实现服务端需要的部分：无符号整数、UUID、文本、序列。
 */
object Sdp {

    /** 蓝牙基址 UUID：`00000000-0000-1000-8000-00805F9B34FB`。16 位 UUID 都是它的缩短写法。 */
    private val BASE_TAIL = byteArrayOf(
        0x00, 0x00, 0x10, 0x00, 0x80.toByte(), 0x00, 0x00, 0x80.toByte(),
        0x5F, 0x9B.toByte(), 0x34, 0xFB.toByte(),
    )

    /**
     * 一个 UUID：16 位（短）或 128 位（长）。
     *
     * 比对时做归一化——把基址派生的 128 位当成对应的 16 位看。不做这一步的话，
     * 手机按 128 位查、车机按 16 位登记就会「查不到服务」，而两边都没报错，很难查。
     */
    class Uuid private constructor(
        /** 16 位形式；不是短 UUID 时为 -1。 */
        val short: Int,
        /** 16 字节大端形式。 */
        val bytes: ByteArray,
    ) {
        val isShort: Boolean get() = short >= 0

        /** `0xFE35` 这样的展示形式。 */
        val text: String
            get() = if (isShort) {
                "0x" + ((short or 0x10000).toString(16).substring(1).uppercase())
            } else {
                bytes.joinToString("") { ((it.toInt() and 0xFF) or 0x100).toString(16).substring(1) }
                    .uppercase()
                    .chunked(8)
                    .joinToString("-")
            }

        fun sameAs(other: Uuid): Boolean = bytes.contentEquals(other.bytes)

        /** 编码成数据元素。 */
        fun element(): ByteArray =
            if (isShort) Sdp.element(3, byteArrayOf((short ushr 8).toByte(), (short and 0xFF).toByte()))
            else Sdp.element(3, bytes)

        companion object {
            fun of16(value: Int): Uuid {
                val body = ByteArray(16)
                body[2] = ((value ushr 8) and 0xFF).toByte()
                body[3] = (value and 0xFF).toByte()
                BASE_TAIL.copyInto(body, 4)
                return Uuid(value and 0xFFFF, body)
            }

            fun of128(bytes: ByteArray): Uuid {
                require(bytes.size == 16) { "128 位 UUID 要 16 字节" }
                return Uuid(shortOf(bytes), bytes.copyOf())
            }

            /** 是基址派生的就取出 16 位值，否则 -1。 */
            private fun shortOf(bytes: ByteArray): Int {
                if (bytes[0] != 0.toByte() || bytes[1] != 0.toByte()) return -1
                for (i in 4 until 16) if (bytes[i] != BASE_TAIL[i - 4]) return -1
                return ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
            }

            /** 从 `0000FE35-0000-1000-8000-00805F9B34FB` 这样的文本解析；解析不了返回 null。 */
            fun parse(text: String): Uuid? {
                val hex = text.replace("-", "")
                if (hex.length != 32 || !hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
                val bytes = ByteArray(16)
                for (i in 0 until 16) {
                    bytes[i] = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: return null
                }
                return of128(bytes)
            }
        }
    }

    // ---------------------------------------------------------------- 编码

    /**
     * 通用数据元素：类型 + 长度 + 内容。
     *
     * 整数和 UUID 优先用**定长**编码（1/2/4/8/16 字节直接写在头字节里）：
     * `UINT16` 是 `0x09 xx xx`、`UUID16` 是 `0x19 xx xx`。用「带长度字节」的写法（`0x0D 0x02 …`）
     * 规范上也算合法，但会多占一个字节，有些实现按定长去认，稳妥起见按规范的标准形式写。
     */
    fun element(type: Int, body: ByteArray): ByteArray {
        if (type == 1 || type == 3) {
            val fixed = when (body.size) {
                1 -> 0
                2 -> 1
                4 -> 2
                8 -> 3
                16 -> 4
                else -> -1
            }
            if (fixed >= 0) return byteArrayOf(((type shl 3) or fixed).toByte()) + body
        }
        val header = when {
            body.size <= 0xFF -> byteArrayOf(((type shl 3) or 5).toByte(), body.size.toByte())
            body.size <= 0xFFFF -> byteArrayOf(
                ((type shl 3) or 6).toByte(),
                (body.size ushr 8).toByte(),
                (body.size and 0xFF).toByte(),
            )
            else -> throw IllegalArgumentException("SDP 数据元素超过 65535 字节")
        }
        return header + body
    }

    fun uint8(value: Int): ByteArray = element(1, byteArrayOf(value.toByte()))

    fun uint16(value: Int): ByteArray =
        element(1, byteArrayOf((value ushr 8).toByte(), (value and 0xFF).toByte()))

    fun uint32(value: Int): ByteArray = element(
        1,
        byteArrayOf(
            ((value ushr 24) and 0xFF).toByte(),
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte(),
        ),
    )

    fun sequence(children: ByteArray): ByteArray = element(6, children)

    fun sequence(vararg children: ByteArray): ByteArray = element(6, children.reduce { a, b -> a + b })

    fun text(value: String): ByteArray = element(5, value.toByteArray(Charsets.UTF_8))

    // ---------------------------------------------------------------- 属性表

    /** 请求里要哪些属性。0x0000～0xFFFF 表示全要。 */
    class AttrIds(private val ranges: List<IntRange>) {
        fun contains(id: Int): Boolean = ranges.any { id in it }

        val wantsAll: Boolean get() = ranges.any { it.first <= 0 && it.last >= 0xFFFF }

        companion object {
            val ALL = AttrIds(listOf(0..0xFFFF))
        }
    }

    /** 把记录里的属性按请求挑出来，拼成 `SEQUENCE { UINT16 属性ID, 值 } …`，属性 ID 升序。 */
    fun attributeList(attributes: Map<Int, ByteArray>, wanted: AttrIds): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        for ((id, value) in attributes.entries.sortedBy { it.key }) {
            if (wanted.contains(id)) {
                body.write(uint16(id))
                body.write(value)
            }
        }
        return sequence(body.toByteArray())
    }

    /**
     * 一条 RFCOMM 服务记录（HiCar 的 FE35 / FE36 都是这个形状）。
     *
     * 关键属性：
     * - `0x0001` ServiceClassIDList：查服务时比的就是这里；
     * - `0x0004` ProtocolDescriptorList：**通道号在这里**，手机按它直连 RFCOMM；
     * - `0x0005` BrowseGroupList：不写有的手机在「附近设备」里列不出来；
     * - `0x0100` ServiceName。
     *
     * 注意 `0x0000`（ServiceRecordHandle）**不放在属性表里**：句柄是 SDP 记录句柄，
     * 服务端在「按句柄查属性」的请求里单独传它，当成普通属性塞进列表会让客户端解析错位。
     */
    fun rfcommRecord(
        handle: Int,
        serviceName: String,
        uuid: Uuid,
        channel: Int,
        profileVersion: Int = 0x0100,
    ): Map<Int, ByteArray> {
        val attributes = LinkedHashMap<Int, ByteArray>()
        attributes[0x0001] = sequence(uuid.element())
        attributes[0x0004] = sequence(
            sequence(UUID_L2CAP.element(), uint16(PSM_RFCOMM)),
            sequence(UUID_RFCOMM.element(), uint8(channel)),
        )
        attributes[0x0005] = sequence(UUID_PUBLIC_BROWSE_ROOT.element())
        if (uuid.isShort) {
            attributes[0x0009] = sequence(sequence(uuid.element(), uint16(profileVersion)))
        }
        attributes[0x0100] = text(serviceName)
        return attributes
    }

    private val UUID_L2CAP = Uuid.of16(0x0100)
    private val UUID_RFCOMM = Uuid.of16(0x0003)
    private val UUID_PUBLIC_BROWSE_ROOT = Uuid.of16(0x1002)

    const val PSM_RFCOMM = 0x0003

    // ---------------------------------------------------------------- 解析

    /** 解析请求参数用的游标。越界一律返回空值，由调用方转成「语法错误」。 */
    class Cursor(private val bytes: ByteArray) {
        private var pos = 0

        fun readU8(): Int {
            if (pos >= bytes.size) return -1
            return bytes[pos++].toInt() and 0xFF
        }

        fun readU16(): Int {
            if (pos + 1 >= bytes.size) return -1
            val value = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
            pos += 2
            return value
        }

        fun readU32(): Int {
            if (pos + 3 >= bytes.size) return -1
            var value = 0
            for (i in 0 until 4) value = (value shl 8) or (bytes[pos + i].toInt() and 0xFF)
            pos += 4
            return value
        }

        fun readBytes(count: Int): ByteArray? {
            if (count < 0 || pos + count > bytes.size) return null
            val out = bytes.copyOfRange(pos, pos + count)
            pos += count
            return out
        }

        /** 读一个数据元素，返回类型和内容；解不出来返回 null。 */
        class Element(val type: Int, val body: ByteArray)

        fun readElement(): Element? {
            if (pos >= bytes.size) return null
            val header = bytes[pos++].toInt() and 0xFF
            val type = header ushr 3
            val index = header and 0x07
            val size = when (index) {
                0 -> 1
                1 -> 2
                2 -> 4
                3 -> 8
                4 -> 16
                5 -> readU8()
                6 -> readU16()
                else -> return null
            }
            if (size < 0) return null
            val body = readBytes(size) ?: return null
            return Element(type, body)
        }

        /** 读 `SEQUENCE { UUID, … }`，也就是服务查询里的 UUID 过滤条件。 */
        fun readUuidSequence(): List<Uuid>? {
            val element = readElement() ?: return null
            if (element.type != 6) return null
            val inner = Cursor(element.body)
            val out = ArrayList<Uuid>(4)
            while (true) {
                val item = inner.readElement() ?: break
                if (item.type != 3) return null
                when (item.body.size) {
                    2 -> out.add(Uuid.of16(((item.body[0].toInt() and 0xFF) shl 8) or (item.body[1].toInt() and 0xFF)))
                    4 -> out.add(Uuid.of16(((item.body[2].toInt() and 0xFF) shl 8) or (item.body[3].toInt() and 0xFF)))
                    16 -> out.add(Uuid.of128(item.body))
                    else -> return null
                }
            }
            return if (out.isEmpty()) null else out
        }

        /**
         * 读属性 ID 列表。
         *
         * 列表里每一项有两种写法：
         * - 2 字节 UINT16：单个属性 ID；
         * - 4 字节 UINT32：**区间**，高 16 位是起始属性 ID、低 16 位是结束属性 ID。
         *
         * 区间这一条不看懂就一定会出错：手机查全量属性时发的是
         * `0x0000FFFF`（0x0000～0xFFFF 全部属性），当成单个 ID 读出来就是
         * 「只要属性 0xFFFF」——一个不存在的属性，于是回一个空属性表，
         * 手机看不到 RFCOMM 通道号，连接就没下文。
         */
        fun readAttributeIdList(): AttrIds? {
            val element = readElement() ?: return null
            if (element.type != 6) return null
            val inner = Cursor(element.body)
            val ranges = ArrayList<IntRange>()
            while (true) {
                val item = inner.readElement() ?: break
                if (item.type != 1) return null
                when (item.body.size) {
                    1 -> ranges.add((item.body[0].toInt() and 0xFF)..(item.body[0].toInt() and 0xFF))
                    2 -> {
                        val id = ((item.body[0].toInt() and 0xFF) shl 8) or (item.body[1].toInt() and 0xFF)
                        ranges.add(id..id)
                    }
                    4 -> {
                        // 区间：高 16 位起始、低 16 位结束
                        val start = ((item.body[0].toInt() and 0xFF) shl 8) or (item.body[1].toInt() and 0xFF)
                        val end = ((item.body[2].toInt() and 0xFF) shl 8) or (item.body[3].toInt() and 0xFF)
                        ranges.add(start..end)
                    }
                    else -> return null
                }
            }
            if (ranges.isEmpty()) return null
            return AttrIds(ranges)
        }
    }
}
