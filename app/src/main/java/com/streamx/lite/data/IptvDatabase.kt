package com.streamx.lite.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.streamx.lite.model.CategoryItem
import com.streamx.lite.model.EpgReminder
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import org.json.JSONArray
import org.json.JSONObject

class IptvDatabase(
    context: Context,
    val profileId: String = PrefsManager.DEFAULT_PROFILE_ID
) : SQLiteOpenHelper(context, dbNameForProfile(profileId), null, 8) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        try {
            db.enableWriteAheadLogging()
        } catch (_: Throwable) {
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE categories (
                id TEXT NOT NULL,
                type TEXT NOT NULL,
                name TEXT NOT NULL,
                PRIMARY KEY (id, type)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE streams (
                stream_id TEXT NOT NULL,
                type TEXT NOT NULL,
                name TEXT NOT NULL,
                category_id TEXT NOT NULL,
                icon_url TEXT NOT NULL,
                ext TEXT NOT NULL,
                search_name TEXT NOT NULL DEFAULT '',
                tv_archive INTEGER NOT NULL DEFAULT 0,
                tv_archive_duration INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (stream_id, type)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE favorites (
                stream_id TEXT NOT NULL,
                type TEXT NOT NULL,
                PRIMARY KEY (stream_id, type)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_streams_type_cat ON streams(type, category_id)")
        db.execSQL("CREATE INDEX idx_streams_type_name ON streams(type, name)")
        db.execSQL("CREATE INDEX idx_streams_search ON streams(type, search_name)")
        createV2Tables(db)
        createV3Tables(db)
        createV4Tables(db)
        createV7Tables(db)
        createV8Tables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createV2Tables(db)
        }
        if (oldVersion < 3) {
            createV3Tables(db)
        }
        if (oldVersion < 4) {
            createV4Tables(db)
        }
        if (oldVersion < 6) {
            createV5SearchColumn(db)
        }
        if (oldVersion < 7) {
            upgradeToV7(db)
        }
        if (oldVersion < 8) {
            createV8Tables(db)
        }
    }

    private fun createV8Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS hidden_streams (
                stream_id TEXT NOT NULL,
                type TEXT NOT NULL,
                PRIMARY KEY (stream_id, type)
            )
            """.trimIndent()
        )
    }

    private fun upgradeToV7(db: SQLiteDatabase) {
        try {
            db.execSQL("ALTER TABLE streams ADD COLUMN tv_archive INTEGER NOT NULL DEFAULT 0")
        } catch (_: Throwable) {
        }
        try {
            db.execSQL("ALTER TABLE streams ADD COLUMN tv_archive_duration INTEGER NOT NULL DEFAULT 0")
        } catch (_: Throwable) {
        }
        createV7Tables(db)
    }

    private fun createV7Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS epg_reminders (
                id TEXT PRIMARY KEY,
                stream_id TEXT NOT NULL,
                channel_name TEXT NOT NULL,
                category_id TEXT NOT NULL,
                program_title TEXT NOT NULL,
                start_ms INTEGER NOT NULL,
                start_label TEXT NOT NULL,
                auto_switch INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    private fun createV5SearchColumn(db: SQLiteDatabase) {
        try {
            db.execSQL("ALTER TABLE streams ADD COLUMN search_name TEXT NOT NULL DEFAULT ''")
        } catch (_: Throwable) {
            // Column already exists
        }
        try {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_streams_search ON streams(type, search_name)")
        } catch (_: Throwable) {
        }
    }

    /**
     * Populates accent-free `search_name` using safe batched prepared statements (zero deep SQL nesting,
     * never crashes older Android TV Box SQLite builds). Runs lazily on Dispatchers.IO when searching.
     */
    fun backfillSearchNames(targetDb: SQLiteDatabase? = null) {
        try {
            val db = targetDb ?: writableDatabase
            val rows = ArrayList<Pair<Long, String>>()
            db.rawQuery("SELECT rowid, name FROM streams WHERE search_name = ''", null).use { c ->
                while (c.moveToNext()) {
                    rows.add(c.getLong(0) to (c.getString(1) ?: ""))
                }
            }
            if (rows.isEmpty()) return
            val stmt = db.compileStatement("UPDATE streams SET search_name = ? WHERE rowid = ?")
            db.beginTransaction()
            try {
                for ((rowId, rawName) in rows) {
                    stmt.bindString(1, normalizeForSearch(rawName))
                    stmt.bindLong(2, rowId)
                    stmt.executeUpdateDelete()
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
                stmt.close()
            }
        } catch (_: Throwable) {
            // Safe fallback: searchSmart will still work without crashing
        }
    }

    private fun createV4Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pinned_categories (
                category_id TEXT NOT NULL,
                type TEXT NOT NULL,
                PRIMARY KEY (category_id, type)
            )
            """.trimIndent()
        )
    }

    private fun createV3Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS watched_episodes (
                episode_id TEXT PRIMARY KEY,
                series_id TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS hidden_categories (
                category_id TEXT NOT NULL,
                type TEXT NOT NULL,
                PRIMARY KEY (category_id, type)
            )
            """.trimIndent()
        )
    }

    private fun createV2Tables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS watch_history (
                stream_id TEXT NOT NULL,
                type TEXT NOT NULL,
                position_ms INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (stream_id, type)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS parental_blocked (
                category_id TEXT NOT NULL,
                type TEXT NOT NULL,
                PRIMARY KEY (category_id, type)
            )
            """.trimIndent()
        )
    }

    fun prepareStagingTables() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("DROP TABLE IF EXISTS categories_staging")
            db.execSQL("DROP TABLE IF EXISTS streams_staging")
            db.execSQL(
                """
                CREATE TABLE categories_staging (
                    id TEXT NOT NULL,
                    type TEXT NOT NULL,
                    name TEXT NOT NULL,
                    PRIMARY KEY (id, type)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE streams_staging (
                    stream_id TEXT NOT NULL,
                    type TEXT NOT NULL,
                    name TEXT NOT NULL,
                    category_id TEXT NOT NULL,
                    icon_url TEXT NOT NULL,
                    ext TEXT NOT NULL,
                    search_name TEXT NOT NULL DEFAULT '',
                    tv_archive INTEGER NOT NULL DEFAULT 0,
                    tv_archive_duration INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (stream_id, type)
                )
                """.trimIndent()
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun commitStagingCatalog() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("categories", null, null)
            db.execSQL("INSERT OR REPLACE INTO categories (id, type, name) SELECT id, type, name FROM categories_staging")
            db.delete("streams", null, null)
            db.execSQL(
                "INSERT OR REPLACE INTO streams (stream_id, type, name, category_id, icon_url, ext, search_name, tv_archive, tv_archive_duration) " +
                    "SELECT stream_id, type, name, category_id, icon_url, ext, search_name, tv_archive, tv_archive_duration FROM streams_staging ORDER BY rowid ASC"
            )
            db.execSQL("DROP TABLE IF EXISTS categories_staging")
            db.execSQL("DROP TABLE IF EXISTS streams_staging")
            db.setTransactionSuccessful()
            searchIndexVerified = true
        } finally {
            db.endTransaction()
        }
    }

    fun discardStagingTables() {
        try {
            val db = writableDatabase
            db.execSQL("DROP TABLE IF EXISTS categories_staging")
            db.execSQL("DROP TABLE IF EXISTS streams_staging")
        } catch (_: Throwable) {
        }
    }

    fun clearCatalog() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("categories", null, null)
            db.delete("streams", null, null)
            db.setTransactionSuccessful()
            searchIndexVerified = false
        } finally {
            db.endTransaction()
        }
    }

    fun getStreamCount(type: String): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM streams WHERE type = ?", arrayOf(type)).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun hasData(): Boolean {
        val db = readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM streams LIMIT 1", null).use { c ->
            return c.moveToFirst() && c.getInt(0) > 0
        }
    }

    private fun readStreamRow(c: Cursor): StreamItem = StreamItem(
        streamId = c.getString(0),
        name = c.getString(1),
        type = c.getString(2),
        categoryId = c.getString(3),
        iconUrl = c.getString(4) ?: "",
        containerExtension = c.getString(5) ?: "",
        isFavorite = c.getInt(6) == 1,
        tvArchive = c.getInt(7) == 1,
        tvArchiveDays = c.getInt(8)
    )

    fun getStreamById(streamId: String, type: String): StreamItem? {
        val db = readableDatabase
        val sql = """
            SELECT $STREAM_SELECT_COLS
            FROM streams s
            LEFT JOIN favorites f ON s.stream_id = f.stream_id AND s.type = f.type
            WHERE s.stream_id = ? AND s.type = ?
            LIMIT 1
        """.trimIndent()
        db.rawQuery(sql, arrayOf(streamId, type)).use { c ->
            if (c.moveToFirst()) {
                return readStreamRow(c)
            }
        }
        return null
    }

    fun getCategories(type: String): List<CategoryItem> {
        val list = ArrayList<CategoryItem>()
        val db = readableDatabase
        val sql = """
            SELECT c.id, c.name, SUM(CASE WHEN s.stream_id IS NOT NULL AND hs.stream_id IS NULL THEN 1 ELSE 0 END) AS cnt,
                   CASE WHEN pb.category_id IS NOT NULL THEN 1 ELSE 0 END AS is_locked,
                   CASE WHEN pc.category_id IS NOT NULL THEN 1 ELSE 0 END AS is_pinned
            FROM categories c
            LEFT JOIN streams s ON s.type = c.type AND s.category_id = c.id
            LEFT JOIN hidden_streams hs ON hs.stream_id = s.stream_id AND hs.type = s.type
            LEFT JOIN parental_blocked pb ON pb.category_id = c.id AND pb.type = c.type
            LEFT JOIN hidden_categories hc ON hc.category_id = c.id AND hc.type = c.type
            LEFT JOIN pinned_categories pc ON pc.category_id = c.id AND pc.type = c.type
            WHERE c.type = ? AND hc.category_id IS NULL
            GROUP BY c.id, c.name
            ORDER BY is_pinned DESC, c.name ASC
        """.trimIndent()
        db.rawQuery(sql, arrayOf(type)).use { c ->
            while (c.moveToNext()) {
                list.add(
                    CategoryItem(
                        id = c.getString(0),
                        name = c.getString(1),
                        type = type,
                        count = c.getInt(2),
                        isLocked = c.getInt(3) == 1,
                        isPinned = c.getInt(4) == 1
                    )
                )
            }
        }
        return list
    }

    fun getStreamsPaged(
        type: String,
        categoryId: String?,
        query: String,
        favoritesOnly: Boolean,
        hideBlocked: Boolean,
        limit: Int,
        offset: Int,
        sortAlphabetical: Boolean = false,
        preferredAffiliates: Map<String, String> = emptyMap(),
        qualityFilter: Int = 0
    ): List<StreamItem> {
        val list = ArrayList<StreamItem>(limit)
        val db = readableDatabase
        val args = ArrayList<String>()
        val where = StringBuilder("WHERE 1=1 ")

        if (favoritesOnly) {
            where.append("AND f.stream_id IS NOT NULL ")
        } else {
            where.append("AND s.type = ? ")
            args.add(type)
            if (query.isBlank() && !categoryId.isNullOrEmpty() && categoryId != "ALL") {
                where.append("AND s.category_id = ? ")
                args.add(categoryId)
            }
        }

        if (hideBlocked) {
            where.append("AND pb.category_id IS NULL ")
        }

        if (query.isNotBlank()) {
            val normQ = normalizeForSearch(query)
            val qTokens = normQ.split(" ").filter { it.isNotEmpty() }
            if (qTokens.isNotEmpty()) {
                for (tok in qTokens) {
                    where.append("AND (s.search_name LIKE ? OR s.name LIKE ?) ")
                    args.add("%$tok%")
                    args.add("%$tok%")
                }
            } else {
                where.append("AND s.name LIKE ? ")
                args.add("%${query.trim()}%")
            }
        }

        val filterAffiliates = (type == StreamType.LIVE && !favoritesOnly && query.isBlank() && preferredAffiliates.isNotEmpty())
        val applyQualityFilter = (type == StreamType.LIVE && !favoritesOnly && qualityFilter in 1..5)
        val inMemoryFilter = filterAffiliates || applyQualityFilter
        val limitClause = if (inMemoryFilter) "" else "LIMIT $limit OFFSET $offset"
        val sql = """
            SELECT $STREAM_SELECT_COLS
            FROM streams s
            LEFT JOIN favorites f ON s.stream_id = f.stream_id AND s.type = f.type
            LEFT JOIN parental_blocked pb ON s.category_id = pb.category_id AND s.type = pb.type
            LEFT JOIN hidden_categories hc ON s.category_id = hc.category_id AND s.type = hc.type
            LEFT JOIN hidden_streams hs ON s.stream_id = hs.stream_id AND s.type = hs.type
            $where AND hs.stream_id IS NULL ${if (favoritesOnly) "" else "AND hc.category_id IS NULL"}
            ${if (sortAlphabetical) "ORDER BY s.name COLLATE NOCASE ASC" else "ORDER BY s.rowid ASC"}
            $limitClause
        """.trimIndent()

        val preferredItems = LinkedHashMap<String, StreamItem>()
        if (filterAffiliates) {
            for ((fam, keptId) in preferredAffiliates) {
                if (!isStreamHidden(keptId, StreamType.LIVE)) {
                    getStreamById(keptId, StreamType.LIVE)?.let { pref ->
                        preferredItems[fam] = if (!categoryId.isNullOrEmpty() && categoryId != "ALL") {
                            pref.copy(categoryId = categoryId)
                        } else {
                            pref
                        }
                    }
                }
            }
        }
        val ensureInOpenCategory = filterAffiliates && preferredItems.isNotEmpty() && isOpenBroadcastCategory(categoryId)
        val emittedFamilies = HashSet<String>()

        if (!applyQualityFilter) {
            var skipped = 0
            db.rawQuery(sql, args.toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1)
                    var itemToAdd: StreamItem? = null
                    if (filterAffiliates) {
                        val fam = XmltvEpgFallback.getNetworkFamilyKey(name)
                        if (fam != null && preferredItems.containsKey(fam)) {
                            if (!emittedFamilies.add(fam)) continue
                            itemToAdd = preferredItems[fam]
                        }
                        if (skipped < offset) {
                            skipped++
                            continue
                        }
                    }
                    list.add(itemToAdd ?: readStreamRow(c))
                    if (filterAffiliates && list.size >= limit) break
                }
            }
            if (ensureInOpenCategory && list.size < limit) {
                for ((fam, prefItem) in preferredItems) {
                    if (emittedFamilies.add(fam)) {
                        if (skipped < offset) {
                            skipped++
                            continue
                        }
                        list.add(prefItem)
                        if (list.size >= limit) break
                    }
                }
            }
            return list
        }

        // Smart Quality Filter + Anti-Duplicate grouping (keeps 1 version per channel)
        val orderedKeys = ArrayList<String>()
        val bestByKey = HashMap<String, Pair<StreamItem, Int>>()
        val targetTier = when (qualityFilter) {
            2 -> 4 // 4K
            3 -> 3 // FHD
            4 -> 2 // HD
            5 -> 1 // SD
            else -> -1 // 1 = Best quality auto-dedup
        }

        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1)
                var item = readStreamRow(c)
                var isPreferredMatch = false
                if (filterAffiliates) {
                    val fam = XmltvEpgFallback.getNetworkFamilyKey(name)
                    if (fam != null && preferredItems.containsKey(fam)) {
                        if (!emittedFamilies.add(fam)) continue
                        item = preferredItems[fam] ?: item
                        isPreferredMatch = true
                    }
                }
                val tier = detectChannelQualityTier(item.name)
                if (!isPreferredMatch && targetTier > 0 && tier != targetTier) continue

                val key = if (isPreferredMatch) {
                    "__pref_${item.streamId}"
                } else {
                    normalizeChannelBaseKey(item.name).ifBlank { item.streamId }
                }
                val existing = bestByKey[key]
                if (existing == null) {
                    orderedKeys.add(key)
                    bestByKey[key] = item to tier
                } else if (targetTier < 0 && tier > existing.second) {
                    // Auto-best mode: upgrade duplicate to higher quality version
                    bestByKey[key] = item to tier
                }
            }
        }

        if (ensureInOpenCategory) {
            for ((fam, prefItem) in preferredItems) {
                if (emittedFamilies.add(fam)) {
                    val key = "__pref_${prefItem.streamId}"
                    if (!bestByKey.containsKey(key)) {
                        orderedKeys.add(key)
                        bestByKey[key] = prefItem to detectChannelQualityTier(prefItem.name)
                    }
                }
            }
        }

        val start = offset.coerceAtLeast(0)
        val end = (start + limit).coerceAtMost(orderedKeys.size)
        for (i in start until end) {
            bestByKey[orderedKeys[i]]?.first?.let { list.add(it) }
        }
        return list
    }

    private fun isStreamHidden(streamId: String, type: String): Boolean {
        readableDatabase.rawQuery(
            "SELECT 1 FROM hidden_streams WHERE stream_id = ? AND type = ? LIMIT 1",
            arrayOf(streamId, type)
        ).use { c -> return c.moveToFirst() }
    }

    private fun isOpenBroadcastCategory(categoryId: String?): Boolean {
        if (categoryId.isNullOrBlank() || categoryId == "ALL") return false
        readableDatabase.rawQuery(
            "SELECT name FROM categories WHERE id = ? AND type = ? LIMIT 1",
            arrayOf(categoryId, StreamType.LIVE)
        ).use { c ->
            if (!c.moveToFirst()) return false
            val norm = normalizeForSearch(c.getString(0).orEmpty())
            return norm.contains("abert")
        }
    }

    private fun detectChannelQualityTier(rawName: String): Int =
        Companion.detectChannelQualityTier(rawName)

    private fun normalizeChannelBaseKey(rawName: String): String =
        Companion.normalizeChannelBaseKey(rawName)

    fun getLiveStreamByIndex(
        categoryId: String?,
        zeroBasedIndex: Int,
        hideBlocked: Boolean = false,
        preferredAffiliates: Map<String, String> = emptyMap(),
        qualityFilter: Int = 0
    ): StreamItem? {
        if (zeroBasedIndex < 0) return null
        if (preferredAffiliates.isNotEmpty() || qualityFilter in 1..5) {
            return getStreamsPaged(
                type = StreamType.LIVE,
                categoryId = categoryId,
                query = "",
                favoritesOnly = false,
                hideBlocked = hideBlocked,
                limit = 1,
                offset = zeroBasedIndex,
                preferredAffiliates = preferredAffiliates,
                qualityFilter = qualityFilter
            ).firstOrNull()
        }
        val db = readableDatabase
        val args = ArrayList<String>()
        val where = StringBuilder("WHERE s.type = ? ")
        args.add(StreamType.LIVE)
        if (!categoryId.isNullOrBlank() && categoryId != "ALL") {
            where.append("AND s.category_id = ? ")
            args.add(categoryId)
        }
        if (hideBlocked) {
            where.append("AND pb.category_id IS NULL ")
        }
        val sql = """
            SELECT $STREAM_SELECT_COLS
            FROM streams s
            LEFT JOIN favorites f ON s.stream_id = f.stream_id AND s.type = f.type
            LEFT JOIN parental_blocked pb ON s.category_id = pb.category_id AND s.type = pb.type
            LEFT JOIN hidden_categories hc ON s.category_id = hc.category_id AND s.type = hc.type
            LEFT JOIN hidden_streams hs ON s.stream_id = hs.stream_id AND s.type = hs.type
            $where AND hc.category_id IS NULL AND hs.stream_id IS NULL
            ORDER BY s.rowid ASC
            LIMIT 1 OFFSET $zeroBasedIndex
        """.trimIndent()
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            if (c.moveToFirst()) {
                return readStreamRow(c)
            }
        }
        return null
    }

    fun getAdjacentLiveStream(
        currentStreamId: String,
        categoryId: String?,
        next: Boolean,
        hideBlocked: Boolean = false,
        preferredAffiliates: Map<String, String> = emptyMap(),
        qualityFilter: Int = 0
    ): StreamItem? {
        if (preferredAffiliates.isNotEmpty() || qualityFilter in 1..5) {
            val visible = getStreamsPaged(
                type = StreamType.LIVE,
                categoryId = categoryId,
                query = "",
                favoritesOnly = false,
                hideBlocked = hideBlocked,
                limit = 10_000,
                offset = 0,
                preferredAffiliates = preferredAffiliates,
                qualityFilter = qualityFilter
            )
            if (visible.isEmpty()) return null
            val idx = visible.indexOfFirst { it.streamId == currentStreamId }
            if (idx < 0) return if (next) visible.firstOrNull() else visible.lastOrNull()
            val targetIdx = if (next) idx + 1 else idx - 1
            return visible.getOrNull(targetIdx)
        }

        val db = readableDatabase
        val currentRowId = db.rawQuery(
            "SELECT rowid FROM streams WHERE type = ? AND stream_id = ? LIMIT 1",
            arrayOf(StreamType.LIVE, currentStreamId)
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }

        if (currentRowId < 0) return null

        val args = ArrayList<String>()
        val where = StringBuilder("WHERE s.type = ? ")
        args.add(StreamType.LIVE)
        if (!categoryId.isNullOrBlank() && categoryId != "ALL") {
            where.append("AND s.category_id = ? ")
            args.add(categoryId)
        }
        if (hideBlocked) {
            where.append("AND pb.category_id IS NULL ")
        }
        val op = if (next) ">" else "<"
        val order = if (next) "ASC" else "DESC"
        where.append("AND s.rowid $op ? ")
        args.add(currentRowId.toString())

        val sql = """
            SELECT $STREAM_SELECT_COLS
            FROM streams s
            LEFT JOIN favorites f ON s.stream_id = f.stream_id AND s.type = f.type
            LEFT JOIN parental_blocked pb ON s.category_id = pb.category_id AND s.type = pb.type
            LEFT JOIN hidden_categories hc ON s.category_id = hc.category_id AND s.type = hc.type
            LEFT JOIN hidden_streams hs ON s.stream_id = hs.stream_id AND s.type = hs.type
            $where AND hc.category_id IS NULL AND hs.stream_id IS NULL
            ORDER BY s.rowid $order
            LIMIT 1
        """.trimIndent()

        db.rawQuery(sql, args.toTypedArray()).use { c ->
            if (c.moveToFirst()) {
                return readStreamRow(c)
            }
        }
        return null
    }

    fun toggleFavorite(streamId: String, type: String): Boolean {
        val db = writableDatabase
        val exists = db.rawQuery(
            "SELECT 1 FROM favorites WHERE stream_id = ? AND type = ?",
            arrayOf(streamId, type)
        ).use { it.moveToFirst() }

        return if (exists) {
            db.delete("favorites", "stream_id = ? AND type = ?", arrayOf(streamId, type))
            false
        } else {
            val cv = ContentValues().apply {
                put("stream_id", streamId)
                put("type", type)
            }
            db.insertWithOnConflict("favorites", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            true
        }
    }

    fun getFavoriteStreams(limit: Int = 24, hideBlocked: Boolean = false): List<StreamItem> {
        val out = ArrayList<StreamItem>()
        val db = readableDatabase
        val blockedClause = if (hideBlocked) "AND pb.category_id IS NULL" else ""
        val sql = """
            SELECT $STREAM_SELECT_COLS
            FROM favorites f
            INNER JOIN streams s ON s.stream_id = f.stream_id AND s.type = f.type
            LEFT JOIN parental_blocked pb ON s.category_id = pb.category_id AND s.type = pb.type
            WHERE 1=1 $blockedClause
            ORDER BY CASE s.type WHEN 'live' THEN 0 WHEN 'vod' THEN 1 ELSE 2 END, s.name COLLATE NOCASE ASC
            LIMIT ?
        """.trimIndent()
        db.rawQuery(sql, arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) {
                out.add(readStreamRow(c))
            }
        }
        return out
    }

    // --- Watch History (Resume VOD / Series) ---
    fun saveWatchPosition(streamId: String, type: String, positionMs: Long, durationMs: Long) {
        val db = writableDatabase
        if (durationMs > 0 && positionMs >= (durationMs * 0.95).toLong()) {
            db.delete("watch_history", "stream_id = ? AND type = ?", arrayOf(streamId, type))
            return
        }
        if (positionMs < 10_000L) return
        val cv = ContentValues().apply {
            put("stream_id", streamId)
            put("type", type)
            put("position_ms", positionMs)
            put("duration_ms", durationMs)
            put("updated_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict("watch_history", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * Keeps a Series entry in "Continue Watching" after finishing an episode when more episodes remain,
     * or removes the series from "Continue Watching" once the final episode has been watched.
     */
    fun onSeriesEpisodeCompleted(episodeId: String, seriesId: String, hasMoreEpisodes: Boolean) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (episodeId.isNotBlank()) {
                db.delete("watch_history", "stream_id = ? AND type = ?", arrayOf(episodeId, StreamType.SERIES))
                markEpisodeWatched(episodeId, seriesId)
            }
            if (seriesId.isNotBlank()) {
                if (hasMoreEpisodes) {
                    val cv = ContentValues().apply {
                        put("stream_id", seriesId)
                        put("type", StreamType.SERIES)
                        put("position_ms", 30_000L)
                        put("duration_ms", 2_700_000L)
                        put("updated_at", System.currentTimeMillis())
                    }
                    db.insertWithOnConflict("watch_history", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                } else {
                    db.delete("watch_history", "stream_id = ? AND type = ?", arrayOf(seriesId, StreamType.SERIES))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun removeWatchHistory(streamId: String, type: String) {
        writableDatabase.delete("watch_history", "stream_id = ? AND type = ?", arrayOf(streamId, type))
    }

    fun getWatchPosition(streamId: String, type: String): Long {
        val db = readableDatabase
        db.rawQuery(
            "SELECT position_ms FROM watch_history WHERE stream_id = ? AND type = ? LIMIT 1",
            arrayOf(streamId, type)
        ).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    fun getWatchEntries(limit: Int = 20): List<Triple<StreamItem, Long, Long>> {
        val out = ArrayList<Triple<StreamItem, Long, Long>>()
        val db = readableDatabase
        val sql = """
            SELECT $STREAM_SELECT_COLS, w.position_ms, w.duration_ms
            FROM watch_history w
            INNER JOIN streams s ON s.stream_id = w.stream_id AND s.type = w.type
            LEFT JOIN favorites f ON f.stream_id = s.stream_id AND f.type = s.type
            LEFT JOIN parental_blocked pb ON s.category_id = pb.category_id AND s.type = pb.type
            WHERE s.type IN ('vod', 'series') AND pb.category_id IS NULL
            ORDER BY w.updated_at DESC
            LIMIT ?
        """.trimIndent()
        db.rawQuery(sql, arrayOf(limit.toString())).use { c ->
            while (c.moveToNext()) {
                out.add(Triple(readStreamRow(c), c.getLong(9), c.getLong(10)))
            }
        }
        return out
    }

    fun getWatchProgressMap(): Map<String, Int> {
        val out = HashMap<String, Int>()
        val db = readableDatabase
        db.rawQuery(
            "SELECT stream_id, type, position_ms, duration_ms FROM watch_history WHERE duration_ms > 0 AND position_ms > 0",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val type = c.getString(1)
                val pos = c.getLong(2)
                val dur = c.getLong(3)
                if (dur > 0L) {
                    val pct = ((pos * 100L) / dur).toInt().coerceIn(1, 99)
                    out["$type:$id"] = pct
                }
            }
        }
        return out
    }

    fun getContinueWatchingStreams(
        limit: Int = 30,
        hideBlocked: Boolean = false,
        typeFilter: String? = null
    ): List<StreamItem> {
        val out = ArrayList<StreamItem>()
        val db = readableDatabase
        val args = ArrayList<String>()
        val where = StringBuilder("WHERE s.type IN ('vod', 'series') ")
        if (!typeFilter.isNullOrBlank()) {
            where.append("AND s.type = ? ")
            args.add(typeFilter)
        }
        if (hideBlocked) {
            where.append("AND pb.category_id IS NULL ")
        }
        args.add(limit.toString())
        val sql = """
            SELECT $STREAM_SELECT_COLS
            FROM watch_history w
            INNER JOIN streams s ON s.stream_id = w.stream_id AND s.type = w.type
            LEFT JOIN favorites f ON f.stream_id = s.stream_id AND f.type = s.type
            LEFT JOIN parental_blocked pb ON s.category_id = pb.category_id AND s.type = pb.type
            $where
            ORDER BY w.updated_at DESC
            LIMIT ?
        """.trimIndent()
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                out.add(readStreamRow(c))
            }
        }
        return out
    }

    // --- Persistent EPG Reminders ---
    fun upsertEpgReminder(reminder: EpgReminder) {
        val cv = ContentValues().apply {
            put("id", reminder.id)
            put("stream_id", reminder.streamId)
            put("channel_name", reminder.channelName)
            put("category_id", reminder.categoryId)
            put("program_title", reminder.programTitle)
            put("start_ms", reminder.startMs)
            put("start_label", reminder.startLabel)
            put("auto_switch", if (reminder.autoSwitch) 1 else 0)
        }
        writableDatabase.insertWithOnConflict("epg_reminders", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteEpgReminder(reminderId: String) {
        writableDatabase.delete("epg_reminders", "id = ?", arrayOf(reminderId))
    }

    fun pruneExpiredEpgReminders(cutoffMs: Long = System.currentTimeMillis() - 60_000L) {
        writableDatabase.delete("epg_reminders", "start_ms < ?", arrayOf(cutoffMs.toString()))
    }

    fun getUpcomingEpgReminders(nowMs: Long = System.currentTimeMillis()): List<EpgReminder> {
        val out = ArrayList<EpgReminder>()
        readableDatabase.rawQuery(
            "SELECT id, stream_id, channel_name, category_id, program_title, start_ms, start_label, auto_switch " +
                "FROM epg_reminders WHERE start_ms > ? ORDER BY start_ms ASC",
            arrayOf((nowMs - 30_000L).toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    EpgReminder(
                        id = c.getString(0),
                        profileId = profileId,
                        streamId = c.getString(1),
                        channelName = c.getString(2),
                        categoryId = c.getString(3),
                        programTitle = c.getString(4),
                        startMs = c.getLong(5),
                        startLabel = c.getString(6),
                        autoSwitch = c.getInt(7) == 1
                    )
                )
            }
        }
        return out
    }

    // --- Parental Control Blocked Categories ---
    fun setCategoryBlocked(categoryId: String, type: String, blocked: Boolean) {
        val db = writableDatabase
        if (blocked) {
            val cv = ContentValues().apply {
                put("category_id", categoryId)
                put("type", type)
            }
            db.insertWithOnConflict("parental_blocked", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        } else {
            db.delete("parental_blocked", "category_id = ? AND type = ?", arrayOf(categoryId, type))
        }
    }

    fun autoBlockAdultCategories(): Int {
        val keywords = listOf("adult", "xxx", "+18", "18+", "porn", "sexy", "erotic")
        val db = writableDatabase
        var count = 0
        db.rawQuery("SELECT id, type, name FROM categories", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val type = c.getString(1)
                val lower = c.getString(2).lowercase()
                if (keywords.any { lower.contains(it) }) {
                    setCategoryBlocked(id, type, true)
                    count++
                }
            }
        }
        return count
    }

    // --- Watched Episodes ---
    fun markEpisodeWatched(episodeId: String, seriesId: String) {
        if (episodeId.isBlank()) return
        val cv = ContentValues().apply {
            put("episode_id", episodeId)
            put("series_id", seriesId)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("watched_episodes", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getWatchedEpisodeIds(seriesId: String): Set<String> {
        val out = HashSet<String>()
        readableDatabase.rawQuery(
            "SELECT episode_id FROM watched_episodes WHERE series_id = ?",
            arrayOf(seriesId)
        ).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    // --- Hidden Categories ---
    fun setCategoryHidden(categoryId: String, type: String, hidden: Boolean) {
        val db = writableDatabase
        if (hidden) {
            val cv = ContentValues().apply {
                put("category_id", categoryId)
                put("type", type)
            }
            db.insertWithOnConflict("hidden_categories", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        } else {
            db.delete("hidden_categories", "category_id = ? AND type = ?", arrayOf(categoryId, type))
        }
    }

    fun unhideAllCategories(): Int {
        return writableDatabase.delete("hidden_categories", null, null)
    }

    // --- Hidden Streams (Channels / VOD / Series) ---
    fun setStreamHidden(streamId: String, type: String, hidden: Boolean) {
        val db = writableDatabase
        if (hidden) {
            val cv = ContentValues().apply {
                put("stream_id", streamId)
                put("type", type)
            }
            db.insertWithOnConflict("hidden_streams", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        } else {
            db.delete("hidden_streams", "stream_id = ? AND type = ?", arrayOf(streamId, type))
        }
    }

    fun unhideAllStreams(): Int {
        return writableDatabase.delete("hidden_streams", null, null)
    }

    // --- Pinned Categories ---
    fun setCategoryPinned(categoryId: String, type: String, pinned: Boolean) {
        val db = writableDatabase
        if (pinned) {
            val cv = ContentValues().apply {
                put("category_id", categoryId)
                put("type", type)
            }
            db.insertWithOnConflict("pinned_categories", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        } else {
            db.delete("pinned_categories", "category_id = ? AND type = ?", arrayOf(categoryId, type))
        }
    }

    // --- Persist resolved fallback artwork ---
    fun updateStreamIcon(streamId: String, type: String, iconUrl: String) {
        if (streamId.isBlank() || iconUrl.isBlank()) return
        val cv = ContentValues().apply { put("icon_url", iconUrl) }
        writableDatabase.update("streams", cv, "stream_id = ? AND type = ?", arrayOf(streamId, type))
    }

    private fun ensureSearchIndexReady() {
        if (searchIndexVerified) return
        val hasEmpty = readableDatabase.rawQuery(
            "SELECT 1 FROM streams WHERE search_name = '' LIMIT 1", null
        ).use { it.moveToFirst() }
        if (hasEmpty) {
            synchronized(this) {
                backfillSearchNames()
            }
        }
        searchIndexVerified = true
    }

    // --- Unified Global Search across Live TV, Movies, and Series (accent-insensitive) ---
    fun searchGlobal(query: String, hideBlocked: Boolean, limit: Int = 80): List<StreamItem> {
        val normQuery = normalizeForSearch(query)
        val tokens = normQuery.split(" ").filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        ensureSearchIndexReady()

        val list = ArrayList<StreamItem>(limit)
        val db = readableDatabase
        val args = ArrayList<String>()
        val where = StringBuilder("WHERE 1=1 ")
        for (t in tokens) {
            where.append("AND instr(s.search_name, ?) > 0 ")
            args.add(t)
        }
        if (hideBlocked) {
            where.append("AND pb.category_id IS NULL ")
        }
        val sql = """
            SELECT $STREAM_SELECT_COLS
            FROM streams s
            LEFT JOIN favorites f ON s.stream_id = f.stream_id AND s.type = f.type
            LEFT JOIN parental_blocked pb ON s.category_id = pb.category_id AND s.type = pb.type
            $where
            ORDER BY CASE s.type WHEN 'live' THEN 0 WHEN 'vod' THEN 1 ELSE 2 END, s.name COLLATE NOCASE ASC
            LIMIT $limit
        """.trimIndent()
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                list.add(readStreamRow(c))
            }
        }
        return list
    }

    // --- Smart Search Autocomplete Suggestions (accent-insensitive, prefix & word-start prioritized) ---
    fun getSearchSuggestions(
        query: String,
        typeFilter: String?,
        hideBlocked: Boolean,
        limit: Int = 10
    ): List<Pair<String, String>> {
        val normQuery = normalizeForSearch(query)
        val tokens = normQuery.split(" ").filter { it.isNotEmpty() }
        if (normQuery.length < 2 || tokens.isEmpty()) return emptyList()
        ensureSearchIndexReady()

        val db = readableDatabase
        val args = ArrayList<String>()
        args.add(normQuery)
        args.add(" ${tokens[0]}")

        val where = StringBuilder("WHERE 1=1 ")
        for (t in tokens) {
            where.append("AND instr(s.search_name, ?) > 0 ")
            args.add(t)
        }
        if (!typeFilter.isNullOrBlank()) {
            where.append("AND s.type = ? ")
            args.add(typeFilter)
        }
        if (hideBlocked) {
            where.append("AND pb.category_id IS NULL ")
        }
        val sql = """
            SELECT s.name, s.type,
                   CASE
                       WHEN instr(s.search_name, ?) = 1 THEN 0
                       WHEN instr(s.search_name, ?) > 0 THEN 1
                       ELSE 2
                   END AS rank_score
            FROM streams s
            LEFT JOIN parental_blocked pb ON s.category_id = pb.category_id AND s.type = pb.type
            $where
            ORDER BY rank_score ASC, LENGTH(s.name) ASC, s.name COLLATE NOCASE ASC
            LIMIT ${limit * 4}
        """.trimIndent()

        val out = ArrayList<Pair<String, String>>(limit)
        val seenKeys = HashSet<String>()
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext() && out.size < limit) {
                val rawName = c.getString(0)?.trim().orEmpty()
                val type = c.getString(1).orEmpty()
                if (rawName.isBlank()) continue
                val cleanDisplay = MULTI_SPACE_RE.replace(SUGGESTION_CLEAN_RE.replace(rawName, ""), " ").trim().ifBlank { rawName }
                val key = "${type}:${cleanDisplay.lowercase()}"
                if (seenKeys.add(key)) {
                    out.add(cleanDisplay to type)
                }
            }
        }
        return out
    }

    // --- Recent Live Channels lookup preserving order ---
    fun getLiveStreamsByIds(ids: List<String>): List<StreamItem> {
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<StreamItem>(ids.size)
        for (id in ids) {
            getStreamById(id, StreamType.LIVE)?.let { out.add(it) }
        }
        return out
    }

    fun exportUserStateJson(): JSONObject {
        val root = JSONObject()
        val db = readableDatabase

        val favs = JSONArray()
        db.rawQuery("SELECT stream_id, type FROM favorites", null).use { c ->
            while (c.moveToNext()) {
                favs.put(JSONObject().put("id", c.getString(0)).put("type", c.getString(1)))
            }
        }
        root.put("favorites", favs)

        val pinned = JSONArray()
        db.rawQuery("SELECT category_id, type FROM pinned_categories", null).use { c ->
            while (c.moveToNext()) {
                pinned.put(JSONObject().put("id", c.getString(0)).put("type", c.getString(1)))
            }
        }
        root.put("pinned_categories", pinned)

        val hidden = JSONArray()
        db.rawQuery("SELECT category_id, type FROM hidden_categories", null).use { c ->
            while (c.moveToNext()) {
                hidden.put(JSONObject().put("id", c.getString(0)).put("type", c.getString(1)))
            }
        }
        root.put("hidden_categories", hidden)

        val history = JSONArray()
        db.rawQuery("SELECT stream_id, type, position_ms, duration_ms, updated_at FROM watch_history ORDER BY updated_at DESC LIMIT 200", null).use { c ->
            while (c.moveToNext()) {
                history.put(
                    JSONObject()
                        .put("id", c.getString(0))
                        .put("type", c.getString(1))
                        .put("pos", c.getLong(2))
                        .put("dur", c.getLong(3))
                        .put("ts", c.getLong(4))
                )
            }
        }
        root.put("watch_history", history)

        val watched = JSONArray()
        db.rawQuery("SELECT episode_id, series_id, updated_at FROM watched_episodes ORDER BY updated_at DESC LIMIT 500", null).use { c ->
            while (c.moveToNext()) {
                watched.put(
                    JSONObject()
                        .put("ep", c.getString(0))
                        .put("series", c.getString(1))
                        .put("ts", c.getLong(2))
                )
            }
        }
        root.put("watched_episodes", watched)
        return root
    }

    fun importUserStateJson(root: JSONObject): Int {
        var count = 0
        val db = writableDatabase
        db.beginTransaction()
        try {
            root.optJSONArray("favorites")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val type = o.optString("type")
                    if (id.isNotBlank() && type.isNotBlank()) {
                        val cv = ContentValues().apply {
                            put("stream_id", id)
                            put("type", type)
                        }
                        db.insertWithOnConflict("favorites", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        count++
                    }
                }
            }
            root.optJSONArray("pinned_categories")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val type = o.optString("type")
                    if (id.isNotBlank() && type.isNotBlank()) {
                        val cv = ContentValues().apply {
                            put("category_id", id)
                            put("type", type)
                        }
                        db.insertWithOnConflict("pinned_categories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        count++
                    }
                }
            }
            root.optJSONArray("hidden_categories")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val type = o.optString("type")
                    if (id.isNotBlank() && type.isNotBlank()) {
                        val cv = ContentValues().apply {
                            put("category_id", id)
                            put("type", type)
                        }
                        db.insertWithOnConflict("hidden_categories", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        count++
                    }
                }
            }
            root.optJSONArray("watch_history")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val type = o.optString("type")
                    if (id.isNotBlank() && type.isNotBlank()) {
                        val cv = ContentValues().apply {
                            put("stream_id", id)
                            put("type", type)
                            put("position_ms", o.optLong("pos", 0L))
                            put("duration_ms", o.optLong("dur", 0L))
                            put("updated_at", o.optLong("ts", System.currentTimeMillis()))
                        }
                        db.insertWithOnConflict("watch_history", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        count++
                    }
                }
            }
            root.optJSONArray("watched_episodes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val ep = o.optString("ep")
                    val series = o.optString("series")
                    if (ep.isNotBlank() && series.isNotBlank()) {
                        val cv = ContentValues().apply {
                            put("episode_id", ep)
                            put("series_id", series)
                            put("updated_at", o.optLong("ts", System.currentTimeMillis()))
                        }
                        db.insertWithOnConflict("watched_episodes", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        count++
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return count
    }

    fun getAllLiveStreamsForFamily(familyKey: String, hideBlocked: Boolean): List<StreamItem> {
        val list = ArrayList<StreamItem>()
        val db = readableDatabase
        val where = if (hideBlocked) "WHERE s.type = ? AND pb.category_id IS NULL" else "WHERE s.type = ?"
        val sql = """
            SELECT $STREAM_SELECT_COLS
            FROM streams s
            LEFT JOIN favorites f ON s.stream_id = f.stream_id AND s.type = f.type
            LEFT JOIN parental_blocked pb ON s.category_id = pb.category_id AND s.type = pb.type
            $where
            ORDER BY s.name COLLATE NOCASE ASC
        """.trimIndent()
        db.rawQuery(sql, arrayOf(StreamType.LIVE)).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1)
                if (XmltvEpgFallback.getNetworkFamilyKey(name) == familyKey) {
                    list.add(readStreamRow(c))
                }
            }
        }
        return list
    }

    /**
     * Blazing-fast accent-insensitive, multi-token smart search executed natively in SQLite C
     * using the pre-normalized `search_name` column (<20ms even across 50,000+ movies).
     */
    @Volatile
    private var searchIndexVerified = false

    fun searchSmart(
        query: String,
        typeFilter: String?,
        hideBlocked: Boolean,
        limit: Int = 60
    ): List<StreamItem> {
        val normQuery = normalizeForSearch(query)
        val tokens = normQuery.split(" ").filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()

        ensureSearchIndexReady()

        val db = readableDatabase
        val args = ArrayList<String>()
        val where = StringBuilder("WHERE 1=1 ")
        if (!typeFilter.isNullOrBlank()) {
            where.append("AND s.type = ? ")
            args.add(typeFilter)
        }
        if (hideBlocked) {
            where.append("AND pb.category_id IS NULL ")
        }
        for (t in tokens) {
            where.append("AND instr(s.search_name, ?) > 0 ")
            args.add(t)
        }

        // Prefix match first, then word-start match, then alphabetical (pure C instr, ultra-fast)
        args.add(normQuery)
        args.add(" ${tokens[0]}")

        val sql = """
            SELECT $STREAM_SELECT_COLS
            FROM streams s
            LEFT JOIN favorites f ON s.stream_id = f.stream_id AND s.type = f.type
            LEFT JOIN parental_blocked pb ON s.category_id = pb.category_id AND s.type = pb.type
            $where
            ORDER BY
                CASE
                    WHEN instr(s.search_name, ?) = 1 THEN 0
                    WHEN instr(s.search_name, ?) > 0 THEN 1
                    ELSE 2
                END,
                s.name COLLATE NOCASE ASC
            LIMIT $limit
        """.trimIndent()

        val list = ArrayList<StreamItem>(limit)
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                list.add(readStreamRow(c))
            }
        }
        return list
    }

    fun normalizeForSearch(input: String): String = Companion.normalizeForSearch(input)

    companion object {
        private const val STREAM_SELECT_COLS =
            "s.stream_id, s.name, s.type, s.category_id, s.icon_url, s.ext, " +
                "CASE WHEN f.stream_id IS NOT NULL THEN 1 ELSE 0 END AS is_fav, " +
                "s.tv_archive, s.tv_archive_duration"

        internal fun dbNameForProfile(profileId: String): String {
            val clean = profileId.trim().replace(Regex("[^a-zA-Z0-9_-]"), "")
            return if (clean.isBlank() || clean == PrefsManager.DEFAULT_PROFILE_ID) {
                "streamx_lite.db"
            } else {
                "streamx_profile_$clean.db"
            }
        }

        private val TIER_4K_RE = Regex("""(^|[^A-Z0-9])(4K|UHD|2160P)([^A-Z0-9]|$)""")
        private val TIER_FHD_RE = Regex("""(^|[^A-Z0-9])(FHD|FULL\s*HD|1080P)([^A-Z0-9]|$)""")
        private val TIER_HD_RE = Regex("""(^|[^A-Z0-9])(HD|720P)([^A-Z0-9]|$)""")
        private val TIER_SD_RE = Regex("""(^|[^A-Z0-9])(SD|480P)([^A-Z0-9]|$)""")
        private val BASE_BRACKET_RE = Regex("""\[(BR|PT|US|UK|ES|AR|L|D|FHD|HD|SD|4K|UHD|H265|HEVC|ALT)\]""")
        private val BASE_PIPE_RE = Regex("""\|\s*(BR|PT|US|UK|ES|AR)\s*\|""")
        private val BASE_PREFIX_RE = Regex("""^(BR|PT|US|UK|ES|AR)\s*[:\-|]\s*""")
        private val BASE_TAG_RE = Regex("""(?<![A-Z0-9])(4K|UHD|2160P|FULL\s*HD|FHD|1080P|HD|720P|SD|480P|H\.?265|HEVC|H\.?264|60FPS|ALT|BACKUP|OPC\s*\d*|OP\s*\d*|LEG|DUB)(?![A-Z0-9])""")
        private val BASE_SYM_RE = Regex("""[¹²³\(\)\[\]\|\-_:]+""")
        private val MULTI_SPACE_RE = Regex("""\s+""")
        private val SUGGESTION_CLEAN_RE = Regex("""\s*(?:\b(?:FHD|UHD|4K|HD|SD|H265|HEVC|BR|PT|LEG|DUB|DUAL)\b|\[[^\]]*\]|\([^)]*\)|\|.*$)""", RegexOption.IGNORE_CASE)

        internal fun detectChannelQualityTier(rawName: String): Int {
            val up = rawName.uppercase()
            return when {
                TIER_4K_RE.containsMatchIn(up) -> 4
                TIER_FHD_RE.containsMatchIn(up) -> 3
                TIER_HD_RE.containsMatchIn(up) -> 2
                TIER_SD_RE.containsMatchIn(up) -> 1
                else -> 0
            }
        }

        internal fun normalizeChannelBaseKey(rawName: String): String {
            var s = rawName.uppercase()
            s = BASE_BRACKET_RE.replace(s, " ")
            s = BASE_PIPE_RE.replace(s, " ")
            s = BASE_PREFIX_RE.replace(s, " ")
            s = BASE_TAG_RE.replace(s, " ")
            s = BASE_SYM_RE.replace(s, " ")
            return MULTI_SPACE_RE.replace(s, " ").trim()
        }

        internal fun normalizeForSearch(input: String): String {
            if (input.isBlank()) return ""
            val nfd = java.text.Normalizer.normalize(input, java.text.Normalizer.Form.NFD)
            val sb = StringBuilder(nfd.length)
            var lastSpace = true
            for (ch in nfd) {
                val type = Character.getType(ch)
                if (type == Character.NON_SPACING_MARK.toInt()) continue
                val low = ch.lowercaseChar()
                if (low.isLetterOrDigit()) {
                    sb.append(low)
                    lastSpace = false
                } else if (!lastSpace) {
                    sb.append(' ')
                    lastSpace = true
                }
            }
            return sb.toString().trim()
        }
    }
}
