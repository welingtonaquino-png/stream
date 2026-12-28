package com.streamx.lite.ui

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.animation.DecelerateInterpolator
import com.streamx.lite.R

object MotionUtils {

    private val easeOut = DecelerateInterpolator(1.6f)

    @Suppress("DEPRECATION")
    fun applyOpenTransition(activity: Activity) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                activity.overrideActivityTransition(
                    Activity.OVERRIDE_TRANSITION_OPEN,
                    R.anim.screen_enter,
                    R.anim.screen_exit
                )
            } else {
                activity.overridePendingTransition(R.anim.screen_enter, R.anim.screen_exit)
            }
        } catch (_: Throwable) {
        }
    }

    @Suppress("DEPRECATION")
    fun applyCloseTransition(activity: Activity) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                activity.overrideActivityTransition(
                    Activity.OVERRIDE_TRANSITION_CLOSE,
                    R.anim.screen_pop_enter,
                    R.anim.screen_pop_exit
                )
            } else {
                activity.overridePendingTransition(R.anim.screen_pop_enter, R.anim.screen_pop_exit)
            }
        } catch (_: Throwable) {
        }
    }

    fun animateFocusScale(view: View, hasFocus: Boolean, scale: Float = 1.07f, liftDp: Float = 8f) {
        view.animate().cancel()
        val targetScale = if (hasFocus) scale else 1f
        val targetZ = if (hasFocus) liftDp * view.resources.displayMetrics.density else 0f
        view.animate()
            .scaleX(targetScale)
            .scaleY(targetScale)
            .translationZ(targetZ)
            .setDuration(if (hasFocus) 140L else 110L)
            .setInterpolator(easeOut)
            .start()
    }

    fun animateFocusShift(view: View, hasFocus: Boolean, shiftDp: Float = 4f) {
        view.animate().cancel()
        val targetX = if (hasFocus) shiftDp * view.resources.displayMetrics.density else 0f
        view.animate()
            .translationX(targetX)
            .setDuration(if (hasFocus) 125L else 100L)
            .setInterpolator(easeOut)
            .start()
    }

    fun resetTransforms(view: View) {
        view.animate().cancel()
        view.scaleX = 1f
        view.scaleY = 1f
        view.translationX = 0f
        view.translationY = 0f
        view.translationZ = 0f
        view.alpha = 1f
    }

    fun fadeInSoft(view: View, durationMs: Long = 180L, fromAlpha: Float = 0f) {
        view.animate().cancel()
        view.alpha = fromAlpha
        view.visibility = View.VISIBLE
        view.animate()
            .alpha(1f)
            .setDuration(durationMs)
            .setInterpolator(easeOut)
            .start()
    }

    fun fadeOutSoft(view: View, durationMs: Long = 180L) {
        if (view.visibility != View.VISIBLE) return
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .setDuration(durationMs)
            .setInterpolator(easeOut)
            .withEndAction {
                view.visibility = View.GONE
                view.alpha = 1f
            }
            .start()
    }

    fun fadeSlideInTop(view: View, durationMs: Long = 200L) {
        view.animate().cancel()
        val offset = -18f * view.resources.displayMetrics.density
        if (view.visibility != View.VISIBLE) {
            view.alpha = 0f
            view.translationY = offset
            view.visibility = View.VISIBLE
        }
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(durationMs)
            .setInterpolator(easeOut)
            .start()
    }

    fun fadeSlideOutTop(view: View, durationMs: Long = 200L) {
        if (view.visibility != View.VISIBLE) return
        val offset = -18f * view.resources.displayMetrics.density
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .translationY(offset)
            .setDuration(durationMs)
            .setInterpolator(easeOut)
            .withEndAction {
                view.visibility = View.GONE
                view.alpha = 1f
                view.translationY = 0f
            }
            .start()
    }

    fun fadeSlideInBottom(view: View, durationMs: Long = 210L) {
        view.animate().cancel()
        val offset = 24f * view.resources.displayMetrics.density
        if (view.visibility != View.VISIBLE) {
            view.alpha = 0f
            view.translationY = offset
            view.visibility = View.VISIBLE
        }
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(durationMs)
            .setInterpolator(easeOut)
            .start()
    }

    fun fadeSlideOutBottom(view: View, durationMs: Long = 200L) {
        if (view.visibility != View.VISIBLE) return
        val offset = 24f * view.resources.displayMetrics.density
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .translationY(offset)
            .setDuration(durationMs)
            .setInterpolator(easeOut)
            .withEndAction {
                view.visibility = View.GONE
                view.alpha = 1f
                view.translationY = 0f
            }
            .start()
    }

    fun slideInFromRight(view: View, durationMs: Long = 240L) {
        view.animate().cancel()
        val width = if (view.width > 0) view.width.toFloat() else 340f * view.resources.displayMetrics.density
        view.alpha = 0f
        view.translationX = width * 0.35f
        view.visibility = View.VISIBLE
        view.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(durationMs)
            .setInterpolator(easeOut)
            .start()
    }

    fun slideOutToRight(view: View, durationMs: Long = 210L, onEnd: (() -> Unit)? = null) {
        if (view.visibility != View.VISIBLE) {
            onEnd?.invoke()
            return
        }
        val width = if (view.width > 0) view.width.toFloat() else 340f * view.resources.displayMetrics.density
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .translationX(width * 0.35f)
            .setDuration(durationMs)
            .setInterpolator(easeOut)
            .withEndAction {
                view.visibility = View.GONE
                view.alpha = 1f
                view.translationX = 0f
                onEnd?.invoke()
            }
            .start()
    }

    fun slideInFromLeft(view: View, durationMs: Long = 240L) {
        view.animate().cancel()
        val width = if (view.width > 0) view.width.toFloat() else 320f * view.resources.displayMetrics.density
        view.alpha = 0f
        view.translationX = -width * 0.35f
        view.visibility = View.VISIBLE
        view.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(durationMs)
            .setInterpolator(easeOut)
            .start()
    }

    fun slideOutToLeft(view: View, durationMs: Long = 210L, onEnd: (() -> Unit)? = null) {
        if (view.visibility != View.VISIBLE) {
            onEnd?.invoke()
            return
        }
        val width = if (view.width > 0) view.width.toFloat() else 320f * view.resources.displayMetrics.density
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .translationX(-width * 0.35f)
            .setDuration(durationMs)
            .setInterpolator(easeOut)
            .withEndAction {
                view.visibility = View.GONE
                view.alpha = 1f
                view.translationX = 0f
                onEnd?.invoke()
            }
            .start()
    }
}
