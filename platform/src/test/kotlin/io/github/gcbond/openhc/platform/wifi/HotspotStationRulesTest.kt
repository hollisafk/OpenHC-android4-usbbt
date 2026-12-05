package io.github.gcbond.openhc.platform.wifi

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 开热点前先关车机 WiFi 的判断。实测 GM-W（安卓 5.1）WiFi 开着时 `setWifiApEnabled` 静默失败，
 * 所以老系统上必须先把 WiFi 关下去再申请；等不到就放弃等待直接申请，别把连接拖到超时。
 */
class HotspotStationRulesTest {

    private val sdk51 = 22
    private val sdk90 = 28

    @Test
    fun newerSystemsLetTheSystemHandleStationWifi() {
        // 安卓 8.0 起走 startLocalOnlyHotspot，系统自己处理终端 WiFi，我们不插手。
        for (sdk in 26..36) {
            assertEquals(
                HotspotStationRules.Action.REQUEST,
                HotspotStationRules.decide(sdk, stationOn = true, askedAtMillis = null, nowMillis = 0),
                "安卓 API $sdk 不该由应用去关 WiFi",
            )
        }
        assertEquals(false, HotspotStationRules.needsStationOff(sdk90))
    }

    @Test
    fun stationAlreadyOffGoesStraightToRequest() {
        assertEquals(
            HotspotStationRules.Action.REQUEST,
            HotspotStationRules.decide(sdk51, stationOn = false, askedAtMillis = null, nowMillis = 0),
        )
    }

    @Test
    fun stationOnDisablesItFirstThenWaits() {
        val asked = 1_000L
        // 还没请求过：先关。
        assertEquals(
            HotspotStationRules.Action.DISABLE_STATION_FIRST,
            HotspotStationRules.decide(sdk51, stationOn = true, askedAtMillis = null, nowMillis = 0),
        )
        // 请求过、还没关下去：等。
        assertEquals(
            HotspotStationRules.Action.WAIT_STATION_OFF,
            HotspotStationRules.decide(sdk51, stationOn = true, askedAtMillis = asked, nowMillis = asked + 1_000),
        )
        // 关下去以后 stationOn 变 false，直接申请（由上面那条覆盖）。
        assertEquals(
            HotspotStationRules.Action.REQUEST,
            HotspotStationRules.decide(sdk51, stationOn = false, askedAtMillis = asked, nowMillis = asked + 1_000),
        )
    }

    @Test
    fun waitsUntilTheDeadlineThenGivesUp() {
        val asked = 5_000L
        val deadline = HotspotStationRules.STATION_OFF_WAIT_MILLIS
        // 刚好到点之前还在等。
        assertEquals(
            HotspotStationRules.Action.WAIT_STATION_OFF,
            HotspotStationRules.decide(sdk51, stationOn = true, askedAtMillis = asked, nowMillis = asked + deadline - 1),
        )
        // 到点还没关下去：不再等，直接申请。
        assertEquals(
            HotspotStationRules.Action.GIVE_UP_WAITING,
            HotspotStationRules.decide(sdk51, stationOn = true, askedAtMillis = asked, nowMillis = asked + deadline),
        )
    }

    @Test
    fun everyLegacyVersionNeedsIt() {
        // 安卓 4.1～7.1（API 16～25）都走旧的 setWifiApEnabled。
        for (sdk in 16..25) {
            assertEquals(true, HotspotStationRules.needsStationOff(sdk), "安卓 API $sdk 应该先关 WiFi")
        }
    }
}
