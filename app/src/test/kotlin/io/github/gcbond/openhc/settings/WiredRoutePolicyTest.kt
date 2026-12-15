package io.github.gcbond.openhc.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 有线连接方式的三档决策：设置优先，自动档才看 VPN 授权。 */
class WiredRoutePolicyTest {

    @Test
    fun autoUsesTunWhenVpnIsGranted() {
        val route = WiredRoutePolicy.decide(WiredNetworkMode.AUTO, vpnGranted = true)
        assertFalse(route.userStack)
    }

    @Test
    fun autoFallsBackToUserStackWithoutVpn() {
        val route = WiredRoutePolicy.decide(WiredNetworkMode.AUTO, vpnGranted = false)
        assertTrue(route.userStack)
    }

    @Test
    fun explicitTunIgnoresMissingVpn() {
        // 明确选了 TUN：即便没有授权也走 TUN，由会话报「需要授权」，不悄悄降级。
        val route = WiredRoutePolicy.decide(WiredNetworkMode.TUN, vpnGranted = false)
        assertFalse(route.userStack)
    }

    @Test
    fun explicitUserStackIgnoresGrantedVpn() {
        // 车机上常开代理时选这一档：有授权也照样走用户态协议栈，不抢 VPN。
        val route = WiredRoutePolicy.decide(WiredNetworkMode.USER_STACK, vpnGranted = true)
        assertTrue(route.userStack)
    }

    @Test
    fun storedValuesRoundTrip() {
        WiredNetworkMode.entries.forEach { mode ->
            assertEquals(mode, WiredNetworkMode.fromStorage(mode.storageValue))
        }
    }

    @Test
    fun unknownStoredValueFallsBackToAuto() {
        assertEquals(WiredNetworkMode.AUTO, WiredNetworkMode.fromStorage(null))
        assertEquals(WiredNetworkMode.AUTO, WiredNetworkMode.fromStorage(""))
        assertEquals(WiredNetworkMode.AUTO, WiredNetworkMode.fromStorage("something-old"))
    }
}
