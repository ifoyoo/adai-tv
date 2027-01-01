package com.adai.tv.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.adai.tv.BuildConfig

class LocalStore(context: Context) {

    companion object {
        val DEFAULT_CONFIG_URL: String = BuildConfig.DEFAULT_CONFIG_URL
        private const val PREFS_NAME = "adai_tv_prefs"
        private const val KEY_CONFIG_URL = "config_url"
        private const val KEY_ACTIVE_SITE = "active_site"
        private const val KEY_DECODE_SW = "decode_sw"
        private const val KEY_ASPECT_MODE = "aspect_mode"
        private const val KEY_PLAY_SPEED = "play_speed"
        private const val KEY_LAST_LIVE_SRC = "last_live_src"
        private const val KEY_LAST_LIVE_CH = "last_live_ch"
        private const val KEY_SKIP_INTRO_SEC = "skip_intro_sec"
        private const val KEY_AD_FILTER = "ad_filter_enabled"
        private const val KEY_UI_SCALE = "ui_scale"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val dbHelper = DbHelper(context.applicationContext)

    var adFilterEnabled: Boolean
        get() = prefs.getBoolean(KEY_AD_FILTER, true)
        set(value) = prefs.edit().putBoolean(KEY_AD_FILTER, value).apply()

    var skipIntroSec: Int
        get() = prefs.getInt(KEY_SKIP_INTRO_SEC, 0)
        set(value) = prefs.edit().putInt(KEY_SKIP_INTRO_SEC, value.coerceIn(0, 300)).apply()

    var configUrl: String
        get() = prefs.getString(KEY_CONFIG_URL, DEFAULT_CONFIG_URL)?.trim().orEmpty()
            .ifEmpty { DEFAULT_CONFIG_URL }
        set(value) = prefs.edit().putString(KEY_CONFIG_URL, value.trim().ifEmpty { DEFAULT_CONFIG_URL }).apply()

    var activeSiteKey: String
        get() = prefs.getString(KEY_ACTIVE_SITE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTIVE_SITE, value).apply()

    // 0=标准, 1=大, 2=特大
    var uiScale: Int
        get() = prefs.getInt(KEY_UI_SCALE, 0).coerceIn(0, 2)
        set(value) = prefs.edit().putInt(KEY_UI_SCALE, value.coerceIn(0, 2)).apply()

    var preferSoftwareDecode: Boolean
        get() = prefs.getBoolean(KEY_DECODE_SW, false)
        set(value) = prefs.edit().putBoolean(KEY_DECODE_SW, value).apply()

    // 0=自适应, 1=铺满, 2=16:9, 3=4:3
    var aspectMode: Int
        get() = prefs.getInt(KEY_ASPECT_MODE, 0)
        set(value) = prefs.edit().putInt(KEY_ASPECT_MODE, value).apply()

    var playSpeed: Float
        get() = prefs.getFloat(KEY_PLAY_SPEED, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_PLAY_SPEED, value).apply()

    var lastLiveSourceIndex: Int
        get() = prefs.getInt(KEY_LAST_LIVE_SRC, 0)
        set(value) = prefs.edit().putInt(KEY_LAST_LIVE_SRC, value).apply()

    var lastLiveChannelName: String
        get() = prefs.getString(KEY_LAST_LIVE_CH, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_LIVE_CH, value).apply()

    fun saveHistory(entry: HistoryEntry) {
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("site_key", entry.siteKey)
            put("vod_id", entry.vodId)
            put("vod_name", entry.vodName)
            put("vod_pic", entry.vodPic)
            put("vod_remarks", entry.vodRemarks)
            put("route_name", entry.routeName)
            put("ep_index", entry.epIndex)
            put("ep_name", entry.epName)
            put("position_ms", entry.positionMs)
            put("duration_ms", entry.durationMs)
            put("updated_at", entry.updatedAt)
        }
        db.insertWithOnConflict("history", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        db.execSQL(
            "DELETE FROM history WHERE rowid NOT IN (SELECT rowid FROM history ORDER BY updated_at DESC LIMIT 80)"
        )
    }

    fun getHistory(siteKey: String, vodId: String): HistoryEntry? {
        val db = dbHelper.readableDatabase
        db.rawQuery(
            "SELECT site_key,vod_id,vod_name,vod_pic,vod_remarks,route_name,ep_index,ep_name,position_ms,duration_ms,updated_at " +
                "FROM history WHERE site_key=? AND vod_id=? LIMIT 1",
            arrayOf(siteKey, vodId)
        ).use { c ->
            if (!c.moveToFirst()) return null
            return HistoryEntry(
                siteKey = c.getString(0),
                vodId = c.getString(1),
                vodName = c.getString(2),
                vodPic = c.getString(3),
                vodRemarks = c.getString(4),
                routeName = c.getString(5),
                epIndex = c.getInt(6),
                epName = c.getString(7),
                positionMs = c.getLong(8),
                durationMs = c.getLong(9),
                updatedAt = c.getLong(10)
            )
        }
    }

    fun listHistory(limit: Int = 60): List<HistoryEntry> {
        val out = ArrayList<HistoryEntry>()
        val db = dbHelper.readableDatabase
        db.rawQuery(
            "SELECT site_key,vod_id,vod_name,vod_pic,vod_remarks,route_name,ep_index,ep_name,position_ms,duration_ms,updated_at " +
                "FROM history ORDER BY updated_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    HistoryEntry(
                        c.getString(0), c.getString(1), c.getString(2), c.getString(3),
                        c.getString(4), c.getString(5), c.getInt(6), c.getString(7),
                        c.getLong(8), c.getLong(9), c.getLong(10)
                    )
                )
            }
        }
        return out
    }

    fun clearHistory() {
        dbHelper.writableDatabase.delete("history", null, null)
    }

    fun isFavorite(siteKey: String, vodId: String): Boolean {
        val db = dbHelper.readableDatabase
        db.rawQuery(
            "SELECT 1 FROM favorites WHERE site_key=? AND vod_id=? LIMIT 1",
            arrayOf(siteKey, vodId)
        ).use { c -> return c.moveToFirst() }
    }

    fun toggleFavorite(entry: FavoriteEntry): Boolean {
        val db = dbHelper.writableDatabase
        if (isFavorite(entry.siteKey, entry.vodId)) {
            db.delete("favorites", "site_key=? AND vod_id=?", arrayOf(entry.siteKey, entry.vodId))
            return false
        }
        val cv = ContentValues().apply {
            put("site_key", entry.siteKey)
            put("vod_id", entry.vodId)
            put("vod_name", entry.vodName)
            put("vod_pic", entry.vodPic)
            put("vod_remarks", entry.vodRemarks)
            put("created_at", entry.createdAt)
        }
        db.insertWithOnConflict("favorites", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        return true
    }

    fun listFavorites(limit: Int = 100): List<FavoriteEntry> {
        val out = ArrayList<FavoriteEntry>()
        val db = dbHelper.readableDatabase
        db.rawQuery(
            "SELECT site_key,vod_id,vod_name,vod_pic,vod_remarks,created_at FROM favorites ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    FavoriteEntry(
                        c.getString(0), c.getString(1), c.getString(2),
                        c.getString(3), c.getString(4), c.getLong(5)
                    )
                )
            }
        }
        return out
    }

    fun clearFavorites() {
        dbHelper.writableDatabase.delete("favorites", null, null)
    }

    fun addSearchHistory(keyword: String) {
        val k = keyword.trim()
        if (k.isEmpty()) return
        val db = dbHelper.writableDatabase
        val cv = ContentValues().apply {
            put("keyword", k)
            put("updated_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict("search_history", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        db.execSQL(
            "DELETE FROM search_history WHERE keyword NOT IN (SELECT keyword FROM search_history ORDER BY updated_at DESC LIMIT 24)"
        )
    }

    fun listSearchHistory(): List<String> {
        val out = ArrayList<String>()
        dbHelper.readableDatabase.rawQuery(
            "SELECT keyword FROM search_history ORDER BY updated_at DESC LIMIT 16", null
        ).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    fun clearSearchHistory() {
        dbHelper.writableDatabase.delete("search_history", null, null)
    }

    private class DbHelper(context: Context) : SQLiteOpenHelper(context, "adai_local.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE history (
                    site_key TEXT NOT NULL,
                    vod_id TEXT NOT NULL,
                    vod_name TEXT NOT NULL,
                    vod_pic TEXT DEFAULT '',
                    vod_remarks TEXT DEFAULT '',
                    route_name TEXT DEFAULT '',
                    ep_index INTEGER DEFAULT 0,
                    ep_name TEXT DEFAULT '',
                    position_ms INTEGER DEFAULT 0,
                    duration_ms INTEGER DEFAULT 0,
                    updated_at INTEGER NOT NULL,
                    PRIMARY KEY (site_key, vod_id)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE favorites (
                    site_key TEXT NOT NULL,
                    vod_id TEXT NOT NULL,
                    vod_name TEXT NOT NULL,
                    vod_pic TEXT DEFAULT '',
                    vod_remarks TEXT DEFAULT '',
                    created_at INTEGER NOT NULL,
                    PRIMARY KEY (site_key, vod_id)
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE search_history (
                    keyword TEXT PRIMARY KEY,
                    updated_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }
}
