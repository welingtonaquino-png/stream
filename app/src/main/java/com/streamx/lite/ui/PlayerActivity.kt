package com.streamx.lite.ui

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.util.Rational
import android.view.GestureDetector
import android.view.MotionEvent
import androidx.media3.ui.CaptionStyleCompat
import androidx.appcompat.app.AlertDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.isActive
import kotlin.math.abs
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
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.TrackSelectionDialogBuilder
import androidx.recyclerview.widget.LinearLayoutManager
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivityPlayerBinding
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var db: IptvDatabase
    private lateinit var prefs: PrefsManager
    private var player: ExoPlayer? = null
    private var libVlc: LibVLC? = null
    private var vlcPlayer: VlcMediaPlayer? = null
    private var usingVlcEngine: Boolean = false
    private var vlcOverlayJob: Job? = null

    private var primaryUrl: String = ""
    private var fallbackUrl: String = ""
    private var currentStreamId: String = ""
    private var seriesId: String = ""
    private var streamType: String = ""
    private var categoryId: String = "ALL"
    private var categoryName: String = "Todos"
    private var playerListener: Player.Listener? = null
    private var triedFallback = false
    private var reconnectAttempts = 0
    private var reconnectJob: Job? = null
    private var stallWatchdogJob: Job? = null
    private val numberBuffer = StringBuilder()
    private var numberInputJob: Job? = null
    private var playerClockJob: Job? = null

    // Series next-episode playlist
    private var epIds: ArrayList<String> = arrayListOf()
    private var epTitles: ArrayList<String> = arrayListOf()
    private var epExts: ArrayList<String> = arrayListOf()
    private var epIndex: Int = -1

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
        prefs = PrefsManager(this)

        hideSystemBars()

        val title = intent.getStringExtra("title").orEmpty()
        primaryUrl = intent.getStringExtra("url").orEmpty()
        fallbackUrl = intent.getStringExtra("fallback_url").orEmpty()
        currentStreamId = intent.getStringExtra("stream_id").orEmpty()
        seriesId = intent.getStringExtra("series_id").orEmpty()
        streamType = intent.getStringExtra("stream_type").orEmpty()
        categoryId = intent.getStringExtra("category_id") ?: "ALL"
        categoryName = intent.getStringExtra("category_name") ?: "Todos"

        epIds = intent.getStringArrayListExtra("ep_ids") ?: arrayListOf()
        epTitles = intent.getStringArrayListExtra("ep_titles") ?: arrayListOf()
        epExts = intent.getStringArrayListExtra("ep_exts") ?: arrayListOf()
        epIndex = intent.getIntExtra("ep_index", -1)

        val isLive = streamType == StreamType.LIVE
        binding.tvPlayerTitle.text = title
        binding.tvLiveBadge.visibility = if (isLive) View.VISIBLE else View.GONE
        binding.btnDrawer.visibility = if (isLive) View.VISIBLE else View.GONE
        binding.btnRecall.visibility = if (isLive) View.VISIBLE else View.GONE
        binding.btnProtocol.visibility = if (isLive) View.VISIBLE else View.GONE
        binding.btnFavPlayer.visibility = if (currentStreamId.isNotBlank()) View.VISIBLE else View.GONE
        refreshFavoriteButton()
        updateNextEpisodeButton()

        if (isLive && currentStreamId.isNotBlank()) {
            prefs.recordLiveChannel(currentStreamId)
        }

        binding.playerView.setControllerVisibilityListener(
            androidx.media3.ui.PlayerView.ControllerVisibilityListener { visibility ->
                binding.topOverlay.visibility = visibility
                updateCornerClockVisibility()
            }
        )

        binding.btnFavPlayer.setOnClickListener { toggleCurrentFavorite() }
        binding.btnProtocol.setOnClickListener { toggleLiveProtocol() }
        binding.btnDrawer.setOnClickListener { toggleChannelDrawer() }
        binding.btnRecall.setOnClickListener { recallPreviousChannel() }
        binding.btnRecall.setOnLongClickListener {
            showRecentChannelsInPlayer()
            true
        }
        binding.btnNextEpisode.setOnClickListener { playNextEpisode() }

        binding.btnAspect.setOnClickListener {
            resizeIdx = (resizeIdx + 1) % resizeModes.size
            if (usingVlcEngine) {
                vlcPlayer?.videoScale = when (resizeIdx) {
                    1 -> VlcMediaPlayer.ScaleType.SURFACE_FILL
                    2 -> VlcMediaPlayer.ScaleType.SURFACE_16_9
                    else -> VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
                }
                showVlcOverlayTemporarily()
            } else {
                binding.playerView.resizeMode = resizeModes[resizeIdx]
            }
        }

        binding.btnTracks.setOnClickListener {
            if (usingVlcEngine) {
                showVlcAudioTracksDialog()
                return@setOnClickListener
            }
            val p = player ?: return@setOnClickListener
            TrackSelectionDialogBuilder(this, "Áudio", p, C.TRACK_TYPE_AUDIO)
                .setAllowAdaptiveSelections(false)
                .build()
                .show()
        }

        binding.btnSubtitles.setOnClickListener {
            if (usingVlcEngine) {
                showVlcSubtitleTracksDialog()
                return@setOnClickListener
            }
            val p = player ?: return@setOnClickListener
            TrackSelectionDialogBuilder(this, "Legendas", p, C.TRACK_TYPE_TEXT)
                .setAllowAdaptiveSelections(false)
                .build()
                .show()
        }

        binding.btnExternal.setOnClickListener {
            openExternalPlayer(activeLiveUrl())
        }

        binding.rvQuickChannels.layoutManager = LinearLayoutManager(this)

        applySubtitleStyle()
        startPlayerClockIfEnabled()
        if (!DeviceUtils.isTv(this)) {
            setupMobileTouchGestures()
        }

        if (isLive && currentStreamId.isNotBlank()) {
            loadShortEpg(currentStreamId)
        }
    }

    private fun startPlayerClockIfEnabled() {
        playerClockJob?.cancel()
        if (!prefs.isPlayerClockEnabled()) {
            binding.tvPlayerClock.visibility = View.GONE
            return
        }
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        playerClockJob = lifecycleScope.launch {
            while (isActive) {
                binding.tvPlayerClock.text = fmt.format(Date())
                updateCornerClockVisibility()
                delay(15_000)
            }
        }
    }

    private fun updateCornerClockVisibility() {
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        val show = prefs.isPlayerClockEnabled() && !inPip && binding.topOverlay.visibility != View.VISIBLE
        binding.tvPlayerClock.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun showRecentChannelsInPlayer() {
        lifecycleScope.launch {
            val ids = prefs.getRecentLiveChannelIds()
            val list = withContext(Dispatchers.IO) { db.getLiveStreamsByIds(ids) }
            if (list.isEmpty()) {
                Toast.makeText(this@PlayerActivity, "Nenhum canal recente.", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val names = list.mapIndexed { i, c -> "${i + 1}. ${c.name}" }.toTypedArray()
            AlertDialog.Builder(this@PlayerActivity)
                .setTitle("Últimos Canais Assistidos")
                .setItems(names) { _, which ->
                    list.getOrNull(which)?.let { ch -> switchToLiveStream(ch) }
                }
                .setNegativeButton("Fechar", null)
                .show()
        }
    }

    @OptIn(UnstableApi::class)
    private fun applySubtitleStyle() {
        val sv = binding.playerView.subtitleView ?: return
        val textColor = if (prefs.getSubtitleColor() == 1) Color.YELLOW else Color.WHITE
        val style = CaptionStyleCompat(
            textColor,
            Color.TRANSPARENT,
            Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_OUTLINE,
            Color.BLACK,
            null
        )
        sv.setStyle(style)
        val fraction = when (prefs.getSubtitleSize()) {
            0 -> 0.042f
            2 -> 0.072f
            else -> 0.056f
        }
        sv.setFractionalTextSize(fraction)
    }

    private fun showHudBadge(text: String) {
        binding.tvNumberPad.text = text
        binding.tvNumberPad.visibility = View.VISIBLE
        numberInputJob?.cancel()
        numberInputJob = lifecycleScope.launch {
            delay(900)
            if (numberBuffer.isEmpty()) {
                binding.tvNumberPad.visibility = View.GONE
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun setupMobileTouchGestures() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        var gestureMode = 0 // 0=none, 1=brightness, 2=volume
        var startBrightness = 0.5f
        var startVolume = 0
        var maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                gestureMode = 0
                val curB = window.attributes.screenBrightness
                startBrightness = if (curB < 0f) 0.5f else curB
                maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (usingVlcEngine) {
                    if (binding.topOverlay.visibility == View.VISIBLE) {
                        hideVlcOverlay()
                    } else {
                        showVlcOverlayTemporarily()
                    }
                } else {
                    if (binding.playerView.isControllerFullyVisible) {
                        binding.playerView.hideController()
                    } else {
                        binding.playerView.showController()
                    }
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (streamType == StreamType.LIVE) return false
                val w = binding.playerView.width.coerceAtLeast(1)
                if (e.x < w / 2f) {
                    seekBy(-10_000L)
                } else {
                    seekBy(10_000L)
                }
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                val start = e1 ?: return false
                val dx = e2.x - start.x
                val dy = start.y - e2.y
                if (gestureMode == 0) {
                    if (abs(dy) > abs(dx) && abs(dy) > 24f) {
                        val w = binding.root.width.coerceAtLeast(1)
                        gestureMode = if (start.x < w / 2f) 1 else 2
                    } else {
                        return false
                    }
                }
                val h = binding.root.height.coerceAtLeast(1).toFloat()
                val deltaPct = dy / (h * 0.65f)
                if (gestureMode == 1) {
                    val nextB = (startBrightness + deltaPct).coerceIn(0.05f, 1.0f)
                    val lp = window.attributes
                    lp.screenBrightness = nextB
                    window.attributes = lp
                    showHudBadge("☀ ${(nextB * 100).toInt()}%")
                } else if (gestureMode == 2) {
                    val nextV = (startVolume + (deltaPct * maxVolume).toInt()).coerceIn(0, maxVolume)
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextV, 0)
                    val pct = (nextV * 100) / maxVolume
                    showHudBadge("🔊 $pct%")
                }
                return true
            }
        })

        val touchHandler = View.OnTouchListener { _, ev ->
            if (binding.drawerPanel.visibility == View.VISIBLE) return@OnTouchListener false
            detector.onTouchEvent(ev)
        }
        binding.playerView.setOnTouchListener(touchHandler)
        binding.vlcVideoLayout.setOnTouchListener(touchHandler)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !DeviceUtils.isTv(this) &&
            (player?.isPlaying == true || vlcPlayer?.isPlaying == true)
        ) {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            } catch (_: Exception) {
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            binding.topOverlay.visibility = View.GONE
            binding.drawerPanel.visibility = View.GONE
            binding.tvPlayerClock.visibility = View.GONE
            binding.playerView.useController = false
        } else {
            binding.playerView.useController = true
            hideSystemBars()
            updateCornerClockVisibility()
        }
    }

    /**
     * Instant TV Remote Zapping:
     * Intercepts UP/DOWN/CH+/CH- in dispatchKeyEvent BEFORE PlayerView eats them,
     * so you can switch channels immediately even while the banner is visible!
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val drawerOpen = binding.drawerPanel.visibility == View.VISIBLE

            if (drawerOpen && (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                closeChannelDrawer()
                return true
            }

            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                    togglePlayPause()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    player?.play()
                    binding.playerView.showController()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    player?.pause()
                    binding.playerView.showController()
                    return true
                }
            }

            if (streamType == StreamType.LIVE && !drawerOpen) {
                val digit = keyCodeToDigit(event.keyCode)
                if (digit != null) {
                    onNumberKeyPressed(digit)
                    return true
                }
                if (numberBuffer.isNotEmpty() &&
                    (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)
                ) {
                    commitNumberChannel()
                    return true
                }
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                        zapChannel(next = true)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                        zapChannel(next = false)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (!isTopOverlayFocused()) {
                            toggleChannelDrawer()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (!isTopOverlayFocused()) {
                            recallPreviousChannel()
                            return true
                        }
                    }
                }
            } else if (streamType != StreamType.LIVE) {
                val topFocused = isTopOverlayFocused()
                when (event.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        seekBy(15_000L)
                        return true
                    }
                    KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        seekBy(-15_000L)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (!topFocused) {
                            seekBy(15_000L)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (!topFocused) {
                            seekBy(-15_000L)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        binding.playerView.showController()
                        binding.btnTracks.requestFocus()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (topFocused) {
                            binding.playerView.requestFocus()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (!topFocused) {
                            togglePlayPause()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        togglePlayPause()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isTopOverlayFocused(): Boolean {
        if (binding.topOverlay.visibility != View.VISIBLE) return false
        val focused = currentFocus ?: return false
        return focused.id == binding.btnFavPlayer.id ||
            focused.id == binding.btnProtocol.id ||
            focused.id == binding.btnDrawer.id ||
            focused.id == binding.btnRecall.id ||
            focused.id == binding.btnTracks.id ||
            focused.id == binding.btnSubtitles.id ||
            focused.id == binding.btnAspect.id ||
            focused.id == binding.btnExternal.id ||
            focused.id == binding.btnNextEpisode.id
    }

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = (p.currentPosition + deltaMs).coerceIn(0L, dur)
        p.seekTo(target)
        binding.playerView.showController()
        val sec = (deltaMs / 1000L).toInt()
        val label = if (sec > 0) "+${sec}s" else "${sec}s"
        binding.tvNumberPad.text = label
        binding.tvNumberPad.visibility = View.VISIBLE
        numberInputJob?.cancel()
        numberInputJob = lifecycleScope.launch {
            delay(900)
            if (numberBuffer.isEmpty()) {
                binding.tvNumberPad.visibility = View.GONE
            }
        }
    }

    private fun showVlcOverlayTemporarily() {
        binding.topOverlay.visibility = View.VISIBLE
        updateCornerClockVisibility()
        vlcOverlayJob?.cancel()
        vlcOverlayJob = lifecycleScope.launch {
            delay(5000)
            if (usingVlcEngine && binding.drawerPanel.visibility != View.VISIBLE) {
                hideVlcOverlay()
            }
        }
    }

    private fun hideVlcOverlay() {
        vlcOverlayJob?.cancel()
        binding.topOverlay.visibility = View.GONE
        updateCornerClockVisibility()
    }

    private fun showVlcAudioTracksDialog() {
        val mp = vlcPlayer ?: return
        val tracks = mp.audioTracks?.toList().orEmpty()
        if (tracks.isEmpty()) {
            Toast.makeText(this, "Nenhuma faixa de áudio adicional.", Toast.LENGTH_SHORT).show()
            return
        }
        val currentId = mp.audioTrack
        val labels = tracks.map { t ->
            val mark = if (t.id == currentId) " ✓" else ""
            (t.name ?: "Faixa ${t.id}") + mark
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Áudio (LibVLC)")
            .setItems(labels) { _, which ->
                tracks.getOrNull(which)?.let { mp.audioTrack = it.id }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showVlcSubtitleTracksDialog() {
        val mp = vlcPlayer ?: return
        val tracks = mp.spuTracks?.toList().orEmpty()
        if (tracks.isEmpty()) {
            Toast.makeText(this, "Nenhuma legenda disponível.", Toast.LENGTH_SHORT).show()
            return
        }
        val currentId = mp.spuTrack
        val labels = tracks.map { t ->
            val mark = if (t.id == currentId) " ✓" else ""
            (t.name ?: "Legenda ${t.id}") + mark
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Legendas (LibVLC)")
            .setItems(labels) { _, which ->
                tracks.getOrNull(which)?.let { mp.spuTrack = it.id }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun togglePlayPause() {
        if (usingVlcEngine) {
            val mp = vlcPlayer ?: return
            if (mp.isPlaying) mp.pause() else mp.play()
            showVlcOverlayTemporarily()
            return
        }
        val p = player ?: return
        if (p.isPlaying) {
            p.pause()
        } else {
            p.play()
        }
        binding.playerView.showController()
    }

    private fun closeChannelDrawer() {
        (binding.rvQuickChannels.adapter as? QuickChannelAdapter)?.cancelPendingLoads()
        binding.drawerPanel.visibility = View.GONE
    }

    private fun toggleChannelDrawer() {
        if (binding.drawerPanel.visibility == View.VISIBLE) {
            closeChannelDrawer()
            return
        }
        val creds = prefs.getCredentials() ?: return
        val repo = XtreamRepository((application as StreamXApp).okHttpClient, db)
        binding.playerView.hideController()
        binding.drawerPanel.visibility = View.VISIBLE

        lifecycleScope.launch {
            val channels = withContext(Dispatchers.IO) {
                db.getStreamsPaged(StreamType.LIVE, categoryId, "", false, false, 250, 0)
            }
            binding.tvDrawerHeader.text = "${categoryName.uppercase()} • ${channels.size} CANAIS"
            binding.rvQuickChannels.adapter = QuickChannelAdapter(
                scope = lifecycleScope,
                repo = repo,
                creds = creds,
                items = channels,
                activeId = currentStreamId,
                onPick = { picked ->
                    closeChannelDrawer()
                    switchToLiveStream(picked)
                },
                onLongClickFav = { item ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        val nowFav = db.toggleFavorite(item.streamId, item.type)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                this@PlayerActivity,
                                if (nowFav) "★ ${item.name} nos favoritos" else "☆ ${item.name} removido dos favoritos",
                                Toast.LENGTH_SHORT
                            ).show()
                            if (item.streamId == currentStreamId) {
                                binding.btnFavPlayer.text = if (nowFav) "★" else "☆"
                            }
                        }
                    }
                }
            )
            val activePos = channels.indexOfFirst { it.streamId == currentStreamId }.coerceAtLeast(0)
            val lm = binding.rvQuickChannels.layoutManager as? LinearLayoutManager
            val offset = (binding.rvQuickChannels.height / 3).coerceAtLeast(80)
            lm?.scrollToPositionWithOffset(activePos, offset)
            binding.rvQuickChannels.post {
                val vh = binding.rvQuickChannels.findViewHolderForAdapterPosition(activePos)
                if (vh != null) {
                    vh.itemView.requestFocus()
                } else {
                    binding.rvQuickChannels.requestFocus()
                }
            }
        }
    }

    private fun favoriteTargetId(): String {
        return if (streamType == StreamType.SERIES && seriesId.isNotBlank()) seriesId else currentStreamId
    }

    private fun refreshFavoriteButton() {
        val targetId = favoriteTargetId()
        if (targetId.isBlank()) return
        lifecycleScope.launch {
            val item = withContext(Dispatchers.IO) { db.getStreamById(targetId, streamType) }
            binding.btnFavPlayer.text = if (item?.isFavorite == true) "★" else "☆"
        }
    }

    private fun toggleCurrentFavorite() {
        val targetId = favoriteTargetId()
        if (targetId.isBlank()) return
        lifecycleScope.launch(Dispatchers.IO) {
            val nowFav = db.toggleFavorite(targetId, streamType)
            withContext(Dispatchers.Main) {
                binding.btnFavPlayer.text = if (nowFav) "★" else "☆"
                Toast.makeText(
                    this@PlayerActivity,
                    if (nowFav) "Adicionado aos favoritos" else "Removido dos favoritos",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun activeLiveUrl(): String {
        return if (triedFallback && fallbackUrl.isNotBlank()) fallbackUrl else primaryUrl
    }

    private fun isCurrentlyUsingHls(): Boolean {
        return activeLiveUrl().endsWith(".m3u8", ignoreCase = true)
    }

    private fun updateProtocolButton() {
        binding.btnProtocol.text = if (isCurrentlyUsingHls()) "HLS" else "TS"
    }

    private fun cancelLiveStallWatchdog() {
        stallWatchdogJob?.cancel()
        stallWatchdogJob = null
    }

    private fun startLiveStallWatchdog(exo: ExoPlayer) {
        if (streamType != StreamType.LIVE) return
        cancelLiveStallWatchdog()
        stallWatchdogJob = lifecycleScope.launch {
            delay(7000)
            if (player !== exo) return@launch
            if (exo.playbackState != Player.STATE_READY || !exo.isPlaying) {
                val app = application as StreamXApp
                if (!triedFallback && fallbackUrl.isNotBlank()) {
                    triedFallback = true
                    val nowHls = isCurrentlyUsingHls()
                    app.sharedUsingHls = nowHls
                    updateProtocolButton()
                    binding.tvReconnectStatus.text = if (nowHls) "Alternando para HLS..." else "Alternando para MPEG-TS..."
                    binding.tvReconnectStatus.visibility = View.VISIBLE
                    exo.stop()
                    exo.clearMediaItems()
                    exo.setMediaItem((application as StreamXApp).buildMediaItem(fallbackUrl))
                    exo.prepare()
                    exo.playWhenReady = true
                    startLiveStallWatchdog(exo)
                } else if (reconnectAttempts < 3) {
                    reconnectAttempts++
                    binding.tvReconnectStatus.text = "Reconectando ($reconnectAttempts/3)..."
                    binding.tvReconnectStatus.visibility = View.VISIBLE
                    exo.stop()
                    exo.clearMediaItems()
                    exo.setMediaItem((application as StreamXApp).buildMediaItem(activeLiveUrl()))
                    exo.prepare()
                    exo.playWhenReady = true
                    startLiveStallWatchdog(exo)
                }
            }
        }
    }

    private fun toggleLiveProtocol() {
        if (streamType != StreamType.LIVE || fallbackUrl.isBlank()) return
        val app = application as StreamXApp
        cancelLiveStallWatchdog()
        reconnectJob?.cancel()
        reconnectAttempts = 0
        triedFallback = !triedFallback
        val nowHls = isCurrentlyUsingHls()
        app.sharedUsingHls = nowHls
        updateProtocolButton()
        val nextUrl = activeLiveUrl()
        Toast.makeText(
            this,
            if (nowHls) "Alternando para HLS..." else "Alternando para MPEG-TS...",
            Toast.LENGTH_SHORT
        ).show()
        if (usingVlcEngine) {
            playUrlInVlc(nextUrl)
            showVlcOverlayTemporarily()
            return
        }
        val exo = player ?: return
        exo.stop()
        exo.clearMediaItems()
        exo.setMediaItem(app.buildMediaItem(nextUrl))
        exo.prepare()
        exo.playWhenReady = true
        startLiveStallWatchdog(exo)
    }

    private fun recallPreviousChannel() {
        val prevId = prefs.getPrevLiveChannelId()
        if (prevId.isBlank() || prevId == currentStreamId) {
            Toast.makeText(this, "Nenhum canal anterior registrado.", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val prev = withContext(Dispatchers.IO) { db.getStreamById(prevId, StreamType.LIVE) }
            if (prev != null) {
                switchToLiveStream(prev)
            }
        }
    }

    private fun keyCodeToDigit(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> 0
        KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_NUMPAD_1 -> 1
        KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_NUMPAD_2 -> 2
        KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_NUMPAD_3 -> 3
        KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_NUMPAD_4 -> 4
        KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_NUMPAD_5 -> 5
        KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_NUMPAD_6 -> 6
        KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_7 -> 7
        KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_NUMPAD_8 -> 8
        KeyEvent.KEYCODE_9, KeyEvent.KEYCODE_NUMPAD_9 -> 9
        else -> null
    }

    private fun onNumberKeyPressed(digit: Int) {
        if (numberBuffer.length >= 4) {
            numberBuffer.clear()
        }
        numberBuffer.append(digit)
        binding.tvNumberPad.text = numberBuffer.toString()
        binding.tvNumberPad.visibility = View.VISIBLE

        numberInputJob?.cancel()
        numberInputJob = lifecycleScope.launch {
            delay(1500)
            commitNumberChannel()
        }
    }

    private fun commitNumberChannel() {
        numberInputJob?.cancel()
        val typed = numberBuffer.toString().toIntOrNull()
        numberBuffer.clear()
        binding.tvNumberPad.visibility = View.GONE
        if (typed == null || typed <= 0) return

        lifecycleScope.launch {
            val target = withContext(Dispatchers.IO) {
                db.getLiveStreamByIndex(categoryId, typed - 1)
            }
            if (target != null) {
                switchToLiveStream(target)
            } else {
                Toast.makeText(this@PlayerActivity, "Canal $typed não encontrado.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun zapChannel(next: Boolean) {
        lifecycleScope.launch {
            val adjacent = withContext(Dispatchers.IO) {
                db.getAdjacentLiveStream(currentStreamId, categoryId, next)
            } ?: return@launch
            switchToLiveStream(adjacent)
        }
    }

    private fun switchToLiveStream(item: StreamItem) {
        val creds = prefs.getCredentials() ?: return
        cancelLiveStallWatchdog()
        reconnectJob?.cancel()
        reconnectAttempts = 0
        binding.tvReconnectStatus.visibility = View.GONE

        val preferHls = prefs.isPreferHlsLive()
        currentStreamId = item.streamId
        prefs.recordLiveChannel(currentStreamId)
        primaryUrl = creds.buildStreamUrl(item, preferHls = preferHls)
        fallbackUrl = creds.buildStreamUrl(item, preferHls = !preferHls)
        triedFallback = false

        binding.tvPlayerTitle.text = item.name
        binding.epgOverlayBox.visibility = View.GONE
        binding.playerView.showController()

        val app = application as StreamXApp
        app.sharedStreamId = currentStreamId
        app.sharedUsingHls = preferHls
        updateProtocolButton()
        refreshFavoriteButton()

        if (usingVlcEngine) {
            playUrlInVlc(primaryUrl)
            showVlcOverlayTemporarily()
        } else {
            player?.let { exo ->
                exo.stop()
                exo.clearMediaItems()
                exo.setMediaItem((application as StreamXApp).buildMediaItem(primaryUrl))
                exo.prepare()
                exo.playWhenReady = true
                startLiveStallWatchdog(exo)
            }
        }
        loadShortEpg(currentStreamId)
    }

    private fun updateNextEpisodeButton() {
        val hasNext = streamType == StreamType.SERIES && epIndex >= 0 && epIndex + 1 < epIds.size
        binding.btnNextEpisode.visibility = if (hasNext) View.VISIBLE else View.GONE
    }

    private fun playNextEpisode() {
        val creds = prefs.getCredentials() ?: return
        if (epIndex + 1 >= epIds.size) return
        saveCurrentWatchPosition()

        epIndex += 1
        currentStreamId = epIds[epIndex]
        val nextTitle = epTitles.getOrElse(epIndex) { "Próximo Episódio" }
        val nextExt = epExts.getOrElse(epIndex) { "mp4" }
        primaryUrl = creds.buildEpisodeUrl(currentStreamId, nextExt)
        fallbackUrl = ""
        reconnectAttempts = 0

        binding.tvPlayerTitle.text = nextTitle
        updateNextEpisodeButton()
        Toast.makeText(this, "Reproduzindo: $nextTitle", Toast.LENGTH_SHORT).show()

        player?.apply {
            setMediaItem((application as StreamXApp).buildMediaItem(primaryUrl))
            prepare()
            playWhenReady = true
        }
    }

    override fun onStart() {
        super.onStart()
        initPlayer()
    }

    override fun onPause() {
        saveCurrentWatchPosition()
        super.onPause()
    }

    override fun onStop() {
        cancelLiveStallWatchdog()
        reconnectJob?.cancel()
        saveCurrentWatchPosition()
        super.onStop()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode) {
            return
        }
        releasePlayer()
    }

    private fun saveCurrentWatchPosition() {
        val p = player ?: return
        if (streamType == StreamType.LIVE || currentStreamId.isBlank()) return
        val pos = p.currentPosition
        val dur = p.duration
        if (pos > 0) {
            db.saveWatchPosition(currentStreamId, streamType, pos, dur)
            if (streamType == StreamType.SERIES && seriesId.isNotBlank()) {
                db.saveWatchPosition(seriesId, StreamType.SERIES, pos, dur)
                if (dur > 0 && pos >= (dur * 0.90).toLong()) {
                    db.markEpisodeWatched(currentStreamId, seriesId)
                }
            }
        }
    }

    private fun initVlcPlayer() {
        if (vlcPlayer != null || primaryUrl.isBlank()) return
        val app = application as StreamXApp
        app.releaseSharedPlayer()
        usingVlcEngine = true
        binding.playerView.visibility = View.GONE
        binding.vlcVideoLayout.visibility = View.VISIBLE
        updateProtocolButton()
        binding.tvTechBadge.text = if (prefs.isSoftwareVideoDecoder()) "LibVLC • SW" else "LibVLC • HW"
        binding.tvTechBadge.visibility = View.VISIBLE
        showVlcOverlayTemporarily()

        val cacheMs = when (prefs.getBufferProfile()) {
            1 -> 2500
            2 -> 5000
            else -> 1500
        }
        val options = arrayListOf(
            "--network-caching=$cacheMs",
            "--live-caching=$cacheMs",
            "--http-reconnect",
            "--clock-jitter=0",
            "--clock-synchro=0",
            "--drop-late-frames",
            "--skip-frames"
        )
        val vlc = LibVLC(this, options)
        val mp = VlcMediaPlayer(vlc)
        mp.attachViews(binding.vlcVideoLayout, null, false, false)
        mp.setEventListener { event ->
            when (event.type) {
                VlcMediaPlayer.Event.Playing -> runOnUiThread {
                    reconnectAttempts = 0
                    binding.tvReconnectStatus.visibility = View.GONE
                }
                VlcMediaPlayer.Event.Buffering -> runOnUiThread {
                    if (event.buffering >= 99f) {
                        binding.tvReconnectStatus.visibility = View.GONE
                    } else if (binding.tvReconnectStatus.visibility != View.VISIBLE) {
                        binding.tvReconnectStatus.text = "Carregando ${event.buffering.toInt()}%..."
                        binding.tvReconnectStatus.visibility = View.VISIBLE
                    }
                }
                VlcMediaPlayer.Event.EncounteredError, VlcMediaPlayer.Event.EndReached -> runOnUiThread {
                    if (vlcPlayer !== mp) return@runOnUiThread
                    if (!triedFallback && fallbackUrl.isNotBlank()) {
                        triedFallback = true
                        updateProtocolButton()
                        binding.tvReconnectStatus.text = if (isCurrentlyUsingHls()) "Alternando para HLS..." else "Alternando para MPEG-TS..."
                        binding.tvReconnectStatus.visibility = View.VISIBLE
                        playUrlInVlc(fallbackUrl)
                    } else if (reconnectAttempts < 3) {
                        reconnectAttempts++
                        binding.tvReconnectStatus.text = "Reconectando ($reconnectAttempts/3)..."
                        binding.tvReconnectStatus.visibility = View.VISIBLE
                        reconnectJob?.cancel()
                        reconnectJob = lifecycleScope.launch {
                            delay(2000)
                            playUrlInVlc(activeLiveUrl())
                        }
                    } else {
                        binding.tvReconnectStatus.visibility = View.GONE
                        Toast.makeText(this@PlayerActivity, "Sinal indisponível. Tente TS/HLS ou Externo.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        libVlc = vlc
        vlcPlayer = mp
        playUrlInVlc(activeLiveUrl())
    }

    private fun playUrlInVlc(url: String) {
        val vlc = libVlc ?: return
        val mp = vlcPlayer ?: return
        val cacheMs = when (prefs.getBufferProfile()) {
            1 -> 2500
            2 -> 5000
            else -> 1500
        }
        mp.stop()
        val media = Media(vlc, Uri.parse(url)).apply {
            setHWDecoderEnabled(!prefs.isSoftwareVideoDecoder(), false)
            addOption(":network-caching=$cacheMs")
            addOption(":live-caching=$cacheMs")
            addOption(":http-reconnect")
            addOption(":http-user-agent=VLC/3.0.20 LibVLC/3.0.20")
        }
        mp.media = media
        media.release()
        mp.play()
    }

    private fun initPlayer() {
        if (player != null || vlcPlayer != null || primaryUrl.isBlank()) return

        val app = application as StreamXApp
        val isLive = streamType == StreamType.LIVE
        if (isLive && prefs.isUseVlcForLive()) {
            initVlcPlayer()
            return
        }
        usingVlcEngine = false
        binding.vlcVideoLayout.visibility = View.GONE
        binding.playerView.visibility = View.VISIBLE

        val adoptingShared = isLive &&
            app.sharedPlayer != null &&
            app.sharedStreamId == currentStreamId &&
            app.sharedPlayer?.playbackState != Player.STATE_IDLE &&
            app.sharedPlayer?.playbackState != Player.STATE_ENDED

        val exo: ExoPlayer = if (isLive) {
            app.getOrCreateLivePlayer()
        } else {
            app.releaseSharedPlayer()
            val loadControl = app.buildVodLoadControl()
            ExoPlayer.Builder(this, app.buildRenderersFactory())
                .setLoadControl(loadControl)
                .setMediaSourceFactory(app.buildMediaSourceFactory())
                .setAudioAttributes(app.buildAudioAttributes(), true)
                .build()
                .also { app.applyTrackPreferences(it) }
        }

        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    cancelLiveStallWatchdog()
                    reconnectAttempts = 0
                    binding.tvReconnectStatus.visibility = View.GONE
                    updateTechBadge()
                } else if (playbackState == Player.STATE_BUFFERING && isLive) {
                    startLiveStallWatchdog(exo)
                } else if (playbackState == Player.STATE_ENDED && isLive) {
                    // Live stream closed unexpectedly (common on 1-frame drop) — fallback or reconnect
                    cancelLiveStallWatchdog()
                    if (!triedFallback && fallbackUrl.isNotBlank()) {
                        triedFallback = true
                        app.sharedUsingHls = isCurrentlyUsingHls()
                        updateProtocolButton()
                        exo.stop()
                        exo.clearMediaItems()
                        exo.setMediaItem((application as StreamXApp).buildMediaItem(fallbackUrl))
                        exo.prepare()
                        exo.playWhenReady = true
                        startLiveStallWatchdog(exo)
                    } else if (reconnectAttempts < 3) {
                        reconnectAttempts++
                        binding.tvReconnectStatus.text = "Reconectando ($reconnectAttempts/3)..."
                        binding.tvReconnectStatus.visibility = View.VISIBLE
                        reconnectJob?.cancel()
                        reconnectJob = lifecycleScope.launch {
                            delay(2000)
                            exo.stop()
                            exo.clearMediaItems()
                            exo.setMediaItem((application as StreamXApp).buildMediaItem(activeLiveUrl()))
                            exo.prepare()
                            exo.playWhenReady = true
                            startLiveStallWatchdog(exo)
                        }
                    }
                } else if (playbackState == Player.STATE_ENDED && streamType == StreamType.SERIES) {
                    if (seriesId.isNotBlank()) {
                        db.markEpisodeWatched(currentStreamId, seriesId)
                    }
                    if (epIndex >= 0 && epIndex + 1 < epIds.size) {
                        playNextEpisode()
                    }
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                updateTechBadge()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                updateTechBadge()
            }

            override fun onPlayerError(error: PlaybackException) {
                cancelLiveStallWatchdog()
                if (!triedFallback && fallbackUrl.isNotBlank()) {
                    triedFallback = true
                    if (isLive) {
                        app.sharedUsingHls = isCurrentlyUsingHls()
                        updateProtocolButton()
                    }
                    exo.stop()
                    exo.clearMediaItems()
                    exo.setMediaItem((application as StreamXApp).buildMediaItem(fallbackUrl))
                    exo.prepare()
                    exo.playWhenReady = true
                    if (isLive) startLiveStallWatchdog(exo)
                    return
                }
                if (reconnectAttempts < 3) {
                    reconnectAttempts++
                    binding.tvReconnectStatus.text = "Reconectando ($reconnectAttempts/3)..."
                    binding.tvReconnectStatus.visibility = View.VISIBLE
                    reconnectJob?.cancel()
                    reconnectJob = lifecycleScope.launch {
                        delay(2500)
                        val retryUrl = activeLiveUrl()
                        exo.stop()
                        exo.clearMediaItems()
                        exo.setMediaItem((application as StreamXApp).buildMediaItem(retryUrl))
                        exo.prepare()
                        exo.playWhenReady = true
                        if (isLive) startLiveStallWatchdog(exo)
                    }
                } else {
                    binding.tvReconnectStatus.visibility = View.GONE
                    Toast.makeText(
                        this@PlayerActivity,
                        "Sinal indisponível (${error.errorCodeName}). Tente 'TS/HLS' ou 'Externo'.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        exo.addListener(listener)
        playerListener = listener
        binding.playerView.player = exo

        if (adoptingShared) {
            val primaryIsHls = primaryUrl.endsWith(".m3u8", ignoreCase = true)
            triedFallback = (app.sharedUsingHls != primaryIsHls)
            updateProtocolButton()
            exo.playWhenReady = true
            binding.root.post { updateTechBadge() }
            if (exo.playbackState != Player.STATE_READY) startLiveStallWatchdog(exo)
        } else {
            if (isLive) {
                app.sharedStreamId = currentStreamId
                app.sharedUsingHls = primaryUrl.endsWith(".m3u8", ignoreCase = true)
                updateProtocolButton()
            }
            exo.stop()
            exo.clearMediaItems()
            exo.setMediaItem((application as StreamXApp).buildMediaItem(primaryUrl))
            exo.prepare()
            if (isLive) startLiveStallWatchdog(exo)

            if (!isLive && currentStreamId.isNotBlank()) {
                lifecycleScope.launch {
                    val savedPos = withContext(Dispatchers.IO) { db.getWatchPosition(currentStreamId, streamType) }
                    if (savedPos > 10_000L) {
                        exo.seekTo(savedPos)
                        val m = (savedPos / 1000L) / 60L
                        val s = (savedPos / 1000L) % 60L
                        Toast.makeText(this@PlayerActivity, String.format("Retomando de %02d:%02d", m, s), Toast.LENGTH_SHORT).show()
                    }
                }
            }
            exo.playWhenReady = true
        }
        player = exo
    }

    private fun releasePlayer() {
        vlcOverlayJob?.cancel()
        vlcPlayer?.let { mp ->
            try {
                mp.setEventListener(null)
                mp.stop()
                mp.detachViews()
                mp.release()
            } catch (_: Throwable) {
            }
        }
        vlcPlayer = null
        try {
            libVlc?.release()
        } catch (_: Throwable) {
        }
        libVlc = null
        usingVlcEngine = false

        val app = application as StreamXApp
        val p = player
        playerListener?.let { p?.removeListener(it) }
        playerListener = null
        binding.playerView.player = null
        player = null

        cancelLiveStallWatchdog()
        if (streamType == StreamType.LIVE && isFinishing && !DeviceUtils.isCompactMobile(this)) {
            // Keep sharedPlayer alive ONLY when MainActivity has a visible mini-player (TV/tablet)
            app.sharedStreamId = currentStreamId
        } else if (streamType == StreamType.LIVE) {
            app.releaseSharedPlayer()
        } else {
            p?.release()
        }
    }

    private fun updateTechBadge() {
        val exo = player ?: return
        val parts = ArrayList<String>()
        val vf = exo.videoFormat
        if (vf != null && vf.height > 0) {
            parts.add("${vf.height}p")
            if (vf.frameRate > 1f) {
                parts.add("${vf.frameRate.toInt()}fps")
            }
        }
        val af = exo.audioFormat
        if (af != null) {
            val codec = when (af.sampleMimeType) {
                "audio/ac3" -> "AC3"
                "audio/eac3", "audio/eac3-joc" -> "EAC3"
                "audio/vnd.dts", "audio/vnd.dts.hd" -> "DTS"
                "audio/true-hd" -> "TrueHD"
                "audio/mp4a-latm" -> "AAC"
                "audio/mpeg" -> "MP3"
                "audio/opus" -> "OPUS"
                "audio/flac" -> "FLAC"
                else -> af.sampleMimeType?.substringAfter("/")?.uppercase().orEmpty()
            }
            val ch = when {
                af.channelCount >= 6 -> "5.1"
                af.channelCount == 2 -> "2.0"
                af.channelCount == 1 -> "1.0"
                else -> ""
            }
            val audioTag = listOf(codec, ch).filter { it.isNotBlank() }.joinToString(" ")
            if (audioTag.isNotBlank()) parts.add(audioTag)
        }
        val sleepMin = (application as StreamXApp).getSleepRemainingMinutes()
        if (sleepMin > 0) parts.add("⏱ ${sleepMin}m")

        if (parts.isNotEmpty()) {
            binding.tvTechBadge.text = parts.joinToString(" • ")
            binding.tvTechBadge.visibility = View.VISIBLE
        } else {
            binding.tvTechBadge.visibility = View.GONE
        }
    }

    private fun loadShortEpg(streamId: String) {
        val creds = prefs.getCredentials() ?: return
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
