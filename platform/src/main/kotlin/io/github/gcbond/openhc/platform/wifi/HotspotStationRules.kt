package io.github.gcbond.openhc.platform.wifi

/**
 * 开热点前要不要先关掉车机自己的 WiFi（终端模式）。
 *
 * 有些车机（实测 GM-W，安卓 5.1）WiFi 开着的时候直接调 `setWifiApEnabled` 是**静默失败**的：
 * 系统收下了调用、状态机也进了 `SoftApStartedState`，但 `ap0` 一直起不来，`getWifiApState()` 始终不是
 * ENABLED，应用只能等到超时。手动把 WiFi 关掉再开热点就正常。
 *
 * 单射频的机器本来也该由系统自己「开热点时把 WiFi 断掉」，但上面这类 ROM 没做这件事，于是要靠我们兜底：
 * 申请前发现 WiFi 开着就先关掉、等它真的关下去再申请。关掉的 WiFi 由 [WifiRestore] 在连接结束后打开
 * （`stationWasOnBeforeHotspot` 记着这件事）。
 *
 * 本文件不引用安卓类，由 JVM 单元测试覆盖；接到系统接口上见 [LocalHotspotOwner]。
 */
object HotspotStationRules {

    /** 要调用方做的事。 */
    enum class Action {
        /** 现在就可以申请热点。 */
        REQUEST,

        /** 车机 WiFi 还开着：先关掉，关下去以后再申请。 */
        DISABLE_STATION_FIRST,

        /** 已经请求过关 WiFi 了，还在等它关下去：再等一会儿。 */
        WAIT_STATION_OFF,

        /**
         * 请求关 WiFi 之后等了太久还没关下去（有些 ROM 关 WiFi 很慢、或者根本关不掉）：
         * 不再等，直接申请热点——等下去只会把整次连接拖到超时。
         */
        GIVE_UP_WAITING,
    }

    /**
     * 申请热点前先关车机 WiFi 的版本下限：本应用的 minSdk（安卓 4.1 / API 16）。
     *
     * 安卓 8.0 起走的是系统的「只供本地通信」热点（`startLocalOnlyHotspot`），系统自己会处理终端 WiFi，
     * 不需要我们插手（实测安卓 9 车机开着 WiFi 也能开本地热点）；更早的版本才走旧的 `setWifiApEnabled`。
     */
    const val LEGACY_MAX_SDK = 25

    /** 这个系统版本开热点前要不要先关掉车机 WiFi。 */
    fun needsStationOff(sdkInt: Int): Boolean = sdkInt <= LEGACY_MAX_SDK

    /**
     * 关 WiFi 之后等它关下去的时间：一般 1～2 秒就关完，留余量。
     * 超时就 [Action.GIVE_UP_WAITING] 直接申请，别把整次连接拖到超时。
     */
    const val STATION_OFF_WAIT_MILLIS = 6_000L

    /** 轮询「关下去了没有」的间隔。 */
    const val STATION_OFF_POLL_MILLIS = 250L

    /**
     * 现在该做什么。
     *
     * @param sdkInt 系统版本
     * @param stationOn 车机 WiFi 现在开着吗（`WifiManager.isWifiEnabled`）
     * @param askedAtMillis 这次申请里「请求关 WiFi」的时刻（单调时钟）；还没请求过传 null
     * @param nowMillis 现在（单调时钟）
     */
    fun decide(sdkInt: Int, stationOn: Boolean, askedAtMillis: Long?, nowMillis: Long): Action {
        // 安卓 8.0 起系统自己处理；老系统上 WiFi 本来就关着也不用管。
        if (!needsStationOff(sdkInt) || !stationOn) return Action.REQUEST
        // WiFi 还开着：还没请求过就现在请求关，请求过就继续等。
        if (askedAtMillis == null) return Action.DISABLE_STATION_FIRST
        if (nowMillis - askedAtMillis < STATION_OFF_WAIT_MILLIS) return Action.WAIT_STATION_OFF
        // 等太久了还没关下去：不再等，直接开热点（宁可试一次，也别一直等到连接超时）。
        return Action.GIVE_UP_WAITING
    }
}
