package com.streamx.lite.data

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder

data class LiveProgramImdbInfo(
    val title: String,
    val year: String,
    val imdbRating: String,
    val runtime: String,
    val genres: String,
    val director: String,
    val cast: String,
    val synopsis: String,
    val posterUrl: String,
    val imdbId: String
)

/**
 * Fetches rich IMDb movie/series info for whatever program is currently airing on Live TV:
 * - IMDb rating, year, runtime, genres, director, cast, poster via Cinemeta (free, no key)
 * - Portuguese (PT-BR) synopsis via iTunes Brazil (free, no key), falling back to Cinemeta / EPG description.
 */
object LiveProgramInfoFetcher {

    private val CLEAN_REGEX = Regex(
        """(?i)(?:\[[^\]]*\]|\([^)]*\)|\b(?:HD|FHD|4K|DUBLADO|LEGENDADO|INÉDITO|INEDITO|REPRISE|AO VIVO|TEMP\.?\s*\d+|EP\.?\s*\d+|T\d+\s*E\d+|S\d+\s*E\d+)\b)"""
    )
    private val MULTI_SPACE = Regex("""\s+""")

    fun fetch(client: OkHttpClient, rawTitle: String, fallbackEpgDesc: String = ""): LiveProgramImdbInfo? {
        val cleaned = cleanTitle(rawTitle)
        if (cleaned.length < 2) return null

        val itunesPt = fetchItunesBr(client, cleaned)
        val searchQueries = LinkedHashSet<String>()
        searchQueries.add(cleaned)
        if (itunesPt?.first?.isNotBlank() == true) {
            searchQueries.add(itunesPt.first)
        }

        var meta: JSONObject? = null
        for (q in searchQueries) {
            meta = lookupCinemeta(client, q, "movie") ?: lookupCinemeta(client, q, "series")
            if (meta != null) break
        }

        if (meta == null && itunesPt == null) return null

        val imdbId = meta?.optString("imdb_id").orEmpty().ifBlank { meta?.optString("id").orEmpty() }
        val title = itunesPt?.first?.ifBlank { null }
            ?: meta?.optString("name").orEmpty().ifBlank { cleaned }
        val year = meta?.optString("releaseInfo").orEmpty().ifBlank { meta?.optString("year").orEmpty() }
            .ifBlank { itunesPt?.third.orEmpty() }
        val rating = meta?.optString("imdbRating").orEmpty().trim()
        val runtime = meta?.optString("runtime").orEmpty().trim()

        val genres = joinJsonArray(meta?.optJSONArray("genres"), 4)
        val director = joinJsonArray(meta?.optJSONArray("director"), 2)
        val cast = joinJsonArray(meta?.optJSONArray("cast"), 5)

        val ptSynopsis = itunesPt?.second.orEmpty().trim()
        val cinemetaDesc = meta?.optString("description").orEmpty().trim()
        val synopsis = when {
            ptSynopsis.length >= 25 -> ptSynopsis
            fallbackEpgDesc.trim().length >= 25 -> fallbackEpgDesc.trim()
            cinemetaDesc.isNotBlank() -> cinemetaDesc
            else -> fallbackEpgDesc.trim()
        }

        val poster = meta?.optString("poster").orEmpty().ifBlank { itunesPt?.fourth.orEmpty() }

        return LiveProgramImdbInfo(
            title = title,
            year = year,
            imdbRating = rating,
            runtime = runtime,
            genres = genres,
            director = director,
            cast = cast,
            synopsis = synopsis,
            posterUrl = poster,
            imdbId = imdbId
        )
    }

    private fun cleanTitle(raw: String): String {
        var s = raw.substringBefore(" - Ep").substringBefore(" | ").trim()
        s = CLEAN_REGEX.replace(s, " ")
        return MULTI_SPACE.replace(s, " ").trim()
    }

    private fun lookupCinemeta(client: OkHttpClient, query: String, kind: String): JSONObject? {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val searchUrl = "https://v3-cinemeta.strem.io/catalog/$kind/top/search=$enc.json"
            val req = Request.Builder().url(searchUrl).header("User-Agent", "WelingtonIPTV/5.0").build()
            val firstId = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val metas = JSONObject(resp.body?.string().orEmpty()).optJSONArray("metas") ?: return null
                if (metas.length() == 0) return null
                val first = metas.optJSONObject(0) ?: return null
                first.optString("imdb_id").ifBlank { first.optString("id") }
            }
            if (!firstId.startsWith("tt")) return null

            val metaUrl = "https://v3-cinemeta.strem.io/meta/$kind/$firstId.json"
            val metaReq = Request.Builder().url(metaUrl).header("User-Agent", "WelingtonIPTV/5.0").build()
            client.newCall(metaReq).execute().use { resp ->
                if (!resp.isSuccessful) return null
                JSONObject(resp.body?.string().orEmpty()).optJSONObject("meta")
            }
        } catch (_: Throwable) {
            null
        }
    }

    private data class Quad(val first: String, val second: String, val third: String, val fourth: String)

    // Returns (Portuguese title, Portuguese synopsis, Year, Poster URL) from iTunes Brazil
    private fun fetchItunesBr(client: OkHttpClient, query: String): Quad? {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&country=br&media=movie&limit=3"
            val req = Request.Builder().url(url).header("User-Agent", "WelingtonIPTV/5.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("results") ?: return null
                if (arr.length() == 0) return null
                val r = arr.optJSONObject(0) ?: return null
                val name = r.optString("trackName").trim()
                val desc = r.optString("longDescription").ifBlank { r.optString("shortDescription") }.trim()
                val year = r.optString("releaseDate").take(4)
                val poster = r.optString("artworkUrl100").replace("100x100bb", "400x600bb")
                Quad(name, desc, year, poster)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun joinJsonArray(arr: org.json.JSONArray?, max: Int): String {
        if (arr == null || arr.length() == 0) return ""
        val list = ArrayList<String>()
        for (i in 0 until minOf(arr.length(), max)) {
            val v = arr.optString(i).trim()
            if (v.isNotEmpty()) list.add(v)
        }
        return list.joinToString(", ")
    }
}
