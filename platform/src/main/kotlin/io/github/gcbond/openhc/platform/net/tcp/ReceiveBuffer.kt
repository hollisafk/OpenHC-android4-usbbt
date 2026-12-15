package io.github.gcbond.openhc.platform.net.tcp

/**
 * 接收侧的乱序重组。
 *
 * TCP 段可能乱序到达、重复到达、部分重叠。本类维护一张**按序号排序、互不重叠**的区间表，
 * 把收到的数据整理成连续的一段交给上层。
 *
 * **关键设计：只有一个真相来源。**
 *
 * 表里存的永远是「已收到但还没被上层取走」的数据，按序号升序、互不重叠。
 * 两个序号都从这张表派生，不单独维护，所以不可能不一致：
 * ```
 * rcvNxt    = 表里第一个连续段的末尾（没有连续段时 = delivered）
 * delivered = 上层已经取走的位置（唯一的独立变量）
 * ```
 * 收到数据只是往表里插；[drain] 从 `delivered` 取走并推进 `delivered`；表头因此空出来就删掉。
 * `rcvNxt` 每次访问时按表算出来——**不会出现"推进了 ACK 指针但数据被删掉"或反之的情况**。
 *
 * 投屏场景窗口只有几十 KB，段数很少（通常 1～3 段），每次算 `rcvNxt` 的开销可以忽略。
 *
 * 线程：不做同步，由 TcpConnection 在锁里调用。
 */
class ReceiveBuffer(
    /** 最多缓存多少字节的数据。超出时丢弃新来的段，让对端超时重传。 */
    private val capacity: Int = DEFAULT_CAPACITY,
) {

    /** 一段数据。[seq] 是它第一个字节的序号。 */
    private class Segment(val seq: Int, val data: ByteArray) {
        val end: Int get() = seq + data.size
        val length: Int get() = data.size
    }

    /** 已收到但还没被取走的数据，按序号升序、互不重叠。 */
    private val segments = ArrayList<Segment>()

    /** 已经交给上层的序号。这是本类唯一独立维护的位置变量。 */
    var delivered: Int = 0
        private set

    /** 是否因为缓存不足丢过数据（上层据此决定要不要立刻发 ACK 通告窗口）。 */
    var overflowed = false
        private set

    /**
     * 下一个期望收到的序号，用来回 ACK。
     *
     * 从表派生：表里从 `delivered` 起连续的那一串的末尾；没有连续数据时就是 `delivered`。
     */
    val rcvNxt: Int
        get() {
            var cursor = delivered
            for (segment in segments) {
                if (Seq.after(segment.seq, cursor)) break
                if (Seq.after(segment.end, cursor)) cursor = segment.end
            }
            return cursor
        }

    fun reset(startSeq: Int) {
        delivered = startSeq
        segments.clear()
        overflowed = false
    }

    /** 已收到但还没被上层取走的字节数。 */
    fun bufferedBytes(): Int = segments.sumOf { it.length }

    /**
     * 收到一段数据，`data[offset, offset+length)` 的序号从 [seq] 开始（SYN/FIN 占用的序号已由调用方排除）。
     *
     * 返回**新变连续的字节数**，调用方据此决定是否立刻发 ACK。
     */
    fun receive(seq: Int, data: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0) return 0
        val end = seq + length

        // 整段都收过了：重复段或过期段，丢掉。
        val known = rcvNxt
        if (Seq.atOrBefore(end, known)) return 0

        // 剪掉已经收过的前缀。
        val skip = if (Seq.before(seq, known)) Seq.minus(known, seq) else 0
        if (skip >= length) return 0
        val fresh = length - skip
        val freshSeq = seq + skip

        // 缓存不够就先丢掉这一段，让对端重传（比让缓冲无限增长安全）。
        if (bufferedBytes() + fresh > capacity) {
            overflowed = true
            return 0
        }

        val copy = ByteArray(fresh)
        System.arraycopy(data, offset + skip, copy, 0, fresh)
        insert(Segment(freshSeq, copy))
        // 推进量 = 新的 rcvNxt 减旧的。
        return Seq.minus(rcvNxt, known)
    }

    /**
     * 取走从 [delivered] 开始连续的数据，写进 [out]，返回字节数。
     *
     * [maxLength] 不够时只取一部分，剩下的留在表里，下次接着取。
     */
    fun drain(out: ByteArray, outOffset: Int, maxLength: Int): Int {
        var written = 0
        while (written < maxLength && segments.isNotEmpty()) {
            val first = segments[0]
            // 表头必须接在 delivered 上；中间有空洞就停。
            if (Seq.after(first.seq, delivered)) break
            // 表头整段都在 delivered 之前（已经被取走），删掉。
            if (!Seq.after(first.end, delivered)) {
                segments.removeAt(0)
                continue
            }
            val skip = Seq.minus(delivered, first.seq)
            val available = first.length - skip
            val count = minOf(available, maxLength - written)
            System.arraycopy(first.data, skip, out, outOffset + written, count)
            written += count
            delivered += count
            if (count == available) {
                segments.removeAt(0)
            } else {
                // 只取走一部分：把剩下的裁成新段放回表头。
                val rest = ByteArray(available - count)
                System.arraycopy(first.data, skip + count, rest, 0, rest.size)
                segments[0] = Segment(delivered, rest)
            }
        }
        return written
    }

    /** 插入一段，保持排序且互不重叠（先到先得，后到的重叠部分被裁掉）。 */
    private fun insert(segment: Segment) {
        var index = 0
        while (index < segments.size && Seq.before(segments[index].seq, segment.seq)) index++
        segments.add(index, segment)
        normalize()
    }

    /** 裁掉重叠：保留序号靠前的那一段，后面的只留不重叠的尾巴。 */
    private fun normalize() {
        if (segments.size <= 1) return
        // sortWith 要求「a 排在 b 前面时返回负数」。Seq.diff(a, b) = b - a，正数表示 b 更晚，
        // 所以要让 a 排前面（a 更早）时它返回的正是负数——直接用 diff(a, b) 是对的。
        segments.sortWith { a, b -> Seq.diff(b.seq, a.seq) }
        var i = 0
        while (i < segments.size - 1) {
            val current = segments[i]
            val next = segments[i + 1]
            when {
                // 后一段完全被前一段覆盖。
                !Seq.after(next.end, current.end) -> segments.removeAt(i + 1)
                // 后一段和前一段有重叠：裁掉重叠的前缀。
                Seq.before(next.seq, current.end) -> {
                    val skip = Seq.minus(current.end, next.seq)
                    val rest = ByteArray(next.length - skip)
                    System.arraycopy(next.data, skip, rest, 0, rest.size)
                    segments[i + 1] = Segment(current.end, rest)
                    i++
                }
                else -> i++
            }
        }
    }

    /** 清空。 */
    fun clear() {
        segments.clear()
        overflowed = false
    }

    override fun toString(): String =
        "ReceiveBuffer(rcvNxt=${Seq.format(rcvNxt)} delivered=${Seq.format(delivered)} " +
            "${segments.size} 段 ${bufferedBytes()} 字节)"

    companion object {
        /** 默认缓存上限：64KB，够覆盖常见的乱序深度。 */
        const val DEFAULT_CAPACITY = 64 * 1024
    }
}
