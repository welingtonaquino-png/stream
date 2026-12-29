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
            .putString("pass", SecurePrefsCipher.encryptSecret(creds.password.trim()))
            .apply()
        addOrUpdateProfile(creds.username.trim(), creds)
    }

    fun getCredentials(): Credentials? {
        val server = prefs.getString("server", null) ?: return null
        val user = prefs.getString("user", null) ?: return null
        val rawPass = prefs.getString("pass", null) ?: return null
        if (server.isBlank() || user.isBlank()) return null
        return Credentials(server, user, SecurePrefsCipher.decryptSecret(rawPass))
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
                val pwd = SecurePrefsCipher.decryptSecret(o.get("pass")?.asString.orEmpty())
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
            o.addProperty("pass", SecurePrefsCipher.encryptSecret(c.password.trim()))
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
        val ed = prefs.edit()
        if (currentLast.isNotBlank() && currentLast != streamId) {
            ed.putString("prev_live_id", currentLast)
        }
        ed.putString("last_live_id", streamId)

        // Maintain up to 10 most recent Live channels
        val recents = getRecentLiveChannelIds().toMutableList()
        recents.remove(streamId)
        recents.add(0, streamId)
        while (recents.size > 10) recents.removeAt(recents.lastIndex)
        ed.putString("recent_live_ids", recents.joinToString(","))
        ed.apply()
    }

    fun getRecentLiveChannelIds(): List<String> {
        val raw = prefs.getString("recent_live_ids", "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split(",").filter { it.isNotBlank() }
    }

    fun getLastLiveChannelId(): String = prefs.getString("last_live_id", "") ?: ""
    fun getPrevLiveChannelId(): String = prefs.getString("prev_live_id", "") ?: ""

    fun isAutoStartTv(): Boolean = prefs.getBoolean("auto_start_tv", false)
    fun setAutoStartTv(enabled: Boolean) {
        prefs.edit().putBoolean("auto_start_tv", enabled).apply()
    }

    // Parental Control PIN (stored as salted SHA-256 hash; transparently migrates legacy plaintext)
    fun hasParentalPin(): Boolean {
        val hashed = prefs.getString("parental_pin_hash", "").orEmpty()
        if (hashed.isNotBlank()) return true
        val legacy = prefs.getString("parental_pin", "").orEmpty().trim()
        if (legacy.isNotBlank()) {
            setParentalPin(legacy)
            return true
        }
        return false
    }

    fun verifyParentalPin(candidate: String): Boolean {
        val clean = candidate.trim()
        if (clean.isEmpty()) return false
        var hashed = prefs.getString("parental_pin_hash", "").orEmpty()
        if (hashed.isBlank()) {
            val legacy = prefs.getString("parental_pin", "").orEmpty().trim()
            if (legacy.isBlank()) return false
            setParentalPin(legacy)
            hashed = prefs.getString("parental_pin_hash", "").orEmpty()
        }
        return hashed.isNotBlank() && hashed == SecurePrefsCipher.hashPin(clean)
    }

    fun setParentalPin(pin: String) {
        val clean = pin.trim()
        val ed = prefs.edit().remove("parental_pin")
        if (clean.isEmpty()) {
            ed.remove("parental_pin_hash")
        } else {
            ed.putString("parental_pin_hash", SecurePrefsCipher.hashPin(clean))
        }
        ed.apply()
    }

    // Optional max video height cap (0 = Auto, 1080, 720)
    fun getMaxVideoHeight(): Int = prefs.getInt("max_video_height", 0)
    fun setMaxVideoHeight(height: Int) {
        prefs.edit().putInt("max_video_height", height).apply()
    }

    // Subtitle appearance: size (0=Pequena, 1=Media, 2=Grande), color (0=Branca, 1=Amarela)
    fun getSubtitleSize(): Int = prefs.getInt("sub_size", 1)
    fun setSubtitleSize(size: Int) {
        prefs.edit().putInt("sub_size", size).apply()
    }

    fun getSubtitleColor(): Int = prefs.getInt("sub_color", 0)
    fun setSubtitleColor(color: Int) {
        prefs.edit().putInt("sub_color", color).apply()
    }

    // Movies & Series sort mode (false = server order/newest, true = A-Z)
    fun isSortAlphabetical(): Boolean = prefs.getBoolean("sort_alpha", false)
    fun setSortAlphabetical(alpha: Boolean) {
        prefs.edit().putBoolean("sort_alpha", alpha).apply()
    }

    // Launch app automatically on TV Box boot
    fun isLaunchOnBoot(): Boolean = prefs.getBoolean("launch_on_boot", false)
    fun setLaunchOnBoot(enabled: Boolean) {
        prefs.edit().putBoolean("launch_on_boot", enabled).apply()
    }

    // Buffer profile: 0=Rapido (1.5s), 1=Normal (2.5s), 2=Estavel (5s)
    fun getBufferProfile(): Int = prefs.getInt("buffer_profile", 0)
    fun setBufferProfile(profile: Int) {
        prefs.edit().putInt("buffer_profile", profile.coerceIn(0, 2)).apply()
    }

    // Discreet corner clock during fullscreen playback
    fun isPlayerClockEnabled(): Boolean = prefs.getBoolean("player_clock", false)
    fun setPlayerClockEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("player_clock", enabled).apply()
    }

    // Default Live TV protocol: false = MPEG-TS (.ts), true = HLS (.m3u8)
    fun isPreferHlsLive(): Boolean = prefs.getBoolean("prefer_hls_live", false)
    fun setPreferHlsLive(preferHls: Boolean) {
        prefs.edit().putBoolean("prefer_hls_live", preferHls).apply()
    }

    // Video decoder mode: false = Hardware (HW), true = Software (SW fallback for interlaced Live TV)
    fun isSoftwareVideoDecoder(): Boolean = prefs.getBoolean("sw_video_decoder", false)
    fun setSoftwareVideoDecoder(enabled: Boolean) {
        prefs.edit().putBoolean("sw_video_decoder", enabled).apply()
    }

    // Visual theme: 0 = Azul Sky (padrao), 1 = AMOLED Preto Puro, 2 = Cinema Vermelho, 3 = Cinema Dark
    fun getAppTheme(): Int = prefs.getInt("app_theme", 0)
    fun setAppTheme(theme: Int) {
        prefs.edit().putInt("app_theme", theme.coerceIn(0, 3)).apply()
    }

    // UI Font scale: 0 = Normal (1.0f), 1 = Grande (1.15f), 2 = Extra Grande (1.30f)
    fun getFontScaleMode(): Int = prefs.getInt("font_scale_mode", 0)
    fun setFontScaleMode(mode: Int) {
        prefs.edit().putInt("font_scale_mode", mode.coerceIn(0, 2)).apply()
    }

    // Audio volume leveler / anti-spike: 0 = Desativado, 1 = Suave, 2 = Forte (Anti-Pico), 3 = Modo Noturno (Voz)
    fun getAudioLevelerMode(): Int = prefs.getInt("audio_leveler_mode", 2)
    fun setAudioLevelerMode(mode: Int) {
        prefs.edit().putInt("audio_leveler_mode", mode.coerceIn(0, 3)).apply()
    }

    // VOD/Series audio output mode:
    // 0 = Estereo 2.0 + AudioTrack (padrao), 1 = Estereo 2.0 + Auto VLC,
    // 2 = Estereo 2.0 + OpenSL ES, 3 = HDMI Passthrough 5.1 (AudioTrack)
    fun getVodAudioOutputMode(): Int = prefs.getInt("vod_audio_output_mode", 0)
    fun setVodAudioOutputMode(mode: Int) {
        prefs.edit().putInt("vod_audio_output_mode", mode.coerceIn(0, 3)).apply()
    }

    // Live TV channel quality filter & anti-duplicate mode:
    // 0 = Todas (sem filtro), 1 = Melhor qualidade (sem repetidos),
    // 2 = Somente 4K, 3 = Somente Full HD, 4 = Somente HD, 5 = Somente SD
    fun getLiveQualityFilter(): Int = prefs.getInt("live_quality_filter", 0)
    fun setLiveQualityFilter(mode: Int) {
        prefs.edit().putInt("live_quality_filter", mode.coerceIn(0, 5)).apply()
    }

    // External Brazilian XMLTV EPG Fallback (epgshare01 BR1 + EPG-Scrapper-BR + optional custom URL)
    fun isExternalEpgEnabled(): Boolean = prefs.getBoolean("external_epg_enabled", true)
    fun setExternalEpgEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("external_epg_enabled", enabled).apply()
    }

    fun getCustomEpgUrl(): String = prefs.getString("custom_epg_url", "").orEmpty().trim()
    fun setCustomEpgUrl(url: String) {
        prefs.edit().putString("custom_epg_url", url.trim()).apply()
    }

    // Optional Wyzie Subs API Key (free tier: 1,000 req/day) for extra subtitle sources
    fun getWyzieApiKey(): String = prefs.getString("wyzie_api_key", "").orEmpty().trim()
    fun setWyzieApiKey(key: String) {
        prefs.edit().putString("wyzie_api_key", key.trim()).apply()
    }

    // Preferred single affiliate per broadcast network family (hides duplicate regional affiliates in channel lists)
    fun getPreferredAffiliateId(familyKey: String): String =
        prefs.getString("pref_aff_id_$familyKey", "").orEmpty().trim()

    fun getPreferredAffiliateName(familyKey: String): String =
        prefs.getString("pref_aff_name_$familyKey", "").orEmpty().trim()

    fun setPreferredAffiliate(familyKey: String, streamId: String, channelName: String) {
        prefs.edit()
            .putString("pref_aff_id_$familyKey", streamId.trim())
            .putString("pref_aff_name_$familyKey", channelName.trim())
            .apply()
    }

    fun clearPreferredAffiliate(familyKey: String) {
        prefs.edit()
            .remove("pref_aff_id_$familyKey")
            .remove("pref_aff_name_$familyKey")
            .apply()
    }

    fun getAllPreferredAffiliates(): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (fam in XmltvEpgFallback.NETWORK_FAMILIES) {
            val id = getPreferredAffiliateId(fam)
            if (id.isNotEmpty()) map[fam] = id
        }
        return map
    }

    // Recent searches history for the Netflix-style TV Search keyboard (up to 8 entries)
    fun getRecentSearches(): List<String> {
        val raw = prefs.getString("recent_searches_v1", "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split("\u001F").map { it.trim() }.filter { it.isNotEmpty() }.take(8)
    }

    fun addRecentSearch(query: String) {
        val q = query.trim()
        if (q.length < 2) return
        val cur = getRecentSearches().filterNot { it.equals(q, ignoreCase = true) }
        val next = (listOf(q) + cur).take(8)
        prefs.edit().putString("recent_searches_v1", next.joinToString("\u001F")).apply()
    }

    fun clearRecentSearches() {
        prefs.edit().remove("recent_searches_v1").apply()
    }
}
