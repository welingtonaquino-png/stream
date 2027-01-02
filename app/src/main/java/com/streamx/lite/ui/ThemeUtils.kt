package com.streamx.lite.ui

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import com.streamx.lite.data.PrefsManager

object ThemeUtils {
    const val THEME_SKY = 0
    const val THEME_AMOLED = 1
    const val THEME_CINEMA = 2
    const val THEME_CINEMA_DARK = 3
    const val THEME_UNITV = 4

    fun themeName(mode: Int): String = when (mode) {
        THEME_AMOLED -> "AMOLED Preto Puro"
        THEME_CINEMA -> "Cinema Vermelho"
        THEME_CINEMA_DARK -> "Cinema Dark (Grafite)"
        THEME_UNITV -> "UniTV Oficial (Vermelho)"
        else -> "Azul Sky (Padrão)"
    }

    fun fontScaleName(mode: Int): String = when (mode) {
        1 -> "Grande (+15%)"
        2 -> "Extra Grande (+30%)"
        else -> "Normal"
    }

    fun wrapContextWithFontScale(base: Context): Context {
        val mode = try {
            PrefsManager(base).getFontScaleMode()
        } catch (_: Exception) {
            0
        }
        val scale = when (mode) {
            1 -> 1.15f
            2 -> 1.30f
            else -> return base
        }
        val config = Configuration(base.resources.configuration)
        config.fontScale = scale
        return base.createConfigurationContext(config)
    }

    fun bgColor(context: Context): Int = when (PrefsManager(context).getAppTheme()) {
        THEME_AMOLED -> Color.parseColor("#000000")
        THEME_CINEMA -> Color.parseColor("#0D070A")
        THEME_CINEMA_DARK -> Color.parseColor("#090B10")
        THEME_UNITV -> Color.parseColor("#111216")
        else -> Color.parseColor("#070C17")
    }

    fun headerColor(context: Context): Int = when (PrefsManager(context).getAppTheme()) {
        THEME_AMOLED -> Color.parseColor("#050505")
        THEME_CINEMA -> Color.parseColor("#180C10")
        THEME_CINEMA_DARK -> Color.parseColor("#10131C")
        THEME_UNITV -> Color.parseColor("#1A1C22")
        else -> Color.parseColor("#0C1426")
    }

    fun sidebarColor(context: Context): Int = when (PrefsManager(context).getAppTheme()) {
        THEME_AMOLED -> Color.parseColor("#070707")
        THEME_CINEMA -> Color.parseColor("#140A0E")
        THEME_CINEMA_DARK -> Color.parseColor("#0D1018")
        THEME_UNITV -> Color.parseColor("#14161A")
        else -> Color.parseColor("#0D1629")
    }

    fun surfaceColor(context: Context): Int = when (PrefsManager(context).getAppTheme()) {
        THEME_AMOLED -> Color.parseColor("#121212")
        THEME_CINEMA -> Color.parseColor("#241118")
        THEME_CINEMA_DARK -> Color.parseColor("#171C28")
        THEME_UNITV -> Color.parseColor("#26282C")
        else -> Color.parseColor("#131F38")
    }

    fun accentColor(context: Context): Int = when (PrefsManager(context).getAppTheme()) {
        THEME_AMOLED -> Color.parseColor("#E5E7EB") // Pure dark neutral silver-white (no blue!)
        THEME_CINEMA -> Color.parseColor("#EF4444")
        THEME_CINEMA_DARK -> Color.parseColor("#E50914")
        THEME_UNITV -> Color.parseColor("#E51923")
        else -> Color.parseColor("#00A8FF")
    }

    fun accentFillColor(context: Context): Int = when (PrefsManager(context).getAppTheme()) {
        THEME_AMOLED -> Color.parseColor("#2E2E2E") // Dark graphite selected fill
        THEME_CINEMA -> Color.parseColor("#B91C1C")
        THEME_CINEMA_DARK -> Color.parseColor("#B91C1C")
        THEME_UNITV -> Color.parseColor("#A80303")
        else -> Color.parseColor("#0088CC")
    }

    fun borderColor(context: Context): Int = when (PrefsManager(context).getAppTheme()) {
        THEME_AMOLED -> Color.parseColor("#2A2A2A")
        THEME_CINEMA -> Color.parseColor("#47202E")
        THEME_CINEMA_DARK -> Color.parseColor("#262D3D")
        THEME_UNITV -> Color.parseColor("#333740")
        else -> Color.parseColor("#1E2D4A")
    }

    fun osdColor(context: Context): Int = when (PrefsManager(context).getAppTheme()) {
        THEME_AMOLED -> Color.parseColor("#E0000000")
        THEME_CINEMA -> Color.parseColor("#E012070B")
        THEME_CINEMA_DARK -> Color.parseColor("#CC090B10")
        THEME_UNITV -> Color.parseColor("#E614161B")
        else -> Color.parseColor("#DC091326")
    }

    fun makeTabBackground(context: Context, radiusDp: Float = 8f): StateListDrawable {
        val d = context.resources.displayMetrics.density
        val r = radiusDp * d
        val accentFill = accentFillColor(context)
        val surface = surfaceColor(context)
        val accent = accentColor(context)
        val border = borderColor(context)

        val selected = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(accentFill)
            setStroke((1.5f * d).toInt().coerceAtLeast(1), accent)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(accent)
            setStroke((2.5f * d).toInt().coerceAtLeast(2), Color.WHITE)
        }
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(Color.TRANSPARENT)
            setStroke((1f * d).toInt().coerceAtLeast(1), border)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_selected), selected)
            addState(intArrayOf(), normal)
        }
    }

    fun makeUniTvListHeaderDrawable(context: Context): GradientDrawable {
        val d = context.resources.displayMetrics.density
        val colors = if (PrefsManager(context).getAppTheme() == THEME_UNITV) {
            intArrayOf(
                Color.parseColor("#4A0005"),
                Color.parseColor("#8D0009"),
                Color.parseColor("#4A0005")
            )
        } else {
            val fill = accentFillColor(context)
            intArrayOf(headerColor(context), fill, headerColor(context))
        }
        return GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(6f * d, 6f * d, 6f * d, 6f * d, 0f, 0f, 0f, 0f)
        }
    }

    fun makePillDrawable(context: Context, fill: Int, stroke: Int = Color.TRANSPARENT, radiusDp: Float = 8f): GradientDrawable {
        val d = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * d
            setColor(fill)
            if (stroke != Color.TRANSPARENT) {
                setStroke((1f * d).toInt().coerceAtLeast(1), stroke)
            }
        }
    }

    fun tintProgressBar(context: Context, bar: ProgressBar) {
        bar.progressTintList = ColorStateList.valueOf(accentColor(context))
        bar.progressBackgroundTintList = ColorStateList.valueOf(surfaceColor(context))
    }

    fun makeFocusableButtonBackground(
        context: Context,
        isAccent: Boolean = false,
        radiusDp: Float = 8f
    ): StateListDrawable {
        val d = context.resources.displayMetrics.density
        val r = radiusDp * d
        val accent = accentColor(context)
        val fill = accentFillColor(context)
        val surface = surfaceColor(context)
        val border = borderColor(context)

        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(accent)
            setStroke((2.5f * d).toInt().coerceAtLeast(3), Color.WHITE)
        }
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(fill)
            setStroke((2f * d).toInt().coerceAtLeast(2), Color.WHITE)
        }
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(if (isAccent) fill else surface)
            setStroke((1f * d).toInt().coerceAtLeast(1), if (isAccent) accent else border)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    fun styleAccentButton(context: Context, view: View) {
        view.background = makeFocusableButtonBackground(context, isAccent = true, radiusDp = 8f)
        if (view is TextView) {
            view.setTextColor(Color.WHITE)
        }
    }

    fun applyMainTheme(
        root: View,
        header: View?,
        sidebar: View?,
        topBar: View? = null,
        bottomNav: View? = null
    ) {
        val ctx = root.context
        root.setBackgroundColor(bgColor(ctx))
        header?.setBackgroundColor(headerColor(ctx))
        sidebar?.setBackgroundColor(sidebarColor(ctx))
        topBar?.setBackgroundColor(headerColor(ctx))
        bottomNav?.setBackgroundColor(headerColor(ctx))
    }
}
