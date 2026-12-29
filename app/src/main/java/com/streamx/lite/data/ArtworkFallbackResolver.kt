package com.streamx.lite.data

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.util.LruCache
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import com.google.gson.JsonParser
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class ArtworkFallbackResolver(
    private val client: OkHttpClient,
    private val db: IptvDatabase
) {
    private val memCache = LruCache<String, String>(600)
    private val semaphore = Semaphore(5)

    private val probeClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    fun getCachedFallback(item: StreamItem): String? {
        val v = memCache.get("${item.type}:${item.streamId}") ?: return null
        return v.ifBlank { null }
    }

    suspend fun resolveFallback(item: StreamItem): String? = withContext(Dispatchers.IO) {
        val key = "${item.type}:${item.streamId}"
        memCache.get(key)?.let { return@withContext it.ifBlank { null } }

        val url = semaphore.withPermit {
            memCache.get(key)?.let { return@withPermit it.ifBlank { null } }
            when (item.type) {
                StreamType.LIVE -> resolveLiveLogo(item.name)
                StreamType.VOD -> resolveMoviePoster(item.name)
                StreamType.SERIES -> resolveSeriesPoster(item.name)
                else -> null
            }
        }

        memCache.put(key, url.orEmpty())
        if (!url.isNullOrBlank()) {
            db.updateStreamIcon(item.streamId, item.type, url)
        }
        url
    }

    suspend fun resolveCoverByName(name: String, type: String): String? = withContext(Dispatchers.IO) {
        val key = "name:$type:${normalize(name)}"
        memCache.get(key)?.let { return@withContext it.ifBlank { null } }
        val url = semaphore.withPermit {
            when (type) {
                StreamType.SERIES -> resolveSeriesPoster(name)
                StreamType.VOD -> resolveMoviePoster(name)
                else -> resolveLiveLogo(name)
            }
        }
        memCache.put(key, url.orEmpty())
        url
    }

    private fun resolveLiveLogo(rawName: String): String? {
        val norm = normalize(rawName)
        if (norm.isBlank()) return null

        // 1. Curated high-accuracy Brazilian & International TV logo map
        for ((token, slug) in BRAZIL_LOGOS) {
            if (norm.contains(token)) {
                return if (slug.contains("/")) {
                    "https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/$slug.png"
                } else {
                    "https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/brazil/$slug.png"
                }
            }
        }

        // 2. Dynamic slug probe on tv-logos GitHub repository (Brazil -> US)
        val cleaned = cleanChannelForSlug(rawName)
        if (cleaned.length in 2..28) {
            val slug = NON_ALNUM_SLUG_RE.replace(cleaned, "-").trim('-')
            if (slug.length >= 2) {
                val candidates = listOf(
                    "https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/brazil/$slug-br.png",
                    "https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/united-states/$slug-us.png"
                )
                for (candidate in candidates) {
                    if (headExists(candidate)) return candidate
                }
            }
        }
        return null
    }

    private fun resolveMoviePoster(rawTitle: String): String? {
        val clean = cleanTitle(rawTitle)
        if (clean.length < 2) return null

        // 0. IMDb Suggestion API (fast, vertical posters for PT-BR & EN titles)
        fetchImdbSuggestionPoster(clean)?.let { return it }
        // 1. iTunes Store BR
        fetchItunesArtwork(clean, media = "movie", entity = "movie", country = "BR")?.let { return it }
        // 2. iTunes Store US (catches international / original English titles)
        fetchItunesArtwork(clean, media = "movie", entity = "movie", country = "US")?.let { return it }
        // 3. Wikipedia PT-BR REST summary thumbnail
        fetchWikipediaThumb(clean, lang = "pt")?.let { return it }
        // 4. Wikipedia EN REST summary thumbnail
        fetchWikipediaThumb(clean, lang = "en")?.let { return it }
        // 5. TVMaze fallback (some specials / mini-movies listed there)
        fetchTvMazeSingle(clean)?.let { return it }

        return null
    }

    private fun resolveSeriesPoster(rawTitle: String): String? {
        val clean = cleanTitle(rawTitle)
        if (clean.length < 2) return null

        // 0. IMDb Suggestion API (fast, vertical posters for PT-BR & EN series)
        fetchImdbSuggestionPoster(clean)?.let { return it }
        // 1. TVMaze exact match
        fetchTvMazeSingle(clean)?.let { return it }
        // 2. TVMaze fuzzy search
        fetchTvMazeSearch(clean)?.let { return it }
        // 3. iTunes TV Shows BR
        fetchItunesArtwork(clean, media = "tvShow", entity = "tvSeason", country = "BR")?.let { return it }
        // 4. iTunes TV Shows US
        fetchItunesArtwork(clean, media = "tvShow", entity = "tvSeason", country = "US")?.let { return it }
        // 5. Wikipedia PT-BR REST summary
        fetchWikipediaThumb(clean, lang = "pt")?.let { return it }

        return null
    }

    private fun fetchImdbSuggestionPoster(query: String): String? {
        return try {
            val q = URLEncoder.encode(query, "UTF-8")
            val url = "https://v3.sg.media-imdb.com/suggestion/x/$q.json"
            val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return null
                val root = JsonParser.parseString(body).asJsonObject
                val arr = root.getAsJsonArray("d") ?: return null
                for (el in arr) {
                    if (!el.isJsonObject) continue
                    val obj = el.asJsonObject
                    val id = obj.get("id")?.asString.orEmpty()
                    if (!id.startsWith("tt")) continue
                    val img = obj.getAsJsonObject("i")?.get("imageUrl")?.asString.orEmpty()
                    if (img.startsWith("http")) {
                        return img.replace("._V1_.", "._V1_UX300_.")
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchItunesArtwork(query: String, media: String, entity: String, country: String): String? {
        return try {
            val q = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$q&media=$media&entity=$entity&limit=3&country=$country"
            val req = Request.Builder().url(url).header("User-Agent", "WelingtonIPTV/4.5").build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return null
                val root = JsonParser.parseString(body).asJsonObject
                val results = root.getAsJsonArray("results") ?: return null
                for (el in results) {
                    if (!el.isJsonObject) continue
                    val obj = el.asJsonObject
                    val art = obj.get("artworkUrl100")?.asString
                        ?: obj.get("artworkUrl60")?.asString
                        ?: continue
                    if (art.isNotBlank()) {
                        return art.replace("100x100bb", "400x400bb").replace("60x60bb", "400x400bb")
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchTvMazeSingle(query: String): String? {
        return try {
            val q = URLEncoder.encode(query, "UTF-8")
            val url = "https://api.tvmaze.com/singlesearch/shows?q=$q"
            val req = Request.Builder().url(url).header("User-Agent", "WelingtonIPTV/4.5").build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return null
                val obj = JsonParser.parseString(body).asJsonObject
                val img = obj.getAsJsonObject("image") ?: return null
                img.get("medium")?.asString?.takeIf { it.isNotBlank() }
                    ?: img.get("original")?.asString?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchTvMazeSearch(query: String): String? {
        return try {
            val q = URLEncoder.encode(query, "UTF-8")
            val url = "https://api.tvmaze.com/search/shows?q=$q"
            val req = Request.Builder().url(url).header("User-Agent", "WelingtonIPTV/4.5").build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return null
                val arr = JsonParser.parseString(body).asJsonArray ?: return null
                for (el in arr) {
                    if (!el.isJsonObject) continue
                    val show = el.asJsonObject.getAsJsonObject("show") ?: continue
                    val img = show.getAsJsonObject("image") ?: continue
                    val found = img.get("medium")?.asString?.takeIf { it.isNotBlank() }
                        ?: img.get("original")?.asString?.takeIf { it.isNotBlank() }
                    if (!found.isNullOrBlank()) return found
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchWikipediaThumb(query: String, lang: String): String? {
        return try {
            val formatted = MULTI_SPACE_RE.replace(query.trim(), "_")
            val encoded = URLEncoder.encode(formatted, "UTF-8").replace("+", "%20")
            val url = "https://$lang.wikipedia.org/api/rest_v1/page/summary/$encoded"
            val req = Request.Builder().url(url).header("User-Agent", "WelingtonIPTV/4.5").build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) return null
                val obj = JsonParser.parseString(body).asJsonObject
                val type = obj.get("type")?.asString.orEmpty()
                if (type == "disambiguation") return null
                val thumb = obj.getAsJsonObject("thumbnail")?.get("source")?.asString
                if (!thumb.isNullOrBlank()) return thumb
                obj.getAsJsonObject("originalimage")?.get("source")?.asString?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun headExists(url: String): Boolean {
        return try {
            val req = Request.Builder().url(url).head().header("User-Agent", "WelingtonIPTV/4.5").build()
            probeClient.newCall(req).execute().use { resp -> resp.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    private fun cleanChannelForSlug(raw: String): String {
        var s = normalize(raw)
        s = SLUG_PREFIX_RE.replace(s, "")
        s = SLUG_TAG_RE.replace(s, " ")
        s = SLUG_PUNCT_RE.replace(s, " ")
        return MULTI_SPACE_RE.replace(s, " ").trim()
    }

    private fun cleanTitle(raw: String): String {
        var s = raw
        // Strip leading IPTV prefixes like "BR | ", "FILME - ", "4K | ", "[L] "
        s = TITLE_PREFIX_1_RE.replace(s, "")
        s = TITLE_PREFIX_2_RE.replace(s, "")
        // Strip bracketed tags and parenthesized years/languages
        s = BRACKETS_RE.replace(s, " ")
        s = PARENS_RE.replace(s, " ")
        // Strip technical/language tags
        s = TITLE_TECH_RE.replace(s, " ")
        // Strip trailing 4-digit year
        s = YEAR_RE.replace(s, " ")
        s = TITLE_SYM_RE.replace(s, " ")
        s = TRAILING_DASH_RE.replace(s, "")
        return MULTI_SPACE_RE.replace(s, " ").trim()
    }

    private fun normalize(s: String): String {
        val nfd = Normalizer.normalize(s, Normalizer.Form.NFD)
        return DIACRITICS_RE.replace(nfd, "").lowercase().trim()
    }

    companion object {
        private val MULTI_SPACE_RE = Regex("\\s+")
        private val DIACRITICS_RE = Regex("\\p{InCombiningDiacriticalMarks}+")
        private val NON_ALNUM_SLUG_RE = Regex("[^a-z0-9]+")
        private val SLUG_PREFIX_RE = Regex("^(br|bra|pt|us|usa|uk|es|lat|canais|canal|tv)\\s*[:|\\-/]+\\s*")
        private val SLUG_TAG_RE = Regex("\\b(4k|uhd|fhd|hd|sd|h265|hevc|60fps|hdr|br|bra|brasil|backup|alt|alternativo|fhd2|hd2|sd2|24h|tv)\\b")
        private val SLUG_PUNCT_RE = Regex("[\\[\\](){}|\\-:]")
        private val TITLE_PREFIX_1_RE = Regex("^\\s*(?:\\[[^\\]]*\\]|\\([^)]*\\)|[A-Z]{2,6}\\s*[|:\\-/]+)\\s*", RegexOption.IGNORE_CASE)
        private val TITLE_PREFIX_2_RE = Regex("^\\s*(?:filme|filmes|serie|series|série|séries|novela|anime|doc|4k|uhd|fhd|hd|sd|lancamento|lançamento)\\s*[|:\\-/]+\\s*", RegexOption.IGNORE_CASE)
        private val BRACKETS_RE = Regex("\\[[^\\]]*\\]")
        private val PARENS_RE = Regex("\\([^)]*\\)")
        private val TITLE_TECH_RE = Regex("\\b(4K|UHD|FHD|HD|SD|H265|H264|HEVC|HDR|HDR10|1080P|720P|2160P|WEB-?DL|BLURAY|CAM|TS|LEG|DUB|DUBLADO|LEGENDADO|DUAL|NACIONAL|CAMRIP|EXTENDED|DIRECTORS CUT|COMPLETO|COMPLETA|S\\d{1,2}E\\d{1,2}|T\\d{1,2})\\b", RegexOption.IGNORE_CASE)
        private val YEAR_RE = Regex("\\b(19|20)\\d{2}\\b")
        private val TITLE_SYM_RE = Regex("[|*_]+")
        private val TRAILING_DASH_RE = Regex("\\s+-\\s*$")

        private val PALETTE = intArrayOf(
            Color.parseColor("#0284C7"), // Sky Blue
            Color.parseColor("#2563EB"), // Royal Blue
            Color.parseColor("#7C3AED"), // Violet
            Color.parseColor("#DB2777"), // Pink
            Color.parseColor("#DC2626"), // Crimson
            Color.parseColor("#EA580C"), // Orange
            Color.parseColor("#D97706"), // Amber
            Color.parseColor("#059669"), // Emerald
            Color.parseColor("#0D9488"), // Teal
            Color.parseColor("#4F46E5")  // Indigo
        )

        private val MONO_PREFIX_RE = Regex("^\\s*(?:\\[[^\\]]*\\]|[A-Z]{2,4}\\s*[|:\\-/]+)\\s*", RegexOption.IGNORE_CASE)
        private val MONO_TAG_RE = Regex("\\b(4K|UHD|FHD|HD|SD|H265|HEVC|LEG|DUB|BR)\\b", RegexOption.IGNORE_CASE)
        private val MONO_SPLIT_RE = Regex("[\\s\\-_|:/]+")
        private val DARK_BASE = Color.parseColor("#0B1324")

        private data class MonogramSpec(
            val initials: String,
            val accentColor: Int,
            val isPoster: Boolean
        )

        private val monogramSpecCache = LruCache<String, MonogramSpec>(240)

        fun createMonogramDrawable(rawName: String, isPoster: Boolean = false): Drawable {
            val cacheKey = if (isPoster) "P:$rawName" else "L:$rawName"
            val spec = monogramSpecCache.get(cacheKey) ?: run {
                val cleaned = rawName
                    .replace(MONO_PREFIX_RE, "")
                    .replace(MONO_TAG_RE, " ")
                    .trim()
                val words = cleaned.split(MONO_SPLIT_RE).filter { it.isNotEmpty() && it[0].isLetterOrDigit() }
                val initials = when {
                    words.size >= 2 -> "${words[0][0]}${words[1][0]}".uppercase()
                    words.size == 1 -> words[0].take(if (isPoster) 2 else 3).uppercase()
                    else -> "TV"
                }
                val hash = abs((cleaned.ifBlank { rawName }).hashCode())
                val accent = PALETTE[hash % PALETTE.size]
                MonogramSpec(initials, accent, isPoster).also { monogramSpecCache.put(cacheKey, it) }
            }
            return MonogramBadgeDrawable(spec.initials, spec.accentColor, DARK_BASE, spec.isPoster)
        }

        private class MonogramBadgeDrawable(
            private val initials: String,
            private val accentColor: Int,
            private val baseColor: Int,
            private val isPoster: Boolean
        ) : Drawable() {
            private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
                color = Color.argb(95, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            }
            private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            private val rect = RectF()
            private var radius = 12f
            private var textCy = 0f

            override fun onBoundsChange(bounds: Rect) {
                super.onBoundsChange(bounds)
                if (bounds.width() <= 0 || bounds.height() <= 0) return
                rect.set(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat())
                val topTint = Color.argb(
                    if (isPoster) 190 else 215,
                    Color.red(accentColor),
                    Color.green(accentColor),
                    Color.blue(accentColor)
                )
                bgPaint.shader = LinearGradient(
                    rect.left, rect.top, rect.right, rect.bottom,
                    topTint, baseColor, Shader.TileMode.CLAMP
                )
                val minSide = minOf(rect.width(), rect.height())
                radius = if (isPoster) 14f else (minSide * 0.22f)
                textPaint.textSize = minSide * (if (isPoster) 0.28f else 0.38f)
                val fm = textPaint.fontMetrics
                textCy = rect.centerY() - (fm.ascent + fm.descent) / 2f
            }

            override fun draw(canvas: Canvas) {
                if (rect.width() <= 0f || rect.height() <= 0f) {
                    if (bounds.width() > 0 && bounds.height() > 0) {
                        onBoundsChange(bounds)
                    } else {
                        return
                    }
                }
                canvas.drawRoundRect(rect, radius, radius, bgPaint)
                canvas.drawRoundRect(rect, radius, radius, borderPaint)
                canvas.drawText(initials, rect.centerX(), textCy, textPaint)
            }

            override fun setAlpha(alpha: Int) {
                bgPaint.alpha = alpha
                textPaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                bgPaint.colorFilter = colorFilter
                textPaint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }

        private val BRAZIL_LOGOS = listOf(
            // Aberta & Regional BR
            "globo news" to "globo-news-br",
            "globonews" to "globo-news-br",
            "globo" to "globo-br",
            "sbt" to "sbt-br",
            "record news" to "record-news-br",
            "record" to "record-tv-br",
            "band news" to "band-news-br",
            "bandnews" to "band-news-br",
            "band sports" to "bandsports-br",
            "bandsports" to "bandsports-br",
            "band" to "band-br",
            "redetv" to "redetv-br",
            "rede tv" to "redetv-br",
            "tv cultura" to "tv-cultura-br",
            "cultura" to "tv-cultura-br",
            "tv brasil" to "tv-brasil-br",
            "tv gazeta" to "tv-gazeta-br",
            "gazeta" to "tv-gazeta-br",
            "tv aparecida" to "tv-aparecida-br",
            "aparecida" to "tv-aparecida-br",
            "cancao nova" to "tv-cancao-nova-br",
            "novo tempo" to "tv-novo-tempo-br",
            "rede vida" to "redevida-br",
            "redevida" to "redevida-br",
            "cnt" to "cnt-br",
            "futura" to "canal-futura-br",
            "tv senado" to "tv-senado-br",
            "tv camara" to "tv-camara-br",
            "tv justica" to "tv-justica-br",
            "canal rural" to "canal-rural-br",
            "terra viva" to "terraviva-br",
            // Esportes
            "sportv 4" to "sportv-4-br",
            "sportv 3" to "sportv-3-br",
            "sportv 2" to "sportv-2-br",
            "sportv" to "sportv-br",
            "premiere" to "premiere-br",
            "combate" to "combate-br",
            "espn 6" to "espn-6-br",
            "espn 5" to "espn-5-br",
            "espn 4" to "espn-4-br",
            "espn 3" to "espn-3-br",
            "espn 2" to "espn-2-br",
            "espn" to "espn-br",
            "fox sports 2" to "fox-sports-2-br",
            "fox sports" to "fox-sports-br",
            "tnt sports" to "tnt-sports-br",
            "nosso futebol" to "nosso-futebol-br",
            "canal off" to "off-br",
            "woohoo" to "woohoo-br",
            "fish tv" to "fish-tv-br",
            "nba" to "united-states/nba-tv-us",
            "ufc" to "united-states/ufc-fight-pass-us",
            "dazn" to "united-states/dazn-us",
            // Filmes & Séries
            "telecine premium" to "telecine-premium-br",
            "telecine action" to "telecine-action-br",
            "telecine touch" to "telecine-touch-br",
            "telecine fun" to "telecine-fun-br",
            "telecine pipoca" to "telecine-pipoca-br",
            "telecine cult" to "telecine-cult-br",
            "telecine" to "telecine-br",
            "hbo family" to "hbo-family-br",
            "hbo plus" to "hbo-plus-br",
            "hbo signature" to "hbo-signature-br",
            "hbo pop" to "hbo-pop-br",
            "hbo mundi" to "hbo-mundi-br",
            "hbo xtreme" to "hbo-xtreme-br",
            "hbo 2" to "hbo-2-br",
            "hbo" to "hbo-br",
            "cinemax" to "cinemax-br",
            "megapix" to "megapix-br",
            "tnt novelas" to "tnt-novelas-br",
            "tnt series" to "tnt-series-br",
            "tnt" to "tnt-br",
            "space" to "space-br",
            "warner" to "warner-channel-br",
            "universal" to "universal-tv-br",
            "studio universal" to "studio-universal-br",
            "usa network" to "usa-br",
            "axn" to "axn-br",
            "sony movies" to "sony-movies-br",
            "sony" to "sony-channel-br",
            "star channel" to "star-channel-br",
            "star hits" to "star-hits-br",
            "fx" to "fx-br",
            "paramount" to "paramount-network-br",
            "amc" to "amc-br",
            "syfy" to "syfy-br",
            "a&e" to "ae-br",
            "arte 1" to "arte-1-br",
            "canal brasil" to "canal-brasil-br",
            "curta" to "curta-br",
            "prime box" to "prime-box-brazil-br",
            "film&arts" to "film-and-arts-br",
            // Variedades & Música
            "multishow" to "multishow-br",
            "gnt" to "gnt-br",
            "viva" to "viva-br",
            "modo viagem" to "modo-viagem-br",
            "bis" to "bis-br",
            "mtv" to "mtv-br",
            "comedy central" to "comedy-central-br",
            "e!" to "e-entertainment-br",
            "lifetime" to "lifetime-br",
            "tlc" to "tlc-br",
            "home & health" to "discovery-home-and-health-br",
            "home&health" to "discovery-home-and-health-br",
            "hgtv" to "hgtv-br",
            "food network" to "food-network-br",
            "sabor & arte" to "sabor-e-arte-br",
            "agro mais" to "agromais-br",
            // Documentários
            "discovery kids" to "discovery-kids-br",
            "discovery turbo" to "discovery-turbo-br",
            "discovery science" to "discovery-science-br",
            "discovery theater" to "discovery-theater-br",
            "discovery world" to "discovery-world-br",
            "investigacao discovery" to "investigation-discovery-br",
            "discovery" to "discovery-channel-br",
            "animal planet" to "animal-planet-br",
            "national geographic" to "national-geographic-br",
            "nat geo" to "national-geographic-br",
            "natgeo" to "national-geographic-br",
            "history 2" to "history-2-br",
            "h2" to "history-2-br",
            "history" to "history-br",
            "smithsonian" to "united-states/smithsonian-channel-us",
            // Infantil
            "cartoon network" to "cartoon-network-br",
            "cartoonito" to "cartoonito-br",
            "adult swim" to "adult-swim-br",
            "gloobinho" to "gloobinho-br",
            "gloob" to "gloob-br",
            "disney" to "disney-channel-br",
            "nick jr" to "nick-jr-br",
            "nickelodeon" to "nickelodeon-br",
            "tooncast" to "tooncast-br",
            "dreamworks" to "dreamworks-br",
            "baby tv" to "babytv-br",
            // Notícias
            "cnn brasil" to "cnn-brasil-br",
            "cnn" to "cnn-brasil-br",
            "jovem pan" to "jovem-pan-news-br",
            "bbc" to "united-states/bbc-news-us",
            "bloomberg" to "united-states/bloomberg-tv-us",
            "fox news" to "united-states/fox-news-us",
            // Streaming / 24h
            "pluto" to "united-states/pluto-tv-us",
            "netflix" to "united-states/netflix-us",
            "prime video" to "united-states/amazon-prime-video-us",
            "max" to "united-states/max-us"
        )
    }
}
