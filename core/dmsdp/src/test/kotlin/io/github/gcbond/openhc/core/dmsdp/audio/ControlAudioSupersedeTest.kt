package io.github.gcbond.openhc.core.dmsdp.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlAudioSupersedeTest {

    @Test
    fun `数据连接没送过声音时控制连接照旧放`() {
        assertFalse(ControlAudioSupersede.drop(true, 1_000L, ControlAudioSupersede.NEVER))
    }

    @Test
    fun `数据连接在送声音时丢掉控制连接的那一份`() {
        assertTrue(ControlAudioSupersede.drop(true, 1_000L, 900L))
        assertTrue("正好卡在时限上也丢", ControlAudioSupersede.drop(true, 1_000L, 1_000L - ControlAudioSupersede.DATA_ACTIVE_MILLIS))
    }

    @Test
    fun `数据连接的声音停了一会儿后控制连接恢复`() {
        assertFalse(ControlAudioSupersede.drop(true, 10_000L, 1_000L))
    }

    @Test
    fun `数据连接自己的包永远不丢`() {
        assertFalse(ControlAudioSupersede.drop(false, 1_000L, 900L))
    }
}
