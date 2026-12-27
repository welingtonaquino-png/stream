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
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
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
        return object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                // Explicit ITU-R BS.775 stereo downmix matrices (avoids UnsupportedOperationException in Media3 ChannelMixingMatrix.create)
                val processors = try {
                    val mixer = ChannelMixingAudioProcessor().apply {
                        // 1ch (Mono) & 2ch (Stereo) identity matrices (zero-overhead passthrough; required so onConfigure never throws UnhandledAudioFormatException)
                        putChannelMixingMatrix(ChannelMixingMatrix(1, 1, floatArrayOf(1.0f)))
                        putChannelMixingMatrix(ChannelMixingMatrix(2, 2, floatArrayOf(
                            1.0f, 0.0f,
                            0.0f, 1.0f
                        )))
                        // 3ch (L, R, C) -> 2.0
                        putChannelMixingMatrix(ChannelMixingMatrix(3, 2, floatArrayOf(
                            1.0f, 0.0f,
                            0.0f, 1.0f,
                            0.707f, 0.707f
                        )))
                        // 4ch (L, R, Ls, Rs) -> 2.0
                        putChannelMixingMatrix(ChannelMixingMatrix(4, 2, floatArrayOf(
                            1.0f, 0.0f,
                            0.0f, 1.0f,
                            0.707f, 0.0f,
                            0.0f, 0.707f
                        )))
                        // 5ch (L, R, C, Ls, Rs) -> 2.0
                        putChannelMixingMatrix(ChannelMixingMatrix(5, 2, floatArrayOf(
                            1.0f, 0.0f,
                            0.0f, 1.0f,
                            0.707f, 0.707f,
                            0.707f, 0.0f,
                            0.0f, 0.707f
                        )))
                        // 6ch / 5.1 (L, R, C, LFE, Ls, Rs) -> 2.0
                        putChannelMixingMatrix(ChannelMixingMatrix(6, 2, floatArrayOf(
                            1.0f, 0.0f,
                            0.0f, 1.0f,
                            0.707f, 0.707f,
                            0.0f, 0.0f,
                            0.707f, 0.0f,
                            0.0f, 0.707f
                        )))
                        // 7ch / 6.1 (L, R, C, LFE, Ls, Rs, Cs) -> 2.0
                        putChannelMixingMatrix(ChannelMixingMatrix(7, 2, floatArrayOf(
                            1.0f, 0.0f,
                            0.0f, 1.0f,
                            0.707f, 0.707f,
                            0.0f, 0.0f,
                            0.707f, 0.0f,
                            0.0f, 0.707f,
                            0.5f, 0.5f
                        )))
                        // 8ch / 7.1 (L, R, C, LFE, Ls, Rs, Lb, Rb) -> 2.0
                        putChannelMixingMatrix(ChannelMixingMatrix(8, 2, floatArrayOf(
                            1.0f, 0.0f,
                            0.0f, 1.0f,
                            0.707f, 0.707f,
                            0.0f, 0.0f,
                            0.707f, 0.0f,
                            0.0f, 0.707f,
                            0.5f, 0.0f,
                            0.0f, 0.5f
                        )))
                    }
                    arrayOf<androidx.media3.common.audio.AudioProcessor>(mixer)
                } catch (_: Throwable) {
                    emptyArray()
                }
                return DefaultAudioSink.Builder(context)
                    .setAudioCapabilities(AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                    .setAudioProcessors(processors)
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
                // Explicitly register FFmpeg audio renderer FIRST (AC-3, E-AC-3, DTS, TrueHD, Opus, FLAC, MP2, AAC)
                // Video still uses hardware MediaCodec for full smoothness
                try {
                    out.add(FfmpegAudioRenderer(eventHandler, eventListener, audioSink))
                } catch (_: Throwable) {
                    // Fallback gracefully if native FFmpeg library fails to load on exotic ABI
                }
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
            }
        }.setEnableDecoderFallback(true)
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

    @OptIn(UnstableApi::class)
    fun getOrCreateLivePlayer(): ExoPlayer {
        sharedPlayer?.let {
            applyTrackPreferences(it)
            return it
        }
        val loadControl = buildLiveLoadControl()
        val dsFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent("StreamXLiteTV/2.8 (Android)")
        return ExoPlayer.Builder(this, buildRenderersFactory())
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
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
                .setBufferDurationsMs(6_000, 18_000, 2_000, 3_500)
                .setTargetBufferBytes(10 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
            2 -> DefaultLoadControl.Builder()
                .setBufferDurationsMs(12_000, 30_000, 5_000, 7_000)
                .setTargetBufferBytes(14 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()
            else -> DefaultLoadControl.Builder()
                .setBufferDurationsMs(3_500, 12_000, 800, 1_800)
                .setTargetBufferBytes(8 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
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
                            val i = Intent(act, PlayerActivity::class.java).apply {
                                putExtra("title", channel.name)
                                putExtra("url", creds.buildStreamUrl(channel, preferHls = false))
                                putExtra("fallback_url", creds.buildStreamUrl(channel, preferHls = true))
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
