package com.streamx.lite.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration

object DeviceUtils {

    fun isTv(context: Context): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        if (uiMode == Configuration.UI_MODE_TYPE_TELEVISION) return true
        val pm = context.packageManager
        if (pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
        ) return true
        return !pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
    }

    fun hasCamera(context: Context): Boolean {
        if (isTv(context)) return false
        return context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    }

    fun isCompactMobile(context: Context): Boolean {
        if (isTv(context)) return false
        return context.resources.configuration.screenWidthDp < 680
    }

    fun applyOrientationForDevice(activity: Activity) {
        try {
            activity.requestedOrientation = if (isTv(activity)) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        } catch (_: Exception) {
            // Safe ignore on Android 8.0 boxes that restrict requestedOrientation
        }
    }
}
