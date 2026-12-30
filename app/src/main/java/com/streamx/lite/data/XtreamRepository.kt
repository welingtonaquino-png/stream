package com.streamx.lite.data

import android.database.sqlite.SQLiteStatement
import android.util.Base64
import android.util.LruCache
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.streamx.lite.model.AccountInfo
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.EpgNowNext
import com.streamx.lite.model.EpgProgram
import com.streamx.lite.model.EpisodeItem
import com.streamx.lite.model.SeriesDetails
import com.streamx.lite.model.StreamType
import com.streamx.lite.model.VodDetails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import android.annotation.SuppressLint
import okhttp3.ConnectionSpec
import okhttp3.Protocol
import okhttp3.Response
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.X509TrustManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class XtreamRepository(
    private val client: OkHttpClient,
    private val db: IptvDatabase
) {

    companion object {
        private val epgCache = LruCache<String, EpgNowNext>(250)
    private val familyEpgCache = java.util.concurrent.ConcurrentHashMap<String, EpgNowNext>()
    private val familyFullDayCache = java.util.concurrent.ConcurrentHashMap<String, List<EpgProgram>>()
        private val epgSemaphore = Semaphore(3)
        private const val EPG_TTL_MS = 10 * 60 * 1000L
    }

    fun getCachedEpg(streamId: String, channelName: String = ""): EpgNowNext? {
        val now = System.currentTimeMillis()
        val entry = epgCache.get(streamId)?.takeIf { now - it.fetchedAtMs < EPG_TTL_MS }
        if (entry?.now != null) return entry
        if (channelName.isNotBlank()) {
            val fam = XmltvEpgFallback.getNetworkFamilyKey(channelName)
            if (fam != null) {
                familyEpgCache[fam]?.takeIf { it.now != null && (now - it.fetchedAtMs < EPG_TTL_MS) }?.let { return it }
            }
            XmltvEpgFallback.getNowNext(channelName)?.takeIf { it.now != null }?.let { return it }
        }
        return entry
    }

    @SuppressLint("TrustAllX509TrustManager")
    private fun buildPermissiveTlsM3uClient(): OkHttpClient {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustAll), SecureRandom())
        }
        return client.newBuilder()
            .readTimeout(90, TimeUnit.SECONDS)
            .sslSocketFactory(sslContext.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectionSpecs(
                listOf(
                    ConnectionSpec.MODERN_TLS,
                    ConnectionSpec.COMPATIBLE_TLS,
                    ConnectionSpec.CLEARTEXT
                )
            )
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()
    }

    private fun executeM3uRequest(m3uUrl: String): Response {
        val m3uClient = client.newBuilder()
            .readTimeout(90, TimeUnit.SECONDS)
            .build()

        fun buildReq(url: String): Request = Request.Builder()
            .url(url)
            .header("User-Agent", "VLC/3.0.18 LibVLC/3.0.18")
            .build()

        try {
            return m3uClient.newCall(buildReq(m3uUrl)).execute()
        } catch (ssl: SSLException) {
            val isHttps = m3uUrl.startsWith("https://", ignoreCase = true)
            val msg = ssl.message.orEmpty()
            val likelyPlainHttpOnHttps = isHttps && (
                msg.contains("Unable to parse TLS packet header", ignoreCase = true) ||
                msg.contains("WRONG_VERSION_NUMBER", ignoreCase = true) ||
                msg.contains("UNEXPECTED_MESSAGE", ignoreCase = true)
            )

            // 1) If server responded with plain HTTP to an https:// request, retry over http://
            if (likelyPlainHttpOnHttps) {
                val httpUrl = "http://" + m3uUrl.substring(8)
                try {
                    return m3uClient.newCall(buildReq(httpUrl)).execute()
                } catch (_: Exception) {
                }
            }

            // 2) Try permissive TLS (handles self-signed, expired, or legacy TLS IPTV servers)
            try {
                return buildPermissiveTlsM3uClient().newCall(buildReq(m3uUrl)).execute()
            } catch (_: Exception) {
            }

            // 3) Final fallback: if URL was https:// and permissive TLS also failed, try plain http://
            if (isHttps && !likelyPlainHttpOnHttps) {
                val httpUrl = "http://" + m3uUrl.substring(8)
                return m3uClient.newCall(buildReq(httpUrl)).execute()
            }

            throw ssl
        }
    }

    suspend fun authenticate(creds: Credentials): Result<String> = withContext(Dispatchers.IO) {
        try {
            if (creds.isM3u) {
                executeM3uRequest(creds.cleanServer).use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(Exception("Erro HTTP ${resp.code} ao baixar M3U"))
                    }
                    val stream = resp.body?.byteStream()
                        ?: return@withContext Result.failure(Exception("Lista M3U vazia"))
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { br ->
                        var checked = 0
                        var valid = false
                        while (checked < 30) {
                            val line = br.readLine() ?: break
                            checked++
                            if (line.contains("#EXTM3U", ignoreCase = true) || line.contains("#EXTINF", ignoreCase = true)) {
                                valid = true
                                break
                            }
                        }
                        if (!valid) return@withContext Result.failure(Exception("URL não parece ser uma lista M3U válida"))
                    }
                    return@withContext Result.success("Lista M3U")
                }
            }
            val req = Request.Builder().url(creds.apiUrl()).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(Exception("Erro HTTP ${resp.code}"))
                }
                val body = resp.body?.string().orEmpty()
                val root = JsonParser.parseString(body).asJsonObject
                val userInfo = root.getAsJsonObject("user_info")
                    ?: return@withContext Result.failure(Exception("Resposta inválida do servidor Xtream"))
                val auth = userInfo.get("auth")?.asInt ?: 0
                if (auth != 1) {
                    return@withContext Result.failure(Exception("Usuário ou senha inválidos"))
                }
                val status = userInfo.get("status")?.asString ?: "Active"
                Result.success(status)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getAccountInfo(creds: Credentials): AccountInfo? = withContext(Dispatchers.IO) {
        if (creds.isM3u) {
            return@withContext AccountInfo("Lista M3U", 0L, "-", "-", false)
        }
        try {
            val req = Request.Builder().url(creds.apiUrl()).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body?.string().orEmpty()
                val root = JsonParser.parseString(body).asJsonObject
                val u = root.getAsJsonObject("user_info") ?: return@withContext null
                val status = u.get("status")?.takeIf { !it.isJsonNull }?.asString ?: "Desconhecido"
                val expRaw = u.get("exp_date")?.takeIf { !it.isJsonNull }?.asString.orEmpty().trim()
                val expSec = expRaw.toLongOrNull() ?: 0L
                val activeCons = u.get("active_cons")?.takeIf { !it.isJsonNull }?.asString ?: "0"
                val maxCons = u.get("max_connections")?.takeIf { !it.isJsonNull }?.asString ?: "1"
                val isTrial = (u.get("is_trial")?.takeIf { !it.isJsonNull }?.asString ?: "0") == "1"
                AccountInfo(
                    status = status,
                    expDateMs = if (expSec > 0L) expSec * 1000L else 0L,
                    activeCons = activeCons,
                    maxCons = maxCons,
                    isTrial = isTrial
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun syncAll(
        creds: Credentials,
        onProgress: (String) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        db.prepareStagingTables()
        try {
            if (creds.isM3u) {
                syncM3u(creds.cleanServer, onProgress)
                db.commitStagingCatalog()
                epgCache.evictAll()
                return@withContext Result.success(Unit)
            }

            onProgress("Sincronizando categorias Ao Vivo...")
            streamCategories(creds.apiUrl("get_live_categories"), StreamType.LIVE)
            onProgress("Sincronizando canais Ao Vivo...")
            streamItems(creds.apiUrl("get_live_streams"), StreamType.LIVE)

            onProgress("Sincronizando categorias de Filmes...")
            streamCategories(creds.apiUrl("get_vod_categories"), StreamType.VOD)
            onProgress("Sincronizando Filmes...")
            streamItems(creds.apiUrl("get_vod_streams"), StreamType.VOD)

            onProgress("Sincronizando categorias de Séries...")
            streamCategories(creds.apiUrl("get_series_categories"), StreamType.SERIES)
            onProgress("Sincronizando Séries...")
            streamItems(creds.apiUrl("get_series"), StreamType.SERIES)

            db.commitStagingCatalog()
            epgCache.evictAll()
            Result.success(Unit)
        } catch (e: Exception) {
            db.discardStagingTables()
            Result.failure(e)
        }
    }

    private fun streamCategories(url: String, type: String) {
        val req = Request.Builder().url(url).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return
            val stream = resp.body?.byteStream() ?: return
            val sqlDb = db.writableDatabase
            val stmt: SQLiteStatement = sqlDb.compileStatement(
                "INSERT OR REPLACE INTO categories_staging (id, type, name) VALUES (?, ?, ?)"
            )
            sqlDb.beginTransaction()
            try {
                JsonReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.isLenient = true
                    if (reader.peek() != JsonToken.BEGIN_ARRAY) return
                    reader.beginArray()
                    while (reader.hasNext()) {
                        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                            reader.skipValue()
                            continue
                        }
                        var id = ""
                        var name = ""
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "category_id" -> id = reader.nextStringSafe()
                                "category_name" -> name = reader.nextStringSafe()
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        if (id.isNotBlank()) {
                            stmt.clearBindings()
                            stmt.bindString(1, id)
                            stmt.bindString(2, type)
                            stmt.bindString(3, name.ifBlank { "Sem Categoria" })
                            stmt.executeInsert()
                        }
                    }
                    reader.endArray()
                }
                sqlDb.setTransactionSuccessful()
            } finally {
                sqlDb.endTransaction()
                stmt.close()
            }
        }
    }

    private fun streamItems(url: String, type: String) {
        val req = Request.Builder().url(url).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return
            val stream = resp.body?.byteStream() ?: return
            val sqlDb = db.writableDatabase
            val stmt: SQLiteStatement = sqlDb.compileStatement(
                "INSERT OR REPLACE INTO streams_staging (stream_id, type, name, category_id, icon_url, ext, search_name, tv_archive, tv_archive_duration) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
            )
            sqlDb.beginTransaction()
            try {
                JsonReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.isLenient = true
                    if (reader.peek() != JsonToken.BEGIN_ARRAY) return
                    reader.beginArray()
                    while (reader.hasNext()) {
                        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                            reader.skipValue()
                            continue
                        }
                        var streamId = ""
                        var name = ""
                        var categoryId = ""
                        var iconUrl = ""
                        var ext = ""
                        var tvArchive = 0L
                        var tvArchiveDays = 0L
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "stream_id", "series_id" -> streamId = reader.nextStringSafe()
                                "name" -> name = reader.nextStringSafe()
                                "category_id" -> categoryId = reader.nextStringSafe()
                                "stream_icon", "cover" -> iconUrl = reader.nextStringSafe()
                                "container_extension" -> ext = reader.nextStringSafe()
                                "tv_archive" -> tvArchive = if (reader.nextStringSafe().trim() == "1") 1L else 0L
                                "tv_archive_duration" -> tvArchiveDays = reader.nextStringSafe().trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        if (streamId.isNotBlank() && name.isNotBlank()) {
                            stmt.clearBindings()
                            stmt.bindString(1, streamId)
                            stmt.bindString(2, type)
                            stmt.bindString(3, name)
                            stmt.bindString(4, categoryId)
                            stmt.bindString(5, iconUrl)
                            stmt.bindString(6, ext)
                            stmt.bindString(7, db.normalizeForSearch(name))
                            stmt.bindLong(8, tvArchive)
                            stmt.bindLong(9, tvArchiveDays)
                            stmt.executeInsert()
                        }
                    }
                    reader.endArray()
                }
                sqlDb.setTransactionSuccessful()
            } finally {
                sqlDb.endTransaction()
                stmt.close()
            }
        }
    }

    fun clearEpgCache() {
        epgCache.evictAll()
        familyEpgCache.clear()
        familyFullDayCache.clear()
    }

    suspend fun getShortEpgNowNext(creds: Credentials, streamId: String, channelName: String = ""): EpgNowNext =
        withContext(Dispatchers.IO) {
            val preResolvedName = channelName.ifBlank {
                db.getStreamById(streamId, StreamType.LIVE)?.name.orEmpty()
            }
            getCachedEpg(streamId, preResolvedName)?.let { return@withContext it }

            epgSemaphore.withPermit {
                getCachedEpg(streamId, preResolvedName)?.let { return@withPermit it }
                var result = if (creds.isM3u) {
                    EpgNowNext(null, null)
                } else {
                    try {
                        val url = creds.apiUrl("get_short_epg", "&stream_id=$streamId&limit=2")
                        val req = Request.Builder().url(url).build()
                        client.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                EpgNowNext(null, null)
                            } else {
                                val body = resp.body?.string().orEmpty()
                                val root = JsonParser.parseString(body).asJsonObject
                                val listings = root.getAsJsonArray("epg_listings")
                                if (listings == null || listings.size() == 0) {
                                    EpgNowNext(null, null)
                                } else {
                                    val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
                                    val nowProg = parseEpgItem(listings[0].asJsonObject, fmt)
                                    val nextProg = if (listings.size() > 1) parseEpgItem(listings[1].asJsonObject, fmt) else null
                                    EpgNowNext(nowProg, nextProg)
                                }
                            }
                        }
                    } catch (_: Exception) {
                        EpgNowNext(null, null)
                    }
                }

                val resolvedName = preResolvedName
                val familyKey = if (resolvedName.isNotBlank()) XmltvEpgFallback.getNetworkFamilyKey(resolvedName) else null

                // Share real provider EPG across affiliates of the same network family (e.g. Globo / NSC / RBS / SBT / Record / Band)
                if (result.now != null && familyKey != null) {
                    familyEpgCache[familyKey] = result
                }

                // Cascade fallback 1: Brazilian XMLTV EPG when provider EPG is missing
                if (result.now == null && resolvedName.isNotBlank()) {
                    XmltvEpgFallback.getNowNext(resolvedName)?.let { fallback ->
                        result = fallback
                    }
                }

                // Cascade fallback 2: Copy EPG from another affiliate of the same network family that already has it
                if (result.now == null && familyKey != null) {
                    familyEpgCache[familyKey]?.let { siblingEpg ->
                        if (siblingEpg.now != null) {
                            result = siblingEpg
                        }
                    }
                }

                epgCache.put(streamId, result)
                result
            }
        }

    suspend fun getFullDayEpg(
        creds: Credentials,
        streamId: String,
        channelName: String = "",
        includeArchive: Boolean = false
    ): List<EpgProgram> =
        withContext(Dispatchers.IO) {
            val fromServer = if (creds.isM3u) {
                emptyList()
            } else {
                val actionUrl = if (includeArchive) {
                    creds.apiUrl("get_simple_data_table", "&stream_id=$streamId")
                } else {
                    creds.apiUrl("get_short_epg", "&stream_id=$streamId&limit=24")
                }
                val fetched = fetchEpgListingsFromUrl(actionUrl)
                if (fetched.isNotEmpty()) {
                    if (includeArchive) {
                        val cutoff = System.currentTimeMillis() - 7L * 24L * 3600_000L
                        fetched.filter { it.endMs >= cutoff }.takeLast(80)
                    } else {
                        fetched
                    }
                } else if (includeArchive) {
                    fetchEpgListingsFromUrl(creds.apiUrl("get_short_epg", "&stream_id=$streamId&limit=24"))
                } else {
                    emptyList()
                }
            }
            val resolvedName = channelName.ifBlank {
                db.getStreamById(streamId, StreamType.LIVE)?.name.orEmpty()
            }
            val familyKey = if (resolvedName.isNotBlank()) XmltvEpgFallback.getNetworkFamilyKey(resolvedName) else null
            if (fromServer.isNotEmpty()) {
                if (familyKey != null && !includeArchive) familyFullDayCache[familyKey] = fromServer
                return@withContext fromServer
            }
            if (resolvedName.isNotBlank()) {
                val xmltvDay = XmltvEpgFallback.getFullDay(resolvedName, includeArchive = includeArchive)
                if (xmltvDay.isNotEmpty()) return@withContext xmltvDay
            }
            if (familyKey != null) {
                familyFullDayCache[familyKey]?.let { siblingDay ->
                    if (siblingDay.isNotEmpty()) return@withContext siblingDay
                }
            }
            emptyList()
        }

    private fun fetchEpgListingsFromUrl(url: String): List<EpgProgram> {
        return try {
            val req = Request.Builder().url(url).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val body = resp.body?.string().orEmpty()
                val root = JsonParser.parseString(body).asJsonObject
                val listings = root.getAsJsonArray("epg_listings") ?: return emptyList()
                val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
                val list = ArrayList<EpgProgram>(listings.size())
                for (el in listings) {
                    parseEpgItem(el.asJsonObject, fmt)?.let { list.add(it) }
                }
                list
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseEpgItem(obj: JsonObject, fmt: SimpleDateFormat): EpgProgram? {
        val rawTitle = obj.get("title")?.asString ?: return null
        val title = decodeBase64Safe(rawTitle).ifBlank { return null }
        val desc = decodeBase64Safe(obj.get("description")?.asString.orEmpty())
        val startSec = obj.get("start_timestamp")?.asString?.toLongOrNull() ?: 0L
        val endSec = obj.get("stop_timestamp")?.asString?.toLongOrNull() ?: 0L
        val hasArch = (obj.get("has_archive")?.takeIf { !it.isJsonNull }?.asString ?: "0") == "1"
        val startMs = startSec * 1000L
        val endMs = endSec * 1000L
        val startLabel = if (startMs > 0L) fmt.format(Date(startMs)) else ""
        val endLabel = if (endMs > 0L) fmt.format(Date(endMs)) else ""
        return EpgProgram(title, desc, startMs, endMs, startLabel, endLabel, hasArchive = hasArch)
    }

    private fun decodeBase64Safe(input: String): String {
        if (input.isBlank()) return ""
        return try {
            String(Base64.decode(input, Base64.DEFAULT), Charsets.UTF_8).trim()
        } catch (_: Exception) {
            input.trim()
        }
    }

    suspend fun getVodDetails(creds: Credentials, vodId: String): VodDetails? =
        withContext(Dispatchers.IO) {
            try {
                val url = creds.apiUrl("get_vod_info", "&vod_id=$vodId")
                val req = Request.Builder().url(url).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val body = resp.body?.string().orEmpty()
                    val root = JsonParser.parseString(body).asJsonObject
                    val info = if (root.has("info") && root.get("info").isJsonObject) root.getAsJsonObject("info") else null
                    val movieData = if (root.has("movie_data") && root.get("movie_data").isJsonObject) root.getAsJsonObject("movie_data") else null
                    if (info == null && movieData == null) return@withContext null

                    fun JsonObject?.str(key: String): String =
                        this?.get(key)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.trim().orEmpty()

                    val backdropUrl = try {
                        val bp = info?.get("backdrop_path")
                        when {
                            bp != null && bp.isJsonArray && bp.asJsonArray.size() > 0 ->
                                bp.asJsonArray[0]?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.trim().orEmpty()
                            bp != null && bp.isJsonPrimitive -> bp.asString.trim()
                            else -> ""
                        }
                    } catch (_: Throwable) { "" }

                    val plot = info.str("plot").ifBlank { info.str("description") }
                    val year = info.str("releasedate").ifBlank { info.str("releaseDate") }.take(4)
                    val duration = info.str("duration")
                    val rating = info.str("rating")
                    val genre = info.str("genre")
                    val director = info.str("director")
                    val cast = info.str("cast").ifBlank { info.str("actors") }
                    val coverUrl = info.str("cover_big").ifBlank { info.str("movie_image") }
                    val title = info.str("name").ifBlank { movieData.str("name") }

                    VodDetails(
                        plot = plot,
                        year = year,
                        duration = duration,
                        rating = rating,
                        genre = genre,
                        director = director,
                        cast = cast,
                        backdropUrl = backdropUrl,
                        coverUrl = coverUrl,
                        title = title
                    )
                }
            } catch (_: Exception) {
                null
            }
        }

    suspend fun getSeriesDetails(creds: Credentials, seriesId: String): Result<SeriesDetails> =
        withContext(Dispatchers.IO) {
            try {
                val url = creds.apiUrl("get_series_info", "&series_id=$seriesId")
                val req = Request.Builder().url(url).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(Exception("Erro HTTP ${resp.code}"))
                    }
                    val body = resp.body?.string().orEmpty()
                    val root = JsonParser.parseString(body).asJsonObject
                    val infoObj = if (root.has("info") && root.get("info").isJsonObject) root.getAsJsonObject("info") else null
                    val plot = infoObj?.get("plot")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                    val rating = infoObj?.get("rating")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                    val year = infoObj?.get("releaseDate")?.takeIf { !it.isJsonNull }?.asString.orEmpty().take(4)
                    val genre = infoObj?.get("genre")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                    val backdropUrl = try {
                        val bp = infoObj?.get("backdrop_path")
                        when {
                            bp != null && bp.isJsonArray && bp.asJsonArray.size() > 0 -> bp.asJsonArray[0].asString.orEmpty()
                            bp != null && bp.isJsonPrimitive -> bp.asString.orEmpty()
                            else -> ""
                        }
                    } catch (_: Throwable) { "" }

                    val episodes = ArrayList<EpisodeItem>()
                    val epsObj = if (root.has("episodes") && root.get("episodes").isJsonObject) root.getAsJsonObject("episodes") else null
                    if (epsObj != null) {
                        for (seasonKey in epsObj.keySet()) {
                            val seasonNum = seasonKey.toIntOrNull() ?: 1
                            val arr = epsObj.getAsJsonArray(seasonKey) ?: continue
                            for (el in arr) {
                                val obj = el.asJsonObject
                                val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asString ?: continue
                                val epNum = obj.get("episode_num")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                val title = obj.get("title")?.takeIf { !it.isJsonNull }?.asString ?: "Episódio $epNum"
                                val ext = obj.get("container_extension")?.takeIf { !it.isJsonNull }?.asString ?: "mp4"
                                val epInfo = if (obj.has("info") && obj.get("info").isJsonObject) obj.getAsJsonObject("info") else null
                                val epThumb = epInfo?.get("movie_image")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                                val epPlot = epInfo?.get("plot")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                                val epDur = epInfo?.get("duration")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                                episodes.add(EpisodeItem(id, seasonNum, epNum, title, ext, epThumb, epPlot, epDur))
                            }
                        }
                    }
                    episodes.sortWith(compareBy({ it.season }, { it.episodeNum }))
                    Result.success(SeriesDetails(plot, episodes, backdropUrl, rating, year, genre))
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun JsonReader.nextStringSafe(): String {
        return when (peek()) {
            JsonToken.NULL -> {
                nextNull()
                ""
            }
            JsonToken.STRING, JsonToken.NUMBER -> nextString()
            JsonToken.BOOLEAN -> nextBoolean().toString()
            else -> {
                skipValue()
                ""
            }
        }
    }

    private fun syncM3u(m3uUrl: String, onProgress: (String) -> Unit) {
        onProgress("Baixando lista M3U...")
        executeM3uRequest(m3uUrl).use { resp ->
            if (!resp.isSuccessful) throw Exception("Erro HTTP ${resp.code} ao baixar M3U")
            val stream = resp.body?.byteStream() ?: throw Exception("Resposta M3U vazia")

            val sqlDb = db.writableDatabase
            val catStmt = sqlDb.compileStatement(
                "INSERT OR REPLACE INTO categories_staging (id, type, name) VALUES (?, ?, ?)"
            )
            val streamStmt = sqlDb.compileStatement(
                "INSERT OR REPLACE INTO streams_staging (stream_id, type, name, category_id, icon_url, ext, search_name, tv_archive, tv_archive_duration) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
            )
            val seenCats = HashSet<String>()
            var totalCount = 0

            sqlDb.beginTransaction()
            try {
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { br ->
                    var pendingName = ""
                    var pendingGroup = "Geral"
                    var pendingLogo = ""
                    var pendingArchive = 0L
                    var pendingArchiveDays = 0L
                    var hasExtInf = false

                    while (true) {
                        val rawLine = br.readLine() ?: break
                        val line = rawLine.trim()
                        if (line.isEmpty()) continue

                        if (line.startsWith("#EXTINF", ignoreCase = true)) {
                            pendingLogo = extractM3uAttr(line, "tvg-logo")
                            pendingGroup = extractM3uAttr(line, "group-title").ifBlank { "Geral" }
                            val catchupMode = extractM3uAttr(line, "catchup")
                            val catchupDays = extractM3uAttr(line, "catchup-days")
                                .ifBlank { extractM3uAttr(line, "tvg-rec") }
                                .toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                            pendingArchive = if (catchupMode.isNotBlank() || catchupDays > 0L) 1L else 0L
                            pendingArchiveDays = if (catchupDays > 0L) catchupDays else if (pendingArchive == 1L) 3L else 0L
                            val commaIdx = line.lastIndexOf(',')
                            pendingName = if (commaIdx >= 0 && commaIdx + 1 < line.length) {
                                line.substring(commaIdx + 1).trim()
                            } else {
                                extractM3uAttr(line, "tvg-name").ifBlank { "Canal" }
                            }
                            hasExtInf = true
                        } else if (!line.startsWith("#") && (line.startsWith("http://") || line.startsWith("https://"))) {
                            val name = if (hasExtInf && pendingName.isNotBlank()) pendingName else "Stream ${totalCount + 1}"
                            val type = detectM3uStreamType(line, pendingGroup)
                            val catName = if (hasExtInf) pendingGroup else "Geral"
                            val catId = "m3u_${type}_${catName.lowercase().hashCode()}"

                            if (seenCats.add(catId)) {
                                catStmt.clearBindings()
                                catStmt.bindString(1, catId)
                                catStmt.bindString(2, type)
                                catStmt.bindString(3, catName)
                                catStmt.executeInsert()
                            }

                            val ext = detectM3uExtension(line)

                            streamStmt.clearBindings()
                            streamStmt.bindString(1, line)
                            streamStmt.bindString(2, type)
                            streamStmt.bindString(3, name)
                            streamStmt.bindString(4, catId)
                            streamStmt.bindString(5, pendingLogo)
                            streamStmt.bindString(6, ext)
                            streamStmt.bindString(7, db.normalizeForSearch(name))
                            streamStmt.bindLong(8, if (type == StreamType.LIVE) pendingArchive else 0L)
                            streamStmt.bindLong(9, if (type == StreamType.LIVE) pendingArchiveDays else 0L)
                            streamStmt.executeInsert()

                            totalCount++
                            if (totalCount % 500 == 0) {
                                onProgress("Importando M3U: $totalCount itens...")
                            }
                            hasExtInf = false
                            pendingName = ""
                            pendingLogo = ""
                            pendingArchive = 0L
                            pendingArchiveDays = 0L
                        }
                    }
                }
                sqlDb.setTransactionSuccessful()
            } finally {
                sqlDb.endTransaction()
                catStmt.close()
                streamStmt.close()
            }
            if (totalCount == 0) throw Exception("Nenhum canal encontrado na lista M3U")
        }
    }
}

internal object M3uParserUtils {
    fun extractM3uAttr(line: String, attr: String): String {
        val key = "$attr=\""
        val start = line.indexOf(key, ignoreCase = true)
        if (start < 0) return ""
        val valStart = start + key.length
        val end = line.indexOf('"', valStart)
        return if (end > valStart) line.substring(valStart, end).trim() else ""
    }

    fun detectM3uStreamType(url: String, groupTitle: String): String {
        val lower = url.lowercase()
        val isVod = lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".avi") ||
            lower.contains("/movie/") || groupTitle.contains("filme", ignoreCase = true) ||
            groupTitle.contains("vod", ignoreCase = true)
        return if (isVod) StreamType.VOD else StreamType.LIVE
    }

    fun detectM3uExtension(url: String): String {
        val lower = url.lowercase().substringBefore('?')
        return when {
            lower.endsWith(".mkv") -> "mkv"
            lower.endsWith(".mp4") -> "mp4"
            lower.endsWith(".m3u8") -> "m3u8"
            else -> "ts"
        }
    }
}

private fun extractM3uAttr(line: String, attr: String): String = M3uParserUtils.extractM3uAttr(line, attr)
private fun detectM3uStreamType(url: String, groupTitle: String): String = M3uParserUtils.detectM3uStreamType(url, groupTitle)
private fun detectM3uExtension(url: String): String = M3uParserUtils.detectM3uExtension(url)
