package com.streamx.lite

import android.app.Application
import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class StreamXApp : Application(), ImageLoaderFactory {

    lateinit var okHttpClient: OkHttpClient
        private set

    // Single shared ExoPlayer instance for zero-reload Mini-Player <-> Fullscreen handoff
    var sharedPlayer: ExoPlayer? = null
    var sharedStreamId: String = ""
    var sharedUsingHls: Boolean = false

    override fun onCreate() {
        super.onCreate()
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @OptIn(UnstableApi::class)
    fun getOrCreateLivePlayer(): ExoPlayer {
        sharedPlayer?.let { return it }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(6_000, 16_000, 1_200, 2_500)
            .setTargetBufferBytes(10 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val dsFactory = OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent("StreamXLiteTV/2.6 (Android)")
        return ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
            .build()
            .also { sharedPlayer = it }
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
