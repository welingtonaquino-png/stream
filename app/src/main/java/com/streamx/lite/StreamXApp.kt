package com.streamx.lite

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import android.content.Intent
import androidx.appcompat.app.AlertDialog
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.EpgProgram
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import com.streamx.lite.ui.PlayerActivity
import okhttp3.OkHttpClient
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.TimeUnit

class StreamXApp : Application(), ImageLoaderFactory {

    lateinit var okHttpClient: OkHttpClient
        private set

    lateinit var streamOkHttpClient: OkHttpClient
        private set

    // Single shared ExoPlayer instance for zero-reload Mini-Player <-> Fullscreen handoff
    var sharedPlayer: ExoPlayer? = null
    var sharedStreamId: String = ""
    var sharedUsingHls: Boolean = false

    // Sleep Timer
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sleepRunnable: Runnable? = null
    private var sleepEndMs: Long = 0L
    private var currentActivityRef: WeakReference<Activity>? = null

    override fun onCreate() {
        super.onCreate()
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

        streamOkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        // Free TV Box storage by deleting leftover OTA APK from previous update
        Thread {
            try {
                val oldApk = File(cacheDir, "StreamX-Lite-update.apk")
                if (oldApk.exists()) oldApk.delete()
            } catch (_: Exception) {
            }
        }.start()
    }

    @OptIn(UnstableApi::class)
    fun buildRenderersFactory(): DefaultRenderersFactory {
        // Bypass broken/silent TV Box hardware decoders ONLY for surround codecs so FFmpeg decodes them to clean PCM,
        // while keeping native Android MediaCodecAudioRenderer for AAC/MP3 Live TV & movies (zero AUDIO_TRACK_INIT_FAILED).
        val surroundMimes = setOf(
            "audio/ac3",
            "audio/eac3",
            "audio/eac3-joc",
            "audio/vnd.dts",
            "audio/vnd.dts.hd",
            "audio/vnd.dts.uhd",
            "audio/true-hd"
        )
        val preferSwVideo = PrefsManager(this).isSoftwareVideoDecoder()
        val smartSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val lower = mimeType.lowercase()
            if (lower in surroundMimes) {
                emptyList()
            } else {
                val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                if (preferSwVideo && lower.startsWith("video/")) {
                    val sw = all.filter { it.softwareOnly || it.name.startsWith("c2.android.", true) || it.name.startsWith("OMX.google.", true) }
                    if (sw.isNotEmpty()) sw + all.filterNot { it in sw } else all
                } else {
                    all
                }
            }
        }

        return object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                // Force PCM-only AudioCapabilities (disables broken HDMI AC3/EAC3 passthrough) without custom AudioProcessors
                return DefaultAudioSink.Builder(context)
                    .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
            }

            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>
            ) {
                // 1) Native MediaCodecAudioRenderer FIRST for AAC/MP3 Live TV & VOD
                super.buildAudioRenderers(
                    context,
                    EXTENSION_RENDERER_MODE_OFF,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    audioSink,
                    eventHandler,
                    eventListener,
                    out
                )
                // 2) FFmpeg software audio renderer SECOND for AC-3, E-AC-3, DTS, TrueHD, MP2, FLAC, Opus, Vorbis
                try {
                    out.add(FfmpegAudioRenderer(eventHandler, eventListener, audioSink))
                } catch (_: Throwable) {
                }
            }
        }
            .setMediaCodecSelector(smartSelector)
            .setEnableDecoderFallback(true)
    }

    fun buildAudioAttributes(): AudioAttributes {
        return AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
    }

    fun applyTrackPreferences(exo: ExoPlayer) {
        val maxH = PrefsManager(this).getMaxVideoHeight()
        val builder = exo.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguages("pt", "por", "pt-BR")
        if (maxH > 0) {
            builder.setMaxVideoSize(Int.MAX_VALUE, maxH)
        } else {
            builder.clearVideoSizeConstraints()
        }
        exo.trackSelectionParameters = builder.build()
    }

    fun buildMediaItem(url: String): MediaItem {
        val builder = MediaItem.Builder().setUri(url)
        if (url.endsWith(".m3u8", ignoreCase = true)) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        return builder.build()
    }

    @OptIn(UnstableApi::class)
    fun buildMediaSourceFactory(): DefaultMediaSourceFactory {
        val dsFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("VLC/3.0.20 LibVLC/3.0.20")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)
        val extractorsFactory = DefaultExtractorsFactory()
            .setTsExtractorFlags(
                DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                    DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
            )
            .setTsExtractorTimestampSearchBytes(2000 * 188)
        return DefaultMediaSourceFactory(dsFactory, extractorsFactory)
    }

    @OptIn(UnstableApi::class)
    fun getOrCreateLivePlayer(): ExoPlayer {
        sharedPlayer?.let {
            applyTrackPreferences(it)
            return it
        }
        val loadControl = buildLiveLoadControl()
        return ExoPlayer.Builder(this, buildRenderersFactory())
            .setLoadControl(loadControl)
            .setMediaSourceFactory(buildMediaSourceFactory())
            .setAudioAttributes(buildAudioAttributes(), true)
            .build()
            .also {
                applyTrackPreferences(it)
                sharedPlayer = it
            }
    }


    fun scheduleSleepTimer(minutes: Int) {
        cancelSleepTimer()
        if (minutes <= 0) return
        val delayMs = minutes * 60_000L
        sleepEndMs = System.currentTimeMillis() + delayMs
        val r = Runnable {
            sleepEndMs = 0L
            releaseSharedPlayer()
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

    @OptIn(UnstableApi::class)
    fun buildLiveLoadControl(): DefaultLoadControl {
        return when (PrefsManager(this).getBufferProfile()) {
            1 -> DefaultLoadControl.Builder()
                .setBufferDurationsMs(8_000, 25_000, 2_500, 4_000)
                .setTargetBufferBytes(DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
            2 -> DefaultLoadControl.Builder()
                .setBufferDurationsMs(15_000, 40_000, 5_000, 7_500)
                .setTargetBufferBytes(DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
            else -> DefaultLoadControl.Builder()
                .setBufferDurationsMs(5_000, 20_000, 1_500, 2_500)
                .setTargetBufferBytes(DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
        }
    }

    @OptIn(UnstableApi::class)
    fun buildVodLoadControl(): DefaultLoadControl {
        return when (PrefsManager(this).getBufferProfile()) {
            1 -> DefaultLoadControl.Builder()
                .setBufferDurationsMs(12_000, 30_000, 2_500, 5_000)
                .setTargetBufferBytes(14 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
            2 -> DefaultLoadControl.Builder()
                .setBufferDurationsMs(20_000, 45_000, 5_000, 8_000)
                .setTargetBufferBytes(18 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
            else -> DefaultLoadControl.Builder()
                .setBufferDurationsMs(8_000, 20_000, 1_500, 3_000)
                .setTargetBufferBytes(12 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
        }
    }

    fun scheduleProgramReminder(channel: StreamItem, program: EpgProgram, creds: Credentials): Boolean {
        val delayMs = program.startMs - System.currentTimeMillis()
        if (delayMs <= 0L) return false
        mainHandler.postDelayed({
            val act = currentActivityRef?.get()
            if (act != null && !act.isFinishing && !act.isDestroyed) {
                try {
                    AlertDialog.Builder(act)
                        .setTitle("🔔 Vai começar agora")
                        .setMessage("${program.title}\nCanal: ${channel.name} (${program.startLabel})")
                        .setPositiveButton("Ir para o canal") { _, _ ->
                            val preferHls = PrefsManager(this).isPreferHlsLive()
                            val i = Intent(act, PlayerActivity::class.java).apply {
                                putExtra("title", channel.name)
                                putExtra("url", creds.buildStreamUrl(channel, preferHls = preferHls))
                                putExtra("fallback_url", creds.buildStreamUrl(channel, preferHls = !preferHls))
                                putExtra("stream_id", channel.streamId)
                                putExtra("stream_type", StreamType.LIVE)
                                putExtra("category_id", channel.categoryId)
                                putExtra("category_name", "Lembrete")
                            }
                            act.startActivity(i)
                        }
                        .setNegativeButton("Agora não", null)
                        .show()
                } catch (_: Exception) {
                }
            }
        }, delayMs)
        return true
    }

    fun releaseSharedPlayer() {
        sharedPlayer?.release()
        sharedPlayer = null
        sharedStreamId = ""
        sharedUsingHls = false
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient(okHttpClient)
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
