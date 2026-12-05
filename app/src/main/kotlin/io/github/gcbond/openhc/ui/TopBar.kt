package io.github.gcbond.openhc.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.settings.AppSettings

// 页面顶上的顶栏：左边 [start]，右边 [end]，正中是深浅色切换（宽度不够时挪到右边那组前面）。
// 和 main 分支的 TopBar 一致，只是换成普通 View。

/** 顶栏宽到这个值才把深浅色切换摆在正中（两边各留得下标题和按钮）。 */
private const val TOP_BAR_CENTERED_MIN = 720f

/**
 * 造一个顶栏。[start] / [end] 是左右两组控件，[onToggleTheme] 在车主点了太阳 / 月亮时回调
 * （由 Activity 写设置、重画整页）。
 */
internal fun topBar(
    context: Context,
    start: List<View>,
    end: List<View>,
    onToggleTheme: (Boolean) -> Unit,
): LinearLayout {
    val widthDp = context.resources.displayMetrics.widthPixels / context.resources.displayMetrics.density
    return if (widthDp >= TOP_BAR_CENTERED_MIN) {
        // 够宽：切换摆正中，左右两组贴两边。
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val left = context.row().apply { start.forEach { addView(it) } }
        val right = context.row().apply {
            start.forEach { }
            end.forEachIndexed { index, view ->
                addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) leftMargin = context.dp(12f)
                })
            }
        }
        outer.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER_VERTICAL
        })
        outer.addView(themeToggle(context, onToggleTheme))
        outer.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
        })
        outer
    } else {
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val left = context.row().apply { start.forEach { addView(it) } }
        outer.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        outer.addView(themeToggle(context, onToggleTheme), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = context.dp(8f); rightMargin = context.dp(8f) })
        end.forEachIndexed { index, view ->
            outer.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) leftMargin = context.dp(8f)
            })
        }
        outer
    }
}

/** 深浅色切换：太阳是浅色，月亮是深色。点了马上换、记进设置。 */
internal fun themeToggle(context: Context, onToggle: (Boolean) -> Unit): LinearLayout {
    val settings = AppSettings(context)
    val pill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        background = context.roundedBackground(Palette.Card, 24f, Palette.CardBorder)
        setPadding(context.dp(4f), context.dp(4f), context.dp(4f), context.dp(4f))
    }
    fun choice(glyph: String, label: String, selected: Boolean, tint: Int, dark: Boolean) {
        val cell = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = if (selected) context.roundedBackground(Palette.Button, 20f) else null
            isClickable = true
            isFocusable = true
            contentDescription = label
            setOnClickListener {
                Palette.dark = dark
                settings.darkTheme = dark
                onToggle(dark)
            }
            addView(
                IconView(context, glyph, if (selected) tint else Palette.Muted, context.dp(22f)),
                LinearLayout.LayoutParams(context.dp(22f), context.dp(22f)),
            )
        }
        pill.addView(cell, LinearLayout.LayoutParams(
            context.dp(if (compactPage) 48f else 54f),
            context.dp(if (compactPage) 36f else 40f),
        ).apply { if (pill.childCount > 0) leftMargin = context.dp(4f) })
    }
    choice(Glyphs.Sun, context.getString(R.string.theme_light), !Palette.dark, Palette.Sun, false)
    choice(Glyphs.Moon, context.getString(R.string.theme_dark), Palette.dark, Palette.Moon, true)
    return pill
}
