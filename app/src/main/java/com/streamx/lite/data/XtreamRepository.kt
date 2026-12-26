package com.streamx.lite.data

import android.database.sqlite.SQLiteStatement
import android.util.Base64
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.EpisodeItem
import com.streamx.lite.model.SeriesDetails
import com.streamx.lite.model.StreamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InputStreamReader

class XtreamRepository(
    private val client: OkHttpClient,
    private val db: IptvDatabase
) {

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

    suspend fun syncAll(
        creds: Credentials,
        onProgress: (String) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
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

    suspend fun getShortEpgNow(creds: Credentials, streamId: String): String? = withContext(Dispatchers.IO) {
        try {
            val url = creds.apiUrl("get_short_epg", "&stream_id=$streamId&limit=1")
            val req = Request.Builder().url(url).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val body = resp.body?.string() ?: return@withContext null
                val root = JsonParser.parseString(body).asJsonObject
                val listings = root.getAsJsonArray("epg_listings") ?: return@withContext null
                if (listings.size() == 0) return@withContext null
                val first = listings[0].asJsonObject
                val encodedTitle = first.get("title")?.asString ?: return@withContext null
                val decoded = String(Base64.decode(encodedTitle, Base64.DEFAULT), Charsets.UTF_8)
                decoded.trim().takeIf { it.isNotEmpty() }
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
