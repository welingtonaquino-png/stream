package com.streamx.lite.ui

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivityPlayerBinding
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var db: IptvDatabase
    private lateinit var prefs: PrefsManager

    private var libVlc: LibVLC? = null
    private var vlcPlayer: VlcMediaPlayer? = null

    private var primaryUrl: String = ""
    private var fallbackUrl: String = ""
    private var currentStreamId: String = ""
    private var seriesId: String = ""
    private var streamType: String = ""
    private var categoryId: String = "ALL"
    private var categoryName: String = "Todos"
    private var triedFallback = false
    private var reconnectAttempts = 0
    private var reconnectJob: Job? = null
    private var overlayHideJob: Job? = null
    private var vodProgressJob: Job? = null
    private val numberBuffer = StringBuilder()
    private var numberInputJob: Job? = null
    private var playerClockJob: Job? = null
    private var pendingResumePosMs: Long = 0L
    private var userSeekingVod: Boolean = false

    // Series next-episode playlist
    private var epIds: ArrayList<String> = arrayListOf()
    private var epTitles: ArrayList<String> = arrayListOf()
    private var epExts: ArrayList<String> = arrayListOf()
    private var epIndex: Int = -1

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
            resizeIdx = (resizeIdx + 1) % 3
            vlcPlayer?.videoScale = when (resizeIdx) {
                1 -> VlcMediaPlayer.ScaleType.SURFACE_FILL
                2 -> VlcMediaPlayer.ScaleType.SURFACE_16_9
                else -> VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
            }
            showOverlayTemporarily()
        }

        binding.btnTracks.setOnClickListener { showAudioTracksDialog() }
        binding.btnSubtitles.setOnClickListener { showSubtitleTracksDialog() }
        binding.btnExternal.setOnClickListener { openExternalPlayer(activeUrl()) }

        // VOD bottom controls
        binding.btnPlayPause.setOnClickListener { togglePlayPause() }
        binding.btnRew10.setOnClickListener { seekBy(-10_000L) }
        binding.btnFwd10.setOnClickListener { seekBy(10_000L) }
        binding.seekVod.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = vlcPlayer?.length ?: 0L
                    if (dur > 0L) {
                        val target = (dur * progress) / 1000L
                        binding.tvCurrentTime.text = formatTime(target)
                    }
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                userSeekingVod = true
                overlayHideJob?.cancel()
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                userSeekingVod = false
                val mp = vlcPlayer ?: return
                val dur = mp.length
                if (dur > 0L && sb != null) {
                    mp.setTime((dur * sb.progress) / 1000L)
                }
                showOverlayTemporarily()
            }
        })

        binding.rvQuickChannels.layoutManager = LinearLayoutManager(this)

        startPlayerClockIfEnabled()
        setupTouchGestures()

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

    private fun showOverlayTemporarily() {
        binding.topOverlay.visibility = View.VISIBLE
        if (streamType != StreamType.LIVE) {
            binding.vodBottomBar.visibility = View.VISIBLE
        } else {
            binding.vodBottomBar.visibility = View.GONE
        }
        updateCornerClockVisibility()
        overlayHideJob?.cancel()
        overlayHideJob = lifecycleScope.launch {
            delay(5000)
            if (!userSeekingVod && binding.drawerPanel.visibility != View.VISIBLE) {
                hideOverlay()
            }
        }
    }

    private fun hideOverlay() {
        overlayHideJob?.cancel()
        binding.topOverlay.visibility = View.GONE
        binding.vodBottomBar.visibility = View.GONE
        updateCornerClockVisibility()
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

    private fun setupTouchGestures() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        var gestureMode = 0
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
                if (binding.topOverlay.visibility == View.VISIBLE) {
                    hideOverlay()
                } else {
                    showOverlayTemporarily()
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (streamType == StreamType.LIVE) return false
                val w = binding.root.width.coerceAtLeast(1)
                if (e.x < w / 2f) seekBy(-10_000L) else seekBy(10_000L)
                return true
            }

            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                if (DeviceUtils.isTv(this@PlayerActivity)) return false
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

        binding.vlcVideoLayout.setOnTouchListener { _, ev ->
            if (binding.drawerPanel.visibility == View.VISIBLE) return@setOnTouchListener false
            detector.onTouchEvent(ev)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !DeviceUtils.isTv(this) &&
            vlcPlayer?.isPlaying == true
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
            hideOverlay()
            closeChannelDrawer()
        } else {
            hideSystemBars()
            updateCornerClockVisibility()
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val drawerOpen = binding.drawerPanel.visibility == View.VISIBLE

            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (drawerOpen) {
                    closeChannelDrawer()
                    return true
                }
                if (binding.topOverlay.visibility == View.VISIBLE) {
                    hideOverlay()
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

                val topFocused = isOverlayFocused()
                when (event.keyCode) {
                    KeyEvent.KEYCODE_CHANNEL_UP -> { zapChannel(next = true); return true }
                    KeyEvent.KEYCODE_CHANNEL_DOWN -> { zapChannel(next = false); return true }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (!topFocused) {
                            zapChannel(next = true)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (!topFocused) {
                            zapChannel(next = false)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (!topFocused) {
                            toggleChannelDrawer()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_MENU -> {
                        toggleChannelDrawer()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (!topFocused) {
                            if (binding.topOverlay.visibility == View.VISIBLE) hideOverlay() else showOverlayTemporarily()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        togglePlayPause()
                        return true
                    }
                }
            } else if (streamType != StreamType.LIVE) {
                val overlayFocused = isOverlayFocused()
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (!overlayFocused) { seekBy(-10_000L); return true }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (!overlayFocused) { seekBy(10_000L); return true }
                    }
                    KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-15_000L); return true }
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(15_000L); return true }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (binding.topOverlay.visibility != View.VISIBLE) {
                            showOverlayTemporarily()
                            binding.btnPlayPause.requestFocus()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (!overlayFocused) {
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

    private fun isOverlayFocused(): Boolean {
        if (binding.topOverlay.visibility != View.VISIBLE && binding.vodBottomBar.visibility != View.VISIBLE) return false
        val focused = currentFocus ?: return false
        return focused.id == binding.btnFavPlayer.id ||
            focused.id == binding.btnProtocol.id ||
            focused.id == binding.btnDrawer.id ||
            focused.id == binding.btnRecall.id ||
            focused.id == binding.btnTracks.id ||
            focused.id == binding.btnSubtitles.id ||
            focused.id == binding.btnAspect.id ||
            focused.id == binding.btnExternal.id ||
            focused.id == binding.btnNextEpisode.id ||
            focused.id == binding.btnPlayPause.id ||
            focused.id == binding.btnRew10.id ||
            focused.id == binding.btnFwd10.id ||
            focused.id == binding.seekVod.id
    }

    private fun seekBy(deltaMs: Long) {
        val mp = vlcPlayer ?: return
        val dur = mp.length
        if (dur <= 0L) return
        val target = (mp.time + deltaMs).coerceIn(0L, dur)
        mp.setTime(target)
        showOverlayTemporarily()
        val sec = (deltaMs / 1000L).toInt()
        showHudBadge(if (sec > 0) "+${sec}s" else "${sec}s")
    }

    private fun togglePlayPause() {
        val mp = vlcPlayer ?: return
        if (mp.isPlaying) {
            mp.pause()
            binding.btnPlayPause.text = "▶"
        } else {
            mp.play()
            binding.btnPlayPause.text = "⏸"
        }
        showOverlayTemporarily()
    }

    private fun showAudioTracksDialog() {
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
            .setTitle("Áudio")
            .setItems(labels) { _, which ->
                tracks.getOrNull(which)?.let { mp.setAudioTrack(it.id) }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showSubtitleTracksDialog() {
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
            .setTitle("Legendas")
            .setItems(labels) { _, which ->
                tracks.getOrNull(which)?.let { mp.setSpuTrack(it.id) }
            }
            .setNegativeButton("Fechar", null)
            .show()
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
        hideOverlay()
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
                if (vh != null) vh.itemView.requestFocus() else binding.rvQuickChannels.requestFocus()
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

    private fun activeUrl(): String {
        return if (triedFallback && fallbackUrl.isNotBlank()) fallbackUrl else primaryUrl
    }

    private fun isCurrentlyUsingHls(): Boolean {
        return activeUrl().endsWith(".m3u8", ignoreCase = true)
    }

    private fun updateProtocolButton() {
        binding.btnProtocol.text = if (isCurrentlyUsingHls()) "HLS" else "TS"
    }

    private fun toggleLiveProtocol() {
        if (streamType != StreamType.LIVE || fallbackUrl.isBlank()) return
        reconnectJob?.cancel()
        reconnectAttempts = 0
        triedFallback = !triedFallback
        val nowHls = isCurrentlyUsingHls()
        updateProtocolButton()
        Toast.makeText(
            this,
            if (nowHls) "Alternando para HLS..." else "Alternando para MPEG-TS...",
            Toast.LENGTH_SHORT
        ).show()
        playUrlInVlc(activeUrl())
        showOverlayTemporarily()
    }

    private fun recallPreviousChannel() {
        val prevId = prefs.getPrevLiveChannelId()
        if (prevId.isBlank() || prevId == currentStreamId) {
            Toast.makeText(this, "Nenhum canal anterior registrado.", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val prev = withContext(Dispatchers.IO) { db.getStreamById(prevId, StreamType.LIVE) }
            if (prev != null) switchToLiveStream(prev)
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
        if (numberBuffer.length >= 4) numberBuffer.clear()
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
            val target = withContext(Dispatchers.IO) { db.getLiveStreamByIndex(categoryId, typed - 1) }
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
        updateProtocolButton()
        refreshFavoriteButton()
        playUrlInVlc(primaryUrl)
        showOverlayTemporarily()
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
        triedFallback = false
        reconnectAttempts = 0
        pendingResumePosMs = 0L

        binding.tvPlayerTitle.text = nextTitle
        updateNextEpisodeButton()
        Toast.makeText(this, "Reproduzindo: $nextTitle", Toast.LENGTH_SHORT).show()
        playUrlInVlc(primaryUrl)
        showOverlayTemporarily()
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
        reconnectJob?.cancel()
        saveCurrentWatchPosition()
        super.onStop()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode) {
            return
        }
        releasePlayer()
    }

    private fun saveCurrentWatchPosition() {
        val mp = vlcPlayer ?: return
        if (streamType == StreamType.LIVE || currentStreamId.isBlank()) return
        val pos = mp.time
        val dur = mp.length
        if (pos > 0L) {
            db.saveWatchPosition(currentStreamId, streamType, pos, dur)
            if (streamType == StreamType.SERIES && seriesId.isNotBlank()) {
                db.saveWatchPosition(seriesId, StreamType.SERIES, pos, dur)
                if (dur > 0L && pos >= (dur * 0.90).toLong()) {
                    db.markEpisodeWatched(currentStreamId, seriesId)
                }
            }
        }
    }

    private fun initPlayer() {
        if (vlcPlayer != null || primaryUrl.isBlank()) return
        val app = application as StreamXApp
        val isLive = streamType == StreamType.LIVE

        updateProtocolButton()
        val decTag = if (prefs.isSoftwareVideoDecoder()) "SW" else "HW"
        val sleepMin = app.getSleepRemainingMinutes()
        val sleepTag = if (sleepMin > 0) " • ⏱ ${sleepMin}m" else ""
        binding.tvTechBadge.text = "LibVLC • $decTag$sleepTag"
        binding.tvTechBadge.visibility = View.VISIBLE
        showOverlayTemporarily()

        val vlc = app.createLibVlc(this, isLive)
        val mp = VlcMediaPlayer(vlc)
        mp.attachViews(binding.vlcVideoLayout, null, true, false)

        mp.setEventListener { event ->
            when (event.type) {
                VlcMediaPlayer.Event.Playing -> runOnUiThread {
                    if (vlcPlayer !== mp) return@runOnUiThread
                    reconnectAttempts = 0
                    binding.tvReconnectStatus.visibility = View.GONE
                    binding.btnPlayPause.text = "⏸"
                    if (!isLive && pendingResumePosMs > 10_000L) {
                        val resumeTarget = pendingResumePosMs
                        pendingResumePosMs = 0L
                        mp.setTime(resumeTarget)
                        Toast.makeText(
                            this@PlayerActivity,
                            "Retomando de ${formatTime(resumeTarget)}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                VlcMediaPlayer.Event.Paused -> runOnUiThread {
                    if (vlcPlayer === mp) binding.btnPlayPause.text = "▶"
                }
                VlcMediaPlayer.Event.Buffering -> runOnUiThread {
                    if (vlcPlayer !== mp) return@runOnUiThread
                    if (event.buffering >= 99f) {
                        binding.tvReconnectStatus.visibility = View.GONE
                    } else if (binding.tvReconnectStatus.visibility != View.VISIBLE) {
                        binding.tvReconnectStatus.text = "Carregando ${event.buffering.toInt()}%..."
                        binding.tvReconnectStatus.visibility = View.VISIBLE
                    }
                }
                VlcMediaPlayer.Event.EndReached -> runOnUiThread {
                    if (vlcPlayer !== mp) return@runOnUiThread
                    if (isLive) {
                        handleLiveDropOrError()
                    } else if (streamType == StreamType.SERIES) {
                        if (seriesId.isNotBlank()) {
                            db.markEpisodeWatched(currentStreamId, seriesId)
                        }
                        if (epIndex >= 0 && epIndex + 1 < epIds.size) {
                            playNextEpisode()
                        } else {
                            finish()
                        }
                    } else {
                        finish()
                    }
                }
                VlcMediaPlayer.Event.EncounteredError -> runOnUiThread {
                    if (vlcPlayer !== mp) return@runOnUiThread
                    if (isLive) {
                        handleLiveDropOrError()
                    } else {
                        binding.tvReconnectStatus.visibility = View.GONE
                        Toast.makeText(
                            this@PlayerActivity,
                            "Erro ao reproduzir vídeo. Tente 'Externo'.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

        libVlc = vlc
        vlcPlayer = mp

        if (!isLive && currentStreamId.isNotBlank()) {
            lifecycleScope.launch {
                val savedPos = withContext(Dispatchers.IO) { db.getWatchPosition(currentStreamId, streamType) }
                pendingResumePosMs = savedPos
                playUrlInVlc(activeUrl())
                startVodProgressUpdater()
            }
        } else {
            playUrlInVlc(activeUrl())
        }
    }

    private fun handleLiveDropOrError() {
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
                playUrlInVlc(activeUrl())
            }
        } else {
            binding.tvReconnectStatus.visibility = View.GONE
            Toast.makeText(this, "Sinal indisponível. Tente 'TS/HLS' ou 'Externo'.", Toast.LENGTH_LONG).show()
        }
    }

    private fun playUrlInVlc(url: String) {
        val vlc = libVlc ?: return
        val mp = vlcPlayer ?: return
        val isLive = streamType == StreamType.LIVE
        val cacheMs = (application as StreamXApp).getCacheMs(isLive)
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

    private fun startVodProgressUpdater() {
        vodProgressJob?.cancel()
        vodProgressJob = lifecycleScope.launch {
            while (isActive) {
                val mp = vlcPlayer
                if (mp != null && !userSeekingVod) {
                    val pos = mp.time.coerceAtLeast(0L)
                    val dur = mp.length.coerceAtLeast(0L)
                    binding.tvCurrentTime.text = formatTime(pos)
                    binding.tvTotalTime.text = formatTime(dur)
                    if (dur > 0L) {
                        binding.seekVod.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                    }
                }
                delay(1000)
            }
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    private fun releasePlayer() {
        overlayHideJob?.cancel()
        vodProgressJob?.cancel()
        reconnectJob?.cancel()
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
            startActivity(Intent.createChooser(intent, "Abrir com player externo"))
        } catch (_: Exception) {
            Toast.makeText(this, "Nenhum player externo encontrado.", Toast.LENGTH_SHORT).show()
        }
    }
}
