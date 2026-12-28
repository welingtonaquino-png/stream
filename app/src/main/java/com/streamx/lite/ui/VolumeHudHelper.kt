package com.streamx.lite.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.streamx.lite.R
import java.lang.ref.WeakReference

object VolumeHudHelper {

    private const val HUD_TAG = "streamx_volume_hud"
    private const val ICON_TAG = "streamx_volume_icon"
    private const val BAR_TAG = "streamx_volume_bar"
    private const val PCT_TAG = "streamx_volume_pct"

    private val handler = Handler(Looper.getMainLooper())
    private var hideRunnable: Runnable? = null
    private var actRef: WeakReference<Activity>? = null

    fun handleKeyEvent(activity: Activity, event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code != KeyEvent.KEYCODE_VOLUME_UP &&
            code != KeyEvent.KEYCODE_VOLUME_DOWN &&
            code != KeyEvent.KEYCODE_VOLUME_MUTE
        ) {
            return false
        }
        // Consume ACTION_UP too so Android never triggers its native volume panel
        if (event.action != KeyEvent.ACTION_DOWN) return true

        val am = activity.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        try {
            when (code) {
                KeyEvent.KEYCODE_VOLUME_UP ->
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
                KeyEvent.KEYCODE_VOLUME_DOWN ->
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
                KeyEvent.KEYCODE_VOLUME_MUTE -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0)
                    } else {
                        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, if (cur > 0) 0 else am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2, 0)
                    }
                }
            }
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxVol)
            val isMuted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.isStreamMute(AudioManager.STREAM_MUSIC) || curVol == 0
            } else {
                curVol == 0
            }
            val pct = if (isMuted) 0 else ((curVol * 100f) / maxVol).toInt().coerceIn(0, 100)
            showHud(activity, pct, isMuted)
        } catch (_: Throwable) {
            return false
        }
        return true
    }

    fun showHud(activity: Activity, pct: Int, isMuted: Boolean = pct == 0) {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.runOnUiThread {
            val decor = activity.window?.decorView as? ViewGroup ?: return@runOnUiThread
            val dp = activity.resources.displayMetrics.density
            val hud = decor.findViewWithTag<LinearLayout>(HUD_TAG) ?: LinearLayout(activity).apply {
                tag = HUD_TAG
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_volume_hud)
                setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
                elevation = 26f * dp

                val iconTv = TextView(activity).apply {
                    tag = ICON_TAG
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                }
                addView(iconTv, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (10 * dp).toInt() })

                val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                    tag = BAR_TAG
                    max = 100
                    progressDrawable = ContextCompat.getDrawable(activity, R.drawable.progress_sky)
                }
                addView(bar, LinearLayout.LayoutParams((164 * dp).toInt(), (6 * dp).toInt()).apply {
                    marginEnd = (12 * dp).toInt()
                })

                val pctTv = TextView(activity).apply {
                    tag = PCT_TAG
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    gravity = Gravity.END
                }
                addView(pctTv, LinearLayout.LayoutParams((40 * dp).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))

                val lp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                ).apply {
                    topMargin = (28 * dp).toInt()
                }
                decor.addView(this, lp)
            }

            val iconTv = hud.findViewWithTag<TextView>(ICON_TAG)
            val bar = hud.findViewWithTag<ProgressBar>(BAR_TAG)
            val pctTv = hud.findViewWithTag<TextView>(PCT_TAG)

            iconTv?.text = when {
                isMuted || pct == 0 -> "🔇"
                pct < 45 -> "🔉"
                else -> "🔊"
            }
            if (bar != null) {
                bar.progress = pct
                ThemeUtils.tintProgressBar(activity, bar)
            }
            pctTv?.text = if (isMuted) "Mudo" else "$pct%"

            hud.animate().cancel()
            if (hud.visibility != View.VISIBLE) {
                hud.alpha = 0f
                hud.translationY = -12f * dp
                hud.visibility = View.VISIBLE
            }
            hud.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(140L)
                .start()

            hideRunnable?.let { handler.removeCallbacks(it) }
            actRef = WeakReference(activity)
            val r = Runnable {
                val a = actRef?.get() ?: return@Runnable
                if (a.isFinishing || a.isDestroyed) return@Runnable
                val d = a.window?.decorView as? ViewGroup ?: return@Runnable
                val v = d.findViewWithTag<View>(HUD_TAG) ?: return@Runnable
                v.animate()
                    .alpha(0f)
                    .translationY(-10f * a.resources.displayMetrics.density)
                    .setDuration(180L)
                    .withEndAction { v.visibility = View.GONE }
                    .start()
            }
            hideRunnable = r
            handler.postDelayed(r, 1750L)
        }
    }
}
