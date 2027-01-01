package com.streamx.lite.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.streamx.lite.BuildConfig
import com.streamx.lite.R
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.model.UpdateInfo
import com.streamx.lite.updater.AppUpdater
import kotlinx.coroutines.launch

/**
 * Ultra-minimal, crash-proof launcher activity (runs BEFORE LoginActivity, MainActivity,
 * IptvDatabase, or LibVLC are ever touched).
 *
 * 1. Checks GitHub Releases for a newer APK before opening the app (4s fast timeout).
 * 2. If a newer version exists -> pauses and offers [Atualizar Agora] (focused) / [Abrir Mesmo Assim].
 * 3. If already up to date or offline -> proceeds straight into LoginActivity automatically.
 * 4. Crash-Loop Safe Recovery: if the previous launch crashed recently, stays on this safe screen
 *    with [Verificar Atualização Novamente] + [Abrir App Mesmo Assim] so broken releases can always
 *    be recovered OTA with the TV remote without needing a USB stick.
 */
class StartupGateActivity : AppCompatActivity() {

    companion object {
        @Volatile
        var checkedThisSession: Boolean = false
        private const val RECENT_CRASH_WINDOW_MS = 120_000L
    }

    private lateinit var tvStatus: TextView
    private lateinit var tvNotes: TextView
    private lateinit var tvCrashBanner: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnPrimary: Button
    private lateinit var btnSecondary: Button

    private var updater: AppUpdater? = null
    private var availableUpdate: UpdateInfo? = null
    private var inRecoveryMode: Boolean = false
    private var proceeded: Boolean = false
    private var isDownloading: Boolean = false

    private var accentColor: Int = Color.parseColor("#38BDF8")
    private var cardBgColor: Int = Color.parseColor("#111C33")
    private var rootBgColor: Int = Color.parseColor("#070D19")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Theme-aware colors with full try/catch so even a theme/pref bug can never crash this gate
        try {
            val themeMode = PrefsManager(this).getAppTheme()
            when (themeMode) {
                ThemeUtils.THEME_AMOLED -> {
                    rootBgColor = Color.parseColor("#000000")
                    cardBgColor = Color.parseColor("#0E0E0E")
                    accentColor = Color.parseColor("#E5E7EB")
                }
                ThemeUtils.THEME_CINEMA -> {
                    rootBgColor = Color.parseColor("#120608")
                    cardBgColor = Color.parseColor("#1E0C10")
                    accentColor = Color.parseColor("#EF4444")
                }
                ThemeUtils.THEME_CINEMA_DARK -> {
                    rootBgColor = Color.parseColor("#090B10")
                    cardBgColor = Color.parseColor("#10131C")
                    accentColor = Color.parseColor("#E50914")
                }
                else -> {
                    rootBgColor = Color.parseColor("#070D19")
                    cardBgColor = Color.parseColor("#111C33")
                    accentColor = Color.parseColor("#38BDF8")
                }
            }
        } catch (_: Throwable) {
        }

        // Detect recent unexpected crash from StreamXApp's boot guard
        var crashMsg = ""
        try {
            val guard = getSharedPreferences(StreamXApp.PREFS_BOOT_GUARD, Context.MODE_PRIVATE)
            val lastCrashMs = guard.getLong(StreamXApp.KEY_LAST_CRASH_MS, 0L)
            val ageMs = System.currentTimeMillis() - lastCrashMs
            if (lastCrashMs > 0L && ageMs in 0L..RECENT_CRASH_WINDOW_MS) {
                inRecoveryMode = true
                crashMsg = guard.getString(StreamXApp.KEY_LAST_CRASH_MSG, "").orEmpty()
            }
        } catch (_: Throwable) {
        }

        buildUi(crashMsg)

        try {
            val app = application as StreamXApp
            updater = AppUpdater(this, app.okHttpClient)
        } catch (_: Throwable) {
            if (!inRecoveryMode) {
                proceedToApp()
                return
            }
        }

        runUpdateCheck(timeoutMs = if (inRecoveryMode) 8000L else 4000L)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun makeButtonDrawable(fillColor: Int, strokeNormal: Int, strokeFocused: Int): StateListDrawable {
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(fillColor)
            setStroke(dp(3), strokeFocused)
        }
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeNormal)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun buildUi(crashMsg: String) {
        val root = FrameLayout(this).apply {
            setBackgroundColor(rootBgColor)
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(26), dp(28), dp(26))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(cardBgColor)
                setStroke(dp(1), Color.parseColor("#2A3B5C"))
            }
        }

        val ivLogo = ImageView(this).apply {
            try {
                setImageResource(R.mipmap.ic_launcher)
            } catch (_: Throwable) {
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        card.addView(ivLogo, LinearLayout.LayoutParams(dp(64), dp(64)).apply {
            bottomMargin = dp(12)
        })

        val tvTitle = TextView(this).apply {
            text = "Welington IPTV Player"
            setTextColor(Color.WHITE)
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        card.addView(tvTitle)

        val tvVersion = TextView(this).apply {
            text = "Versão instalada: v${BuildConfig.VERSION_NAME}"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
            gravity = Gravity.CENTER
        }
        card.addView(tvVersion, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(4)
            bottomMargin = dp(14)
        })

        tvCrashBanner = TextView(this).apply {
            visibility = if (inRecoveryMode) View.VISIBLE else View.GONE
            text = if (crashMsg.isNotBlank()) {
                "⚠️ Modo Seguro de Recuperação\nO app fechou inesperadamente na última abertura.\n($crashMsg)"
            } else {
                "⚠️ Modo Seguro de Recuperação\nO app fechou inesperadamente na última abertura. Você pode atualizar antes de abrir."
            }
            setTextColor(Color.parseColor("#FDE68A"))
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#3B2506"))
                setStroke(dp(1), Color.parseColor("#F59E0B"))
            }
        }
        card.addView(tvCrashBanner, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(14)
        })

        progressBar = ProgressBar(this).apply {
            isIndeterminate = true
        }
        card.addView(progressBar, LinearLayout.LayoutParams(dp(34), dp(34)).apply {
            bottomMargin = dp(10)
        })

        tvStatus = TextView(this).apply {
            text = "Verificando atualizações..."
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        card.addView(tvStatus)

        tvNotes = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12.5f
            maxLines = 5
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        card.addView(tvNotes, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(8)
        })

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        val primaryTextColor = if (accentColor == Color.parseColor("#E5E7EB")) Color.BLACK else Color.WHITE
        btnPrimary = Button(this).apply {
            visibility = View.GONE
            isAllCaps = false
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryTextColor)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = makeButtonDrawable(accentColor, accentColor, Color.WHITE)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        btnSecondary = Button(this).apply {
            visibility = View.VISIBLE
            text = "Pular e Abrir Agora"
            isAllCaps = false
            textSize = 13.5f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = makeButtonDrawable(
                Color.parseColor("#1E293B"),
                Color.parseColor("#475569"),
                Color.WHITE
            )
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { proceedToApp() }
        }

        btnRow.addView(btnPrimary, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            rightMargin = dp(12)
        })
        btnRow.addView(btnSecondary, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        card.addView(btnRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(18)
        })

        val cardWidth = minOf(dp(500), (resources.displayMetrics.widthPixels * 0.90f).toInt())
        root.addView(card, FrameLayout.LayoutParams(
            cardWidth,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        setContentView(root)
        btnSecondary.requestFocus()
    }

    private fun runUpdateCheck(timeoutMs: Long, isManual: Boolean = false) {
        val up = updater ?: run {
            if (!inRecoveryMode) proceedToApp()
            return
        }
        val repo = try {
            PrefsManager(this).getUpdateRepo()
        } catch (_: Throwable) {
            BuildConfig.GITHUB_REPO
        }

        progressBar.visibility = View.VISIBLE
        tvStatus.text = "Verificando atualizações..."
        tvNotes.visibility = View.GONE
        btnPrimary.visibility = View.GONE
        btnSecondary.visibility = View.VISIBLE
        btnSecondary.text = if (inRecoveryMode) "Abrir App Mesmo Assim" else "Pular e Abrir Agora"
        btnSecondary.isEnabled = true

        lifecycleScope.launch {
            val result = up.checkLatestInfo(repo, timeoutMs, isManualCheck = isManual)
            if (proceeded || isFinishing || isDestroyed) return@launch

            checkedThisSession = true
            progressBar.visibility = View.GONE

            val info = result.getOrNull()
            if (info != null) {
                availableUpdate = info
                showUpdateAvailableState(info)
                return@launch
            }

            if (inRecoveryMode) {
                val err = result.exceptionOrNull()?.message
                tvStatus.text = if (err != null) {
                    "Não foi possível checar agora ($err)"
                } else {
                    "Nenhuma versão mais nova publicada ainda (v${BuildConfig.VERSION_NAME})."
                }
                tvNotes.visibility = View.VISIBLE
                tvNotes.text = "Assim que uma nova versão for publicada no GitHub, aperte OK em \"Verificar Novamente\" para atualizar sem abrir o app."
                btnPrimary.visibility = View.VISIBLE
                btnPrimary.text = "🔄 Verificar Novamente"
                btnPrimary.isEnabled = true
                btnPrimary.setOnClickListener { runUpdateCheck(timeoutMs = 8000L, isManual = true) }
                btnSecondary.text = "Abrir App Mesmo Assim"
                btnPrimary.requestFocus()
            } else {
                proceedToApp()
            }
        }
    }

    private fun showUpdateAvailableState(info: UpdateInfo) {
        val abiBadge = if (info.selectedAbi.isNotBlank()) " • ${info.selectedAbi}" else ""
        tvStatus.text = if (info.isMandatory) {
            "⚠️ Atualização obrigatória: v${info.versionName}$abiBadge"
        } else {
            "Nova atualização disponível: v${info.versionName}$abiBadge"
        }
        val combinedNotes = buildString {
            if (info.isMandatory) {
                append("Esta versão corrige componentes essenciais e precisa ser instalada antes de abrir.")
            }
            if (info.releaseNotes.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append(info.releaseNotes.trim())
            }
        }
        if (combinedNotes.isNotBlank()) {
            tvNotes.visibility = View.VISIBLE
            tvNotes.text = combinedNotes
        } else {
            tvNotes.visibility = View.GONE
        }

        btnPrimary.visibility = View.VISIBLE
        btnPrimary.text = "⬇ Atualizar Agora (v${info.versionName})"
        btnPrimary.isEnabled = true
        btnPrimary.setOnClickListener {
            if (isDownloading) return@setOnClickListener
            isDownloading = true
            btnPrimary.isEnabled = false
            btnSecondary.isEnabled = false
            tvStatus.text = "Baixando v${info.versionName}$abiBadge..."
            updater?.startDownloadAndInstall(lifecycleScope, info.downloadUrl, info.sha256) { errMsg ->
                isDownloading = false
                btnPrimary.isEnabled = true
                btnSecondary.isEnabled = !info.isMandatory
                tvStatus.text = "Falha no download ($errMsg). Tente novamente."
                btnPrimary.requestFocus()
            }
        }

        if (info.isMandatory) {
            btnSecondary.visibility = View.GONE
            btnSecondary.isEnabled = false
        } else {
            btnSecondary.visibility = View.VISIBLE
            btnSecondary.text = "Abrir Mesmo Assim"
            btnSecondary.isEnabled = true
        }
        btnPrimary.requestFocus()
    }

    private fun clearCrashFlag() {
        try {
            getSharedPreferences(StreamXApp.PREFS_BOOT_GUARD, Context.MODE_PRIVATE)
                .edit()
                .remove(StreamXApp.KEY_LAST_CRASH_MS)
                .remove(StreamXApp.KEY_LAST_CRASH_MSG)
                .remove(StreamXApp.KEY_LAST_CRASH_FAST)
                .apply()
        } catch (_: Throwable) {
        }
    }

    private fun proceedToApp() {
        if (proceeded || isFinishing || isDestroyed) return
        if (availableUpdate?.isMandatory == true) return
        proceeded = true
        clearCrashFlag()
        val nextIntent = Intent(this, LoginActivity::class.java).apply {
            intent?.data?.let { data = it }
        }
        startActivity(nextIntent)
        finish()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && !isDownloading) {
            if (availableUpdate?.isMandatory == true) {
                return true
            }
            proceedToApp()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
