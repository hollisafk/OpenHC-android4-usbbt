package io.github.gcbond.openhc.wireless

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 「这次连接要不要提前把车机的本地热点开好留着」的判定（[WirelessNetworkPlan.keepHotspotWarm]）。
 *
 * 回归的是这个坑：选了「扫码连接（直连）」以后，车机仍然提前把本地热点开起来了。
 * 原因是这条判定只排除了「车机自带热点」，漏了「WiFi 直连组」——
 * 开热点会停掉车机自己的 WiFi，直连组就建不起来了。
 */
class WirelessHotspotStandbyTest {

    private fun keep(
        connected: Boolean = true,
        directGroup: Boolean = false,
        carHotspot: Boolean = false,
        reconnect: Boolean = false,
        phoneSeen: Boolean = false,
        wiredOnly: Boolean = false,
        wiredActive: Boolean = false,
    ) = WirelessNetworkPlan.keepHotspotWarm(
        connected = connected,
        directGroup = directGroup,
        carHotspot = carHotspot,
        reconnect = reconnect,
        phoneSeen = phoneSeen,
        wiredOnly = wiredOnly,
        wiredActive = wiredActive,
    )

    @Test
    fun aScanConnectionKeepsTheHotspotWarm() {
        // 扫码连接：默认走车机开热点，热点提前开好等着。
        assertTrue(keep())
    }

    @Test
    fun aDirectGroupConnectionNeverOpensTheLocalHotspot() {
        // 回归：选了「扫码连接（直连）」，不该再开本地热点。
        assertFalse(keep(directGroup = true))
        // 直连 + 车机主动回连，同样不开。
        assertFalse(keep(directGroup = true, reconnect = true, phoneSeen = true))
    }

    @Test
    fun aCarHotspotConnectionNeverOpensTheLocalHotspot() {
        // 用车主自己开的热点：不另开本地热点，免得把车主那个挤掉。
        assertFalse(keep(carHotspot = true))
    }

    @Test
    fun aReconnectWaitsUntilThePhoneIsSeen() {
        // 车机主动回连：手机不在旁边时不顶掉车机自己的 WiFi。
        assertFalse(keep(reconnect = true))
        assertTrue(keep(reconnect = true, phoneSeen = true))
    }

    @Test
    fun noConnectionOrWiredOnlyMeansNoHotspot() {
        assertFalse(keep(connected = false))
        assertFalse(keep(wiredOnly = true))
        // 有线正占着，无线不抢。
        assertFalse(keep(wiredActive = true))
    }

    @Test
    fun directGroupBeatsEveryOtherReason() {
        // 直连优先于其它条件：不管是不是车机主动回连、也不管车机自带热点怎么设，都不开本地热点。
        assertFalse(keep(directGroup = true, carHotspot = false, reconnect = true, phoneSeen = true))
        assertFalse(keep(directGroup = true, wiredOnly = false, wiredActive = false))
    }
}
