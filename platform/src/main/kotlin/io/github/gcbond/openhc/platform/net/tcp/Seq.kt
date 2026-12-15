package io.github.gcbond.openhc.platform.net.tcp

/**
 * TCP 序号运算。
 *
 * TCP 的序号是 32 位**回绕**的：`0xFFFFFFFF` 的下一个是 `0`。直接用 `<`、`>` 比较会在回绕点出错，
 * 所以所有比较都换成"环上距离"，按 RFC 1982 的序列号算术做：
 * ```
 * 相对距离(a, b) = (b - a) 按 32 位有符号解释
 * ```
 * 结果是正数表示 b 在 a 之后（a 早于 b），负数表示 b 在 a 之前。差值绝对值必须小于 2^31 才有意义——
 * 一条连接的窗口远小于这个数，实际不会碰到边界。
 *
 * 所有函数都接受 Int（Kotlin 的 Int 就是 32 位，溢出自动回绕，正好符合 TCP 语义）。
 */
object Seq {

    /** 2^31，环上一半。 */
    const val HALF = 0x80000000.toInt()

    /** `b` 相对 `a` 的有符号距离。正数表示 `b` 在 `a` 之后。 */
    fun diff(a: Int, b: Int): Int = b - a

    /** `a` 是否在 `b` 之前（严格）。 */
    fun before(a: Int, b: Int): Boolean = diff(a, b) > 0

    /** `a` 是否在 `b` 之后（严格）。 */
    fun after(a: Int, b: Int): Boolean = diff(a, b) < 0

    /** `a` 是否不在 `b` 之前（即 `a >= b`，环上意义）。 */
    fun atOrAfter(a: Int, b: Int): Boolean = diff(a, b) <= 0

    /** `a` 是否不在 `b` 之后（即 `a <= b`）。 */
    fun atOrBefore(a: Int, b: Int): Boolean = diff(a, b) >= 0

    /**
     * `[start, start + length)` 这个区间是否包含 `seq`。
     *
     * 区间长度必须小于 2^31（TCP 窗口远小于这个值）。`length == 0` 时空区间不包含任何序号。
     */
    fun inRange(seq: Int, start: Int, length: Int): Boolean {
        if (length <= 0) return false
        val d = diff(start, seq)
        return d in 0 until length
    }

    /** 加上一个非负偏移。 */
    fun add(seq: Int, offset: Int): Int = seq + offset

    /** 两个序号的差（`a - b`，环上意义），用于算"还差多少字节"。 */
    fun minus(a: Int, b: Int): Int = a - b

    /** 取两个序号里较早的那个。 */
    fun min(a: Int, b: Int): Int = if (before(a, b)) a else b

    /** 取两个序号里较晚的那个。 */
    fun max(a: Int, b: Int): Int = if (after(a, b)) a else b

    /** 无符号比较用的 long 视图（只在确实需要比大小的场合用，例如日志排序）。 */
    fun toUnsigned(seq: Int): Long = seq.toLong() and 0xFFFFFFFFL

    /** 日志用：无符号十进制。 */
    fun format(seq: Int): String = toUnsigned(seq).toString()
}
