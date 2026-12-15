package io.github.gcbond.openhc.platform.media

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import java.util.Locale

/** 系统里的 H.264 解码器，按优先顺序排好，配置失败时依次换下一个。 */
object DecoderCatalog {
    const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

    /**
     * 挑哪一类解码器。
     *
     * 车机的硬件解码器能力常常不够：实测 rk3399 的 OMX.rk.video_decoder.avc 解 1080p 只出得了 32 帧，
     * 手机按 60 帧送，输入缓冲一直被占满，`queueInputBuffer` 长时间阻塞（内核日志连刷
     * `Rkvpu_SendInputData: stream list full wait`），画面延迟爬到半秒、连协议线程一起堵死，最后手机主动断开。
     * 这时换系统自带的软件解码器反而稳：帧率低一些，但不会把整条连接拖垮。
     */
    enum class Mode {
        /** 硬件优先（默认）：能用硬件就用硬件。 */
        AUTO,

        /** 只用软件解码器。 */
        SOFTWARE_ONLY,
    }

    /** 系统自带的软件 H.264 解码器（安卓 4.x 到现在名字一直没变）。 */
    const val SOFTWARE_NAME = "OMX.google.h264.decoder"

    /** 只要软件解码、而系统清单里又没列出软件解码器时，直接按这个名字试一次。 */
    private val SOFTWARE_FALLBACK = Candidate(SOFTWARE_NAME, hardware = false, sizeSupported = true, lowLatency = false)

    class Candidate(
        val name: String,
        val hardware: Boolean,
        /** 解码器声明支持这个尺寸。不支持的也会排在最后试一下：有的解码器报的能力偏保守。 */
        val sizeSupported: Boolean,
        /** 支持安卓标准的低延迟模式（安卓 11 起）。 */
        val lowLatency: Boolean,
    )

    private class Entry(val info: MediaCodecInfo, val capabilities: MediaCodecInfo.CodecCapabilities)

    /** 解码器清单第一次查要几十毫秒，查一次缓存起来（运行中不会变）。 */
    private val decoders: List<Entry> by lazy {
        val infos = try {
            io.github.gcbond.openhc.platform.compat.MediaCodecListCompat.infos()
        } catch (e: RuntimeException) {
            emptyList()
        }
        infos.mapNotNull { info ->
            if (info.isEncoder) return@mapNotNull null
            if (info.supportedTypes.none { it.equals(MIME, ignoreCase = true) }) return@mapNotNull null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info.isAlias) return@mapNotNull null
            // 加密内容专用的解码器要配 MediaCrypto，用不上。
            if (info.name.lowercase(Locale.ROOT).endsWith(".secure")) return@mapNotNull null
            val capabilities = try {
                info.getCapabilitiesForType(MIME)
            } catch (e: IllegalArgumentException) {
                return@mapNotNull null
            }
            Entry(info, capabilities)
        }
    }

    /**
     * 能解 [width]×[height] 的解码器在前，硬件解码器在前；同一档里保持系统清单的顺序（一般是厂商推荐的顺序）。
     * 清单查不到任何 H.264 解码器时返回空列表，调用方再按类型让系统挑。
     *
     * [mode] 为 [Mode.SOFTWARE_ONLY] 时只留软件解码器；一个都没有时返回只含 [SOFTWARE_NAME] 的列表，
     * 让调用方按名字硬试（比悄悄退回硬件更符合用户的选择）。
     */
    fun candidates(width: Int, height: Int, mode: Mode = Mode.AUTO): List<Candidate> {
        val all = decoders.map { entry ->
            val sizeSupported = try {
                // videoCapabilities / isSizeSupported 是 API 21 才有；4.1 上查不了，按「支持」处理，
                // 让系统自己去挑（挑不出来解码器会配置失败，那时会退到下一个候选）。
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    entry.capabilities.videoCapabilities?.isSizeSupported(width, height) ?: false
                } else {
                    true
                }
            } catch (e: RuntimeException) {
                false
            }
            Candidate(
                name = entry.info.name,
                hardware = isHardware(entry.info),
                sizeSupported = sizeSupported,
                lowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    entry.capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency),
            )
        }
        if (mode == Mode.SOFTWARE_ONLY) {
            val software = all.filter { !it.hardware }
                .sortedWith(compareByDescending<Candidate> { it.sizeSupported })
            return software.ifEmpty { listOf(SOFTWARE_FALLBACK) }
        }
        return all.sortedWith(compareByDescending<Candidate> { it.sizeSupported }.thenByDescending { it.hardware })
    }

    /**
     * 这个尺寸下，首选解码器声明能达到多少帧。查不到（4.1 没有这个接口、或解码器没报）时返回 0，调用方不设上限。
     *
     * 用来给声明给手机的帧率设上限：车机解码器解不了 60 帧，声明 60 只会让输入缓冲长期占满，
     * 延迟越积越大、最后把连接拖断（见 [Mode] 的说明）。
     */
    fun achievableFps(width: Int, height: Int, mode: Mode = Mode.AUTO): Int {
        // getAchievableFrameRatesFor 是安卓 6.0（API 23）才有的。只判 LOLLIPOP 不够：安卓 5.0/5.1 上
        // 方法根本不存在，直接抛 NoSuchMethodError（是 Error 不是 RuntimeException，catch 不到），
        // 一路炸到调用方把整条连接线程带崩——实测 GM-W（5.1 / API 22）点快速回连就闪退。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return 0
        val target = candidates(width, height, mode).firstOrNull { it.sizeSupported } ?: return 0
        val entry = decoders.firstOrNull { it.info.name == target.name } ?: return 0
        return try {
            entry.capabilities.videoCapabilities?.getAchievableFrameRatesFor(width, height)?.upper?.toInt() ?: 0
        } catch (e: RuntimeException) {
            0
        } catch (e: IllegalArgumentException) {
            0
        } catch (e: NoSuchMethodError) {
            // 少数车机把 framework 裁过：版本号够但方法没了。查不到就当没有上限。
            0
        } catch (e: LinkageError) {
            0
        }
    }

    /** 安卓 10 起系统直接标明是否纯软件实现；更早只能按名字判断（系统自带的软件解码器有固定前缀）。 */
    private fun isHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return !info.isSoftwareOnly
        val name = info.name.lowercase(Locale.ROOT)
        return !(name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.contains(".sw."))
    }
}
