package com.streamx.lite.player

import com.streamx.lite.data.PrefsManager

/**
 * Matches LibVLC audio and subtitle track names against the user's preferred language settings.
 */
object TrackLanguageMatcher {

    data class TrackEntry(
        val id: Int,
        val name: String
    )

    private val PT_REGEX = Regex(
        """(?i)(?:portug|pt[\s\-_]?br|pob|\bpor\b|\bpt\b|brasil|dublado|\bdub\b|\[pt\]|\(pt\))"""
    )
    private val EN_REGEX = Regex(
        """(?i)(?:english|ingl[eê]s|\beng\b|\ben\b|\[en\]|\(en\))"""
    )
    private val ES_REGEX = Regex(
        """(?i)(?:espa[nñ]ol|spanish|castellano|latino|\bspa\b|\besp\b|\bes\b|\[es\]|\(es\))"""
    )
    private val FORCED_REGEX = Regex("""(?i)(?:forced|for[cç]ad)""")

    fun vlcAudioLangOption(preferredAudioLang: String): String = when (preferredAudioLang) {
        PrefsManager.LANG_EN -> "eng,en,en-US,en-GB"
        PrefsManager.LANG_ES -> "spa,es,es-LA,es-ES"
        PrefsManager.LANG_ORIG -> "any"
        else -> "por,pt,pt-BR,pob"
    }

    fun vlcSubLangOption(preferredSubLang: String): String = when (preferredSubLang) {
        PrefsManager.SUB_EN -> "eng,en"
        PrefsManager.SUB_ES -> "spa,es"
        PrefsManager.SUB_PT, PrefsManager.SUB_AUTO_PT -> "por,pt,pt-BR,pob"
        else -> ""
    }

    fun audioLangLabel(code: String): String = when (code) {
        PrefsManager.LANG_EN -> "Inglês (Original)"
        PrefsManager.LANG_ES -> "Espanhol"
        PrefsManager.LANG_ORIG -> "Padrão do Stream"
        else -> "Português (Dublado)"
    }

    fun subLangLabel(code: String): String = when (code) {
        PrefsManager.SUB_PT -> "Sempre Português"
        PrefsManager.SUB_EN -> "Sempre Inglês"
        PrefsManager.SUB_ES -> "Sempre Espanhol"
        PrefsManager.SUB_OFF -> "Desativadas"
        else -> "Auto (PT se áudio estrangeiro)"
    }

    fun detectLanguage(trackName: String): String? {
        if (trackName.isBlank()) return null
        return when {
            PT_REGEX.containsMatchIn(trackName) -> PrefsManager.LANG_PT
            EN_REGEX.containsMatchIn(trackName) -> PrefsManager.LANG_EN
            ES_REGEX.containsMatchIn(trackName) -> PrefsManager.LANG_ES
            else -> null
        }
    }

    fun chooseBestAudioTrackId(
        tracks: List<TrackEntry>,
        currentTrackId: Int,
        preferredAudioLang: String
    ): Int? {
        val valid = tracks.filter { it.id != -1 }
        if (valid.isEmpty()) return null

        if (preferredAudioLang == PrefsManager.LANG_ORIG) {
            return if (currentTrackId == -1) valid.first().id else null
        }

        val match = valid.firstOrNull { detectLanguage(it.name) == preferredAudioLang }
        if (match != null) {
            return if (match.id != currentTrackId) match.id else null
        }
        return if (currentTrackId == -1) valid.first().id else null
    }

    fun chooseBestSubtitleTrackId(
        subTracks: List<TrackEntry>,
        currentSubTrackId: Int,
        activeAudioTrackName: String?,
        preferredSubLang: String
    ): Int? {
        val valid = subTracks.filter { it.id != -1 }
        if (preferredSubLang == PrefsManager.SUB_OFF) {
            return if (currentSubTrackId != -1) -1 else null
        }

        val targetLang = when (preferredSubLang) {
            PrefsManager.SUB_AUTO_PT -> {
                val audioLang = detectLanguage(activeAudioTrackName.orEmpty())
                if (audioLang == PrefsManager.LANG_PT) {
                    return if (currentSubTrackId != -1) -1 else null
                }
                PrefsManager.LANG_PT
            }
            PrefsManager.SUB_PT -> PrefsManager.LANG_PT
            PrefsManager.SUB_EN -> PrefsManager.LANG_EN
            PrefsManager.SUB_ES -> PrefsManager.LANG_ES
            else -> return null
        }

        if (valid.isEmpty()) return null
        val matching = valid.filter { detectLanguage(it.name) == targetLang }
        val chosen = matching.firstOrNull { !FORCED_REGEX.containsMatchIn(it.name) }
            ?: matching.firstOrNull()
            ?: return null

        return if (chosen.id != currentSubTrackId) chosen.id else null
    }
}
