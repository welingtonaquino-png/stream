package com.streamx.lite.model

import java.net.URLEncoder

object StreamType {
    const val LIVE = "live"
    const val VOD = "vod"
    const val SERIES = "series"
}

data class Credentials(
    val serverUrl: String,
    val username: String,
    val password: String
) {
    companion object {
        const val M3U_USER_SENTINEL = "__M3U__"
        fun forM3u(url: String): Credentials = Credentials(url.trim(), M3U_USER_SENTINEL, "")

        internal fun encodeQueryParam(value: String): String =
            URLEncoder.encode(value, "UTF-8")

        internal fun encodePathSegment(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }

    val isM3u: Boolean
        get() = username == M3U_USER_SENTINEL

    val cleanServer: String
        get() = if (isM3u) serverUrl.trim() else serverUrl.trim().trimEnd('/')

    fun apiUrl(action: String? = null, extra: String = ""): String {
        val u = encodeQueryParam(username.trim())
        val p = encodeQueryParam(password.trim())
        val base = "$cleanServer/player_api.php?username=$u&password=$p"
        return if (action.isNullOrEmpty()) base else "$base&action=$action$extra"
    }

    fun buildStreamUrl(item: StreamItem, preferHls: Boolean = false): String {
        if (item.streamId.startsWith("http://") || item.streamId.startsWith("https://")) {
            return item.streamId
        }
        val u = encodePathSegment(username.trim())
        val p = encodePathSegment(password.trim())
        return when (item.type) {
            StreamType.LIVE -> {
                val ext = if (preferHls) "m3u8" else "ts"
                "$cleanServer/live/$u/$p/${item.streamId}.$ext"
            }
            StreamType.VOD -> {
                val ext = item.containerExtension.trim().trimStart('.').ifBlank { "mp4" }
                "$cleanServer/movie/$u/$p/${item.streamId}.$ext"
            }
            else -> ""
        }
    }

    fun buildVodUrl(vodId: String, ext: String): String {
        if (vodId.startsWith("http://") || vodId.startsWith("https://")) return vodId
        val cleanExt = ext.trim().trimStart('.').ifBlank { "mp4" }
        val u = encodePathSegment(username.trim())
        val p = encodePathSegment(password.trim())
        return "$cleanServer/movie/$u/$p/$vodId.$cleanExt"
    }

    fun buildEpisodeUrl(episodeId: String, ext: String): String {
        if (episodeId.startsWith("http://") || episodeId.startsWith("https://")) return episodeId
        val cleanExt = ext.trim().trimStart('.').ifBlank { "mp4" }
        val u = encodePathSegment(username.trim())
        val p = encodePathSegment(password.trim())
        return "$cleanServer/series/$u/$p/$episodeId.$cleanExt"
    }

    fun buildTimeshiftUrl(
        streamId: String,
        startMs: Long,
        endMs: Long,
        preferHls: Boolean = false
    ): String {
        if (streamId.startsWith("http://") || streamId.startsWith("https://")) return streamId
        val u = encodePathSegment(username.trim())
        val p = encodePathSegment(password.trim())
        val durationMin = ((endMs - startMs) / 60_000L).coerceAtLeast(1L)
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd:HH-mm", java.util.Locale.US)
        val startStr = fmt.format(java.util.Date(startMs))
        val ext = if (preferHls) "m3u8" else "ts"
        return "$cleanServer/timeshift/$u/$p/$durationMin/$startStr/$streamId.$ext"
    }

    fun buildTimeshiftFallbackUrl(
        streamId: String,
        startMs: Long,
        endMs: Long
    ): String {
        if (streamId.startsWith("http://") || streamId.startsWith("https://")) return ""
        val u = encodeQueryParam(username.trim())
        val p = encodeQueryParam(password.trim())
        val durationMin = ((endMs - startMs) / 60_000L).coerceAtLeast(1L)
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd:HH-mm", java.util.Locale.US)
        val startStr = encodeQueryParam(fmt.format(java.util.Date(startMs)))
        val sid = encodeQueryParam(streamId)
        return "$cleanServer/streaming/timeshift.php?username=$u&password=$p&stream=$sid&start=$startStr&duration=$durationMin"
    }
}

data class ProfileEntry(
    val id: String,
    val name: String,
    val credentials: Credentials,
    val isKids: Boolean = false
)

data class EpgReminder(
    val id: String,
    val profileId: String,
    val streamId: String,
    val channelName: String,
    val categoryId: String,
    val programTitle: String,
    val startMs: Long,
    val startLabel: String,
    val autoSwitch: Boolean = false
)

data class CategoryItem(
    val id: String,
    val name: String,
    val type: String,
    val count: Int = 0,
    val isLocked: Boolean = false,
    val isPinned: Boolean = false
)

data class StreamItem(
    val streamId: String,
    val name: String,
    val type: String,
    val categoryId: String,
    val iconUrl: String,
    val containerExtension: String,
    val isFavorite: Boolean = false,
    val tvArchive: Boolean = false,
    val tvArchiveDays: Int = 0
)

data class EpgProgram(
    val title: String,
    val description: String,
    val startMs: Long,
    val endMs: Long,
    val startLabel: String,
    val endLabel: String,
    val hasArchive: Boolean = false
) {
    fun progressPercent(nowMs: Long = System.currentTimeMillis()): Int {
        if (startMs <= 0L || endMs <= startMs) return 0
        val pct = ((nowMs - startMs) * 100L / (endMs - startMs)).toInt()
        return pct.coerceIn(0, 100)
    }
}

data class EpgNowNext(
    val now: EpgProgram?,
    val next: EpgProgram?,
    val fetchedAtMs: Long = System.currentTimeMillis()
)

data class EpisodeItem(
    val id: String,
    val season: Int,
    val episodeNum: Int,
    val title: String,
    val containerExtension: String,
    val thumbUrl: String = "",
    val plot: String = "",
    val duration: String = ""
)

data class SeriesDetails(
    val plot: String,
    val episodes: List<EpisodeItem>,
    val backdropUrl: String = "",
    val rating: String = "",
    val year: String = "",
    val genre: String = ""
)

data class VodDetails(
    val plot: String,
    val year: String,
    val duration: String,
    val rating: String,
    val genre: String = "",
    val director: String = "",
    val cast: String = "",
    val backdropUrl: String = "",
    val coverUrl: String = "",
    val title: String = ""
)

data class AbiApkAsset(
    val abi: String,
    val url: String,
    val sha256: String = ""
)

data class UpdateInfo(
    val versionName: String,
    val downloadUrl: String,
    val releaseNotes: String,
    val sha256: String = "",
    val versionCode: Int = 0,
    val minRequiredVersionCode: Int = 0,
    val rolloutPercent: Int = 100,
    val selectedAbi: String = "",
    val isMandatory: Boolean = false
)

data class AccountInfo(
    val status: String,
    val expDateMs: Long,
    val activeCons: String,
    val maxCons: String,
    val isTrial: Boolean
)
