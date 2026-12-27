package com.streamx.lite.data

import android.util.LruCache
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

class ArtworkFallbackResolver(
    private val http: OkHttpClient,
    private val db: IptvDatabase
) {
    private val cache = LruCache<String, String>(400)
    private val semaphore = Semaphore(2)

    suspend fun resolveFallback(item: StreamItem): String? {
        val key = "${item.type}:${item.streamId}"
        cache.get(key)?.let { cached ->
            return cached.ifEmpty { null }
        }
        return withContext(Dispatchers.IO) {
            semaphore.withPermit {
                cache.get(key)?.let { cached ->
                    return@withPermit cached.ifEmpty { null }
                }
                val found = try {
                    when (item.type) {
                        StreamType.LIVE -> resolveLiveLogo(item.name)
                        StreamType.SERIES -> resolveSeriesPoster(item.name)
                        StreamType.VOD -> resolveMoviePoster(item.name)
                        else -> null
                    }
                } catch (_: Exception) {
                    null
                }
                cache.put(key, found ?: "")
                if (!found.isNullOrBlank()) {
                    try {
                        db.updateStreamIcon(item.streamId, item.type, found)
                    } catch (_: Exception) {
                    }
                }
                found
            }
        }
    }

    private fun normalize(raw: String): String {
        val noAccents = Normalizer.normalize(raw, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return noAccents.lowercase()
            .replace(Regex("\\[.*?\\]|\\(.*?\\)"), " ")
            .replace(Regex("\\b(fhd|uhd|4k|hd|sd|h265|hevc|60fps|dub|leg|dual|br|pt|brasil|tv|canal|ch)\\b"), " ")
            .replace(Regex("[^a-z0-9 ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun resolveLiveLogo(rawName: String): String? {
        val clean = normalize(rawName)
        if (clean.isBlank()) return null

        val slug = BRAZIL_LOGOS.entries.firstOrNull { (pattern, _) ->
            clean.contains(pattern)
        }?.value ?: return null

        val url = "https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/brazil/$slug.png"
        return if (urlExists(url)) url else null
    }

    private fun urlExists(url: String): Boolean {
        return try {
            val req = Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", "WelingtonIPTV/3.1")
                .build()
            http.newCall(req).execute().use { resp ->
                resp.isSuccessful
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveSeriesPoster(rawName: String): String? {
        val title = cleanMediaTitle(rawName)
        if (title.length < 2) return null
        val q = URLEncoder.encode(title, "UTF-8")
        val req = Request.Builder()
            .url("https://api.tvmaze.com/singlesearch/shows?q=$q")
            .header("User-Agent", "WelingtonIPTV/3.1")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            val obj = JsonParser.parseString(body).asJsonObject
            val img = obj.get("image")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            return img.get("medium")?.takeIf { !it.isJsonNull }?.asString
                ?: img.get("original")?.takeIf { !it.isJsonNull }?.asString
        }
    }

    private fun resolveMoviePoster(rawName: String): String? {
        val title = cleanMediaTitle(rawName)
        if (title.length < 2) return null
        val q = URLEncoder.encode(title, "UTF-8")
        val req = Request.Builder()
            .url("https://itunes.apple.com/search?term=$q&media=movie&entity=movie&limit=1&country=BR")
            .header("User-Agent", "WelingtonIPTV/3.1")
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            val obj = JsonParser.parseString(body).asJsonObject
            val results = obj.getAsJsonArray("results") ?: return null
            if (results.size() == 0) return null
            val first = results[0].asJsonObject
            val art = first.get("artworkUrl100")?.takeIf { !it.isJsonNull }?.asString ?: return null
            return art.replace("100x100bb", "300x450bb")
        }
    }

    private fun cleanMediaTitle(raw: String): String {
        return raw
            .replace(Regex("\\[.*?\\]|\\(.*?\\)"), " ")
            .replace(Regex("\\b(19|20)\\d{2}\\b"), " ")
            .replace(Regex("(?i)\\b(fhd|uhd|4k|hd|sd|h265|hevc|dublado|legendado|dub|leg|dual|cam|web-dl|bluray)\\b"), " ")
            .replace("|", " ")
            .replace("-", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    companion object {
        // Ordered from most specific to most general
        private val BRAZIL_LOGOS = linkedMapOf(
            "globo news" to "globonews-br",
            "globonews" to "globonews-br",
            "sportv 3" to "sportv-3-br",
            "sportv 2" to "sportv-2-br",
            "sportv" to "sportv-br",
            "espn 5" to "espn-5-br",
            "espn 4" to "espn-4-br",
            "espn 3" to "espn-3-br",
            "espn 2" to "espn-2-br",
            "espn" to "espn-br",
            "premiere" to "premiere-br",
            "combate" to "combate-br",
            "tnt sports" to "tnt-sports-br",
            "tnt series" to "tnt-series-br",
            "tnt novelas" to "tnt-novelas-br",
            "tnt" to "tnt-br",
            "telecine premium" to "telecine-premium-br",
            "telecine action" to "telecine-action-br",
            "telecine pipoca" to "telecine-pipoca-br",
            "telecine touch" to "telecine-touch-br",
            "telecine fun" to "telecine-fun-br",
            "telecine cult" to "telecine-cult-br",
            "hbo family" to "hbo-family-br",
            "hbo plus" to "hbo-plus-br",
            "hbo 2" to "hbo-2-br",
            "hbo" to "hbo-br",
            "cinemax" to "cinemax-br",
            "megapix" to "megapix-br",
            "space" to "space-br",
            "warner" to "warner-tv-br",
            "universal" to "universal-tv-br",
            "axn" to "axn-br",
            "sony" to "sony-channel-br",
            "star channel" to "star-channel-br",
            "paramount" to "paramount-network-br",
            "discovery kids" to "discovery-kids-br",
            "discovery" to "discovery-channel-br",
            "animal planet" to "animal-planet-br",
            "history" to "history-br",
            "cartoon network" to "cartoon-network-br",
            "nickelodeon" to "nickelodeon-br",
            "multishow" to "multishow-br",
            "gnt" to "gnt-br",
            "viva" to "viva-br",
            "cnn" to "cnn-brasil-br",
            "jovem pan" to "jovem-pan-news-br",
            "band news" to "bandnews-br",
            "bandnews" to "bandnews-br",
            "band sports" to "bandsports-br",
            "record news" to "record-news-br",
            "globo" to "tv-globo-br",
            "sbt" to "sbt-br",
            "record" to "record-tv-br",
            "band" to "band-br",
            "redetv" to "redetv-br",
            "rede tv" to "redetv-br",
            "cultura" to "tv-cultura-br"
        )
    }
}
