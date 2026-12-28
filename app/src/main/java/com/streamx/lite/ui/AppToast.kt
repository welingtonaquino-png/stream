package com.streamx.lite.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.streamx.lite.R
import java.lang.ref.WeakReference

object AppToast {

    private const val OVERLAY_TAG = "streamx_custom_toast_pill"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var hideRunnable: Runnable? = null
    private var lastActivityRef: WeakReference<Activity>? = null

    fun show(context: Context, message: CharSequence, longDuration: Boolean = false) {
        val text = message.toString().trim()
        if (text.isEmpty()) return
        val act = context as? Activity
        if (act == null || act.isFinishing || act.isDestroyed) {
            Toast.makeText(context, text, if (longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            return
        }
        act.runOnUiThread {
            try {
                val decor = act.window?.decorView as? ViewGroup ?: return@runOnUiThread
                val existing = decor.findViewWithTag<TextView>(OVERLAY_TAG)
                val pill = existing ?: TextView(act).apply {
                    tag = OVERLAY_TAG
                    setBackgroundResource(R.drawable.bg_toast_pill)
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    val dp = resources.displayMetrics.density
                    setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
                    elevation = 24f * dp
                    val lp = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    ).apply {
                        bottomMargin = (56 * dp).toInt()
                        marginStart = (24 * dp).toInt()
                        marginEnd = (24 * dp).toInt()
                    }
                    decor.addView(this, lp)
                }

                pill.text = text
                pill.animate().cancel()
                pill.visibility = View.VISIBLE
                pill.alpha = 0f
                pill.translationY = 12f * act.resources.displayMetrics.density
                pill.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(160L)
                    .start()

                hideRunnable?.let { mainHandler.removeCallbacks(it) }
                lastActivityRef = WeakReference(act)
                val delayMs = if (longDuration) 3200L else 2000L
                val r = Runnable {
                    val a = lastActivityRef?.get() ?: return@Runnable
                    if (a.isFinishing || a.isDestroyed) return@Runnable
                    val d = a.window?.decorView as? ViewGroup ?: return@Runnable
                    val v = d.findViewWithTag<View>(OVERLAY_TAG) ?: return@Runnable
                    v.animate()
                        .alpha(0f)
                        .translationY(10f * a.resources.displayMetrics.density)
                        .setDuration(180L)
                        .withEndAction { v.visibility = View.GONE }
                        .start()
                }
                hideRunnable = r
                mainHandler.postDelayed(r, delayMs)
            } catch (_: Throwable) {
                Toast.makeText(act, text, if (longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            }
        }
    }
}
