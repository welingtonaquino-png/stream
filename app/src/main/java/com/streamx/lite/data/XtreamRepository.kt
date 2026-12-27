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
        private val epgSemaphore = Semaphore(3)
        private const val EPG_TTL_MS = 10 * 60 * 1000L
    }

    fun getCachedEpg(streamId: String): EpgNowNext? {
        val entry = epgCache.get(streamId) ?: return null
        return if (System.currentTimeMillis() - entry.fetchedAtMs < EPG_TTL_MS) entry else null
    }

    suspend fun authenticate(creds: Credentials): Result<String> = withContext(Dispatchers.IO) {
        try {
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
        try {
            epgCache.evictAll()
            db.clearCatalog()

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

            Result.success(Unit)
        } catch (e: Exception) {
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
                "INSERT OR REPLACE INTO categories (id, type, name) VALUES (?, ?, ?)"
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
                "INSERT OR REPLACE INTO streams (stream_id, type, name, category_id, icon_url, ext) VALUES (?, ?, ?, ?, ?, ?)"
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
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "stream_id", "series_id" -> streamId = reader.nextStringSafe()
                                "name" -> name = reader.nextStringSafe()
                                "category_id" -> categoryId = reader.nextStringSafe()
                                "stream_icon", "cover" -> iconUrl = reader.nextStringSafe()
                                "container_extension" -> ext = reader.nextStringSafe()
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

    suspend fun getShortEpgNowNext(creds: Credentials, streamId: String): EpgNowNext =
        withContext(Dispatchers.IO) {
            getCachedEpg(streamId)?.let { return@withContext it }

            epgSemaphore.withPermit {
                getCachedEpg(streamId)?.let { return@withPermit it }
                val result = try {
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
                                val nowProg = parseEpgItem(listings[0].asJsonObject)
                                val nextProg = if (listings.size() > 1) parseEpgItem(listings[1].asJsonObject) else null
                                EpgNowNext(nowProg, nextProg)
                            }
                        }
                    }
                } catch (_: Exception) {
                    EpgNowNext(null, null)
                }
                epgCache.put(streamId, result)
                result
            }
        }

    suspend fun getFullDayEpg(creds: Credentials, streamId: String): List<EpgProgram> =
        withContext(Dispatchers.IO) {
            try {
                val url = creds.apiUrl("get_short_epg", "&stream_id=$streamId&limit=20")
                val req = Request.Builder().url(url).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext emptyList()
                    val body = resp.body?.string().orEmpty()
                    val root = JsonParser.parseString(body).asJsonObject
                    val listings = root.getAsJsonArray("epg_listings") ?: return@withContext emptyList()
                    val list = ArrayList<EpgProgram>()
                    for (el in listings) {
                        parseEpgItem(el.asJsonObject)?.let { list.add(it) }
                    }
                    list
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

    private fun parseEpgItem(obj: JsonObject): EpgProgram? {
        val rawTitle = obj.get("title")?.asString ?: return null
        val title = decodeBase64Safe(rawTitle).ifBlank { return null }
        val desc = decodeBase64Safe(obj.get("description")?.asString.orEmpty())
        val startSec = obj.get("start_timestamp")?.asString?.toLongOrNull() ?: 0L
        val endSec = obj.get("stop_timestamp")?.asString?.toLongOrNull() ?: 0L
        val startMs = startSec * 1000L
        val endMs = endSec * 1000L
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val startLabel = if (startMs > 0L) fmt.format(Date(startMs)) else ""
        val endLabel = if (endMs > 0L) fmt.format(Date(endMs)) else ""
        return EpgProgram(title, desc, startMs, endMs, startLabel, endLabel)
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
                    val info = root.getAsJsonObject("info") ?: return@withContext null
                    VodDetails(
                        plot = info.get("plot")?.asString.orEmpty().ifBlank {
                            info.get("description")?.asString.orEmpty()
                        },
                        year = info.get("releasedate")?.asString.orEmpty().take(4),
                        duration = info.get("duration")?.asString.orEmpty(),
                        rating = info.get("rating")?.asString.orEmpty()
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
                    val plot = root.getAsJsonObject("info")?.get("plot")?.asString.orEmpty()
                    val episodes = ArrayList<EpisodeItem>()
                    val epsObj = root.getAsJsonObject("episodes")
                    if (epsObj != null) {
                        for (seasonKey in epsObj.keySet()) {
                            val seasonNum = seasonKey.toIntOrNull() ?: 1
                            val arr = epsObj.getAsJsonArray(seasonKey) ?: continue
                            for (el in arr) {
                                val obj = el.asJsonObject
                                val id = obj.get("id")?.asString ?: continue
                                val epNum = obj.get("episode_num")?.asInt ?: 0
                                val title = obj.get("title")?.asString ?: "Episódio $epNum"
                                val ext = obj.get("container_extension")?.asString ?: "mp4"
                                episodes.add(EpisodeItem(id, seasonNum, epNum, title, ext))
                            }
                        }
                    }
                    episodes.sortWith(compareBy({ it.season }, { it.episodeNum }))
                    Result.success(SeriesDetails(plot, episodes))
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
}
