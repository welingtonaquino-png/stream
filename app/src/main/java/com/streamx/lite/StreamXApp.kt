package com.streamx.lite

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.EpgProgram
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import com.streamx.lite.ui.PlayerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import android.annotation.SuppressLint
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

class StreamXApp : Application(), ImageLoaderFactory {

    companion object {
        const val PREFS_BOOT_GUARD = "streamx_boot_guard"
        const val KEY_LAST_CRASH_MS = "last_crash_ms"
        const val KEY_LAST_CRASH_MSG = "last_crash_msg"
        const val KEY_LAST_CRASH_FAST = "last_crash_fast"
    }

    private var processStartMs: Long = 0L
    private val databasePool = ConcurrentHashMap<String, IptvDatabase>()

    val database: IptvDatabase
        get() = databaseForProfile(PrefsManager(applicationContext).getActiveProfileId())

    fun databaseForProfile(profileId: String): IptvDatabase {
        val cleanId = profileId.ifBlank { PrefsManager.DEFAULT_PROFILE_ID }
        return databasePool.getOrPut(cleanId) {
            IptvDatabase(applicationContext, cleanId)
        }
    }

    fun deleteProfileDatabase(profileId: String) {
        if (profileId.isBlank() || profileId == PrefsManager.DEFAULT_PROFILE_ID) return
        try {
            databasePool.remove(profileId)?.close()
            applicationContext.deleteDatabase(IptvDatabase.dbNameForProfile(profileId))
        } catch (_: Throwable) {
        }
    }

    val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var okHttpClient: OkHttpClient
        private set

    lateinit var imageOkHttpClient: OkHttpClient
        private set

    // Seamless Mini-Player -> Fullscreen LibVLC handoff (zero reload)
    data class SharedLiveHandoff(
        val libVlc: LibVLC,
        val mediaPlayer: VlcMediaPlayer,
        val streamId: String
    )

    private var pendingLiveHandoff: SharedLiveHandoff? = null

    fun stashLiveHandoff(libVlc: LibVLC, mp: VlcMediaPlayer, streamId: String) {
        releasePendingLiveHandoff()
        pendingLiveHandoff = SharedLiveHandoff(libVlc, mp, streamId)
    }

    fun takeLiveHandoff(expectedStreamId: String): SharedLiveHandoff? {
        val h = pendingLiveHandoff ?: return null
        if (h.streamId != expectedStreamId) {
            releasePendingLiveHandoff()
            return null
        }
        pendingLiveHandoff = null
        return h
    }

    fun releasePendingLiveHandoff() {
        pendingLiveHandoff?.let { h ->
            try {
                h.mediaPlayer.setEventListener(null)
                h.mediaPlayer.stop()
                h.mediaPlayer.detachViews()
                h.mediaPlayer.release()
            } catch (_: Throwable) {
            }
            try {
                h.libVlc.release()
            } catch (_: Throwable) {
            }
        }
        pendingLiveHandoff = null
    }

    // Sleep Timer & Reminders
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sleepRunnable: Runnable? = null
    private var sleepEndMs: Long = 0L
    private var currentActivityRef: WeakReference<Activity>? = null
    private val scheduledReminders = ConcurrentHashMap<String, Runnable>()

    fun getResumedActivity(): Activity? = currentActivityRef?.get()

    override fun onCreate() {
        super.onCreate()
        processStartMs = System.currentTimeMillis()
        val prevCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val now = System.currentTimeMillis()
                com.streamx.lite.data.CrashLogManager.recordCrash(applicationContext, thread.name, throwable, now)
                val fastCrash = (now - processStartMs) < 15_000L
                val summary = buildString {
                    append(throwable.javaClass.simpleName)
                    val m = throwable.message?.trim().orEmpty()
                    if (m.isNotEmpty()) {
                        append(": ")
                        append(m.take(140))
                    }
                }
                getSharedPreferences(PREFS_BOOT_GUARD, Context.MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_LAST_CRASH_MS, now)
                    .putString(KEY_LAST_CRASH_MSG, summary)
                    .putBoolean(KEY_LAST_CRASH_FAST, fastCrash)
                    .commit()
            } catch (_: Throwable) {
            }
            prevCrashHandler?.uncaughtException(thread, throwable)
        }

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) { currentActivityRef = WeakReference(activity) }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        imageOkHttpClient = buildImageOkHttpClient(okHttpClient)
        try { com.streamx.lite.data.XmltvEpgFallback.init(this, imageOkHttpClient) } catch (_: Throwable) {}
        try { com.streamx.lite.epg.EpgReminderManager.restoreAll(this) } catch (_: Throwable) {}
        try { com.streamx.lite.work.EpgSyncWorker.syncSchedule(this) } catch (_: Throwable) {}

        Thread {
            try {
                val oldApk = File(cacheDir, "StreamX-Lite-update.apk")
                if (oldApk.exists()) oldApk.delete()
                cleanupStaleSubtitles()
            } catch (_: Exception) {
            }
        }.start()
    }

    fun clearSubtitleCache() {
        try {
            File(cacheDir, "online_subs").listFiles()?.forEach { it.delete() }
            cacheDir.listFiles { f -> f.name.startsWith("ext_sub_") && f.name.endsWith(".srt") }
                ?.forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    private fun cleanupStaleSubtitles() {
        val now = System.currentTimeMillis()
        val sevenDaysMs = 7L * 24L * 3600_000L
        val oneDayMs = 24L * 3600_000L
        File(cacheDir, "online_subs").listFiles()?.forEach { f ->
            if (now - f.lastModified() > sevenDaysMs) f.delete()
        }
        cacheDir.listFiles { f -> f.name.startsWith("ext_sub_") && f.name.endsWith(".srt") }
            ?.forEach { f ->
                if (now - f.lastModified() > oneDayMs) f.delete()
            }
    }

    fun getCacheMs(isLive: Boolean): Int {
        return when (PrefsManager(this).getBufferProfile()) {
            0 -> if (isLive) 1500 else 2500
            1 -> if (isLive) 2500 else 4000
            2 -> if (isLive) 5000 else 7000
            else -> if (isLive) 10000 else 15000
        }
    }

    fun createLibVlc(context: Context, isLive: Boolean): LibVLC {
        val prefs = PrefsManager(context)
        val bufProfile = prefs.getBufferProfile()
        val cacheMs = getCacheMs(isLive)
        val prefetchKb = if (bufProfile >= 2) 16384 else 8192
        val subSize = when (prefs.getSubtitleSize()) {
            0 -> "20"
            2 -> "12"
            else -> "16"
        }
        val subColor = if (prefs.getSubtitleColor() == 1) "16776960" else "16777215"
        val vodAudioMode = prefs.getVodAudioOutputMode()
        val levelerMode = prefs.getAudioLevelerMode()
        val audioLangFlag = com.streamx.lite.player.TrackLanguageMatcher.vlcAudioLangOption(prefs.getPreferredAudioLang())
        val subLangFlag = com.streamx.lite.player.TrackLanguageMatcher.vlcSubLangOption(prefs.getPreferredSubtitleLang())
        val options = arrayListOf(
            "--network-caching=$cacheMs",
            "--live-caching=$cacheMs",
            "--file-caching=$cacheMs",
            "--http-reconnect",
            "--prefetch-buffer-size=$prefetchKb",
            "--prefetch-read-size=65536",
            "--audio-language=$audioLangFlag",
            "--freetype-rel-fontsize=$subSize",
            "--freetype-color=$subColor",
            "--freetype-outline-thickness=4"
        )
        if (isLive) {
            options.add("--http-continuous")
            options.add("--drop-late-frames")
            options.add("--skip-frames")
        }
        if (subLangFlag.isNotBlank()) {
            options.add("--sub-language=$subLangFlag")
        }
        if (isLive) {
            options.add("--aout=android_audiotrack,opensles")
            options.add("--no-spdif")
            options.add("--stereo-mode=1")
            options.add("--force-dolby-surround=0")
        } else {
            when (vodAudioMode) {
                1 -> {
                    // Auto VLC audio output + Stereo 2.0 downmix
                    options.add("--no-spdif")
                    options.add("--stereo-mode=1")
                    options.add("--force-dolby-surround=0")
                    options.add("--no-audio-time-stretch")
                }
                2 -> {
                    // OpenSL ES + Stereo 2.0 downmix
                    options.add("--aout=opensles")
                    options.add("--no-spdif")
                    options.add("--stereo-mode=1")
                    options.add("--force-dolby-surround=0")
                    options.add("--no-audio-time-stretch")
                }
                3 -> {
                    // HDMI Passthrough 5.1 (AudioTrack)
                    options.add("--aout=android_audiotrack")
                    options.add("--spdif")
                }
                else -> {
                    // Default (0): AudioTrack + Stereo 2.0 downmix (fixes 5.1 AC3/EAC3 silence on TV Boxes)
                    options.add("--aout=android_audiotrack")
                    options.add("--no-spdif")
                    options.add("--stereo-mode=1")
                    options.add("--force-dolby-surround=0")
                    options.add("--no-audio-time-stretch")
                }
            }
        }
        val canUsePcmFilters = isLive || vodAudioMode != 3
        if (canUsePcmFilters) {
            when (levelerMode) {
                3 -> {
                    // Night Mode (Voice): heavy dynamic range compression + soft ceiling for quiet dialogue / loud action
                    options.add("--audio-filter=compressor:normvol")
                    options.add("--compressor-rms-peak=0.25")
                    options.add("--compressor-attack=15.0")
                    options.add("--compressor-release=300.0")
                    options.add("--compressor-threshold=-24.0")
                    options.add("--compressor-ratio=12.0")
                    options.add("--compressor-knee=3.0")
                    options.add("--compressor-makeup-gain=6.0")
                    options.add("--norm-buff-size=20")
                    options.add("--norm-max-level=1.4")
                    options.add("--audio-replay-gain-peak-protection")
                }
                2 -> if (isLive) {
                    options.add("--audio-filter=compressor:normvol")
                    options.add("--compressor-rms-peak=0.2")
                    options.add("--compressor-attack=25.0")
                    options.add("--compressor-release=250.0")
                    options.add("--compressor-threshold=-20.0")
                    options.add("--compressor-ratio=10.0")
                    options.add("--compressor-knee=2.5")
                    options.add("--compressor-makeup-gain=4.0")
                    options.add("--norm-buff-size=20")
                    options.add("--norm-max-level=1.6")
                    options.add("--audio-replay-gain-peak-protection")
                }
                1 -> if (isLive) {
                    options.add("--audio-filter=normvol")
                    options.add("--norm-buff-size=20")
                    options.add("--norm-max-level=1.8")
                    options.add("--audio-replay-gain-peak-protection")
                }
            }
        }
        if (isLive) {
            when (bufProfile) {
                3 -> options.add("--clock-jitter=3000")
                2 -> options.add("--clock-jitter=1500")
                else -> {
                    options.add("--clock-jitter=0")
                    options.add("--clock-synchro=0")
                }
            }
        }
        return LibVLC(context, options)
    }

    fun scheduleSleepTimer(minutes: Int) {
        cancelSleepTimer()
        if (minutes <= 0) return
        val delayMs = minutes * 60_000L
        sleepEndMs = System.currentTimeMillis() + delayMs
        val r = Runnable {
            sleepEndMs = 0L
            currentActivityRef?.get()?.finishAffinity()
        }
        sleepRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    fun cancelSleepTimer() {
        sleepRunnable?.let { mainHandler.removeCallbacks(it) }
        sleepRunnable = null
        sleepEndMs = 0L
    }

    fun getSleepRemainingMinutes(): Int {
        if (sleepEndMs <= 0L) return 0
        val rem = sleepEndMs - System.currentTimeMillis()
        if (rem <= 0L) return 0
        return ((rem + 59_999L) / 60_000L).toInt()
    }

    fun armInProcessReminder(reminder: com.streamx.lite.model.EpgReminder) {
        val delayMs = reminder.startMs - System.currentTimeMillis()
        if (delayMs <= 0L) return
        scheduledReminders.remove(reminder.id)?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            if (scheduledReminders.remove(reminder.id) != null) {
                com.streamx.lite.epg.EpgReminderManager.deliverTriggeredReminder(this, reminder)
            }
        }
        scheduledReminders[reminder.id] = r
        mainHandler.postDelayed(r, delayMs)
    }

    fun cancelInProcessReminder(reminderId: String) {
        scheduledReminders.remove(reminderId)?.let { mainHandler.removeCallbacks(it) }
    }

    fun scheduleProgramReminder(
        channel: StreamItem,
        program: EpgProgram,
        @Suppress("UNUSED_PARAMETER") creds: Credentials,
        autoSwitch: Boolean = false
    ): Boolean {
        return com.streamx.lite.epg.EpgReminderManager.schedule(this, channel, program, autoSwitch)
    }

    @SuppressLint("TrustAllX509TrustManager", "CustomX509TrustManager")
    private fun buildImageOkHttpClient(base: OkHttpClient): OkHttpClient {
        return try {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sc = try {
                SSLContext.getInstance("TLSv1.2")
            } catch (_: Exception) {
                SSLContext.getInstance("TLS")
            }
            sc.init(null, arrayOf(tm), SecureRandom())
            base.newBuilder()
                .sslSocketFactory(sc.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val req = chain.request().newBuilder()
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36")
                        .build()
                    chain.proceed(req)
                }
                .build()
        } catch (_: Throwable) {
            base
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient(imageOkHttpClient)
            .bitmapConfig(Bitmap.Config.RGB_565)
            .allowHardware(false)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.14)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("img_cache"))
                    .maxSizeBytes(35L * 1024L * 1024L)
                    .build()
            }
            .crossfade(false)
            .build()
    }
}
