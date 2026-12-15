package io.github.gcbond.openhc.platform.net.tcp

/**
 * 发送侧的待确认数据队列。
 *
 * TCP 发送侧要把"发出去但还没被确认"的字节留着，超时后原样重发。本类就是这个缓冲区：
 * ```
 * una（send unacknowledged）  ← 最老的未确认字节
 * nxt（send next）            ← 下一个要发的字节
 * end                         ← 已写入缓冲区的末尾
 * ```
 * `[una, nxt)` 已发出待确认，`[nxt, end)` 已排队待发送，`[una, end)` 都要留着。
 *
 * 缓冲是环形的：确认推进后 `[una, ...)` 的空间可以复用。为简化实现，**不做环形复用**，
 * 而是用一块定长数组加"已确认就整体前移"的策略——投屏场景下窗口很小（几十 KB），前移开销可忽略，
 * 换来的是实现简单、不易出边界错。
 *
 * 线程：本类不做同步，由 [TcpConnection] 在自己的锁里调用。
 */
class SendBuffer(private val capacity: Int) {

    private var data = ByteArray(capacity)

    /** 缓冲里第一个字节的序号。 */
    var una: Int = 0
        private set

    /** 下一个要发送的字节序号。 */
    var nxt: Int = 0
        private set

    /** 已写入缓冲的末尾序号。 */
    var end: Int = 0
        private set

    /** 还没被确认的字节数。 */
    val outstanding: Int get() = Seq.minus(end, una)

    /** 还能再写多少字节。 */
    val writable: Int get() = capacity - outstanding

    /** 初始化起始序号（建连接时用）。 */
    fun reset(startSeq: Int) {
        una = startSeq
        nxt = startSeq
        end = startSeq
    }

    /**
     * 写入一段数据，返回实际写入的字节数（可能为 0，表示缓冲满）。
     *
     * 只写 `[nxt, end)` 之后的空闲部分：**已经发出但未确认的字节不能覆盖**。
     */
    fun write(source: ByteArray, offset: Int, length: Int): Int {
        val room = writable
        if (room <= 0 || length <= 0) return 0
        val count = minOf(room, length)
        // 写入位置在缓冲数组里的下标：缓冲总长 capacity，已用 outstanding 字节。
        val tail = outstanding
        if (tail + count > capacity) {
            // 理论上不会发生：writable 已经保证 outstanding + count <= capacity。
            return 0
        }
        System.arraycopy(source, offset, data, tail, count)
        end += count
        return count
    }

    /** 待发送的那一段（`[nxt, end)`）。 */
    fun pendingLength(): Int = Seq.minus(end, nxt)

    /**
     * 把待发送的一段复制到 [out]，最多 [maxLength] 字节。返回复制长度（0 表示没有待发送数据）。
     *
     * 复制后**不推进 [nxt]**：推进由 [advanceSent] 在真正发出去之后做。
     */
    fun peekPending(out: ByteArray, outOffset: Int, maxLength: Int): Int {
        val available = pendingLength()
        if (available <= 0) return 0
        val count = minOf(available, maxLength)
        val from = Seq.minus(nxt, una)
        System.arraycopy(data, from, out, outOffset, count)
        return count
    }

    /** 已把 [count] 字节发出去，推进 [nxt]。 */
    fun advanceSent(count: Int) {
        if (count <= 0) return
        nxt += count
        if (Seq.after(nxt, end)) nxt = end
    }

    /**
     * 对端确认到 [ack]（不含）。返回是否推进了 [una]。
     *
     * 确认号超出 `[una, nxt]` 范围时按 RFC 793 处理：比 [nxt] 还新的是非法确认，忽略。
     */
    fun acknowledge(ack: Int): Boolean {
        if (!Seq.after(ack, una)) return false
        if (Seq.after(ack, nxt)) return false
        val acked = Seq.minus(ack, una)
        // 整体前移：把未确认的部分挪到数组开头，腾出尾部空间。
        val remaining = outstanding - acked
        if (remaining > 0) {
            System.arraycopy(data, acked, data, 0, remaining)
        }
        una = ack
        // nxt 不会早于 una。
        if (Seq.before(nxt, una)) nxt = una
        if (Seq.before(end, una)) end = una
        return true
    }

    /**
     * 重传准备：把 [nxt] 拉回到 [una]，下次 [peekPending] 会从最老的未确认字节开始重发。
     * 返回是否真的需要重传（有未确认数据）。
     */
    fun rewindForRetransmit(): Boolean {
        if (nxt == una) return false
        nxt = una
        return true
    }

    /** 重传时最多回到哪里（用于超时重传只重发最老的一段，而不是整个窗口）。 */
    fun rewindTo(target: Int): Boolean {
        if (!Seq.before(target, nxt) || Seq.before(target, una)) return false
        nxt = target
        return true
    }

    /** 清空（连接复位时用）。 */
    fun clear() {
        una = 0
        nxt = 0
        end = 0
    }

    /**
     * 为不占缓冲空间的序号预留位置（**SYN 和 FIN 各占一个序号**）。
     *
     * 这类序号没有数据，但对方 ACK 时会算上它，所以 [end] 和 [nxt] 都必须跟着前进，
     * 否则 `acknowledge` 会认为对方的确认号"超出 nxt"而忽略掉，导致握手卡住或挥手永远等不到确认。
     */
    fun reserveSequence(count: Int) {
        if (count <= 0) return
        nxt += count
        end += count
    }

    /** 调试用：当前缓冲内容的副本长度。 */
    fun snapshotLength(): Int = outstanding

    override fun toString(): String =
        "SendBuffer(una=${Seq.format(una)} nxt=${Seq.format(nxt)} end=${Seq.format(end)} " +
            "outstanding=$outstanding cap=$capacity)"
}
