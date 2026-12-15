package io.github.gcbond.openhc.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 崩溃日志的正文。只测纯逻辑的 [CrashHandler.describe]：
 * 真去 [CrashHandler.record] 会写文件和 logcat，JVM 单测里跑不了。
 */
class CrashHandlerTest {

    private val thread = Thread.currentThread()

    @Test
    fun describeCarriesVersionThreadAndFullStack() {
        val boom = IllegalStateException("解码器没了")
        val text = CrashHandler.describe(thread, boom, "0.3.3-android4(308)")

        val first = text.lineSequence().first()
        assertTrue(first.startsWith("闪退：java.lang.IllegalStateException: 解码器没了"), first)
        // 版本号必须带上：判断是不是旧包全靠它。
        assertTrue(text.contains("版本 0.3.3-android4(308)"), text)
        assertTrue(text.contains("线程 ${thread.name}"), text)
        // 完整堆栈，包括异常类名和这一行调用。
        assertTrue(text.contains("java.lang.IllegalStateException: 解码器没了"), text)
        assertTrue(text.contains("CrashHandlerTest"), text)
    }

    @Test
    fun describeKeepsCausedByChain() {
        val root = IllegalArgumentException("根因")
        val wrapped = RuntimeException("外层", root)
        val text = CrashHandler.describe(thread, wrapped, "0.3.3-android4(308)")

        // 只看最外层会丢掉真正的原因，Caused by 必须留着。
        assertTrue(text.contains("Caused by: java.lang.IllegalArgumentException: 根因"), text)
        assertEquals(1, Regex("Caused by").findAll(text).count(), "只有一层 cause 就只该出现一次")
    }

    @Test
    fun describeHandlesExceptionWithoutMessage() {
        val text = CrashHandler.describe(thread, NullPointerException(), "0.3.3-android4(308)")
        val first = text.lineSequence().first()
        // 没有 message 时不要拖个空的冒号尾巴。
        assertEquals("闪退：java.lang.NullPointerException", first)
    }
}
