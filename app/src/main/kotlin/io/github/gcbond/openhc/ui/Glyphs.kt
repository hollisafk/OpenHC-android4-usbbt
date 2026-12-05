package io.github.gcbond.openhc.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import androidx.core.graphics.PathParser

/**
 * 界面上的线条图标：24×24 的画布、2 单位粗的圆头线，颜色由使用处着色。
 * 路径数据和 main 分支（Compose 的 ImageVector）是同一份，换到原生 View 后观感一致。
 */
internal object Glyphs {
    const val Back = "M15 18l-6-6 6-6"
    const val Chevron = "M9 18l6-6-6-6"
    const val Gear =
        "M12 9a3 3 0 1 0 0 6a3 3 0 1 0 0-6z M12 5a7 7 0 1 0 0 14a7 7 0 1 0 0-14z " +
            "M12 2v3 M12 19v3 M2 12h3 M19 12h3 M4.9 4.9l2.1 2.1 M17 17l2.1 2.1 M4.9 19.1l2.1-2.1 M17 7l2.1-2.1"
    const val Sun =
        "M12 8a4 4 0 1 0 0 8a4 4 0 1 0 0-8z M12 2v2 M12 20v2 M4.9 4.9l1.4 1.4 M17.7 17.7l1.4 1.4 " +
            "M2 12h2 M20 12h2 M4.9 19.1l1.4-1.4 M17.7 6.3l1.4-1.4"
    const val Moon = "M20 14.5A8 8 0 1 1 9.5 4a6.5 6.5 0 0 0 10.5 10.5z"
    const val Wifi =
        "M2 8.8a15 15 0 0 1 20 0 M5 12.4a10.5 10.5 0 0 1 14 0 M8.5 15.9a5.5 5.5 0 0 1 7 0 M12 19.5h0.01"
    const val Phone = "M8 2h8a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2z M11 18h2"
    const val Plug = "M9 2v4 M15 2v4 M7 6h10v5a5 5 0 0 1-10 0z M12 16v6"
    const val Alert = "M12 3l10 18H2z M12 10v5 M12 18h0.01"
    const val Monitor = "M3 4h18v13H3z M8 21h8 M12 17v4"
    const val Power = "M12 2v9 M6.3 5.8a8 8 0 1 0 11.4 0"
    const val Speaker = "M11 5L6 9H3v6h3l5 4z M15.5 8.5a5 5 0 0 1 0 7 M18.5 5.5a9 9 0 0 1 0 13"
    const val Wheel =
        "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18z M12 9.5a2.5 2.5 0 1 0 0 5a2.5 2.5 0 1 0 0-5z " +
            "M3.5 10.5h6 M14.5 10.5h6 M12 14.5V21"
    const val Document = "M14 2H6v20h12V6z M14 2v4h4 M8 13h8 M8 17h5"

    /** 两个箭头反向绕一圈：在两种无线方式之间换。 */
    const val Swap = "M17 3l3 3-3 3 M20 6H8a4 4 0 0 0-4 4v1 M7 21l-3-3 3-3 M4 18h12a4 4 0 0 0 4-4v-1"
}

/**
 * 画一个线条图标。尺寸由调用方给（`LayoutParams` 或 [sizePx]），颜色用 [tint]。
 * 用 [PathParser] 解析和 main 分支同一份路径数据，缩放到控件大小，线宽按比例跟着缩。
 */
internal class IconView(context: Context) : View(context) {

    /** 24×24 画布上的路径数据（见 [Glyphs]）。 */
    var pathData: String = ""
        set(value) {
            field = value
            path = null
            invalidate()
        }

    var tint: Int = Palette.Text
        set(value) {
            field = value
            invalidate()
        }

    private var path: Path? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /** 按边长建一个图标控件。 */
    constructor(context: Context, pathData: String, tint: Int, sizePx: Int) : this(context) {
        this.pathData = pathData
        this.tint = tint
        layoutParams = android.view.ViewGroup.LayoutParams(sizePx, sizePx)
    }

    override fun onDraw(canvas: Canvas) {
        val data = pathData
        if (data.isEmpty()) return
        val p = path ?: runCatching { PathParser.createPathFromPathData(data) }.getOrNull()?.also { path = it }
            ?: return
        val side = minOf(width, height).toFloat()
        if (side <= 0f) return
        val scale = side / GLYPH_CANVAS
        paint.color = tint
        // 线宽在缩放后的坐标系里给：canvas 已经 scale 过一次，这里再乘 scale 会变成 scale²，
        // 大图标（首页 72dp 方块里的图标）线就粗得发糊，和 main 的观感对不上。
        paint.strokeWidth = GLYPH_STROKE
        canvas.save()
        canvas.scale(scale, scale)
        canvas.drawPath(p, paint)
        canvas.restore()
    }

    private companion object {
        const val GLYPH_CANVAS = 24f
        const val GLYPH_STROKE = 2f
    }
}
