package com.streamx.lite.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.streamx.lite.model.CategoryItem
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType

class IptvDatabase(context: Context) : SQLiteOpenHelper(context, "streamx_lite.db", null, 1) {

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
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS categories")
        db.execSQL("DROP TABLE IF EXISTS streams")
        db.execSQL("DROP TABLE IF EXISTS favorites")
        onCreate(db)
    }

    fun clearCatalog() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("categories", null, null)
            db.delete("streams", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun hasData(): Boolean {
        val db = readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM streams LIMIT 1", null).use { c ->
            return c.moveToFirst() && c.getInt(0) > 0
        }
    }

    fun getCategories(type: String): List<CategoryItem> {
        val list = ArrayList<CategoryItem>()
        val db = readableDatabase
        val sql = """
            SELECT c.id, c.name, COUNT(s.stream_id) AS cnt
            FROM categories c
            LEFT JOIN streams s ON s.type = c.type AND s.category_id = c.id
            WHERE c.type = ?
            GROUP BY c.id, c.name
            ORDER BY c.name ASC
        """.trimIndent()
        db.rawQuery(sql, arrayOf(type)).use { c ->
            while (c.moveToNext()) {
                list.add(CategoryItem(c.getString(0), c.getString(1), type, c.getInt(2)))
            }
        }
        return list
    }

    fun getStreamsPaged(
        type: String,
        categoryId: String?,
        query: String,
        favoritesOnly: Boolean,
        limit: Int,
        offset: Int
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
            if (!categoryId.isNullOrEmpty() && categoryId != "ALL") {
                where.append("AND s.category_id = ? ")
                args.add(categoryId)
            }
        }

        if (query.isNotBlank()) {
            where.append("AND s.name LIKE ? ")
            args.add("%${query.trim()}%")
        }

        val sql = """
            SELECT s.stream_id, s.name, s.type, s.category_id, s.icon_url, s.ext,
                   CASE WHEN f.stream_id IS NOT NULL THEN 1 ELSE 0 END AS is_fav
            FROM streams s
            LEFT JOIN favorites f ON s.stream_id = f.stream_id AND s.type = f.type
            $where
            ORDER BY s.rowid ASC
            LIMIT $limit OFFSET $offset
        """.trimIndent()

        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                list.add(
                    StreamItem(
                        streamId = c.getString(0),
                        name = c.getString(1),
                        type = c.getString(2),
                        categoryId = c.getString(3),
                        iconUrl = c.getString(4),
                        containerExtension = c.getString(5),
                        isFavorite = c.getInt(6) == 1
                    )
                )
            }
        }
        return list
    }

    fun getAdjacentLiveStream(currentStreamId: String, categoryId: String?, next: Boolean): StreamItem? {
        val db = readableDatabase
        val currentRowId = db.rawQuery(
            "SELECT rowid FROM streams WHERE type = ? AND stream_id = ? LIMIT 1",
            arrayOf(StreamType.LIVE, currentStreamId)
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }

        if (currentRowId < 0) return null

        val args = ArrayList<String>()
        val where = StringBuilder("WHERE type = ? ")
        args.add(StreamType.LIVE)
        if (!categoryId.isNullOrBlank() && categoryId != "ALL") {
            where.append("AND category_id = ? ")
            args.add(categoryId)
        }
        val op = if (next) ">" else "<"
        val order = if (next) "ASC" else "DESC"
        where.append("AND rowid $op ? ")
        args.add(currentRowId.toString())

        val sql = """
            SELECT stream_id, name, type, category_id, icon_url, ext
            FROM streams
            $where
            ORDER BY rowid $order
            LIMIT 1
        """.trimIndent()

        db.rawQuery(sql, args.toTypedArray()).use { c ->
            if (c.moveToFirst()) {
                return StreamItem(
                    streamId = c.getString(0),
                    name = c.getString(1),
                    type = c.getString(2),
                    categoryId = c.getString(3),
                    iconUrl = c.getString(4),
                    containerExtension = c.getString(5)
                )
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
}
