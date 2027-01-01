package com.streamx.lite.player

import com.streamx.lite.data.PrefsManager
import com.streamx.lite.player.TrackLanguageMatcher.TrackEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackLanguageMatcherTest {

    @Test
    fun choosesPortugueseDubbedAudioOverEnglish() {
        val tracks = listOf(
            TrackEntry(-1, "Desativar"),
            TrackEntry(1, "Track 1 - [English]"),
            TrackEntry(2, "Track 2 - [Português (BR)]")
        )
        val chosen = TrackLanguageMatcher.chooseBestAudioTrackId(tracks, currentTrackId = 1, preferredAudioLang = PrefsManager.LANG_PT)
        assertEquals(2, chosen)
    }

    @Test
    fun choosesEnglishOriginalAudioWhenPreferred() {
        val tracks = listOf(
            TrackEntry(1, "Português Dublado"),
            TrackEntry(2, "English 5.1")
        )
        val chosen = TrackLanguageMatcher.chooseBestAudioTrackId(tracks, currentTrackId = 1, preferredAudioLang = PrefsManager.LANG_EN)
        assertEquals(2, chosen)
    }

    @Test
    fun autoPtSubtitleTurnsOffWhenAudioIsPortuguese() {
        val subs = listOf(
            TrackEntry(-1, "Desativar"),
            TrackEntry(10, "Português (Brasil)"),
            TrackEntry(11, "English")
        )
        val chosen = TrackLanguageMatcher.chooseBestSubtitleTrackId(
            subTracks = subs,
            currentSubTrackId = 10,
            activeAudioTrackName = "Português 5.1",
            preferredSubLang = PrefsManager.SUB_AUTO_PT
        )
        assertEquals(-1, chosen)
    }

    @Test
    fun autoPtSubtitleSelectsFullPtOverForcedWhenAudioIsEnglish() {
        val subs = listOf(
            TrackEntry(10, "Português (Forced)"),
            TrackEntry(11, "Português [PT-BR]"),
            TrackEntry(12, "English")
        )
        val chosen = TrackLanguageMatcher.chooseBestSubtitleTrackId(
            subTracks = subs,
            currentSubTrackId = -1,
            activeAudioTrackName = "English AC3",
            preferredSubLang = PrefsManager.SUB_AUTO_PT
        )
        assertEquals(11, chosen)
    }

    @Test
    fun returnsNullWhenDesiredTrackAlreadyActive() {
        val tracks = listOf(TrackEntry(5, "PT-BR Dublado"))
        assertNull(TrackLanguageMatcher.chooseBestAudioTrackId(tracks, currentTrackId = 5, preferredAudioLang = PrefsManager.LANG_PT))
    }
}
