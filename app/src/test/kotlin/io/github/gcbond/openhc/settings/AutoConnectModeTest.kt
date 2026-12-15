package io.github.gcbond.openhc.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 「自动连接手机」四种模式：默认车机客户端模式，「自动」按车机能不能发 BLE 广播分流。 */
class AutoConnectModeTest {

    @Test
    fun defaultIsClientMode() {
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.DEFAULT)
    }

    @Test
    fun onlyOffMeansDisabled() {
        assertTrue(AutoConnectMode.CLIENT.enabled)
        assertTrue(AutoConnectMode.BEACON.enabled)
        assertTrue(AutoConnectMode.AUTO.enabled)
        assertFalse(AutoConnectMode.OFF.enabled)
    }

    @Test
    fun autoFollowsBleSupport() {
        assertEquals(AutoConnectMode.BEACON, AutoConnectMode.resolve(AutoConnectMode.AUTO, bleSupported = true))
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.resolve(AutoConnectMode.AUTO, bleSupported = false))
    }

    @Test
    fun explicitModesAreNotResolved() {
        for (mode in listOf(AutoConnectMode.CLIENT, AutoConnectMode.BEACON, AutoConnectMode.OFF)) {
            assertEquals(mode, AutoConnectMode.resolve(mode, bleSupported = true), "$mode 支持广播")
            assertEquals(mode, AutoConnectMode.resolve(mode, bleSupported = false), "$mode 不支持广播")
        }
    }

    @Test
    fun unknownStoredNameFallsBackToDefault() {
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.fromName(null))
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.fromName(""))
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.fromName("NOT_A_MODE"))
        assertEquals(AutoConnectMode.BEACON, AutoConnectMode.fromName("BEACON"))
    }
}
