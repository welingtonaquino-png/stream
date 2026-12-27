package com.streamx.lite.data

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale

data class OnlineSubtitleItem(
    val label: String,
    val langCode: String,
    val source: String,
    val url: String,
    val priority: Int
)

/**
 * Searches and downloads PT-BR / PT / EN .srt subtitles for Movies and Series
 * using Cinemeta (IMDb ID lookup) + OpenSubtitles v3 (zero API key) + optional Wyzie Subs API key.
 */
object OnlineSubtitleSearcher {

    private val EPISODE_REGEX = Regex("""(?i)\b(?:S|T)(\d{1,2})\s*[-_.\s]*E(\d{1,3})\b|\b(\d{1,2})x(\d{1,3})\b""")
    private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val NOISE_REGEX = Regex(
        """(?i)(?:\[[^\]]*\]|\([^)]*\)|\b(?:FHD|UHD|4K|2160P|1080P|720P|480P|HD|SD|BLURAY|WEBRIP|WEB-DL|HDRIP|DUAL|DUBLADO|LEGENDADO|DUB|LEG|NACIONAL|CAM|TS|H264|H265|X264|X265|HEVC|5\.1|AAC)\b|[|•·]+)"""
    )
    private val MULTI_SPACE = Regex("""\s+""")

    fun search(
        client: OkHttpClient,
        rawTitle: String,
        isSeriesHint: Boolean,
        wyzieApiKey: String = ""
    ): Pair<String, List<OnlineSubtitleItem>> {
        val epMatch = EPISODE_REGEX.find(rawTitle)
        val season = epMatch?.let { (it.groupValues[1].ifBlank { it.groupValues[3] }).toIntOrNull() }
        val episode = epMatch?.let { (it.groupValues[2].ifBlank { it.groupValues[4] }).toIntOrNull() }
        val isSeries = isSeriesHint || (season != null && episode != null)

        val cleaned = cleanQuery(rawTitle)
        if (cleaned.length < 2) return cleaned to emptyList()

        val imdbId = lookupImdbSuggestionId(client, cleaned)
            ?: lookupImdbId(client, cleaned, isSeries)
            ?: lookupImdbId(client, cleaned, !isSeries)
            ?: return cleaned to emptyList()

        val results = ArrayList<OnlineSubtitleItem>()

        // 1. OpenSubtitles v3 (free, no API key required)
        fetchOpenSubtitlesV3(client, imdbId, season, episode, results)

        // 2. Optional Wyzie Subs (if user provided a free API key)
        if (wyzieApiKey.isNotBlank()) {
            fetchWyzieSubs(client, imdbId, season, episode, wyzieApiKey, results)
        }

        val sorted = results
            .distinctBy { it.url }
            .sortedWith(compareBy<OnlineSubtitleItem> { it.priority }.thenBy { it.label })
            .take(20)

        return cleaned to sorted
    }

    fun downloadToCache(context: Context, client: OkHttpClient, item: OnlineSubtitleItem): File? {
        return try {
            val req = Request.Builder()
                .url(item.url)
                .header("User-Agent", "WelingtonIPTV/5.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                if (bytes.size < 32) return null
                val dir = File(context.cacheDir, "online_subs")
                if (!dir.exists()) dir.mkdirs()
                val outFile = File(dir, "sub_${item.url.hashCode().toUInt()}.srt")
                FileOutputStream(outFile).use { it.write(bytes) }
                outFile
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun cleanQuery(raw: String): String {
        var s = raw
        // Cut off episode suffix like "S01E02 - Episode Name"
        val epIdx = EPISODE_REGEX.find(s)?.range?.first
        if (epIdx != null && epIdx > 2) {
            s = s.substring(0, epIdx)
        }
        s = NOISE_REGEX.replace(s, " ")
        s = YEAR_REGEX.replace(s, " ")
        s = s.replace(" - ", " ").replace("_", " ")
        return MULTI_SPACE.replace(s, " ").trim()
    }


    private fun lookupImdbSuggestionId(client: OkHttpClient, title: String): String? {
        return try {
            val enc = URLEncoder.encode(title.trim(), "UTF-8").replace("+", "%20")
            val url = "https://v3.sg.media-imdb.com/suggestion/x/$enc.json"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("d") ?: return null
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").trim()
                    if (id.startsWith("tt")) return id
                }
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun lookupImdbId(client: OkHttpClient, title: String, isSeries: Boolean): String? {
        return try {
            val kind = if (isSeries) "series" else "movie"
            val enc = URLEncoder.encode(title, "UTF-8")
            val url = "https://v3-cinemeta.strem.io/catalog/$kind/top/search=$enc.json"
            val req = Request.Builder().url(url).header("User-Agent", "WelingtonIPTV/5.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                val metas = JSONObject(body).optJSONArray("metas") ?: return null
                if (metas.length() == 0) return null
                for (i in 0 until minOf(metas.length(), 5)) {
                    val m = metas.optJSONObject(i) ?: continue
                    val id = m.optString("imdb_id").ifBlank { m.optString("id") }
                    if (id.startsWith("tt")) return id
                }
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun fetchOpenSubtitlesV3(
        client: OkHttpClient,
        imdbId: String,
        season: Int?,
        episode: Int?,
        out: MutableList<OnlineSubtitleItem>
    ) {
        try {
            val url = if (season != null && episode != null) {
                "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$season:$episode.json"
            } else {
                "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
            }
            val req = Request.Builder().url(url).header("User-Agent", "WelingtonIPTV/5.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val subs = JSONObject(resp.body?.string().orEmpty()).optJSONArray("subtitles") ?: return
                var countPt = 0
                var countOther = 0
                for (i in 0 until subs.length()) {
                    val s = subs.optJSONObject(i) ?: continue
                    val subUrl = s.optString("url").trim()
                    val lang = s.optString("lang").lowercase(Locale.ROOT).trim()
                    if (subUrl.isBlank()) continue
                    val prio = langPriority(lang)
                    if (prio >= 50) continue
                    if (prio <= 10) {
                        countPt++
                        if (countPt > 12) continue
                    } else {
                        countOther++
                        if (countOther > 4) continue
                    }
                    val tag = langDisplay(lang)
                    val num = if (prio <= 10) countPt else countOther
                    out.add(
                        OnlineSubtitleItem(
                            label = "$tag #$num • OpenSubtitles",
                            langCode = lang,
                            source = "OpenSubtitles",
                            url = subUrl,
                            priority = prio
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun fetchWyzieSubs(
        client: OkHttpClient,
        imdbId: String,
        season: Int?,
        episode: Int?,
        apiKey: String,
        out: MutableList<OnlineSubtitleItem>
    ) {
        try {
            val sb = StringBuilder("https://sub.wyzie.ru/search?id=$imdbId&language=pt-BR,pt&format=srt&key=${URLEncoder.encode(apiKey, "UTF-8")}")
            if (season != null && episode != null) {
                sb.append("&season=$season&episode=$episode")
            }
            val req = Request.Builder().url(sb.toString()).header("User-Agent", "WelingtonIPTV/5.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val body = resp.body?.string().orEmpty().trim()
                if (!body.startsWith("[")) return
                val arr = JSONArray(body)
                for (i in 0 until minOf(arr.length(), 8)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val subUrl = o.optString("url").trim()
                    if (subUrl.isBlank()) continue
                    val lang = o.optString("language", "pt-br").lowercase(Locale.ROOT)
                    val src = o.optString("source", "Wyzie")
                    val disp = o.optString("display", langDisplay(lang))
                    out.add(
                        OnlineSubtitleItem(
                            label = "🇧🇷 $disp • $src",
                            langCode = lang,
                            source = src,
                            url = subUrl,
                            priority = langPriority(lang)
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun langPriority(lang: String): Int = when (lang) {
        "pob", "pt-br", "pb", "pt_br" -> 1
        "por", "pt" -> 5
        "spa", "es" -> 20
        "eng", "en" -> 25
        else -> 99
    }

    private fun langDisplay(lang: String): String = when (lang) {
        "pob", "pt-br", "pb", "pt_br" -> "🇧🇷 Português (BR)"
        "por", "pt" -> "🇵🇹 Português"
        "spa", "es" -> "🇪🇸 Espanhol"
        "eng", "en" -> "🇺🇸 Inglês"
        else -> lang.uppercase(Locale.ROOT)
    }
}
