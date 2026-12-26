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

    fun saveUpdateRepo(repo: String) {
        prefs.edit().putString("update_repo", repo.trim()).apply()
    }
}
