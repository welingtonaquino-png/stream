package com.streamx.lite.data

import android.content.Context
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.streamx.lite.BuildConfig
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.ProfileEntry
import java.security.SecureRandom
import java.util.UUID

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("streamx_lite_prefs", Context.MODE_PRIVATE)

    companion object {
        const val DEFAULT_PROFILE_ID = "default"
        const val LANG_PT = "pt"
        const val LANG_EN = "en"
        const val LANG_ES = "es"
        const val LANG_ORIG = "orig"

        const val SUB_AUTO_PT = "auto_pt"
        const val SUB_PT = "pt"
        const val SUB_EN = "en"
        const val SUB_ES = "es"
        const val SUB_OFF = "off"
    }

    fun getActiveProfileId(): String =
        prefs.getString("active_profile_id", DEFAULT_PROFILE_ID).orEmpty().ifBlank { DEFAULT_PROFILE_ID }

    private fun pKey(base: String, profileId: String = getActiveProfileId()): String =
        if (profileId == DEFAULT_PROFILE_ID) base else "${base}__p_$profileId"

    fun saveCredentials(creds: Credentials) {
        val activeId = getActiveProfileId()
        saveCredentialsForProfile(activeId, creds)
        val entries = getProfileEntries().toMutableList()
        val idx = entries.indexOfFirst { it.id == activeId }
        val fallbackLabel = if (creds.isM3u) "Lista M3U" else creds.username.trim().ifBlank { "Principal" }
        if (idx >= 0) {
            entries[idx] = entries[idx].copy(credentials = creds)
        } else {
            entries.add(ProfileEntry(activeId, fallbackLabel, creds, isKids = false))
        }
        saveProfileEntries(entries)
    }

    private fun saveCredentialsForProfile(profileId: String, creds: Credentials) {
        prefs.edit()
            .putString(pKey("server", profileId), creds.cleanServer)
            .putString(pKey("user", profileId), creds.username.trim())
            .putString(pKey("pass", profileId), SecurePrefsCipher.encryptSecret(creds.password.trim()))
            .apply()
    }

    fun getCredentials(): Credentials? = getCredentialsForProfile(getActiveProfileId())

    fun getCredentialsForProfile(profileId: String): Credentials? {
        val server = prefs.getString(pKey("server", profileId), null) ?: return null
        val user = prefs.getString(pKey("user", profileId), null) ?: return null
        val rawPass = prefs.getString(pKey("pass", profileId), "") ?: ""
        if (server.isBlank() || user.isBlank()) return null
        return Credentials(server, user, SecurePrefsCipher.decryptSecret(rawPass))
    }

    fun clearCredentials() {
        val activeId = getActiveProfileId()
        prefs.edit()
            .remove(pKey("server", activeId))
            .remove(pKey("user", activeId))
            .remove(pKey("pass", activeId))
            .apply()
    }

    // --- Isolated Multi-Profile & Multi-List Management ---
    fun getProfileEntries(): List<ProfileEntry> {
        val raw = prefs.getString("saved_profiles_v2", null).orEmpty()
        if (raw.isNotBlank()) {
            try {
                val arr = JsonParser.parseString(raw).asJsonArray
                val out = ArrayList<ProfileEntry>()
                for (el in arr) {
                    val o = el.asJsonObject
                    val id = o.get("id")?.asString.orEmpty().ifBlank { DEFAULT_PROFILE_ID }
                    val name = o.get("name")?.asString.orEmpty()
                    val srv = o.get("server")?.asString.orEmpty()
                    val usr = o.get("user")?.asString.orEmpty()
                    val pwd = SecurePrefsCipher.decryptSecret(o.get("pass")?.asString.orEmpty())
                    val kids = o.get("kids")?.asBoolean ?: false
                    if (srv.isNotBlank() && usr.isNotBlank()) {
                        val defaultName = if (usr == Credentials.M3U_USER_SENTINEL) "Lista M3U" else usr
                        out.add(ProfileEntry(id, name.ifBlank { defaultName }, Credentials(srv, usr, pwd), kids))
                    }
                }
                if (out.isNotEmpty()) return out
            } catch (_: Exception) {
            }
        }
        return migrateLegacyProfiles()
    }

    private fun migrateLegacyProfiles(): List<ProfileEntry> {
        val out = ArrayList<ProfileEntry>()
        val rawLegacy = prefs.getString("saved_profiles", null).orEmpty()
        val defaultCreds = getCredentialsForProfile(DEFAULT_PROFILE_ID)
        if (rawLegacy.isNotBlank()) {
            try {
                val arr = JsonParser.parseString(rawLegacy).asJsonArray
                var assignedDefault = false
                for (el in arr) {
                    val o = el.asJsonObject
                    val name = o.get("name")?.asString.orEmpty()
                    val srv = o.get("server")?.asString.orEmpty()
                    val usr = o.get("user")?.asString.orEmpty()
                    val pwd = SecurePrefsCipher.decryptSecret(o.get("pass")?.asString.orEmpty())
                    if (srv.isNotBlank() && usr.isNotBlank()) {
                        val c = Credentials(srv, usr, pwd)
                        val matchesDefault = !assignedDefault && defaultCreds != null &&
                            c.cleanServer.equals(defaultCreds.cleanServer, ignoreCase = true) &&
                            c.username.equals(defaultCreds.username, ignoreCase = true)
                        val id = if (matchesDefault || (!assignedDefault && defaultCreds == null)) {
                            assignedDefault = true
                            DEFAULT_PROFILE_ID
                        } else {
                            "p_" + UUID.randomUUID().toString().replace("-", "").take(8)
                        }
                        val label = name.ifBlank { if (c.isM3u) "Lista M3U" else usr }
                        saveCredentialsForProfile(id, c)
                        out.add(ProfileEntry(id, label, c, isKids = false))
                    }
                }
            } catch (_: Exception) {
            }
        }
        if (out.isEmpty() && defaultCreds != null) {
            val label = if (defaultCreds.isM3u) "Principal (M3U)" else defaultCreds.username
            out.add(ProfileEntry(DEFAULT_PROFILE_ID, label, defaultCreds, isKids = false))
        }
        if (out.isNotEmpty()) {
            saveProfileEntries(out)
        }
        return out
    }

    private fun saveProfileEntries(list: List<ProfileEntry>) {
        val arr = JsonArray()
        for (entry in list) {
            val o = JsonObject()
            o.addProperty("id", entry.id)
            o.addProperty("name", entry.name)
            o.addProperty("server", entry.credentials.cleanServer)
            o.addProperty("user", entry.credentials.username.trim())
            o.addProperty("pass", SecurePrefsCipher.encryptSecret(entry.credentials.password.trim()))
            o.addProperty("kids", entry.isKids)
            arr.add(o)
        }
        prefs.edit().putString("saved_profiles_v2", arr.toString()).apply()
    }

    fun getActiveProfile(): ProfileEntry? {
        val activeId = getActiveProfileId()
        val list = getProfileEntries()
        return list.firstOrNull { it.id == activeId } ?: list.firstOrNull()
    }

    fun createProfile(name: String, creds: Credentials, isKids: Boolean = false): ProfileEntry {
        val list = getProfileEntries().toMutableList()
        val newId = if (list.isEmpty()) {
            DEFAULT_PROFILE_ID
        } else {
            "p_" + UUID.randomUUID().toString().replace("-", "").take(8)
        }
        val cleanName = name.trim().ifBlank {
            if (isKids) "Kids" else if (creds.isM3u) "Lista M3U" else creds.username.trim()
        }
        val entry = ProfileEntry(newId, cleanName, creds, isKids)
        list.add(entry)
        saveCredentialsForProfile(newId, creds)
        if (isKids && prefs.getString(pKey("parental_pin_hash", newId), "").isNullOrBlank()) {
            prefs.edit().putString(pKey("parental_pin_hash", newId), SecurePrefsCipher.hashPin("0000")).apply()
        }
        saveProfileEntries(list)
        return entry
    }

    fun switchActiveProfile(profileId: String): ProfileEntry? {
        val target = getProfileEntries().firstOrNull { it.id == profileId } ?: return null
        prefs.edit().putString("active_profile_id", target.id).apply()
        saveCredentialsForProfile(target.id, target.credentials)
        return target
    }

    fun renameProfile(profileId: String, newName: String, isKids: Boolean? = null) {
        val list = getProfileEntries().toMutableList()
        val idx = list.indexOfFirst { it.id == profileId }
        if (idx < 0) return
        val cur = list[idx]
        list[idx] = cur.copy(
            name = newName.trim().ifBlank { cur.name },
            isKids = isKids ?: cur.isKids
        )
        saveProfileEntries(list)
    }

    fun deleteProfile(profileId: String): ProfileEntry? {
        val list = getProfileEntries().toMutableList()
        if (list.size <= 1) return null
        val removed = list.removeAll { it.id == profileId }
        if (!removed) return null
        saveProfileEntries(list)
        val ed = prefs.edit()
        for (key in prefs.all.keys.toList()) {
            if (key.endsWith("__p_$profileId")) ed.remove(key)
        }
        if (getActiveProfileId() == profileId) {
            val next = list.first()
            ed.putString("active_profile_id", next.id)
            ed.apply()
            saveCredentialsForProfile(next.id, next.credentials)
            return next
        }
        ed.apply()
        return getActiveProfile()
    }

    fun addOrUpdateProfile(label: String, creds: Credentials) {
        val list = getProfileEntries().toMutableList()
        val idx = list.indexOfFirst {
            it.credentials.cleanServer.equals(creds.cleanServer, ignoreCase = true) &&
                it.credentials.username.equals(creds.username.trim(), ignoreCase = true)
        }
        val cleanLabel = label.ifBlank { if (creds.isM3u) "Lista M3U" else creds.username.trim() }
        if (idx >= 0) {
            val updated = list[idx].copy(name = cleanLabel, credentials = creds)
            list[idx] = updated
            saveCredentialsForProfile(updated.id, creds)
            saveProfileEntries(list)
        } else {
            createProfile(cleanLabel, creds, isKids = false)
        }
    }

    fun getProfiles(): List<Pair<String, Credentials>> =
        getProfileEntries().map { it.name to it.credentials }

    // --- Silent 24h Sync Timestamp (profile-scoped) ---
    fun getLastSyncMs(): Long = prefs.getLong(pKey("last_sync_ms"), 0L)
    fun setLastSyncMs(ms: Long) {
        prefs.edit().putLong(pKey("last_sync_ms"), ms).apply()
    }

    fun getUpdateRepo(): String {
        val saved = prefs.getString("update_repo", null).orEmpty().trim()
        return saved.ifBlank { BuildConfig.GITHUB_REPO }
    }

    // Deterministic per-device rollout bucket (0..99) for staged OTA releases
    fun getOtaRolloutBucket(): Int {
        val existing = prefs.getInt("ota_rollout_bucket", -1)
        if (existing in 0..99) return existing
        val generated = SecureRandom().nextInt(100)
        prefs.edit().putInt("ota_rollout_bucket", generated).apply()
        return generated
    }

    // Last / Previous Live Channel (Recall + Auto-Start, profile-scoped)
    fun recordLiveChannel(streamId: String) {
        val lastKey = pKey("last_live_id")
        val prevKey = pKey("prev_live_id")
        val recentsKey = pKey("recent_live_ids")
        val currentLast = prefs.getString(lastKey, "") ?: ""
        val ed = prefs.edit()
        if (currentLast.isNotBlank() && currentLast != streamId) {
            ed.putString(prevKey, currentLast)
        }
        ed.putString(lastKey, streamId)

        // Maintain up to 10 most recent Live channels
        val recents = getRecentLiveChannelIds().toMutableList()
        recents.remove(streamId)
        recents.add(0, streamId)
        while (recents.size > 10) recents.removeAt(recents.lastIndex)
        ed.putString(recentsKey, recents.joinToString(","))
        ed.apply()
    }

    fun getRecentLiveChannelIds(): List<String> {
        val raw = prefs.getString(pKey("recent_live_ids"), "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split(",").filter { it.isNotBlank() }
    }

    fun getLastLiveChannelId(): String = prefs.getString(pKey("last_live_id"), "") ?: ""
    fun getPrevLiveChannelId(): String = prefs.getString(pKey("prev_live_id"), "") ?: ""

    fun isAutoStartTv(): Boolean = prefs.getBoolean("auto_start_tv", false)
    fun isMobileSplitPlayerEnabled(): Boolean = prefs.getBoolean("mobile_split_player", true)
    fun setMobileSplitPlayerEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("mobile_split_player", enabled).apply()
    }
    fun setAutoStartTv(enabled: Boolean) {
        prefs.edit().putBoolean("auto_start_tv", enabled).apply()
    }

    // Parental Control PIN (stored as salted SHA-256 hash; profile-scoped; transparently migrates legacy plaintext)
    fun hasParentalPin(): Boolean {
        val hashKey = pKey("parental_pin_hash")
        val hashed = prefs.getString(hashKey, "").orEmpty()
        if (hashed.isNotBlank()) return true
        if (getActiveProfileId() == DEFAULT_PROFILE_ID) {
            val legacy = prefs.getString("parental_pin", "").orEmpty().trim()
            if (legacy.isNotBlank()) {
                setParentalPin(legacy)
                return true
            }
        }
        return false
    }

    fun verifyParentalPin(candidate: String): Boolean {
        val clean = candidate.trim()
        if (clean.isEmpty()) return false
        val hashKey = pKey("parental_pin_hash")
        var hashed = prefs.getString(hashKey, "").orEmpty()
        if (hashed.isBlank() && getActiveProfileId() == DEFAULT_PROFILE_ID) {
            val legacy = prefs.getString("parental_pin", "").orEmpty().trim()
            if (legacy.isBlank()) return false
            setParentalPin(legacy)
            hashed = prefs.getString(hashKey, "").orEmpty()
        }
        return hashed.isNotBlank() && hashed == SecurePrefsCipher.hashPin(clean)
    }

    fun setParentalPin(pin: String) {
        val clean = pin.trim()
        val hashKey = pKey("parental_pin_hash")
        val ed = prefs.edit().remove("parental_pin")
        if (clean.isEmpty()) {
            ed.remove(hashKey)
        } else {
            ed.putString(hashKey, SecurePrefsCipher.hashPin(clean))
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

    // Buffer profile: 0=Rapido (1.5s), 1=Normal (2.5s, padrao), 2=Estavel (5s), 3=Anti-Travamento (10s)
    fun getBufferProfile(): Int {
        if (!prefs.getBoolean("buffer_profile_v591_default", false)) {
            prefs.edit()
                .putInt("buffer_profile", 1)
                .putBoolean("buffer_profile_v591_default", true)
                .apply()
            return 1
        }
        return prefs.getInt("buffer_profile", 1).coerceIn(0, 3)
    }
    fun setBufferProfile(profile: Int) {
        prefs.edit()
            .putInt("buffer_profile", profile.coerceIn(0, 3))
            .putBoolean("buffer_profile_v591_default", true)
            .apply()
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

    // Visual theme: 0 = Azul Sky, 1 = AMOLED Preto Puro, 2 = Cinema Vermelho, 3 = Cinema Dark, 4 = UniTV Oficial (padrao)
    fun getAppTheme(): Int {
        if (!prefs.getBoolean("unitv_default_v599_theme", false)) {
            prefs.edit()
                .putBoolean("unitv_default_v599_theme", true)
                .putInt("app_theme", 4)
                .apply()
            return 4
        }
        return prefs.getInt("app_theme", 4).coerceIn(0, 4)
    }
    fun setAppTheme(theme: Int) {
        prefs.edit()
            .putBoolean("unitv_default_v599_theme", true)
            .putInt("app_theme", theme.coerceIn(0, 4))
            .apply()
    }

    // Interface layout style: 0 = Classico (SKY), 1 = UniTV Oficial (padrao)
    fun getUiLayoutMode(): Int {
        if (!prefs.getBoolean("unitv_default_v599_layout", false)) {
            prefs.edit()
                .putBoolean("unitv_default_v599_layout", true)
                .putInt("ui_layout_mode", 1)
                .apply()
            return 1
        }
        return prefs.getInt("ui_layout_mode", 1).coerceIn(0, 1)
    }
    fun setUiLayoutMode(mode: Int) {
        prefs.edit()
            .putBoolean("unitv_default_v599_layout", true)
            .putInt("ui_layout_mode", mode.coerceIn(0, 1))
            .apply()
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

    // Preferred single affiliate per broadcast network family (profile-scoped)
    fun getPreferredAffiliateId(familyKey: String): String =
        prefs.getString(pKey("pref_aff_id_$familyKey"), "").orEmpty().trim()

    fun getPreferredAffiliateName(familyKey: String): String =
        prefs.getString(pKey("pref_aff_name_$familyKey"), "").orEmpty().trim()

    fun setPreferredAffiliate(familyKey: String, streamId: String, channelName: String) {
        prefs.edit()
            .putString(pKey("pref_aff_id_$familyKey"), streamId.trim())
            .putString(pKey("pref_aff_name_$familyKey"), channelName.trim())
            .apply()
    }

    fun clearPreferredAffiliate(familyKey: String) {
        prefs.edit()
            .remove(pKey("pref_aff_id_$familyKey"))
            .remove(pKey("pref_aff_name_$familyKey"))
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

    // Recent searches history for the Netflix-style TV Search keyboard (up to 8 entries, profile-scoped)
    fun getRecentSearches(): List<String> {
        val raw = prefs.getString(pKey("recent_searches_v1"), "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split("\u001F").map { it.trim() }.filter { it.isNotEmpty() }.take(8)
    }

    fun addRecentSearch(query: String) {
        val q = query.trim()
        if (q.length < 2) return
        val cur = getRecentSearches().filterNot { it.equals(q, ignoreCase = true) }
        val next = (listOf(q) + cur).take(8)
        prefs.edit().putString(pKey("recent_searches_v1"), next.joinToString("\u001F")).apply()
    }

    fun clearRecentSearches() {
        prefs.edit().remove(pKey("recent_searches_v1")).apply()
    }

    // Preferred Audio Language: "pt" (Português/Dublado), "en" (Inglês), "es" (Espanhol), "orig" (Original do stream)
    fun getPreferredAudioLang(): String =
        prefs.getString("preferred_audio_lang", LANG_PT).orEmpty().ifBlank { LANG_PT }

    fun setPreferredAudioLang(lang: String) {
        prefs.edit().putString("preferred_audio_lang", lang.trim().ifBlank { LANG_PT }).apply()
    }

    // Preferred Subtitle Language: "auto_pt" (PT se áudio estrangeiro), "pt" (Sempre PT), "en", "es", "off" (Desativada)
    fun getPreferredSubtitleLang(): String =
        prefs.getString("preferred_sub_lang", SUB_AUTO_PT).orEmpty().ifBlank { SUB_AUTO_PT }

    fun setPreferredSubtitleLang(lang: String) {
        prefs.edit().putString("preferred_sub_lang", lang.trim().ifBlank { SUB_AUTO_PT }).apply()
    }

    // Auto-play next episode countdown on Series
    fun isAutoPlayNextEpisode(): Boolean = prefs.getBoolean("auto_play_next_ep", true)
    fun setAutoPlayNextEpisode(enabled: Boolean) {
        prefs.edit().putBoolean("auto_play_next_ep", enabled).apply()
    }

    // Background EPG refresh via WorkManager (Wi-Fi / Ethernet)
    fun isBackgroundEpgSyncEnabled(): Boolean = prefs.getBoolean("bg_epg_sync_enabled", true)
    fun setBackgroundEpgSyncEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("bg_epg_sync_enabled", enabled).apply()
    }

    fun getLastEpgBgSyncMs(): Long = prefs.getLong("last_epg_bg_sync_ms", 0L)
    fun setLastEpgBgSyncMs(ms: Long) {
        prefs.edit().putLong("last_epg_bg_sync_ms", ms).apply()
    }

    // Android TV Home Launcher Watch Next & Channel integration (Android 8+)
    fun isTvLauncherIntegrationEnabled(): Boolean = prefs.getBoolean("tv_launcher_enabled", true)
    fun setTvLauncherIntegrationEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("tv_launcher_enabled", enabled).apply()
    }

    fun getTvLauncherChannelId(): Long = prefs.getLong("tv_launcher_channel_id", -1L)
    fun setTvLauncherChannelId(channelId: Long) {
        prefs.edit().putLong("tv_launcher_channel_id", channelId).apply()
    }
}
