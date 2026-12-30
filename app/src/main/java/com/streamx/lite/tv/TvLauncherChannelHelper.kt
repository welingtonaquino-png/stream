package com.streamx.lite.tv

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import com.streamx.lite.ui.DeviceUtils
import kotlinx.coroutines.launch

/**
 * Integrates Welington IPTV Player with the Android TV Home Screen Launcher (API 26+):
 * 1. Publishes in-progress Movies & Series directly to the system "Watch Next" (Continuar Assistindo) row.
 * 2. Publishes a dedicated preview channel ("Favoritos & Continuar") on the Android TV home screen.
 * Safely guarded for minSdk 21 and non-TV devices (zero external AAR bloat).
 */
object TvLauncherChannelHelper {

    const val DEEP_LINK_SCHEME = "streamxlite"
    const val DEEP_LINK_HOST = "play"

    fun buildPlayDeepLinkUri(item: StreamItem, profileId: String): Uri =
        Uri.Builder()
            .scheme(DEEP_LINK_SCHEME)
            .authority(DEEP_LINK_HOST)
            .appendQueryParameter("type", item.type)
            .appendQueryParameter("id", item.streamId)
            .appendQueryParameter("title", item.name)
            .appendQueryParameter("cat", item.categoryId)
            .appendQueryParameter("ext", item.containerExtension)
            .appendQueryParameter("icon", item.iconUrl)
            .appendQueryParameter("profile", profileId)
            .build()

    fun syncAsync(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val appCtx = context.applicationContext
        if (!DeviceUtils.isTv(appCtx)) return
        val app = appCtx as? StreamXApp ?: return
        app.ioScope.launch {
            try {
                syncHomeRowsApi26(app)
            } catch (_: Throwable) {
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun syncHomeRowsApi26(app: StreamXApp) {
        val prefs = PrefsManager(app)
        val resolver = app.contentResolver
        val watchNextUri = Uri.parse("content://android.media.tv/watch_next_program")
        val previewProgUri = Uri.parse("content://android.media.tv/preview_program")

        if (!prefs.isTvLauncherIntegrationEnabled()) {
            try { resolver.delete(watchNextUri, null, null) } catch (_: Throwable) {}
            val savedCh = prefs.getTvLauncherChannelId()
            if (savedCh > 0L) {
                try {
                    resolver.delete(TvContract.buildChannelUri(savedCh), null, null)
                } catch (_: Throwable) {}
                prefs.setTvLauncherChannelId(-1L)
            }
            return
        }

        val db = app.database
        val profileId = prefs.getActiveProfileId()
        val hideBlocked = prefs.hasParentalPin()

        // 1. Sync "Watch Next" row with in-progress Movies & Series
        val watchEntries = db.getWatchEntries(limit = 12)
        try {
            resolver.delete(watchNextUri, null, null)
        } catch (_: Throwable) {
        }
        val nowMs = System.currentTimeMillis()
        for ((item, posMs, durMs) in watchEntries) {
            try {
                val deepUri = buildPlayDeepLinkUri(item, profileId)
                val launchIntent = Intent(Intent.ACTION_VIEW, deepUri).apply {
                    setPackage(app.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val progType = if (item.type == StreamType.SERIES) {
                    TvContract.PreviewPrograms.TYPE_TV_SERIES
                } else {
                    TvContract.PreviewPrograms.TYPE_MOVIE
                }
                val cv = ContentValues().apply {
                    put(TvContract.WatchNextPrograms.COLUMN_TYPE, progType)
                    put(TvContract.WatchNextPrograms.COLUMN_WATCH_NEXT_TYPE, TvContract.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                    put(TvContract.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, nowMs)
                    put(TvContract.WatchNextPrograms.COLUMN_TITLE, item.name)
                    put(TvContract.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID, "${profileId}:${item.type}:${item.streamId}")
                    put(TvContract.WatchNextPrograms.COLUMN_INTENT_URI, launchIntent.toUri(Intent.URI_INTENT_SCHEME))
                    if (item.iconUrl.startsWith("http")) {
                        put(TvContract.WatchNextPrograms.COLUMN_POSTER_ART_URI, item.iconUrl)
                        put(TvContract.WatchNextPrograms.COLUMN_POSTER_ART_ASPECT_RATIO, TvContract.PreviewPrograms.ASPECT_RATIO_2_3)
                    }
                    if (durMs > 0L && posMs > 0L) {
                        put(TvContract.WatchNextPrograms.COLUMN_DURATION_MILLIS, durMs.toInt())
                        put(TvContract.WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, posMs.toInt())
                    }
                }
                resolver.insert(watchNextUri, cv)
            } catch (_: Throwable) {
            }
        }

        // 2. Ensure Preview Channel ("Favoritos & Continuar") exists and populate cards
        val channelId = ensurePreviewChannel(app, prefs)
        if (channelId <= 0L) return

        try {
            resolver.delete(previewProgUri, "${TvContract.PreviewPrograms.COLUMN_CHANNEL_ID} = ?", arrayOf(channelId.toString()))
        } catch (_: Throwable) {
        }

        val favorites = db.getFavoriteStreams(limit = 14, hideBlocked = hideBlocked)
        val continueItems = watchEntries.map { it.first }
        val combined = (continueItems + favorites).distinctBy { "${it.type}:${it.streamId}" }.take(18)

        var weight = 100
        for (item in combined) {
            try {
                val deepUri = buildPlayDeepLinkUri(item, profileId)
                val launchIntent = Intent(Intent.ACTION_VIEW, deepUri).apply {
                    setPackage(app.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val (pType, aspect) = when (item.type) {
                    StreamType.LIVE -> TvContract.PreviewPrograms.TYPE_CHANNEL to TvContract.PreviewPrograms.ASPECT_RATIO_16_9
                    StreamType.SERIES -> TvContract.PreviewPrograms.TYPE_TV_SERIES to TvContract.PreviewPrograms.ASPECT_RATIO_2_3
                    else -> TvContract.PreviewPrograms.TYPE_MOVIE to TvContract.PreviewPrograms.ASPECT_RATIO_2_3
                }
                val cv = ContentValues().apply {
                    put(TvContract.PreviewPrograms.COLUMN_CHANNEL_ID, channelId)
                    put(TvContract.PreviewPrograms.COLUMN_TYPE, pType)
                    put(TvContract.PreviewPrograms.COLUMN_TITLE, item.name)
                    put(TvContract.PreviewPrograms.COLUMN_WEIGHT, weight--)
                    put(TvContract.PreviewPrograms.COLUMN_INTERNAL_PROVIDER_ID, "${profileId}:${item.type}:${item.streamId}")
                    put(TvContract.PreviewPrograms.COLUMN_INTENT_URI, launchIntent.toUri(Intent.URI_INTENT_SCHEME))
                    if (item.iconUrl.startsWith("http")) {
                        put(TvContract.PreviewPrograms.COLUMN_POSTER_ART_URI, item.iconUrl)
                        put(TvContract.PreviewPrograms.COLUMN_POSTER_ART_ASPECT_RATIO, aspect)
                    }
                }
                resolver.insert(previewProgUri, cv)
            } catch (_: Throwable) {
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun ensurePreviewChannel(app: StreamXApp, prefs: PrefsManager): Long {
        val resolver = app.contentResolver
        val existingId = prefs.getTvLauncherChannelId()
        if (existingId > 0L) {
            val chUri = TvContract.buildChannelUri(existingId)
            val stillExists = try {
                resolver.query(chUri, arrayOf(TvContract.Channels._ID), null, null, null)?.use { it.moveToFirst() } == true
            } catch (_: Throwable) {
                false
            }
            if (stillExists) return existingId
        }

        val openAppIntent = Intent(Intent.ACTION_MAIN).apply {
            setPackage(app.packageName)
            addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        }
        val cv = ContentValues().apply {
            put(TvContract.Channels.COLUMN_TYPE, TvContract.Channels.TYPE_PREVIEW)
            put(TvContract.Channels.COLUMN_DISPLAY_NAME, "Favoritos & Continuar")
            put(TvContract.Channels.COLUMN_APP_LINK_INTENT_URI, openAppIntent.toUri(Intent.URI_INTENT_SCHEME))
            put(TvContract.Channels.COLUMN_INTERNAL_PROVIDER_ID, "streamx_home_channel")
        }
        val insertedUri = try {
            resolver.insert(TvContract.Channels.CONTENT_URI, cv)
        } catch (_: Throwable) {
            null
        } ?: return -1L

        val newId = try { ContentUris.parseId(insertedUri) } catch (_: Throwable) { -1L }
        if (newId > 0L) {
            prefs.setTvLauncherChannelId(newId)
            try {
                TvContract.requestChannelBrowsable(app, newId)
            } catch (_: Throwable) {
            }
        }
        return newId
    }
}
