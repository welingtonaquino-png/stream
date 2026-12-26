package com.streamx.lite.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.TrackSelectionDialogBuilder
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivityPlayerBinding
import com.streamx.lite.model.StreamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var db: IptvDatabase
    private var player: ExoPlayer? = null

    private var primaryUrl: String = ""
    private var fallbackUrl: String = ""
    private var currentStreamId: String = ""
    private var streamType: String = ""
    private var categoryId: String = "ALL"
    private var triedFallback = false

    private val resizeModes = intArrayOf(
        AspectRatioFrameLayout.RESIZE_MODE_FIT,
        AspectRatioFrameLayout.RESIZE_MODE_FILL,
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    )
    private var resizeIdx = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        db = IptvDatabase(this)

        hideSystemBars()

        val title = intent.getStringExtra("title").orEmpty()
        primaryUrl = intent.getStringExtra("url").orEmpty()
        fallbackUrl = intent.getStringExtra("fallback_url").orEmpty()
        currentStreamId = intent.getStringExtra("stream_id").orEmpty()
        streamType = intent.getStringExtra("stream_type").orEmpty()
        categoryId = intent.getStringExtra("category_id") ?: "ALL"

        binding.tvPlayerTitle.text = title
        binding.tvLiveBadge.visibility = if (streamType == StreamType.LIVE) View.VISIBLE else View.GONE

        binding.playerView.setControllerVisibilityListener(
            androidx.media3.ui.PlayerView.ControllerVisibilityListener { visibility ->
                binding.topOverlay.visibility = visibility
            }
        )

        binding.btnAspect.setOnClickListener {
            resizeIdx = (resizeIdx + 1) % resizeModes.size
            binding.playerView.resizeMode = resizeModes[resizeIdx]
        }

        binding.btnTracks.setOnClickListener {
            val p = player ?: return@setOnClickListener
            TrackSelectionDialogBuilder(this, "Áudio", p, C.TRACK_TYPE_AUDIO)
                .setAllowAdaptiveSelections(false)
                .build()
                .show()
        }

        binding.btnSubtitles.setOnClickListener {
            val p = player ?: return@setOnClickListener
            TrackSelectionDialogBuilder(this, "Legendas", p, C.TRACK_TYPE_TEXT)
                .setAllowAdaptiveSelections(false)
                .build()
                .show()
        }

        binding.btnExternal.setOnClickListener {
            openExternalPlayer(primaryUrl)
        }

        if (streamType == StreamType.LIVE && currentStreamId.isNotBlank()) {
            loadShortEpg(currentStreamId)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (streamType == StreamType.LIVE && !binding.playerView.isControllerFullyVisible) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    zapChannel(next = true)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    zapChannel(next = false)
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun zapChannel(next: Boolean) {
        val creds = PrefsManager(this).getCredentials() ?: return
        lifecycleScope.launch {
            val adjacent = withContext(Dispatchers.IO) {
                db.getAdjacentLiveStream(currentStreamId, categoryId, next)
            } ?: return@launch

            currentStreamId = adjacent.streamId
            primaryUrl = creds.buildStreamUrl(adjacent, preferHls = false)
            fallbackUrl = creds.buildStreamUrl(adjacent, preferHls = true)
            triedFallback = false

            binding.tvPlayerTitle.text = adjacent.name
            binding.epgOverlayBox.visibility = View.GONE
            binding.playerView.showController()

            player?.apply {
                setMediaItem(MediaItem.fromUri(primaryUrl))
                prepare()
                playWhenReady = true
            }
            loadShortEpg(currentStreamId)
        }
    }

    override fun onStart() {
        super.onStart()
        initPlayer()
    }

    override fun onStop() {
        super.onStop()
        releasePlayer()
    }

    private fun initPlayer() {
        if (player != null || primaryUrl.isBlank()) return

        val app = application as StreamXApp

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(8_000, 20_000, 1_500, 3_000)
            .setTargetBufferBytes(12 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val dataSourceFactory = OkHttpDataSource.Factory(app.okHttpClient)
            .setUserAgent("StreamXLiteTV/2.0 (Android)")

        val exo = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (!triedFallback && fallbackUrl.isNotBlank()) {
                    triedFallback = true
                    exo.setMediaItem(MediaItem.fromUri(fallbackUrl))
                    exo.prepare()
                    exo.playWhenReady = true
                } else {
                    Toast.makeText(
                        this@PlayerActivity,
                        "Erro ao reproduzir (${error.errorCodeName}). Tente 'Player Externo'.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        })

        binding.playerView.player = exo
        exo.setMediaItem(MediaItem.fromUri(primaryUrl))
        exo.prepare()
        exo.playWhenReady = true
        player = exo
    }

    private fun releasePlayer() {
        player?.release()
        player = null
        binding.playerView.player = null
    }

    private fun loadShortEpg(streamId: String) {
        val creds = PrefsManager(this).getCredentials() ?: return
        val repo = XtreamRepository((application as StreamXApp).okHttpClient, db)
        lifecycleScope.launch {
            val epg = repo.getShortEpgNowNext(creds, streamId)
            val now = epg.now
            if (now != null) {
                binding.tvEpgNow.text = "Agora: ${now.title}"
                binding.tvEpgTime.text = if (now.startLabel.isNotEmpty()) "${now.startLabel} - ${now.endLabel}" else ""
                binding.progressPlayerEpg.progress = now.progressPercent()
                binding.tvEpgNext.text = epg.next?.let { "A seguir (${it.startLabel}): ${it.title}" }.orEmpty()
                binding.epgOverlayBox.visibility = View.VISIBLE
            }
        }
    }

    private fun openExternalPlayer(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(url), "video/*")
            }
            startActivity(Intent.createChooser(intent, "Abrir com"))
        } catch (_: Exception) {
            Toast.makeText(this, "Nenhum player externo encontrado.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun hideSystemBars() {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
