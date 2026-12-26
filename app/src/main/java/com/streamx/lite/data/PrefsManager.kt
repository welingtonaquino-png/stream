package com.streamx.lite.data

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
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
        addOrUpdateProfile(creds.username.trim(), creds)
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

    // --- Multi-Server Profiles ---
    fun addOrUpdateProfile(label: String, creds: Credentials) {
        val list = getProfiles().toMutableList()
        val idx = list.indexOfFirst {
            it.second.cleanServer.equals(creds.cleanServer, ignoreCase = true) &&
                it.second.username.equals(creds.username.trim(), ignoreCase = true)
        }
        val cleanLabel = label.ifBlank { creds.username.trim() }
        if (idx >= 0) {
            list[idx] = cleanLabel to creds
        } else {
            list.add(cleanLabel to creds)
        }
        saveProfilesList(list)
    }

    fun getProfiles(): List<Pair<String, Credentials>> {
        val raw = prefs.getString("saved_profiles", null).orEmpty()
        if (raw.isBlank()) {
            val current = getCredentials()
            return if (current != null) listOf(current.username to current) else emptyList()
        }
        return try {
            val arr = JsonParser.parseString(raw).asJsonArray
            val out = ArrayList<Pair<String, Credentials>>()
            for (el in arr) {
                val o = el.asJsonObject
                val name = o.get("name")?.asString.orEmpty()
                val srv = o.get("server")?.asString.orEmpty()
                val usr = o.get("user")?.asString.orEmpty()
                val pwd = o.get("pass")?.asString.orEmpty()
                if (srv.isNotBlank() && usr.isNotBlank()) {
                    out.add(name.ifBlank { usr } to Credentials(srv, usr, pwd))
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveProfilesList(list: List<Pair<String, Credentials>>) {
        val arr = JsonArray()
        for ((name, c) in list) {
            val o = JsonObject()
            o.addProperty("name", name)
            o.addProperty("server", c.cleanServer)
            o.addProperty("user", c.username.trim())
            o.addProperty("pass", c.password.trim())
            arr.add(o)
        }
        prefs.edit().putString("saved_profiles", arr.toString()).apply()
    }

    // --- Silent 24h Sync Timestamp ---
    fun getLastSyncMs(): Long = prefs.getLong("last_sync_ms", 0L)
    fun setLastSyncMs(ms: Long) {
        prefs.edit().putLong("last_sync_ms", ms).apply()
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
