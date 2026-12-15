package io.github.gcbond.openhc.connection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 声明给手机的画布、DPI、帧率和关键帧间隔。 */
class DisplayPlanTest {

    private val screen = ScreenSpec(width = 1920, height = 1080, densityDpi = 240, autoFps = 55)

    @Test
    fun autoUsesTheWholeScreenAndItsRefreshRate() {
        val display = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 0)
        assertEquals(1920 to 1080, display.width to display.height)
        assertEquals(55, display.fps)
        assertEquals(240, display.dpi)
        assertEquals(1.5, display.density)
        assertEquals(110, display.gop, "默认就声明关键帧间隔：55fps 约 2 秒一个")
    }

    @Test
    fun gopFollowsTheDeclaredFps() {
        assertEquals(60, DisplayPlan.resolve(screen, ResolutionChoice.Fixed(1280, 720), fpsSetting = 30).gop)
        assertEquals(120, DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 60).gop)
    }

    @Test
    fun gopIsAboutTwoSecondsWithinTheAllowedRange() {
        assertEquals(120, DisplayPlan.keyFrameInterval(60))
        assertEquals(96, DisplayPlan.keyFrameInterval(48))
        assertEquals(30, DisplayPlan.keyFrameInterval(15), "正好在下限")
        assertEquals(30, DisplayPlan.keyFrameInterval(10), "不足下限按下限")
        assertEquals(30, DisplayPlan.keyFrameInterval(1))
        assertEquals(600, DisplayPlan.keyFrameInterval(300), "正好在上限")
        assertEquals(600, DisplayPlan.keyFrameInterval(500), "超出上限按上限")
        assertEquals(600, DisplayPlan.keyFrameInterval(Int.MAX_VALUE), "不会溢出")
        assertFailsWith<IllegalArgumentException> { DisplayPlan.keyFrameInterval(0) }
    }

    @Test
    fun smallerCanvasScalesTheDpiDown() {
        // 1280×720 显示在 1920×1080 的屏上放大 1.5 倍：DPI 缩小 1.5 倍，界面元素实际大小不变。
        val display = DisplayPlan.resolve(screen, ResolutionChoice.Fixed(1280, 720), fpsSetting = 30)
        assertEquals(1280 to 720, display.width to display.height)
        assertEquals(30, display.fps)
        assertEquals(160, display.dpi)
        assertEquals(1.0, display.density)
    }

    @Test
    fun differentAspectRatioUsesTheFittingScale() {
        // 1024×600 在 1920×1080 上按高放大 1.8 倍（按宽是 1.875 倍，装不下）。
        val display = DisplayPlan.resolve(screen, ResolutionChoice.Fixed(1024, 600), fpsSetting = 0)
        assertEquals(133, display.dpi)
    }

    @Test
    fun oddSizesAreRoundedDownToEven() {
        val odd = ScreenSpec(width = 1365, height = 767, densityDpi = 160, autoFps = 60)
        val display = DisplayPlan.resolve(odd, ResolutionChoice.Auto, fpsSetting = 0)
        assertEquals(1364 to 766, display.width to display.height)
    }

    @Test
    fun landscapeCanvasLowersDpiSoHiCarAllowsMapCardGestures() {
        // 车机横屏 1440x720、原始 293dpi：按 HiCar 的口径物理宽度只有 4.9 英寸，
        // 地图卡片上拖动/双指缩放会变成「点击跳转地图应用」。压到 189dpi 后宽度 7.62 英寸，卡片内可操作。
        val landscape = ScreenSpec(width = 1440, height = 720, densityDpi = 293, autoFps = 59)
        val display = DisplayPlan.resolve(landscape, ResolutionChoice.Auto, fpsSetting = 0)
        assertEquals(1440 to 720, display.width to display.height)
        assertEquals(189, display.dpi)
        assertEquals(189 / 160.0, display.density)
        assert(display.width / display.dpi.toDouble() > 7.5) { "必须越过 HiCar 的 7.5 英寸门槛" }
    }

    @Test
    fun portraitCanvasKeepsTheOriginalDpi() {
        val portrait = ScreenSpec(width = 720, height = 1440, densityDpi = 293, autoFps = 59)
        val display = DisplayPlan.resolve(portrait, ResolutionChoice.Auto, fpsSetting = 0)
        assertEquals(293, display.dpi, "竖屏本来就能在地图卡片里操作，不该改动")
    }

    @Test
    fun portraitScreenWithLandscapeResolutionKeepsTheOriginalDpi() {
        val portrait = ScreenSpec(width = 720, height = 1440, densityDpi = 293, autoFps = 59)
        val display = DisplayPlan.resolve(portrait, ResolutionChoice.Fixed(1280, 720), fpsSetting = 0)
        assertEquals(521, display.dpi, "屏幕竖着、只是画布设成横屏时别压 DPI，否则字会缩得看不清")
    }

    @Test
    fun wideEnoughLandscapeCanvasIsNotChanged() {
        val display = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 0)
        assertEquals(240, display.dpi, "1920/240=8 英寸，已经超过门槛")
    }

    @Test
    fun rejectsBrokenScreenSpecs() {
        assertFailsWith<IllegalArgumentException> {
            DisplayPlan.resolve(ScreenSpec(0, 1080, 160, 60), ResolutionChoice.Auto, 0)
        }
    }

    @Test
    fun softwareDecodeCapsTheDeclaredFps() {
        // 软解只能出 30 帧左右：声明 60 或按 55Hz 屏自动，都压到 30，GOP 跟着帧率走。
        val fixed60 = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 60, softwareDecode = true)
        assertEquals(30, fixed60.fps)
        assertEquals(60, fixed60.gop, "GOP 按封顶后的 30 帧算")
        assertEquals(30, DisplayPlan.resolve(screen, ResolutionChoice.Auto, 0, softwareDecode = true).fps)
        // 本来就低于 30 的不动。
        assertEquals(24, DisplayPlan.resolve(screen, ResolutionChoice.Auto, 24, softwareDecode = true).fps)
        // 硬件解码时照旧。
        assertEquals(60, DisplayPlan.resolve(screen, ResolutionChoice.Auto, 60).fps)
    }

    @Test
    fun softwareDecodeShrinksTheCanvasIntoTheCodecLimit() {
        // 系统软件解码器常常只声明到 1280x720：1080p 的画布要等比缩进来，DPI 跟着放大倍数缩小，元素实际大小不变。
        val display = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 0, softwareDecode = true)
        assertEquals(1280 to 720, display.width to display.height)
        assertEquals(160, display.dpi, "画布缩小到 1/1.5，声明 DPI 也按同一比例缩小，界面元素在屏幕上大小不变")
        // 本来就在限制内的画布不动。
        val small = DisplayPlan.resolve(ScreenSpec(1024, 600, 160, 60), ResolutionChoice.Auto, 0, softwareDecode = true)
        assertEquals(1024 to 600, small.width to small.height)
        // 硬件解码时不缩。
        assertEquals(1920 to 1080, DisplayPlan.resolve(screen, ResolutionChoice.Auto, 0).let { it.width to it.height })
    }

    @Test
    fun decoderCapabilityCapsTheDeclaredFps() {
        // 车机解码器只报得出 32 帧：声明 60 或按刷新率自动，都压到 32，GOP 跟着走。
        val capped = DisplayPlan.resolve(screen, ResolutionChoice.Auto, fpsSetting = 60, decoderMaxFps = 32)
        assertEquals(32, capped.fps)
        assertEquals(64, capped.gop)
        assertEquals(32, DisplayPlan.resolve(screen, ResolutionChoice.Auto, 0, decoderMaxFps = 32).fps)
        // 解码器够用、或者查不到（0）时，按用户设置/刷新率走。
        assertEquals(60, DisplayPlan.resolve(screen, ResolutionChoice.Auto, 60, decoderMaxFps = 60).fps)
        assertEquals(55, DisplayPlan.resolve(screen, ResolutionChoice.Auto, 0, decoderMaxFps = 0).fps)
        // 软解上限和解码器能力同时生效，取小的。
        assertEquals(30, DisplayPlan.resolve(screen, ResolutionChoice.Auto, 60, softwareDecode = true, decoderMaxFps = 60).fps)
        assertEquals(24, DisplayPlan.resolve(screen, ResolutionChoice.Auto, 60, softwareDecode = true, decoderMaxFps = 24).fps)
    }

    @Test
    fun resolutionSettingRoundTrips() {
        assertEquals(ResolutionChoice.Auto, ResolutionChoice.parse(null))
        assertEquals(ResolutionChoice.Auto, ResolutionChoice.parse(ResolutionChoice.Auto.toString()))
        for (preset in DisplayPlan.PRESETS) assertEquals(preset, ResolutionChoice.parse(preset.toString()))
        for (bad in listOf("", "1920", "1920x", "x1080", "0x1080", "-1x2", "axb", "1x2x3")) {
            assertEquals(ResolutionChoice.Auto, ResolutionChoice.parse(bad), bad)
        }
    }
}
