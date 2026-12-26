package com.streamx.lite.data

import android.content.Context
import com.streamx.lite.BuildConfig
import com.streamx.lite.model.Credentials

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("streamx_lite_prefs", Context.MODE_PRIVATE)

    fun saveCredentials(creds: Credentials) {
        prefs.edit()
            .putString("server", creds.cleanServer)
            .putString("user", creds.username.trim())
            .putString("pass", creds.password.trim())
            .apply()
    }

    fun getCredentials(): Credentials? {
        val server = prefs.getString("server", null) ?: return null
        val user = prefs.getString("user", null) ?: return null
        val pass = prefs.getString("pass", null) ?: return null
        if (server.isBlank() || user.isBlank()) return null
        return Credentials(server, user, pass)
    }

    fun clearCredentials() {
        prefs.edit()
            .remove("server")
            .remove("user")
            .remove("pass")
            .apply()
    }

    fun getUpdateRepo(): String {
        val saved = prefs.getString("update_repo", null).orEmpty().trim()
        return saved.ifBlank { BuildConfig.GITHUB_REPO }
    }

    // Last / Previous Live Channel (Recall + Auto-Start)
    fun recordLiveChannel(streamId: String) {
        val currentLast = prefs.getString("last_live_id", "") ?: ""
        if (currentLast.isNotBlank() && currentLast != streamId) {
            prefs.edit()
                .putString("prev_live_id", currentLast)
                .putString("last_live_id", streamId)
                .apply()
        } else {
            prefs.edit().putString("last_live_id", streamId).apply()
        }
    }

    fun getLastLiveChannelId(): String = prefs.getString("last_live_id", "") ?: ""
    fun getPrevLiveChannelId(): String = prefs.getString("prev_live_id", "") ?: ""

    fun isAutoStartTv(): Boolean = prefs.getBoolean("auto_start_tv", false)
    fun setAutoStartTv(enabled: Boolean) {
        prefs.edit().putBoolean("auto_start_tv", enabled).apply()
    }

    // Parental Control PIN (empty = disabled)
    fun getParentalPin(): String = prefs.getString("parental_pin", "") ?: ""
    fun setParentalPin(pin: String) {
        prefs.edit().putString("parental_pin", pin.trim()).apply()
    }

    // Optional max video height cap (0 = Auto, 1080, 720)
    fun getMaxVideoHeight(): Int = prefs.getInt("max_video_height", 0)
    fun setMaxVideoHeight(height: Int) {
        prefs.edit().putInt("max_video_height", height).apply()
    }
}
