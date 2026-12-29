package com.streamx.lite.data

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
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
 * Fetches rich IMDb movie/series info in Portuguese (PT-BR) for Live TV programs:
 * 1. iTunes Brazil (PT-BR title, PT-BR synopsis, director, genre, poster)
 * 2. IMDb public Suggestion API (resolves PT-BR & EN titles -> tt... IMDb ID + cast + poster)
 * 3. Cinemeta /meta/{kind}/{ttId}.json (IMDb rating, runtime, genres, director, full cast, poster)
 * 4. Automatic PT-BR translation of genres + English synopses when no PT-BR synopsis is available.
 */
object LiveProgramInfoFetcher {

    private val BLOCK_PREFIX_REGEX = Regex(
        """(?i)^(?:sess[aã]o\s+da\s+tarde|tela\s+quente|temperatura\s+m[aá]xima|domingo\s+maior|supercine|coruj[aã]o|cine\s+maior|cine\s+espetacular|tela\s+de\s+sucessos|cinema\s+em\s+casa|cine\s+clube|cine\s+band|sess[aã]o\s+de\s+s[aá]bado|campe[oõ]es\s+de\s+bilheteria)\s*[:\-–]\s*"""
    )
    private val CLEAN_REGEX = Regex(
        """(?i)(?:\[[^\]]*\]|\([^)]*\)|\b(?:HD|FHD|4K|DUBLADO|LEGENDADO|INÉDITO|INEDITO|REPRISE|AO VIVO|TEMP\.?\s*\d+|EP\.?\s*\d+|T\d+\s*E\d+|S\d+\s*E\d+)\b)"""
    )
    private val MULTI_SPACE = Regex("""\s+""")

    private val GENRE_PT_MAP = mapOf(
        "action" to "Ação",
        "adventure" to "Aventura",
        "animation" to "Animação",
        "biography" to "Biografia",
        "comedy" to "Comédia",
        "crime" to "Crime",
        "documentary" to "Documentário",
        "drama" to "Drama",
        "family" to "Família",
        "fantasy" to "Fantasia",
        "film-noir" to "Noir",
        "history" to "História",
        "horror" to "Terror",
        "music" to "Música",
        "musical" to "Musical",
        "mystery" to "Mistério",
        "news" to "Notícias",
        "reality-tv" to "Reality",
        "romance" to "Romance",
        "sci-fi" to "Ficção Científica",
        "science fiction" to "Ficção Científica",
        "short" to "Curta",
        "sport" to "Esporte",
        "sports" to "Esportes",
        "talk-show" to "Talk Show",
        "thriller" to "Suspense",
        "war" to "Guerra",
        "western" to "Faroeste",
        "action & adventure" to "Ação e Aventura",
        "kids & family" to "Infantil e Família"
    )

    private data class ImdbHit(
        val id: String,
        val title: String,
        val kind: String,
        val year: String,
        val cast: String,
        val poster: String
    )

    private data class ItunesHit(
        val title: String,
        val synopsis: String,
        val year: String,
        val poster: String,
        val director: String,
        val genre: String
    )

    fun fetch(client: OkHttpClient, rawTitle: String, fallbackEpgDesc: String = ""): LiveProgramImdbInfo? {
        val cleaned = cleanTitle(rawTitle)
        if (cleaned.length < 2) return null

        // 1. iTunes Brazil (PT-BR synopsis, director, genre, clean BR title)
        val itunesPt = fetchItunesBr(client, cleaned)

        // 2. IMDb Suggestion API (understands Portuguese & English titles -> exact tt... ID + cast)
        var imdbHit = lookupImdbSuggestion(client, cleaned)
        if (imdbHit == null && itunesPt != null && itunesPt.title.isNotBlank() && !itunesPt.title.equals(cleaned, ignoreCase = true)) {
            imdbHit = lookupImdbSuggestion(client, itunesPt.title)
        }

        // 3. Cinemeta full meta by exact tt... ID (or fallback search by title)
        var meta: JSONObject? = null
        if (imdbHit != null) {
            val primaryKind = imdbHit.kind
            val altKind = if (primaryKind == "series") "movie" else "series"
            meta = fetchCinemetaMetaById(client, imdbHit.id, primaryKind)
                ?: fetchCinemetaMetaById(client, imdbHit.id, altKind)
        }
        if (meta == null) {
            meta = lookupCinemetaBySearch(client, cleaned, "movie")
                ?: lookupCinemetaBySearch(client, cleaned, "series")
        }

        if (meta == null && imdbHit == null && itunesPt == null) return null

        val imdbId = meta?.optString("imdb_id").orEmpty()
            .ifBlank { meta?.optString("id").orEmpty() }
            .ifBlank { imdbHit?.id.orEmpty() }

        // Prioritize Portuguese title from iTunes BR or EPG cleaned title
        val originalEnTitle = meta?.optString("name").orEmpty().trim()
            .ifBlank { imdbHit?.title.orEmpty().trim() }
        val ptTitle = itunesPt?.title?.ifBlank { null } ?: cleaned
        val title = if (originalEnTitle.isNotBlank() && !originalEnTitle.equals(ptTitle, ignoreCase = true)) {
            "$ptTitle ($originalEnTitle)"
        } else {
            ptTitle.ifBlank { originalEnTitle }
        }

        val year = meta?.optString("releaseInfo").orEmpty()
            .ifBlank { meta?.optString("year").orEmpty() }
            .ifBlank { imdbHit?.year.orEmpty() }
            .ifBlank { itunesPt?.year.orEmpty() }

        val rating = meta?.optString("imdbRating").orEmpty().trim()
        val runtime = meta?.optString("runtime").orEmpty().trim()
            .replace("mins", "min", ignoreCase = true)

        val genres = translateGenresPtBr(
            joinJsonArray(meta?.optJSONArray("genres"), 4)
                .ifBlank { itunesPt?.genre.orEmpty() }
        )
        val director = joinJsonArray(meta?.optJSONArray("director"), 2)
            .ifBlank { itunesPt?.director.orEmpty() }
        val cast = joinJsonArray(meta?.optJSONArray("cast"), 6)
            .ifBlank { imdbHit?.cast.orEmpty() }

        val ptSynopsis = itunesPt?.synopsis.orEmpty().trim()
        val cinemetaDesc = meta?.optString("description").orEmpty().trim()
        val epgDesc = fallbackEpgDesc.trim()
        val synopsis = when {
            ptSynopsis.length >= 20 -> ptSynopsis
            epgDesc.length >= 20 -> epgDesc
            cinemetaDesc.isNotBlank() -> translateToPortuguese(client, cinemetaDesc) ?: cinemetaDesc
            else -> epgDesc
        }

        val poster = meta?.optString("poster").orEmpty()
            .ifBlank { imdbHit?.poster.orEmpty() }
            .ifBlank { itunesPt?.poster.orEmpty() }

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

    private fun translateGenresPtBr(rawGenres: String): String {
        if (rawGenres.isBlank()) return ""
        return rawGenres.split(",")
            .map { part ->
                val trimmed = part.trim()
                GENRE_PT_MAP[trimmed.lowercase()] ?: trimmed
            }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(", ")
    }

    private fun translateToPortuguese(client: OkHttpClient, text: String): String? {
        val clean = text.trim()
        if (clean.length < 4) return null
        return try {
            val enc = URLEncoder.encode(clean.take(1200), "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=pt&dt=t&q=$enc"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                val root = JSONArray(body)
                val sentences = root.optJSONArray(0) ?: return null
                val sb = StringBuilder()
                for (i in 0 until sentences.length()) {
                    val seg = sentences.optJSONArray(i)?.optString(0).orEmpty()
                    sb.append(seg)
                }
                sb.toString().trim().ifBlank { null }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun cleanTitle(raw: String): String {
        var s = raw.trim()
        s = BLOCK_PREFIX_REGEX.replace(s, "")
        s = s.substringBefore(" - Ep").substringBefore(" | ").trim()
        s = CLEAN_REGEX.replace(s, " ")
        return MULTI_SPACE.replace(s, " ").trim()
    }

    private fun lookupImdbSuggestion(client: OkHttpClient, query: String): ImdbHit? {
        return try {
            val enc = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
            val url = "https://v3.sg.media-imdb.com/suggestion/x/$enc.json"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("d") ?: return null
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").trim()
                    if (!id.startsWith("tt")) continue
                    val qid = o.optString("qid").lowercase()
                    if (qid.isNotBlank() && qid !in listOf("movie", "tvseries", "tvminiseries", "tvmovie", "short", "video")) {
                        continue
                    }
                    val kind = if (qid.startsWith("tv")) "series" else "movie"
                    val title = o.optString("l").trim()
                    val cast = o.optString("s").trim()
                    val y = o.optInt("y", 0)
                    val year = if (y > 1900) y.toString() else ""
                    val poster = o.optJSONObject("i")?.optString("imageUrl").orEmpty().trim()
                    return ImdbHit(id, title, kind, year, cast, poster)
                }
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun fetchCinemetaMetaById(client: OkHttpClient, ttId: String, kind: String): JSONObject? {
        return try {
            val metaUrl = "https://v3-cinemeta.strem.io/meta/$kind/$ttId.json"
            val req = Request.Builder().url(metaUrl).header("User-Agent", "WelingtonIPTV/5.0").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val m = JSONObject(resp.body?.string().orEmpty()).optJSONObject("meta")
                if (m != null && m.optString("name").isNotBlank()) m else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun lookupCinemetaBySearch(client: OkHttpClient, query: String, kind: String): JSONObject? {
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
            fetchCinemetaMetaById(client, firstId, kind)
        } catch (_: Throwable) {
            null
        }
    }

    private fun fetchItunesBr(client: OkHttpClient, query: String): ItunesHit? {
        return try {
            val enc = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$enc&country=br&lang=pt_br&media=movie&limit=3"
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
                val director = r.optString("artistName").trim()
                val genre = r.optString("primaryGenreName").trim()
                ItunesHit(name, desc, year, poster, director, genre)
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
