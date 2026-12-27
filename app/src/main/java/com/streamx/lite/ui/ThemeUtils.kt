package com.streamx.lite.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.view.View
import com.streamx.lite.data.PrefsManager

object ThemeUtils {
    const val THEME_SKY = 0
    const val THEME_AMOLED = 1
    const val THEME_CINEMA = 2

    fun themeName(mode: Int): String = when (mode) {
        THEME_AMOLED -> "AMOLED Preto Puro"
        THEME_CINEMA -> "Cinema Vermelho"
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
        else -> Color.parseColor("#070C17")
    }

    fun headerColor(context: Context): Int = when (PrefsManager(context).getAppTheme()) {
        THEME_AMOLED -> Color.parseColor("#0A0A0A")
        THEME_CINEMA -> Color.parseColor("#180C10")
        else -> Color.parseColor("#0C1426")
    }

    fun sidebarColor(context: Context): Int = when (PrefsManager(context).getAppTheme()) {
        THEME_AMOLED -> Color.parseColor("#080808")
        THEME_CINEMA -> Color.parseColor("#140A0E")
        else -> Color.parseColor("#0D1629")
    }

    fun accentColor(context: Context): Int = when (PrefsManager(context).getAppTheme()) {
        THEME_AMOLED -> Color.parseColor("#38BDF8")
        THEME_CINEMA -> Color.parseColor("#EF4444")
        else -> Color.parseColor("#00A8FF")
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
