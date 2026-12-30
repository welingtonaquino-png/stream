package com.streamx.lite.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XmltvEpgFallback
import com.streamx.lite.data.XtreamRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Periodic background EPG (and stale catalog) refresher constrained to Wi-Fi / Ethernet
 * so TV Boxes and phones always have fresh guide data ready on launch.
 */
class EpgSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val prefs = PrefsManager(applicationContext)
        if (!prefs.isBackgroundEpgSyncEnabled()) {
            return@withContext Result.success()
        }
        val app = applicationContext as? StreamXApp ?: return@withContext Result.success()

        try {
            if (prefs.isExternalEpgEnabled()) {
                XmltvEpgFallback.refreshSync(applicationContext, app.imageOkHttpClient)
            }

            val creds = prefs.getCredentials()
            if (creds != null) {
                val repo = XtreamRepository(app.okHttpClient, app.database)
                // Pre-warm short EPG for recent & favorite live channels
                val favLiveIds = app.database.getFavoriteStreams(limit = 12, hideBlocked = prefs.hasParentalPin())
                    .filter { it.type == com.streamx.lite.model.StreamType.LIVE }
                    .map { it.streamId }
                val targetIds = (prefs.getRecentLiveChannelIds() + favLiveIds).distinct().take(12)
                for (sid in targetIds) {
                    try {
                        repo.getShortEpgNowNext(creds, sid)
                    } catch (_: Throwable) {
                    }
                }
            }
            prefs.setLastEpgBgSyncMs(System.currentTimeMillis())
            Result.success()
        } catch (_: Throwable) {
            Result.retry()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "streamx_periodic_epg_sync"

        fun syncSchedule(context: Context) {
            try {
                val prefs = PrefsManager(context)
                val wm = WorkManager.getInstance(context)
                if (!prefs.isBackgroundEpgSyncEnabled()) {
                    wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                    return
                }
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresBatteryNotLow(true)
                    .build()
                val req = PeriodicWorkRequestBuilder<EpgSyncWorker>(12, TimeUnit.HOURS)
                    .setConstraints(constraints)
                    .setInitialDelay(30, TimeUnit.MINUTES)
                    .build()
                wm.enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    req
                )
            } catch (_: Throwable) {
            }
        }
    }
}
