package com.streamx.lite.ui

import com.streamx.lite.R

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import android.graphics.Color
import android.widget.TextView
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.SeekBar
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
import android.text.InputType
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import com.streamx.lite.model.EpgProgram
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.io.File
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
    private var isTouchLocked = false
    private val speedSteps = floatArrayOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    private var speedIdx = 1
    private var streamInfoJob: Job? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var currentNextEpg: EpgProgram? = null
    private var epgLoadJob: Job? = null
    private var hideBlocked: Boolean = false

    private val srtPickerLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            attachLocalSubtitleUri(uri)
        }
    }

    private var primaryUrl: String = ""
    private var fallbackUrl: String = ""
    private var currentStreamId: String = ""
    private var seriesId: String = ""
    private var streamType: String = ""
    private var isCatchupPlayback: Boolean = false
    private var categoryId: String = "ALL"
    private var categoryName: String = "Todos"
    private var triedFallback = false
    private var reconnectJob: Job? = null
    private var freezeWatchdogJob: Job? = null
    private var blackScreenCheckJob: Job? = null
    private var videoVoutCount: Int = 0
    private var forceSoftwareForSession: Boolean = false
    private var autoSwFallbackTried: Boolean = false
    private var zapTuneJob: Job? = null
    private var reconnectAttempts = 0
    @Volatile private var lastVlcProgressMs: Long = 0L
    @Volatile private var lastObservedMediaTimeMs: Long = -1L
    @Volatile private var bufferingSinceMs: Long = 0L
    private var sessionBufferBoostMs: Int = 0
    private var playbackStartedOnce: Boolean = false
    private val rebufferTimestampsMs = ArrayDeque<Long>()
    private var lastAutoBoostAtMs: Long = 0L
    @Volatile private var userPausedPlayback: Boolean = false
    private var manualAudioSelected: Boolean = false
    private var manualSubSelected: Boolean = false
    private var lastPeriodicSaveAtMs: Long = 0L
    private var nextEpCountdownJob: Job? = null
    private var nextEpCountdownDismissed = false
    private var overlayHideJob: Job? = null
    private var vodProgressJob: Job? = null
    private val numberBuffer = StringBuilder()
    private var numberInputJob: Job? = null
    private var playerClockJob: Job? = null
    private var pendingResumePosMs: Long = 0L
    private var userSeekingVod: Boolean = false
    private var scrubPendingTargetMs: Long = -1L
    private var scrubStartTimeMs: Long = 0L
    private var scrubHoldCount: Int = 0
    private var lastScrubInputMs: Long = 0L
    private var scrubCommitJob: Job? = null
    private var introSkippedForEpisode: Boolean = false
    private var skipIntroAutoDismissed: Boolean = false
    private var skipIntroStage: Int = 0
    private var skipIntroHideJob: Job? = null
    private var contentPlot: String = ""
    private var startFromBeginning: Boolean = false
    private var pauseInfoJob: Job? = null
    private var lastBackPressMs: Long = 0L
    private var aspectModeIdx: Int = 0
    private val aspectModes = arrayOf(
        "Automático" to VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT,
        "Preencher (Zoom)" to VlcMediaPlayer.ScaleType.SURFACE_FILL,
        "16:9" to VlcMediaPlayer.ScaleType.SURFACE_16_9,
        "4:3" to VlcMediaPlayer.ScaleType.SURFACE_4_3,
        "Original" to VlcMediaPlayer.ScaleType.SURFACE_ORIGINAL
    )

    // Series next-episode playlist
    private var epIds: ArrayList<String> = arrayListOf()
    private var epTitles: ArrayList<String> = arrayListOf()
    private var epExts: ArrayList<String> = arrayListOf()
    private var epIndex: Int = -1

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeUtils.wrapContextWithFontScale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        db = (application as StreamXApp).database
        prefs = PrefsManager(this)
        hideBlocked = intent.getBooleanExtra("hide_blocked", prefs.hasParentalPin())

        hideSystemBars()

        val title = intent.getStringExtra("title").orEmpty()
        primaryUrl = intent.getStringExtra("url").orEmpty()
        fallbackUrl = intent.getStringExtra("fallback_url").orEmpty()
        currentStreamId = intent.getStringExtra("stream_id").orEmpty()
        seriesId = intent.getStringExtra("series_id").orEmpty()
        streamType = intent.getStringExtra("stream_type").orEmpty()
        isCatchupPlayback = intent.getBooleanExtra("is_catchup", false)
        contentPlot = intent.getStringExtra("plot").orEmpty()
        startFromBeginning = intent.getBooleanExtra("start_from_beginning", false)
        categoryId = intent.getStringExtra("category_id") ?: "ALL"
        categoryName = intent.getStringExtra("category_name") ?: "Todos"

        epIds = intent.getStringArrayListExtra("ep_ids") ?: arrayListOf()
        epTitles = intent.getStringArrayListExtra("ep_titles") ?: arrayListOf()
        epExts = intent.getStringArrayListExtra("ep_exts") ?: arrayListOf()
        epIndex = intent.getIntExtra("ep_index", -1)

        val isLive = streamType == StreamType.LIVE && !isCatchupPlayback
        binding.tvPlayerTitle.text = title
        if (isCatchupPlayback) {
            binding.tvLiveBadge.text = "⏪ REPLAY"
            binding.tvLiveBadge.visibility = View.VISIBLE
        } else {
            binding.tvLiveBadge.visibility = if (isLive) View.VISIBLE else View.GONE
        }
        binding.btnDrawer.visibility = if (isLive) View.VISIBLE else View.GONE
        binding.btnFavPlayer.visibility = if (currentStreamId.isNotBlank() && !isCatchupPlayback) View.VISIBLE else View.GONE
        refreshFavoriteButton()
        updateNextEpisodeButton()
        if (!isLive) {
            binding.topOverlay.setBackgroundResource(com.streamx.lite.R.drawable.bg_netflix_top_scrim)
        }
        binding.btnEpisodes.visibility = if (streamType == StreamType.SERIES && epIds.size > 1) View.VISIBLE else View.GONE

        if (isLive && currentStreamId.isNotBlank()) {
            prefs.recordLiveChannel(currentStreamId)
        }

        binding.btnFavPlayer.setOnClickListener { toggleCurrentFavorite() }
        binding.btnDrawer.setOnClickListener { toggleChannelDrawer() }
        binding.btnNextEpisode.setOnClickListener { playNextEpisode() }
        binding.btnNextEpNow.setOnClickListener {
            cancelNextEpisodeCountdown(dismissed = true)
            playNextEpisode()
        }
        binding.btnNextEpCancel.setOnClickListener {
            cancelNextEpisodeCountdown(dismissed = true)
        }

        binding.btnTracks.setOnClickListener { showAudioTracksDialog() }
        binding.btnSubtitles.setOnClickListener { showSubtitleTracksDialog() }
        binding.btnLockScreen.setOnClickListener { setTouchLocked(true) }
        binding.btnMoreOptions.setOnClickListener { togglePlayerOptionsDrawer() }
        binding.btnCloseOptDrawer.setOnClickListener { closePlayerOptionsDrawer() }
        binding.optNightMode.setOnClickListener {
            val next = if (prefs.getAudioLevelerMode() == 3) 2 else 3
            prefs.setAudioLevelerMode(next)
            refreshPlayerOptionsLabels()
            showHudBadge(if (next == 3) "🌙 Modo Noturno Ativado" else "Modo Noturno Desligado")
            reloadPlayerAtCurrentPosition()
        }
        binding.optAspectRatio.setOnClickListener {
            cycleAspectRatio(showOverlay = false)
            refreshPlayerOptionsLabels()
        }
        binding.optAudioTracks.setOnClickListener {
            closePlayerOptionsDrawer()
            binding.btnTracks.performClick()
        }
        binding.optSubtitles.setOnClickListener {
            closePlayerOptionsDrawer()
            binding.btnSubtitles.performClick()
        }
        binding.optLockTouch.setOnClickListener {
            closePlayerOptionsDrawer()
            binding.btnLockScreen.performClick()
        }
        binding.optAllMore.setOnClickListener {
            closePlayerOptionsDrawer()
            showMoreOptionsDialog()
        }
        binding.btnUnlockOverlay.setOnClickListener { setTouchLocked(false) }
        binding.btnSpeed.setOnClickListener {
            speedIdx = (speedIdx + 1) % speedSteps.size
            val rate = speedSteps[speedIdx]
            vlcPlayer?.setRate(rate)
            val label = "${rate}x"
            binding.btnSpeed.text = label
            showHudBadge("Velocidade $label")
            showOverlayTemporarily()
        }
        binding.btnEpisodes.setOnClickListener { toggleEpisodesDrawer() }
        binding.btnCloseEpDrawer.setOnClickListener { closeEpisodesDrawer() }
        binding.btnSkipIntro.setOnClickListener {
            val mp = vlcPlayer ?: return@setOnClickListener
            val dur = mp.length
            if (dur <= 0L) return@setOnClickListener
            val jumpMs = if (skipIntroStage == 0) 95_000L else 30_000L
            val target = (mp.time.coerceAtLeast(0L) + jumpMs).coerceAtMost((dur - 5_000L).coerceAtLeast(0L))
            scrubCommitJob?.cancel()
            pauseInfoJob?.cancel()
            skipIntroHideJob?.cancel()
            scrubPendingTargetMs = -1L
            userSeekingVod = false
            binding.tvSeekPreviewPill.visibility = View.GONE
            binding.root.post {
                try {
                    vlcPlayer?.setTime(target)
                } catch (_: Throwable) {
                }
            }
            if (skipIntroStage == 0) {
                skipIntroStage = 1
                introSkippedForEpisode = true
                binding.btnSkipIntro.animate().cancel()
                binding.btnSkipIntro.alpha = 1f
                binding.btnSkipIntro.text = "Pular mais +30s ⏭"
                binding.btnSkipIntro.visibility = View.VISIBLE
                showHudBadge("Abertura pulada (+1m 35s)")
                scheduleSkipIntroFadeOut(6500L)
            } else {
                showHudBadge("+30s")
                binding.btnSkipIntro.animate().cancel()
                binding.btnSkipIntro.alpha = 1f
                scheduleSkipIntroFadeOut(4500L)
            }
        }
        binding.tvEpgNext.setOnClickListener {
            val prog = currentNextEpg ?: return@setOnClickListener
            val c = prefs.getCredentials() ?: return@setOnClickListener
            val item = StreamItem(currentStreamId, binding.tvPlayerTitle.text.toString(), StreamType.LIVE, categoryId, "", "ts")
            val choices = arrayOf(
                "🔔 Apenas notificar quando começar",
                "📺 Mudar automaticamente para este canal"
            )
            AlertDialog.Builder(this@PlayerActivity)
                .setTitle("Lembrete: ${prog.title} (${prog.startLabel})")
                .setItems(choices) { _, which ->
                    val autoSwitch = (which == 1)
                    val ok = (application as StreamXApp).scheduleProgramReminder(item, prog, c, autoSwitch = autoSwitch)
                    val modeTxt = if (autoSwitch) " (troca automática)" else ""
                    AppToast.show(
                        this@PlayerActivity,
                        if (ok) "⏰ Lembrete agendado$modeTxt: ${prog.title} (${prog.startLabel})" else "Este programa já começou.",
                        longDuration = true
                    )
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        // VOD bottom + Netflix center controls
        binding.btnPlayPause.setOnClickListener { togglePlayPause() }
        binding.btnRew10.setOnClickListener { queueNetflixSeek(-1) }
        binding.btnFwd10.setOnClickListener { queueNetflixSeek(1) }
        binding.seekVod.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = vlcPlayer?.length ?: 0L
                    if (dur > 0L) {
                        val target = (dur * progress) / 1000L
                        binding.tvCurrentTime.text = formatTime(target)
                        binding.tvTotalTime.text = "-${formatTime((dur - target).coerceAtLeast(0L))}"
                        binding.tvSeekPreviewPill.text = formatTime(target)
                        binding.tvSeekPreviewPill.visibility = View.VISIBLE
                    }
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {
                userSeekingVod = true
                scrubCommitJob?.cancel()
                scrubPendingTargetMs = -1L
                overlayHideJob?.cancel()
            }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                userSeekingVod = false
                binding.tvSeekPreviewPill.visibility = View.GONE
                val mp = vlcPlayer ?: return
                val dur = mp.length
                if (dur > 0L && sb != null) {
                    mp.setTime((dur * sb.progress) / 1000L)
                }
                showOverlayTemporarily()
            }
        })

        binding.rvQuickChannels.layoutManager = object : LinearLayoutManager(this) {
            override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
                val itemView = findContainingItemView(focused) ?: return super.onInterceptFocusSearch(focused, direction)
                val pos = getPosition(itemView)
                if (pos == androidx.recyclerview.widget.RecyclerView.NO_POSITION) {
                    return super.onInterceptFocusSearch(focused, direction)
                }
                if (direction == View.FOCUS_DOWN) {
                    if (pos >= itemCount - 1) return focused
                    val next = findViewByPosition(pos + 1)
                    if (next != null) return next
                    scrollToPosition(pos + 1)
                    return focused
                } else if (direction == View.FOCUS_UP) {
                    if (pos <= 0) return focused
                    val prev = findViewByPosition(pos - 1)
                    if (prev != null) return prev
                    scrollToPosition(pos - 1)
                    return focused
                }
                return super.onInterceptFocusSearch(focused, direction)
            }
        }
        binding.rvQuickChannels.setHasFixedSize(true)
        binding.rvQuickChannels.setItemViewCacheSize(24)
        binding.rvQuickChannels.itemAnimator = null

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

    private fun showOverlayTemporarily(focusTop: Boolean = false) {
        val wasHidden = binding.topOverlay.visibility != View.VISIBLE
        MotionUtils.fadeSlideInTop(binding.topOverlay)
        if (streamType != StreamType.LIVE) {
            MotionUtils.fadeSlideInBottom(binding.vodBottomBar)
            if (focusTop) {
                binding.btnTracks.post { binding.btnTracks.requestFocus() }
            } else if (wasHidden || currentFocus == null || currentFocus?.id == binding.btnFavPlayer.id) {
                binding.btnPlayPause.post { binding.btnPlayPause.requestFocus() }
            }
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
        currentFocus?.clearFocus()
        MotionUtils.fadeSlideOutTop(binding.topOverlay)
        MotionUtils.fadeSlideOutBottom(binding.vodBottomBar)
        updateCornerClockVisibility()
    }

    private fun showHudBadge(text: String) {
        binding.tvNumberPad.text = text
        MotionUtils.fadeInSoft(binding.tvNumberPad, 140L)
        numberInputJob?.cancel()
        numberInputJob = lifecycleScope.launch {
            delay(900)
            if (numberBuffer.isEmpty()) {
                MotionUtils.fadeOutSoft(binding.tvNumberPad, 200L)
            }
        }
    }

    private fun setupTouchGestures() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        var gestureMode = 0
        var startBrightness = 0.5f
        var startVolume = 0
        var maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        var swipeSeekStartMs = 0L
        var swipeSeekTargetMs = -1L

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                gestureMode = 0
                swipeSeekTargetMs = -1L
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
                if (e.x < w / 2f) {
                    queueNetflixSeek(-1)
                    showHudBadge("⏪ -10s")
                } else {
                    queueNetflixSeek(1)
                    showHudBadge("+10s ⏩")
                }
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
                    } else if (streamType != StreamType.LIVE && abs(dx) > abs(dy) && abs(dx) > 28f) {
                        val mp = vlcPlayer ?: return false
                        if (mp.length <= 0L) return false
                        gestureMode = 3
                        userSeekingVod = true
                        scrubCommitJob?.cancel()
                        scrubPendingTargetMs = -1L
                        swipeSeekStartMs = mp.time.coerceAtLeast(0L)
                        swipeSeekTargetMs = swipeSeekStartMs
                        binding.vodBottomBar.visibility = View.VISIBLE
                        overlayHideJob?.cancel()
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
                } else if (gestureMode == 3) {
                    val mp = vlcPlayer ?: return false
                    val dur = mp.length
                    if (dur <= 0L) return false
                    val w = binding.root.width.coerceAtLeast(1).toFloat()
                    val deltaMs = ((dx / w) * 180_000f).toLong()
                    val target = (swipeSeekStartMs + deltaMs).coerceIn(0L, dur)
                    swipeSeekTargetMs = target
                    binding.seekVod.progress = ((target * 1000L) / dur).toInt().coerceIn(0, 1000)
                    binding.tvCurrentTime.text = formatTime(target)
                    binding.tvTotalTime.text = "-${formatTime((dur - target).coerceAtLeast(0L))}"
                    val diff = target - swipeSeekStartMs
                    binding.tvSeekPreviewPill.text = "${formatTime(target)}  •  ${formatDeltaShort(diff)}"
                    binding.tvSeekPreviewPill.visibility = View.VISIBLE
                }
                return true
            }
        })

        binding.vlcVideoLayout.setOnTouchListener { _, ev ->
            if (isTouchLocked) {
                if (ev.action == MotionEvent.ACTION_UP) {
                    binding.btnUnlockOverlay.visibility = View.VISIBLE
                }
                return@setOnTouchListener true
            }
            if (binding.drawerPanel.visibility == View.VISIBLE) return@setOnTouchListener false
            val handled = detector.onTouchEvent(ev)
            if ((ev.action == MotionEvent.ACTION_UP || ev.action == MotionEvent.ACTION_CANCEL) && gestureMode == 3) {
                gestureMode = 0
                userSeekingVod = false
                binding.tvSeekPreviewPill.visibility = View.GONE
                val target = swipeSeekTargetMs
                swipeSeekTargetMs = -1L
                if (target >= 0L) {
                    vlcPlayer?.setTime(target)
                }
                showOverlayTemporarily()
                return@setOnTouchListener true
            }
            handled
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
        if (VolumeHudHelper.handleKeyEvent(this, event)) return true
        if (event.action == KeyEvent.ACTION_DOWN) {
            val drawerOpen = binding.drawerPanel.visibility == View.VISIBLE
            val epDrawerOpen = binding.episodeDrawerPanel.visibility == View.VISIBLE
            val optDrawerOpen = binding.playerOptionsDrawerPanel.visibility == View.VISIBLE

            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (optDrawerOpen) {
                    closePlayerOptionsDrawer()
                    return true
                }
                if (epDrawerOpen) {
                    closeEpisodesDrawer()
                    return true
                }
                if (drawerOpen) {
                    closeChannelDrawer()
                    return true
                }
                if (binding.pauseInfoOverlay.visibility == View.VISIBLE) {
                    hidePauseInfoOverlay()
                    return true
                }
                if (binding.topOverlay.visibility == View.VISIBLE) {
                    hideOverlay()
                    return true
                }
                if (streamType != StreamType.LIVE) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastBackPressMs > 2200L) {
                        lastBackPressMs = now
                        showHudBadge("Aperte Voltar novamente para sair")
                        return true
                    }
                }
            }

            val isMenuKey =
                event.keyCode == KeyEvent.KEYCODE_MENU ||
                event.keyCode == KeyEvent.KEYCODE_SETTINGS ||
                event.keyCode == KeyEvent.KEYCODE_GUIDE ||
                event.keyCode == KeyEvent.KEYCODE_BOOKMARK ||
                event.keyCode == KeyEvent.KEYCODE_TV_CONTENTS_MENU ||
                event.keyCode == KeyEvent.KEYCODE_TV_MEDIA_CONTEXT_MENU

            if (isMenuKey) {
                if (streamType == StreamType.LIVE) {
                    toggleChannelDrawer()
                    return true
                }
                if (streamType == StreamType.SERIES && epIds.isNotEmpty()) {
                    toggleEpisodesDrawer()
                    return true
                }
            }

            if (streamType == StreamType.LIVE && !drawerOpen) {
                val digit = keyCodeToDigit(event.keyCode)
                if (digit != null) {
                    if (digit == 0 && numberBuffer.isEmpty()) {
                        recallPreviousChannel()
                        return true
                    }
                    onNumberKeyPressed(digit)
                    return true
                }
                if (event.keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS || event.keyCode == KeyEvent.KEYCODE_LAST_CHANNEL) {
                    recallPreviousChannel()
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
                        zapChannel(next = true)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        zapChannel(next = false)
                        return true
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
                    KeyEvent.KEYCODE_MEDIA_PLAY -> {
                        setPlaying(true)
                        return true
                    }
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                        setPlaying(false)
                        return true
                    }
                }
            } else if (streamType != StreamType.LIVE && !epDrawerOpen && !optDrawerOpen) {
                val overlayFocused = isOverlayFocused()
                val curId = currentFocus?.id
                val directScrubFocus = !overlayFocused ||
                    curId == binding.seekVod.id ||
                    curId == binding.btnPlayPause.id
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (directScrubFocus) { queueNetflixSeek(-1); return true }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (directScrubFocus) { queueNetflixSeek(1); return true }
                    }
                    KeyEvent.KEYCODE_MEDIA_REWIND -> { queueNetflixSeek(-1, 15_000L); return true }
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { queueNetflixSeek(1, 15_000L); return true }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (binding.topOverlay.visibility != View.VISIBLE) {
                            showOverlayTemporarily(focusTop = true)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (binding.topOverlay.visibility != View.VISIBLE) {
                            showOverlayTemporarily(focusTop = false)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (scrubPendingTargetMs >= 0L) {
                            commitPendingSeekNow()
                            return true
                        }
                        if (!overlayFocused) {
                            togglePlayPause()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        togglePlayPause()
                        return true
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY -> {
                        setPlaying(true)
                        return true
                    }
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                        setPlaying(false)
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
            focused.id == binding.btnDrawer.id ||
            focused.id == binding.btnTracks.id ||
            focused.id == binding.btnSubtitles.id ||
            focused.id == binding.btnMoreOptions.id ||
            focused.id == binding.btnNextEpisode.id ||
            focused.id == binding.btnPlayPause.id ||
            focused.id == binding.btnRew10.id ||
            focused.id == binding.btnFwd10.id ||
            focused.id == binding.btnEpisodes.id ||
            focused.id == binding.btnSkipIntro.id ||
            focused.id == binding.seekVod.id ||
            focused.id == binding.btnNextEpNow.id ||
            focused.id == binding.btnNextEpCancel.id ||
            focused.id == binding.btnLockScreen.id ||
            focused.id == binding.btnSpeed.id
    }

    private fun formatDeltaShort(deltaMs: Long): String {
        val sign = if (deltaMs >= 0L) "+" else "-"
        val totalSec = abs(deltaMs) / 1000L
        val m = totalSec / 60L
        val s = totalSec % 60L
        return if (m > 0L) "${sign}${m}m ${String.format(java.util.Locale.US, "%02d", s)}s" else "${sign}${s}s"
    }

    private fun queueNetflixSeek(direction: Int, baseStepMs: Long = 10_000L, immediateCommit: Boolean = false) {
        val mp = vlcPlayer ?: return
        val dur = mp.length
        if (dur <= 0L) return

        val now = System.currentTimeMillis()
        if (scrubPendingTargetMs < 0L || (now - lastScrubInputMs) > 900L) {
            scrubStartTimeMs = mp.time.coerceAtLeast(0L)
            scrubPendingTargetMs = scrubStartTimeMs
            scrubHoldCount = 0
        }
        lastScrubInputMs = now
        scrubHoldCount++

        val stepMs = if (immediateCommit) {
            baseStepMs
        } else {
            when {
                scrubHoldCount >= 14 -> 60_000L
                scrubHoldCount >= 8 -> 30_000L
                scrubHoldCount >= 4 -> 20_000L
                else -> baseStepMs
            }
        }

        scrubPendingTargetMs = (scrubPendingTargetMs + direction * stepMs).coerceIn(0L, dur)
        val target = scrubPendingTargetMs
        val totalDelta = target - scrubStartTimeMs

        userSeekingVod = true
        binding.vodBottomBar.visibility = View.VISIBLE
        binding.seekVod.progress = ((target * 1000L) / dur).toInt().coerceIn(0, 1000)
        binding.tvCurrentTime.text = formatTime(target)
        binding.tvTotalTime.text = "-${formatTime((dur - target).coerceAtLeast(0L))}"
        binding.tvSeekPreviewPill.text = "${formatTime(target)}  •  ${formatDeltaShort(totalDelta)}"
        binding.tvSeekPreviewPill.visibility = View.VISIBLE
        overlayHideJob?.cancel()

        scrubCommitJob?.cancel()
        if (immediateCommit) {
            commitPendingSeekNow()
        } else {
            scrubCommitJob = lifecycleScope.launch {
                delay(460L)
                commitPendingSeekNow()
            }
        }
    }

    private fun commitPendingSeekNow() {
        scrubCommitJob?.cancel()
        scrubCommitJob = null
        val target = scrubPendingTargetMs
        scrubPendingTargetMs = -1L
        scrubHoldCount = 0
        userSeekingVod = false
        binding.tvSeekPreviewPill.visibility = View.GONE
        if (target >= 0L) {
            vlcPlayer?.setTime(target)
        }
        showOverlayTemporarily()
    }

    private fun updatePlayPauseIcons(playing: Boolean) {
        val icon = if (playing) "⏸" else "▶"
        binding.btnPlayPause.text = icon
    }

    private fun setPlaying(play: Boolean) {
        val mp = vlcPlayer ?: return
        if (play) {
            userPausedPlayback = false
            lastVlcProgressMs = System.currentTimeMillis()
            if (!mp.isPlaying) mp.play()
            updatePlayPauseIcons(true)
        } else {
            userPausedPlayback = true
            if (mp.isPlaying) mp.pause()
            updatePlayPauseIcons(false)
        }
        showOverlayTemporarily()
    }

    private fun togglePlayPause() {
        val mp = vlcPlayer ?: return
        setPlaying(!mp.isPlaying)
    }

    private fun formatDelaySec(delayUs: Long): String {
        val sec = delayUs / 1_000_000.0
        return String.format(java.util.Locale.US, "%+.1fs", sec)
    }

    private fun vodAudioModeLabel(mode: Int): String = when (mode) {
        1 -> "Estéreo 2.0 • Auto VLC"
        2 -> "Estéreo 2.0 • OpenSL ES"
        3 -> "HDMI Passthrough 5.1"
        else -> "Estéreo 2.0 • AudioTrack"
    }

    private fun describeActiveAudio(mp: VlcMediaPlayer): String {
        return try {
            val media = mp.media ?: return "-"
            try {
                val parts = ArrayList<String>()
                val count = media.trackCount
                for (i in 0 until count) {
                    val tr = media.getTrack(i)
                    if (tr is IMedia.AudioTrack) {
                        val codec = tr.codec?.ifBlank { "?" } ?: "?"
                        val ch = if (tr.channels > 0) "${tr.channels}ch" else ""
                        val hz = if (tr.rate > 0) "${tr.rate / 1000}kHz" else ""
                        val info = listOf(codec, ch, hz).filter { it.isNotBlank() }.joinToString(" ")
                        if (info.isNotBlank()) parts.add(info)
                    }
                }
                if (parts.isEmpty()) "-" else parts.first()
            } finally {
                media.release()
            }
        } catch (_: Throwable) {
            "-"
        }
    }

    private fun reloadPlayerAtCurrentPosition() {
        val curPos = try { vlcPlayer?.time ?: 0L } catch (_: Throwable) { 0L }
        if (streamType != StreamType.LIVE && curPos > 3_000L) {
            pendingResumePosMs = curPos
        }
        releasePlayer()
        initPlayer()
    }

    private fun showAudioTracksDialog() {
        val mp = vlcPlayer ?: return
        val isLive = streamType == StreamType.LIVE
        val tracks = mp.audioTracks?.toList().orEmpty()
        val currentId = mp.audioTrack
        val labels = ArrayList<String>()
        for (t in tracks) {
            val mark = if (t.id == currentId) " ✓" else ""
            labels.add((t.name ?: "Faixa ${t.id}") + mark)
        }
        val aoutIdx = if (!isLive) {
            val idx = labels.size
            labels.add("Saída VOD: ${vodAudioModeLabel(prefs.getVodAudioOutputMode())} (trocar)")
            idx
        } else -1
        val levelerIdx = labels.size
        val curLev = when (prefs.getAudioLevelerMode()) {
            3 -> "Modo Noturno (Voz)"
            2 -> "Forte (Anti-Pico)"
            1 -> "Suave"
            else -> "Desativado"
        }
        labels.add("Nivelador de Volume: $curLev (trocar)")
        val syncBaseIdx = labels.size
        labels.add("Sincronia de Áudio: -0,5s (adiantar)")
        labels.add("Sincronia de Áudio: +0,5s (atrasar)")
        labels.add("Resetar sincronia de áudio (0,0s)")
        val extIdx = labels.size
        labels.add("Abrir no Player Externo (VLC/MX/Sistema)")

        val curDelay = mp.audioDelay
        val audioInfo = describeActiveAudio(mp)
        val infoTag = if (audioInfo != "-") " • $audioInfo" else ""
        val delayTag = if (curDelay != 0L) " (${formatDelaySec(curDelay)})" else ""
        val title = "Áudio$infoTag$delayTag"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < tracks.size -> tracks.getOrNull(which)?.let {
                        manualAudioSelected = true
                        mp.setAudioTrack(it.id)
                        if (mp.volume in 0..99) mp.volume = 100
                    }
                    which == aoutIdx -> {
                        val nextMode = (prefs.getVodAudioOutputMode() + 1) % 4
                        prefs.setVodAudioOutputMode(nextMode)
                        val lbl = vodAudioModeLabel(nextMode)
                        showHudBadge("Saída: $lbl")
                        AppToast.show(this@PlayerActivity, "Recarregando com: $lbl", longDuration = false)
                        reloadPlayerAtCurrentPosition()
                    }
                    which == levelerIdx -> {
                        val nextMode = (prefs.getAudioLevelerMode() + 1) % 4
                        prefs.setAudioLevelerMode(nextMode)
                        val lbl = when (nextMode) {
                            3 -> "Modo Noturno (Voz)"
                            2 -> "Anti-Pico Forte"
                            1 -> "Normalizador Suave"
                            else -> "Desativado"
                        }
                        showHudBadge("Áudio: $lbl")
                        reloadPlayerAtCurrentPosition()
                    }
                    which == syncBaseIdx -> {
                        val next = mp.audioDelay - 500_000L
                        mp.setAudioDelay(next)
                        showHudBadge("Áudio ${formatDelaySec(next)}")
                    }
                    which == syncBaseIdx + 1 -> {
                        val next = mp.audioDelay + 500_000L
                        mp.setAudioDelay(next)
                        showHudBadge("Áudio ${formatDelaySec(next)}")
                    }
                    which == extIdx -> openExternalPlayer(activeUrl())
                    else -> {
                        mp.setAudioDelay(0L)
                        showHudBadge("Áudio 0,0s")
                    }
                }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun searchOnlineSubtitles(queryTitle: String) {
        val searchTitle = queryTitle.trim()
        if (searchTitle.isBlank()) {
            promptManualOnlineSubtitleSearch("")
            return
        }
        AppToast.show(this@PlayerActivity, "Buscando legendas PT-BR para \"$searchTitle\"...", longDuration = false)
        lifecycleScope.launch(Dispatchers.IO) {
            val client = (application as StreamXApp).okHttpClient
            val (cleaned, list) = com.streamx.lite.data.OnlineSubtitleSearcher.search(
                client = client,
                rawTitle = searchTitle,
                isSeriesHint = (streamType == StreamType.SERIES),
                wyzieApiKey = prefs.getWyzieApiKey()
            )
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (list.isEmpty()) {
                    AlertDialog.Builder(this@PlayerActivity)
                        .setTitle("Nenhuma legenda encontrada")
                        .setMessage("Não encontramos legendas para \"$cleaned\". Tente buscar pelo nome original (em inglês).")
                        .setPositiveButton("Digitar outro nome") { _, _ -> promptManualOnlineSubtitleSearch(cleaned) }
                        .setNegativeButton("Fechar", null)
                        .show()
                    return@withContext
                }
                val names = list.map { it.label }.toTypedArray()
                AlertDialog.Builder(this@PlayerActivity)
                    .setTitle("Legendas Online • $cleaned")
                    .setItems(names) { _, idx ->
                        val chosen = list.getOrNull(idx) ?: return@setItems
                        applyOnlineSubtitle(chosen)
                    }
                    .setNeutralButton("Outro nome") { _, _ -> promptManualOnlineSubtitleSearch(cleaned) }
                    .setNegativeButton("Fechar", null)
                    .show()
            }
        }
    }

    private fun promptManualOnlineSubtitleSearch(prefill: String) {
        val input = android.widget.EditText(this).apply {
            hint = "Nome do filme ou série (ex: Inception ou Breaking Bad S01E01)"
            setText(prefill)
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Buscar Legenda Online")
            .setView(input)
            .setPositiveButton("Buscar") { _, _ ->
                val q = input.text?.toString().orEmpty().trim()
                if (q.isNotBlank()) searchOnlineSubtitles(q)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun applyOnlineSubtitle(item: com.streamx.lite.data.OnlineSubtitleItem) {
        AppToast.show(this@PlayerActivity, "Baixando legenda...", longDuration = false)
        lifecycleScope.launch(Dispatchers.IO) {
            val client = (application as StreamXApp).okHttpClient
            val file = com.streamx.lite.data.OnlineSubtitleSearcher.downloadToCache(this@PlayerActivity, client, item)
            withContext(Dispatchers.Main) {
                if (file == null) {
                    AppToast.show(this@PlayerActivity, "Falha ao baixar a legenda. Tente outra opção.", longDuration = false)
                    return@withContext
                }
                val ok = try {
                    vlcPlayer?.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(file), true) == true
                } catch (_: Throwable) {
                    false
                }
                if (ok) {
                    showHudBadge("Legenda aplicada ✓")
                    AppToast.show(this@PlayerActivity, "Legenda aplicada! Se precisar, ajuste a sincronia em Legendas.", longDuration = false)
                } else {
                    AppToast.show(this@PlayerActivity, "Não foi possível carregar o arquivo .srt.", longDuration = false)
                }
            }
        }
    }

    private fun showSubtitleTracksDialog() {
        val mp = vlcPlayer ?: return
        val tracks = mp.spuTracks?.toList().orEmpty()
        val currentId = mp.spuTrack
        val labels = ArrayList<String>()
        for (t in tracks) {
            val mark = if (t.id == currentId) " ✓" else ""
            labels.add((t.name ?: "Legenda ${t.id}") + mark)
        }
        val onlineSubIdx = if (streamType != StreamType.LIVE) {
            val idx = labels.size
            labels.add("🌐 Buscar Legenda Online (PT-BR)")
            idx
        } else -1
        val extLocalIdx = labels.size
        labels.add("Carregar legenda local (.srt / .ass / .vtt)")
        val extUrlIdx = labels.size
        labels.add("Carregar legenda por URL (.srt)")
        val syncBaseIdx = labels.size
        labels.add("Sincronia de Legenda: -0,5s (adiantar)")
        labels.add("Sincronia de Legenda: +0,5s (atrasar)")
        labels.add("Resetar sincronia de legenda (0,0s)")

        val curDelay = mp.spuDelay
        val title = if (curDelay == 0L) "Legendas" else "Legendas (sincronia: ${formatDelaySec(curDelay)})"
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < (if (onlineSubIdx >= 0) onlineSubIdx else extLocalIdx) -> tracks.getOrNull(which)?.let {
                        manualSubSelected = true
                        mp.setSpuTrack(it.id)
                    }
                    onlineSubIdx >= 0 && which == onlineSubIdx -> searchOnlineSubtitles(binding.tvPlayerTitle.text?.toString().orEmpty())
                    which == extLocalIdx -> srtPickerLauncher.launch(arrayOf("*/*"))
                    which == extUrlIdx -> promptExternalSubtitleUrl()
                    which == syncBaseIdx -> {
                        val next = mp.spuDelay - 500_000L
                        mp.setSpuDelay(next)
                        showHudBadge("Legenda ${formatDelaySec(next)}")
                    }
                    which == syncBaseIdx + 1 -> {
                        val next = mp.spuDelay + 500_000L
                        mp.setSpuDelay(next)
                        showHudBadge("Legenda ${formatDelaySec(next)}")
                    }
                    else -> {
                        mp.setSpuDelay(0L)
                        showHudBadge("Legenda 0,0s")
                    }
                }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showRecentChannelsInPlayer() {
        lifecycleScope.launch {
            val ids = prefs.getRecentLiveChannelIds()
            val list = withContext(Dispatchers.IO) { db.getLiveStreamsByIds(ids) }
            if (list.isEmpty()) {
                AppToast.show(this@PlayerActivity, "Nenhum canal recente.", longDuration = false)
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
        MotionUtils.slideOutToLeft(binding.drawerPanel)
    }

    private fun toggleChannelDrawer() {
        if (binding.drawerPanel.visibility == View.VISIBLE) {
            closeChannelDrawer()
            return
        }
        val creds = prefs.getCredentials() ?: return
        val repo = XtreamRepository((application as StreamXApp).okHttpClient, db)
        hideOverlay()
        MotionUtils.slideInFromLeft(binding.drawerPanel)

        lifecycleScope.launch {
            val (resolvedCatName, channels) = withContext(Dispatchers.IO) {
                if (currentStreamId.isNotBlank()) {
                    val activeItem = db.getStreamById(currentStreamId, StreamType.LIVE)
                    val realCatId = activeItem?.categoryId.orEmpty()
                    if (realCatId.isNotBlank() && (categoryId.isBlank() || categoryId == "ALL" || categoryId != realCatId)) {
                        categoryId = realCatId
                        val catObj = db.getCategories(StreamType.LIVE).firstOrNull { it.id == realCatId }
                        if (catObj != null) categoryName = catObj.name
                    }
                }
                val filtered = db.getStreamsPaged(
                    type = StreamType.LIVE,
                    categoryId = categoryId,
                    query = "",
                    favoritesOnly = false,
                    hideBlocked = hideBlocked,
                    limit = 2000,
                    offset = 0,
                    preferredAffiliates = prefs.getAllPreferredAffiliates(),
                    qualityFilter = prefs.getLiveQualityFilter()
                )
                val finalList = if (currentStreamId.isNotBlank() && filtered.none { it.streamId == currentStreamId } && prefs.getLiveQualityFilter() != 0) {
                    val unfiltered = db.getStreamsPaged(
                        type = StreamType.LIVE,
                        categoryId = categoryId,
                        query = "",
                        favoritesOnly = false,
                        hideBlocked = hideBlocked,
                        limit = 2000,
                        offset = 0,
                        preferredAffiliates = prefs.getAllPreferredAffiliates(),
                        qualityFilter = 0
                    )
                    if (unfiltered.any { it.streamId == currentStreamId }) unfiltered else filtered
                } else {
                    filtered
                }
                categoryName to finalList
            }
            binding.tvDrawerHeader.text = "${resolvedCatName.uppercase()} • ${channels.size} CANAIS"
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
                            AppToast.show(this@PlayerActivity, if (nowFav) "★ ${item.name} nos favoritos" else "☆ ${item.name} removido dos favoritos", longDuration = false)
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
            val focusActive = {
                if (binding.drawerPanel.visibility == View.VISIBLE) {
                    val vh = binding.rvQuickChannels.findViewHolderForAdapterPosition(activePos)
                    if (vh != null) vh.itemView.requestFocus() else binding.rvQuickChannels.requestFocus()
                }
            }
            binding.rvQuickChannels.post { focusActive() }
            binding.rvQuickChannels.postDelayed({ focusActive() }, 90L)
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
                AppToast.show(this@PlayerActivity, if (nowFav) "Adicionado aos favoritos" else "Removido dos favoritos", longDuration = false)
            }
        }
    }

    private fun activeUrl(): String {
        return if (triedFallback && fallbackUrl.isNotBlank()) fallbackUrl else primaryUrl
    }

    private fun isCurrentlyUsingHls(): Boolean {
        return activeUrl().endsWith(".m3u8", ignoreCase = true)
    }

    private fun cycleAspectRatio(showOverlay: Boolean = true) {
        aspectModeIdx = (aspectModeIdx + 1) % aspectModes.size
        val (label, scaleType) = aspectModes[aspectModeIdx]
        vlcPlayer?.let { mp ->
            mp.aspectRatio = null
            mp.scale = 0f
            mp.videoScale = scaleType
            mp.updateVideoSurfaces()
        }
        showHudBadge("Tela: $label")
        if (showOverlay) showOverlayTemporarily()
    }

    private fun showMoreOptionsDialog() {
        val isLive = streamType == StreamType.LIVE && !isCatchupPlayback
        val aspectLabel = aspectModes[aspectModeIdx].first
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        items.add("🔄 Reconectar transmissão agora")
        actions.add {
            reconnectJob?.cancel()
            reconnectAttempts = 0
            binding.tvReconnectStatus.setOnClickListener(null)
            binding.tvReconnectStatus.text = "🔄 Reconectando..."
            binding.tvReconnectStatus.visibility = View.VISIBLE
            playUrlInVlc(activeUrl())
        }

        if (isLive) {
            val proto = if (isCurrentlyUsingHls()) "HLS" else "TS"
            items.add("Protocolo de transmissão (Atual: $proto)")
            actions.add { toggleLiveProtocol() }

            items.add("Voltar ao Canal Anterior (Tecla 0)")
            actions.add { recallPreviousChannel() }

            items.add("Histórico de Canais Recentes")
            actions.add { showRecentChannelsInPlayer() }
        }

        items.add("Formato de Tela (Atual: $aspectLabel)")
        actions.add { cycleAspectRatio() }

        items.add("Info Técnica do Stream (Resolução / FPS / Codec)")
        actions.add { toggleStreamInfoOverlay() }

        items.add("Abrir em Player Externo")
        actions.add { openExternalPlayer(activeUrl()) }

        AlertDialog.Builder(this)
            .setTitle("Mais opções do player")
            .setItems(items.toTypedArray()) { _, which ->
                actions.getOrNull(which)?.invoke()
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun toggleLiveProtocol() {
        if (streamType != StreamType.LIVE || isCatchupPlayback || fallbackUrl.isBlank()) return
        reconnectJob?.cancel()
        cancelNextEpisodeCountdown(dismissed = false)
        streamInfoJob?.cancel()
        reconnectAttempts = 0
        triedFallback = !triedFallback
        val nowHls = isCurrentlyUsingHls()
        AppToast.show(this@PlayerActivity, if (nowHls) "Alternando para HLS..." else "Alternando para MPEG-TS...", longDuration = false)
        playUrlInVlc(activeUrl())
        showOverlayTemporarily()
    }

    private fun recallPreviousChannel() {
        val prevId = prefs.getPrevLiveChannelId()
        if (prevId.isBlank() || prevId == currentStreamId) {
            AppToast.show(this@PlayerActivity, "Nenhum canal anterior registrado.", longDuration = false)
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
            val target = withContext(Dispatchers.IO) {
                db.getLiveStreamByIndex(
                    categoryId = categoryId,
                    zeroBasedIndex = typed - 1,
                    hideBlocked = hideBlocked,
                    preferredAffiliates = prefs.getAllPreferredAffiliates(),
                    qualityFilter = prefs.getLiveQualityFilter()
                )
            }
            if (target != null) {
                switchToLiveStream(target)
            } else {
                AppToast.show(this@PlayerActivity, "Canal $typed não encontrado.", longDuration = false)
            }
        }
    }

    private fun zapChannel(next: Boolean) {
        lifecycleScope.launch {
            val adjacent = withContext(Dispatchers.IO) {
                db.getAdjacentLiveStream(
                    currentStreamId = currentStreamId,
                    categoryId = categoryId,
                    next = next,
                    hideBlocked = hideBlocked,
                    preferredAffiliates = prefs.getAllPreferredAffiliates(),
                    qualityFilter = prefs.getLiveQualityFilter()
                )
            } ?: return@launch
            switchToLiveStream(adjacent, debounceTune = true)
        }
    }

    private fun switchToLiveStream(item: StreamItem, debounceTune: Boolean = false) {
        val creds = prefs.getCredentials() ?: return
        reconnectJob?.cancel()
        zapTuneJob?.cancel()
        epgLoadJob?.cancel()
        reconnectAttempts = 0
        manualAudioSelected = false
        manualSubSelected = false
        lastVlcProgressMs = System.currentTimeMillis()
        bufferingSinceMs = 0L
        sessionBufferBoostMs = 0
        videoVoutCount = 0
        forceSoftwareForSession = false
        autoSwFallbackTried = false
        blackScreenCheckJob?.cancel()
        playbackStartedOnce = false
        rebufferTimestampsMs.clear()
        binding.tvReconnectStatus.setOnClickListener(null)
        binding.tvReconnectStatus.visibility = View.GONE

        val preferHls = prefs.isPreferHlsLive()
        currentStreamId = item.streamId
        prefs.recordLiveChannel(currentStreamId)
        primaryUrl = creds.buildStreamUrl(item, preferHls = preferHls)
        fallbackUrl = creds.buildStreamUrl(item, preferHls = !preferHls)
        triedFallback = false

        binding.tvPlayerTitle.text = item.name
        binding.epgOverlayBox.visibility = View.GONE
        refreshFavoriteButton()
        showOverlayTemporarily()
        currentFocus?.clearFocus()

        if (debounceTune) {
            val targetId = currentStreamId
            val targetUrl = primaryUrl
            zapTuneJob = lifecycleScope.launch {
                delay(280L)
                if (currentStreamId == targetId) {
                    playUrlInVlc(targetUrl)
                    loadShortEpg(targetId)
                }
            }
        } else {
            playUrlInVlc(primaryUrl)
            loadShortEpg(currentStreamId)
        }
    }

    private fun updateNextEpisodeButton() {
        val hasNext = streamType == StreamType.SERIES && epIndex >= 0 && epIndex + 1 < epIds.size
        binding.btnNextEpisode.visibility = if (hasNext) View.VISIBLE else View.GONE
    }

    private fun startNextEpisodeCountdown() {
        if (nextEpCountdownJob?.isActive == true || nextEpCountdownDismissed) return
        if (streamType != StreamType.SERIES || epIndex < 0 || epIndex + 1 >= epIds.size) return
        val nextTitle = epTitles.getOrNull(epIndex + 1) ?: "Próximo episódio"
        val totalSec = 30
        binding.progressNextEp.max = totalSec
        binding.progressNextEp.progress = totalSec
        MotionUtils.fadeSlideInBottom(binding.nextEpisodeCard, 220L)
        binding.btnNextEpNow.post { binding.btnNextEpNow.requestFocus() }
        nextEpCountdownJob = lifecycleScope.launch {
            for (sec in totalSec downTo 1) {
                binding.tvNextEpCountdown.text = "$nextTitle  •  em ${sec}s"
                binding.progressNextEp.progress = sec
                delay(1000)
            }
            MotionUtils.fadeSlideOutBottom(binding.nextEpisodeCard, 180L)
            playNextEpisode()
        }
    }

    private fun refreshPlayerOptionsLabels() {
        val nightOn = prefs.getAudioLevelerMode() == 3
        binding.optNightMode.text = if (nightOn) "🌙 Modo Noturno (Voz): Ligado" else "🌙 Modo Noturno (Voz): Desligado"
        binding.optAspectRatio.text = "📐 Proporção: ${aspectModes[aspectModeIdx].first}"
    }

    private fun togglePlayerOptionsDrawer() {
        if (binding.playerOptionsDrawerPanel.visibility == View.VISIBLE) {
            closePlayerOptionsDrawer()
        } else {
            hideOverlay()
            hidePauseInfoOverlay()
            refreshPlayerOptionsLabels()
            MotionUtils.slideInFromRight(binding.playerOptionsDrawerPanel)
            binding.optNightMode.post { binding.optNightMode.requestFocus() }
        }
    }

    private fun closePlayerOptionsDrawer() {
        MotionUtils.slideOutToRight(binding.playerOptionsDrawerPanel) {
            showOverlayTemporarily(focusTop = false)
        }
    }

    private fun schedulePauseInfoOverlay() {
        if (streamType == StreamType.LIVE) return
        pauseInfoJob?.cancel()
        pauseInfoJob = lifecycleScope.launch {
            delay(3000L)
            val mp = vlcPlayer
            val drawersClosed = binding.episodeDrawerPanel.visibility != View.VISIBLE &&
                binding.playerOptionsDrawerPanel.visibility != View.VISIBLE &&
                binding.drawerPanel.visibility != View.VISIBLE
            if (mp != null && !mp.isPlaying && drawersClosed) {
                binding.tvPauseTitle.text = binding.tvPlayerTitle.text
                binding.tvPausePlot.text = contentPlot
                binding.tvPausePlot.visibility = if (contentPlot.isNotBlank()) View.VISIBLE else View.GONE
                MotionUtils.fadeInSoft(binding.pauseInfoOverlay, 260L)
            }
        }
    }

    private fun hidePauseInfoOverlay() {
        pauseInfoJob?.cancel()
        pauseInfoJob = null
        MotionUtils.fadeOutSoft(binding.pauseInfoOverlay, 160L)
    }

    private fun cancelNextEpisodeCountdown(dismissed: Boolean = false) {
        nextEpCountdownJob?.cancel()
        nextEpCountdownJob = null
        binding.nextEpisodeCard.visibility = View.GONE
        if (dismissed) nextEpCountdownDismissed = true
    }

    private fun toggleEpisodesDrawer() {
        if (binding.episodeDrawerPanel.visibility == View.VISIBLE) {
            closeEpisodesDrawer()
        } else {
            openEpisodesDrawer()
        }
    }

    private fun openEpisodesDrawer() {
        if (streamType != StreamType.SERIES || epIds.isEmpty()) return
        hideOverlay()
        binding.rvPlayerEpisodes.layoutManager = LinearLayoutManager(this)
        binding.rvPlayerEpisodes.adapter = PlayerEpisodeDrawerAdapter(
            titles = epTitles,
            activeIndex = epIndex,
            onSelect = { idx ->
                closeEpisodesDrawer()
                if (idx != epIndex) {
                    playEpisodeAtIndex(idx)
                }
            }
        )
        MotionUtils.slideInFromRight(binding.episodeDrawerPanel)
        binding.rvPlayerEpisodes.scrollToPosition(epIndex.coerceIn(0, (epIds.size - 1).coerceAtLeast(0)))
        binding.rvPlayerEpisodes.post {
            val vh = binding.rvPlayerEpisodes.findViewHolderForAdapterPosition(epIndex)
            if (vh != null) {
                vh.itemView.requestFocus()
            } else {
                binding.rvPlayerEpisodes.requestFocus()
            }
        }
    }

    private fun closeEpisodesDrawer() {
        MotionUtils.slideOutToRight(binding.episodeDrawerPanel) {
            showOverlayTemporarily(focusTop = false)
        }
    }

    private class PlayerEpisodeDrawerAdapter(
        private val titles: List<String>,
        private val activeIndex: Int,
        private val onSelect: (Int) -> Unit
    ) : RecyclerView.Adapter<PlayerEpisodeDrawerAdapter.VH>() {

        class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val tvNum: TextView = itemView.findViewById(R.id.tvPlayerEpNum)
            val tvTitle: TextView = itemView.findViewById(R.id.tvPlayerEpTitle)
            val tvState: TextView = itemView.findViewById(R.id.tvPlayerEpState)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_player_episode, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = titles.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val isCurrent = position == activeIndex
            holder.tvNum.text = String.format(java.util.Locale.US, "%02d", position + 1)
            holder.tvTitle.text = titles.getOrElse(position) { "Episódio ${position + 1}" }
            if (isCurrent) {
                holder.tvState.text = "▶ ASSISTINDO AGORA"
                holder.tvState.visibility = View.VISIBLE
                holder.tvNum.setTextColor(Color.parseColor("#E50914"))
            } else {
                holder.tvState.visibility = View.GONE
                holder.tvNum.setTextColor(Color.parseColor("#38BDF8"))
            }
            holder.itemView.setOnClickListener { onSelect(position) }
        }
    }

    private fun playEpisodeAtIndex(targetIdx: Int) {
        cancelNextEpisodeCountdown(dismissed = false)
        nextEpCountdownDismissed = false
        introSkippedForEpisode = false
        skipIntroAutoDismissed = false
        skipIntroStage = 0
        manualAudioSelected = false
        manualSubSelected = false
        skipIntroHideJob?.cancel()
        binding.btnSkipIntro.animate().cancel()
        binding.btnSkipIntro.alpha = 1f
        binding.btnSkipIntro.text = "Pular abertura ⏭"
        binding.btnSkipIntro.visibility = View.GONE
        val creds = prefs.getCredentials() ?: return
        if (targetIdx !in epIds.indices) return
        saveCurrentWatchPosition()

        epIndex = targetIdx
        currentStreamId = epIds[epIndex]
        val nextTitle = epTitles.getOrElse(epIndex) { "Episódio ${epIndex + 1}" }
        val nextExt = epExts.getOrElse(epIndex) { "mp4" }
        primaryUrl = creds.buildEpisodeUrl(currentStreamId, nextExt)
        fallbackUrl = ""
        triedFallback = false
        reconnectAttempts = 0
        pendingResumePosMs = 0L

        binding.tvPlayerTitle.text = nextTitle
        updateNextEpisodeButton()
        AppToast.show(this@PlayerActivity, "Reproduzindo: $nextTitle", longDuration = false)
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) { db.getWatchPosition(currentStreamId, StreamType.SERIES) }
            pendingResumePosMs = saved
            playUrlInVlc(primaryUrl)
            showOverlayTemporarily()
        }
    }

    private fun playNextEpisode() {
        if (epIndex + 1 >= epIds.size) return
        playEpisodeAtIndex(epIndex + 1)
    }

    override fun finish() {
        super.finish()
        MotionUtils.applyCloseTransition(this)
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
        freezeWatchdogJob?.cancel()
        saveCurrentWatchPosition()
        super.onStop()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode) {
            return
        }
        releasePlayer()
    }

    override fun onDestroy() {
        playerClockJob?.cancel()
        releasePlayer()
        super.onDestroy()
    }

    private fun saveCurrentWatchPosition(syncLauncher: Boolean = true) {
        val mp = vlcPlayer ?: return
        if (streamType == StreamType.LIVE || isCatchupPlayback || currentStreamId.isBlank()) return
        val pos = try { mp.time } catch (_: Throwable) { 0L }
        val dur = try { mp.length } catch (_: Throwable) { 0L }
        if (pos <= 0L) return
        val targetStreamId = currentStreamId
        val targetType = streamType
        val targetSeriesId = seriesId
        val hasMoreEpisodes = targetType == StreamType.SERIES && epIndex >= 0 && epIndex + 1 < epIds.size
        val app = application as StreamXApp
        app.ioScope.launch {
            try {
                if (targetType == StreamType.SERIES && targetSeriesId.isNotBlank() && dur > 0L && pos >= (dur * 0.90).toLong()) {
                    db.onSeriesEpisodeCompleted(targetStreamId, targetSeriesId, hasMoreEpisodes)
                } else {
                    db.saveWatchPosition(targetStreamId, targetType, pos, dur)
                    if (targetType == StreamType.SERIES && targetSeriesId.isNotBlank()) {
                        db.saveWatchPosition(targetSeriesId, StreamType.SERIES, pos, dur)
                    }
                }
                if (syncLauncher) {
                    com.streamx.lite.tv.TvLauncherChannelHelper.syncAsync(app)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun requestPlayerAudioFocus() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(true)
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
        } catch (_: Throwable) {
        }
    }

    private fun abandonPlayerAudioFocus() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Throwable) {
        }
    }

    private fun applyPreferredAudioAndSubtitles(mp: VlcMediaPlayer, isLive: Boolean) {
        try {
            if (mp.volume in 0..99) mp.volume = 100
            val audioTracks = mp.audioTracks?.map {
                com.streamx.lite.player.TrackLanguageMatcher.TrackEntry(it.id, it.name ?: "")
            }.orEmpty()
            if (!manualAudioSelected && audioTracks.isNotEmpty()) {
                val targetAudioId = com.streamx.lite.player.TrackLanguageMatcher.chooseBestAudioTrackId(
                    tracks = audioTracks,
                    currentTrackId = mp.audioTrack,
                    preferredAudioLang = prefs.getPreferredAudioLang()
                )
                if (targetAudioId != null) {
                    mp.audioTrack = targetAudioId
                }
            }
            if (!isLive && !manualSubSelected) {
                val subTracks = mp.spuTracks?.map {
                    com.streamx.lite.player.TrackLanguageMatcher.TrackEntry(it.id, it.name ?: "")
                }.orEmpty()
                val activeAudioName = audioTracks.firstOrNull { it.id == mp.audioTrack }?.name
                val targetSubId = com.streamx.lite.player.TrackLanguageMatcher.chooseBestSubtitleTrackId(
                    subTracks = subTracks,
                    currentSubTrackId = mp.spuTrack,
                    activeAudioTrackName = activeAudioName,
                    preferredSubLang = prefs.getPreferredSubtitleLang()
                )
                if (targetSubId != null) {
                    mp.spuTrack = targetSubId
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun startFreezeWatchdog(mp: VlcMediaPlayer, isLive: Boolean) {
        freezeWatchdogJob?.cancel()
        val now = System.currentTimeMillis()
        lastVlcProgressMs = now
        lastObservedMediaTimeMs = -1L
        bufferingSinceMs = 0L
        freezeWatchdogJob = lifecycleScope.launch {
            var liveStartedOnce = false
            val pollIntervalMs = if (isLive) 500L else 3_000L
            while (isActive) {
                delay(pollIntervalMs)
                if (vlcPlayer !== mp) return@launch
                if (userPausedPlayback || userSeekingVod || reconnectJob?.isActive == true) {
                    lastVlcProgressMs = System.currentTimeMillis()
                    bufferingSinceMs = 0L
                    continue
                }
                val curMediaTime = try { mp.time } catch (_: Throwable) { -1L }
                val checkNow = System.currentTimeMillis()
                if (curMediaTime > 0L && curMediaTime != lastObservedMediaTimeMs) {
                    lastObservedMediaTimeMs = curMediaTime
                    lastVlcProgressMs = checkNow
                    bufferingSinceMs = 0L
                    liveStartedOnce = true
                    continue
                }
                val effectiveCache = ((application as StreamXApp).getCacheMs(isLive) + sessionBufferBoostMs)
                    .coerceAtMost(if (isLive) 15000 else 20000)
                val timeoutMs = if (isLive && liveStartedOnce) {
                    2_000L
                } else {
                    com.streamx.lite.player.ReconnectPolicy.freezeTimeoutForCacheMs(effectiveCache)
                }
                val frozen = com.streamx.lite.player.ReconnectPolicy.isStreamFrozen(
                    isExpectedPlaying = !userPausedPlayback,
                    lastProgressAtMs = lastVlcProgressMs,
                    bufferingSinceMs = bufferingSinceMs,
                    nowMs = checkNow,
                    freezeTimeoutMs = timeoutMs
                )
                if (frozen) {
                    lastVlcProgressMs = checkNow
                    bufferingSinceMs = 0L
                    if (isLive) {
                        handleLiveDropOrError(reason = "Sinal travado")
                    } else {
                        handleVodRetryOrError(mp, reason = "Stream travado")
                    }
                }
            }
        }
    }

    private fun initPlayer() {
        if (vlcPlayer != null || primaryUrl.isBlank()) return
        requestPlayerAudioFocus()
        val app = application as StreamXApp
        val isLive = streamType == StreamType.LIVE && !isCatchupPlayback
        userPausedPlayback = false
        manualAudioSelected = false
        manualSubSelected = false

        val decTag = if (prefs.isSoftwareVideoDecoder()) "SW" else "HW"
        val sleepMin = app.getSleepRemainingMinutes()
        val sleepTag = if (sleepMin > 0) " • ⏱ ${sleepMin}m" else ""
        binding.tvTechBadge.text = "LibVLC • $decTag$sleepTag"
        binding.tvTechBadge.visibility = View.VISIBLE
        showOverlayTemporarily()

        val handoff = if (isLive && currentStreamId.isNotBlank()) app.takeLiveHandoff(currentStreamId) else null
        val reusedFromMini = handoff != null
        val vlc = handoff?.libVlc ?: app.createLibVlc(applicationContext, isLive)
        val mp = handoff?.mediaPlayer ?: VlcMediaPlayer(vlc)
        if (reusedFromMini) {
            binding.vlcVideoLayout.post {
                if (vlcPlayer === mp && !isFinishing && !isDestroyed) {
                    try {
                        mp.detachViews()
                    } catch (_: Throwable) {
                    }
                    mp.attachViews(binding.vlcVideoLayout, null, true, false)
                    mp.videoScale = VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
                    mp.updateVideoSurfaces()
                }
            }
        } else {
            mp.attachViews(binding.vlcVideoLayout, null, true, false)
        }

        mp.setEventListener { event ->
            when (event.type) {
                VlcMediaPlayer.Event.TimeChanged -> {
                    val t = event.timeChanged
                    if (t > 0L) {
                        lastObservedMediaTimeMs = t
                        lastVlcProgressMs = System.currentTimeMillis()
                        bufferingSinceMs = 0L
                    }
                }
                VlcMediaPlayer.Event.Vout -> runOnUiThread {
                    if (vlcPlayer !== mp) return@runOnUiThread
                    videoVoutCount = event.voutCount
                    if (event.voutCount > 0) {
                        blackScreenCheckJob?.cancel()
                        syncPlayerVideoSurface(mp)
                    }
                }
                VlcMediaPlayer.Event.Playing -> runOnUiThread {
                    if (vlcPlayer !== mp) return@runOnUiThread
                    reconnectAttempts = 0
                    userPausedPlayback = false
                    playbackStartedOnce = true
                    lastVlcProgressMs = System.currentTimeMillis()
                    bufferingSinceMs = 0L
                    binding.tvReconnectStatus.visibility = View.GONE
                    MotionUtils.fadeOutSoft(binding.bufferingOverlay, 160L)
                    hidePauseInfoOverlay()
                    updatePlayPauseIcons(true)
                    syncPlayerVideoSurface(mp)
                    scheduleBlackScreenWatchdog(mp)
                    applyPreferredAudioAndSubtitles(mp, isLive)
                    if (!isLive) {
                        binding.root.postDelayed({ if (vlcPlayer === mp) applyPreferredAudioAndSubtitles(mp, false) }, 700L)
                        binding.root.postDelayed({ if (vlcPlayer === mp) applyPreferredAudioAndSubtitles(mp, false) }, 1800L)
                    }
                    if (!isLive && pendingResumePosMs > 10_000L) {
                        val resumeTarget = pendingResumePosMs
                        pendingResumePosMs = 0L
                        mp.setTime(resumeTarget)
                        AppToast.show(this@PlayerActivity, "Retomando de ${formatTime(resumeTarget)}", longDuration = false)
                    }
                }
                VlcMediaPlayer.Event.ESAdded -> runOnUiThread {
                    if (vlcPlayer !== mp) return@runOnUiThread
                    applyPreferredAudioAndSubtitles(mp, isLive)
                }
                VlcMediaPlayer.Event.Paused -> runOnUiThread {
                    if (vlcPlayer === mp) {
                        userPausedPlayback = true
                        updatePlayPauseIcons(false)
                        schedulePauseInfoOverlay()
                    }
                }
                VlcMediaPlayer.Event.Buffering -> runOnUiThread {
                    if (vlcPlayer !== mp) return@runOnUiThread
                    val pct = event.buffering.toInt().coerceIn(0, 100)
                    if (pct >= 99) {
                        lastVlcProgressMs = System.currentTimeMillis()
                        bufferingSinceMs = 0L
                        binding.tvReconnectStatus.visibility = View.GONE
                        MotionUtils.fadeOutSoft(binding.bufferingOverlay, 160L)
                    } else {
                        if (bufferingSinceMs == 0L) {
                            val nowBuf = System.currentTimeMillis()
                            bufferingSinceMs = nowBuf
                            if (playbackStartedOnce) {
                                rebufferTimestampsMs.addLast(nowBuf)
                                while (rebufferTimestampsMs.isNotEmpty() && nowBuf - rebufferTimestampsMs.first() > 60_000L) {
                                    rebufferTimestampsMs.removeFirst()
                                }
                                if (rebufferTimestampsMs.size >= 2 && nowBuf - lastAutoBoostAtMs >= 45_000L) {
                                    val baseCache = (application as StreamXApp).getCacheMs(isLive)
                                    val maxCap = if (isLive) 15000 else 20000
                                    if (baseCache + sessionBufferBoostMs < maxCap) {
                                        sessionBufferBoostMs += 3000
                                        lastAutoBoostAtMs = nowBuf
                                        rebufferTimestampsMs.clear()
                                        val newSec = (baseCache + sessionBufferBoostMs).coerceAtMost(maxCap) / 1000
                                        AppToast.show(this@PlayerActivity, "Lista instável — buffer ajustado para ${newSec}s", longDuration = false)
                                    }
                                }
                            }
                        }
                        binding.tvBufferingPct.text = "Carregando ${pct}%"
                        if (binding.bufferingOverlay.visibility != View.VISIBLE) {
                            MotionUtils.fadeInSoft(binding.bufferingOverlay, 160L)
                        }
                    }
                }
                VlcMediaPlayer.Event.EndReached -> runOnUiThread {
                    if (vlcPlayer !== mp) return@runOnUiThread
                    if (isLive) {
                        handleLiveDropOrError()
                    } else if (streamType == StreamType.SERIES) {
                        val finishedStreamId = currentStreamId
                        val finishedSeriesId = seriesId
                        val hasMore = epIndex >= 0 && epIndex + 1 < epIds.size
                        if (finishedSeriesId.isNotBlank() && finishedStreamId.isNotBlank()) {
                            (application as StreamXApp).ioScope.launch {
                                try {
                                    db.onSeriesEpisodeCompleted(finishedStreamId, finishedSeriesId, hasMore)
                                    com.streamx.lite.tv.TvLauncherChannelHelper.syncAsync(applicationContext)
                                } catch (_: Throwable) {
                                }
                            }
                        }
                        if (hasMore && !nextEpCountdownDismissed && prefs.isAutoPlayNextEpisode()) {
                            startNextEpisodeCountdown()
                        } else {
                            finish()
                        }
                    } else {
                        if (!isCatchupPlayback && currentStreamId.isNotBlank()) {
                            val finishedId = currentStreamId
                            val finishedType = streamType
                            (application as StreamXApp).ioScope.launch {
                                try {
                                    db.removeWatchHistory(finishedId, finishedType)
                                    com.streamx.lite.tv.TvLauncherChannelHelper.syncAsync(applicationContext)
                                } catch (_: Throwable) {
                                }
                            }
                        }
                        finish()
                    }
                }
                VlcMediaPlayer.Event.EncounteredError -> runOnUiThread {
                    if (vlcPlayer !== mp) return@runOnUiThread
                    if (isLive) {
                        handleLiveDropOrError()
                    } else {
                        handleVodRetryOrError(mp)
                    }
                }
            }
        }

        libVlc = vlc
        vlcPlayer = mp
        startFreezeWatchdog(mp, isLive)

        if (!isLive && !isCatchupPlayback && currentStreamId.isNotBlank()) {
            lifecycleScope.launch {
                val savedPos = if (startFromBeginning) 0L else withContext(Dispatchers.IO) { db.getWatchPosition(currentStreamId, streamType) }
                pendingResumePosMs = savedPos
                playUrlInVlc(activeUrl())
                startVodProgressUpdater()
            }
        } else if (isCatchupPlayback) {
            playUrlInVlc(activeUrl())
            startVodProgressUpdater()
        } else if (reusedFromMini) {
            binding.tvReconnectStatus.visibility = View.GONE
            if (!mp.isPlaying) {
                playUrlInVlc(activeUrl())
            }
        } else {
            playUrlInVlc(activeUrl())
        }
    }

    private fun handleVodRetryOrError(mp: VlcMediaPlayer, reason: String = "Conexão perdida") {
        val curPos = try { mp.time } catch (_: Throwable) { 0L }
        if (curPos > 5_000L) {
            pendingResumePosMs = curPos
        }
        val maxAttempts = com.streamx.lite.player.ReconnectPolicy.maxAttempts(isLive = false)
        if (reconnectAttempts < maxAttempts) {
            reconnectAttempts++
            if (isCatchupPlayback && fallbackUrl.isNotBlank()) {
                triedFallback = com.streamx.lite.player.ReconnectPolicy.shouldUseFallbackForAttempt(
                    attemptOneBased = reconnectAttempts,
                    hasFallbackUrl = true,
                    currentlyUsingFallback = triedFallback
                )
            }
            val backoffMs = com.streamx.lite.player.ReconnectPolicy.computeBackoffMs(reconnectAttempts, isLive = false)
            val sec = (backoffMs / 1000L).coerceAtLeast(1L)
            binding.tvReconnectStatus.text = "🔄 $reason • Reconectando em ${sec}s ($reconnectAttempts/$maxAttempts)..."
            binding.tvReconnectStatus.visibility = View.VISIBLE
            reconnectJob?.cancel()
            reconnectJob = lifecycleScope.launch {
                delay(backoffMs)
                if (vlcPlayer === mp) {
                    binding.tvReconnectStatus.text = "🔄 Reconectando ($reconnectAttempts/$maxAttempts)..."
                    playUrlInVlc(activeUrl())
                }
            }
        } else {
            binding.tvReconnectStatus.text = "⚠️ Falha na conexão — toque para tentar de novo"
            binding.tvReconnectStatus.visibility = View.VISIBLE
            binding.tvReconnectStatus.setOnClickListener {
                reconnectAttempts = 0
                binding.tvReconnectStatus.setOnClickListener(null)
                binding.tvReconnectStatus.text = "🔄 Reconectando..."
                playUrlInVlc(activeUrl())
            }
            AppToast.show(this@PlayerActivity, "Erro ao reproduzir vídeo. Toque em 'Reconectar' ou use 'Externo'.", longDuration = true)
        }
    }

    private fun handleLiveDropOrError(reason: String = "Sinal instável") {
        val maxAttempts = com.streamx.lite.player.ReconnectPolicy.maxAttempts(isLive = true)
        if (reconnectAttempts < maxAttempts) {
            reconnectAttempts++
            val useFallback = com.streamx.lite.player.ReconnectPolicy.shouldUseFallbackForAttempt(
                attemptOneBased = reconnectAttempts,
                hasFallbackUrl = fallbackUrl.isNotBlank(),
                currentlyUsingFallback = triedFallback
            )
            triedFallback = useFallback
            val protoTag = if (isCurrentlyUsingHls()) "HLS" else "TS"
            val backoffMs = if (reconnectAttempts == 1 && fallbackUrl.isNotBlank()) {
                600L
            } else {
                com.streamx.lite.player.ReconnectPolicy.computeBackoffMs(reconnectAttempts, isLive = true)
            }
            val sec = (backoffMs / 1000L).coerceAtLeast(1L)
            binding.tvReconnectStatus.text = "🔄 $reason • Reconectando ($protoTag) $reconnectAttempts/$maxAttempts (${sec}s)..."
            binding.tvReconnectStatus.visibility = View.VISIBLE
            reconnectJob?.cancel()
            reconnectJob = lifecycleScope.launch {
                delay(backoffMs)
                binding.tvReconnectStatus.text = "🔄 Reconectando ($protoTag) $reconnectAttempts/$maxAttempts..."
                playUrlInVlc(activeUrl())
            }
        } else {
            binding.tvReconnectStatus.text = "⚠️ Sinal indisponível — toque para reconectar"
            binding.tvReconnectStatus.visibility = View.VISIBLE
            binding.tvReconnectStatus.setOnClickListener {
                reconnectAttempts = 0
                binding.tvReconnectStatus.setOnClickListener(null)
                binding.tvReconnectStatus.text = "🔄 Reconectando..."
                playUrlInVlc(activeUrl())
            }
            AppToast.show(this@PlayerActivity, "Sinal indisponível. Tente 'TS/HLS', 'Reconectar' ou 'Externo'.", longDuration = true)
        }
    }

    private fun syncPlayerVideoSurface(mp: VlcMediaPlayer) {
        binding.vlcVideoLayout.post {
            if (vlcPlayer !== mp || isFinishing || isDestroyed) return@post
            try {
                val w = binding.vlcVideoLayout.width
                val h = binding.vlcVideoLayout.height
                if (w > 0 && h > 0) {
                    mp.vlcVout.setWindowSize(w, h)
                }
                mp.updateVideoSurfaces()
            } catch (_: Throwable) {
            }
        }
    }

    private fun scheduleBlackScreenWatchdog(mp: VlcMediaPlayer) {
        if (prefs.isSoftwareVideoDecoder() || forceSoftwareForSession || autoSwFallbackTried) return
        blackScreenCheckJob?.cancel()
        blackScreenCheckJob = lifecycleScope.launch {
            delay(2800L)
            if (vlcPlayer !== mp || isFinishing || isDestroyed) return@launch
            val playingNow = try { mp.isPlaying } catch (_: Throwable) { false }
            val hasTimeProgress = (try { mp.time } catch (_: Throwable) { 0L }) > 500L || lastObservedMediaTimeMs > 500L
            val currentVt = try { mp.currentVideoTrack } catch (_: Throwable) { null }
            val missingVideo = videoVoutCount == 0 || (currentVt == null && hasTimeProgress)
            if (playingNow && hasTimeProgress && missingVideo) {
                autoSwFallbackTried = true
                forceSoftwareForSession = true
                val resumeAt = try { mp.time } catch (_: Throwable) { 0L }
                if (resumeAt > 2000L && streamType != StreamType.LIVE) {
                    pendingResumePosMs = resumeAt
                }
                binding.tvTechBadge.text = "LibVLC • SW (Auto)"
                AppToast.show(this@PlayerActivity, "🎬 Ajustando imagem automaticamente (SW)...", longDuration = false)
                try {
                    mp.detachViews()
                    mp.attachViews(binding.vlcVideoLayout, null, true, false)
                } catch (_: Throwable) {
                }
                playUrlInVlc(activeUrl())
            }
        }
    }

    private fun playUrlInVlc(url: String) {
        val vlc = libVlc ?: return
        val mp = vlcPlayer ?: return
        val isLive = streamType == StreamType.LIVE && !isCatchupPlayback
        val useSw = prefs.isSoftwareVideoDecoder() || forceSoftwareForSession
        val baseCacheMs = (application as StreamXApp).getCacheMs(isLive)
        val cacheMs = (baseCacheMs + sessionBufferBoostMs).coerceAtMost(if (isLive) 15000 else 20000)
        videoVoutCount = 0
        blackScreenCheckJob?.cancel()
        lastVlcProgressMs = System.currentTimeMillis()
        bufferingSinceMs = System.currentTimeMillis()
        mp.stop()
        val vodAudioMode = prefs.getVodAudioOutputMode()
        val media = Media(vlc, Uri.parse(url)).apply {
            setHWDecoderEnabled(!useSw, false)
            if (useSw) {
                addOption(":codec=avcodec,all")
            }
            if (!isLive && vodAudioMode == 3) {
                addOption(":spdif")
            } else {
                addOption(":no-spdif")
                addOption(":stereo-mode=1")
            }
            addOption(":network-caching=$cacheMs")
            addOption(":live-caching=$cacheMs")
            addOption(":file-caching=$cacheMs")
            addOption(":http-reconnect")
            if (isLive) {
                addOption(":http-continuous")
            }
            addOption(":prefetch-read-size=65536")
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
                if (mp != null && !userSeekingVod && scrubPendingTargetMs < 0L) {
                    val pos = mp.time.coerceAtLeast(0L)
                    val dur = mp.length.coerceAtLeast(0L)
                    binding.tvCurrentTime.text = formatTime(pos)
                    if (dur > 0L) {
                        val rem = (dur - pos).coerceAtLeast(0L)
                        binding.tvTotalTime.text = "-${formatTime(rem)}"
                        val rate = mp.rate.coerceAtLeast(0.5f)
                        val realRemMs = (rem / rate).toLong()
                        val endCal = java.util.Calendar.getInstance().apply {
                            timeInMillis = System.currentTimeMillis() + realRemMs
                        }
                        binding.tvEndsAt.text = String.format(
                            java.util.Locale.US,
                            "Termina às %02d:%02d",
                            endCal.get(java.util.Calendar.HOUR_OF_DAY),
                            endCal.get(java.util.Calendar.MINUTE)
                        )
                        binding.seekVod.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)

                        val nowMs = System.currentTimeMillis()
                        if (!isCatchupPlayback && mp.isPlaying && pos > 10_000L && nowMs - lastPeriodicSaveAtMs >= 15_000L) {
                            lastPeriodicSaveAtMs = nowMs
                            saveCurrentWatchPosition(syncLauncher = false)
                        }

                        if (skipIntroStage == 0) {
                            if (pos < 5_000L) {
                                skipIntroAutoDismissed = false
                            }
                            val inIntroWindow = streamType == StreamType.SERIES &&
                                !introSkippedForEpisode &&
                                !skipIntroAutoDismissed &&
                                !isTouchLocked &&
                                dur > 600_000L &&
                                pos in 5_000L..180_000L
                            if (inIntroWindow && binding.btnSkipIntro.visibility != View.VISIBLE) {
                                showSkipIntroWithAutoFade(12_000L)
                            } else if (!inIntroWindow && binding.btnSkipIntro.visibility == View.VISIBLE && skipIntroHideJob?.isActive != true) {
                                fadeOutSkipIntro(markAutoDismissed = false)
                            }
                        }
                        if (streamType == StreamType.SERIES && epIndex >= 0 && epIndex + 1 < epIds.size &&
                            dur > 90_000L && rem in 1L..30_000L && prefs.isAutoPlayNextEpisode()
                        ) {
                            startNextEpisodeCountdown()
                        }
                    } else {
                        binding.tvTotalTime.text = "00:00"
                    }
                }
                delay(1000)
            }
        }
    }

    private fun showSkipIntroWithAutoFade(visibleDurationMs: Long) {
        skipIntroHideJob?.cancel()
        binding.btnSkipIntro.animate().cancel()
        binding.btnSkipIntro.text = "Pular abertura ⏭"
        binding.btnSkipIntro.alpha = 0f
        binding.btnSkipIntro.visibility = View.VISIBLE
        binding.btnSkipIntro.animate()
            .alpha(1f)
            .setDuration(300L)
            .start()
        scheduleSkipIntroFadeOut(visibleDurationMs)
    }

    private fun scheduleSkipIntroFadeOut(delayMs: Long) {
        skipIntroHideJob?.cancel()
        skipIntroHideJob = lifecycleScope.launch {
            delay(delayMs)
            fadeOutSkipIntro(markAutoDismissed = true)
        }
    }

    private fun fadeOutSkipIntro(markAutoDismissed: Boolean) {
        if (markAutoDismissed) {
            skipIntroAutoDismissed = true
        }
        if (binding.btnSkipIntro.visibility != View.VISIBLE) return
        val hadFocus = binding.btnSkipIntro.hasFocus()
        binding.btnSkipIntro.animate().cancel()
        binding.btnSkipIntro.animate()
            .alpha(0f)
            .setDuration(600L)
            .withEndAction {
                binding.btnSkipIntro.visibility = View.GONE
                binding.btnSkipIntro.alpha = 1f
                binding.btnSkipIntro.text = "Pular abertura ⏭"
                if (hadFocus && binding.vodBottomBar.visibility == View.VISIBLE) {
                    binding.btnPlayPause.requestFocus()
                }
            }
            .start()
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s) else String.format(java.util.Locale.US, "%02d:%02d", m, s)
    }

    private fun releasePlayer() {
        overlayHideJob?.cancel()
        vodProgressJob?.cancel()
        reconnectJob?.cancel()
        freezeWatchdogJob?.cancel()
        blackScreenCheckJob?.cancel()
        scrubCommitJob?.cancel()
        zapTuneJob?.cancel()
        pauseInfoJob?.cancel()
        skipIntroHideJob?.cancel()
        nextEpCountdownJob?.cancel()
        streamInfoJob?.cancel()
        numberInputJob?.cancel()
        epgLoadJob?.cancel()
        scrubPendingTargetMs = -1L
        userSeekingVod = false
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
        abandonPlayerAudioFocus()
    }

    private fun loadShortEpg(streamId: String) {
        val creds = prefs.getCredentials() ?: return
        val repo = XtreamRepository((application as StreamXApp).okHttpClient, db)
        val chName = binding.tvPlayerTitle.text?.toString().orEmpty()
        fun bindEpgUi(epg: com.streamx.lite.model.EpgNowNext?) {
            val now = epg?.now ?: return
            binding.tvEpgNow.text = "Agora: ${now.title}"
            binding.tvEpgTime.text = if (now.startLabel.isNotEmpty()) "${now.startLabel} - ${now.endLabel}" else ""
            binding.progressPlayerEpg.progress = now.progressPercent()
            currentNextEpg = epg.next
            binding.tvEpgNext.text = epg.next?.let { "A seguir (${it.startLabel}): ${it.title}  ⏰ (tocar para lembrar)" }.orEmpty()
            binding.epgOverlayBox.visibility = View.VISIBLE
        }
        bindEpgUi(repo.getCachedEpg(streamId, chName))
        epgLoadJob?.cancel()
        epgLoadJob = lifecycleScope.launch {
            val epg = repo.getShortEpgNowNext(creds, streamId, chName)
            if (currentStreamId == streamId) {
                bindEpgUi(epg)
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
            AppToast.show(this, "Nenhum player externo encontrado.", longDuration = false)
        }
    }

    private fun setTouchLocked(locked: Boolean) {
        isTouchLocked = locked
        if (locked) {
            hideOverlay()
            binding.btnUnlockOverlay.visibility = View.VISIBLE
            AppToast.show(this@PlayerActivity, "Tela bloqueada contra toques.", longDuration = false)
        } else {
            binding.btnUnlockOverlay.visibility = View.GONE
            showOverlayTemporarily()
            AppToast.show(this@PlayerActivity, "Tela desbloqueada.", longDuration = false)
        }
    }

    private fun attachLocalSubtitleUri(uri: Uri) {
        val mp = vlcPlayer ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            val tempFile = try {
                val out = File(cacheDir, "ext_sub_${System.currentTimeMillis()}.srt")
                contentResolver.openInputStream(uri)?.use { input ->
                    out.outputStream().use { output -> input.copyTo(output) }
                }
                if (out.exists() && out.length() > 0L) out else null
            } catch (_: Exception) {
                null
            }
            withContext(Dispatchers.Main) {
                if (tempFile != null) {
                    val ok = mp.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(tempFile), true)
                    AppToast.show(this@PlayerActivity, if (ok) "Legenda externa carregada!" else "Não foi possível carregar a legenda.", longDuration = false)
                } else {
                    AppToast.show(this@PlayerActivity, "Falha ao ler arquivo de legenda.", longDuration = false)
                }
            }
        }
    }

    private fun promptExternalSubtitleUrl() {
        val input = EditText(this).apply {
            hint = "https://exemplo.com/legenda.srt"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Carregar Legenda por URL")
            .setView(input)
            .setPositiveButton("Carregar") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.startsWith("http://") || raw.startsWith("https://")) {
                    val ok = vlcPlayer?.addSlave(IMedia.Slave.Type.Subtitle, Uri.parse(raw), true) == true
                    AppToast.show(this@PlayerActivity, if (ok) "Legenda externa aplicada!" else "Não foi possível aplicar a legenda.", longDuration = false)
                } else {
                    AppToast.show(this@PlayerActivity, "URL inválida.", longDuration = false)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun toggleStreamInfoOverlay() {
        if (binding.tvStreamInfo.visibility == View.VISIBLE) {
            streamInfoJob?.cancel()
            streamInfoJob = null
            binding.tvStreamInfo.visibility = View.GONE
            return
        }
        binding.tvStreamInfo.visibility = View.VISIBLE
        streamInfoJob?.cancel()
        streamInfoJob = lifecycleScope.launch {
            while (isActive) {
                val mp = vlcPlayer
                if (mp != null) {
                    val vt = mp.currentVideoTrack
                    val res = if (vt != null && vt.width > 0 && vt.height > 0) "${vt.width}x${vt.height}" else "Detectando..."
                    val fps = if (vt != null && vt.frameRateDen > 0 && vt.frameRateNum > 0) {
                        String.format(java.util.Locale.US, "%.1f fps", vt.frameRateNum.toDouble() / vt.frameRateDen.toDouble())
                    } else "-"
                    val codec = vt?.codec?.ifBlank { "-" } ?: "-"
                    val bitrate = if (vt != null && vt.bitrate > 0) "${vt.bitrate / 1000} kbps" else "-"
                    val dec = if (prefs.isSoftwareVideoDecoder() || forceSoftwareForSession) "Software (SW)" else "Hardware (HW)"
                    val proto = when {
                        streamType != StreamType.LIVE -> "VOD / Série"
                        isCurrentlyUsingHls() -> "HLS (.m3u8)"
                        else -> "MPEG-TS (.ts)"
                    }
                    val host = try { Uri.parse(activeUrl()).host.orEmpty() } catch (_: Exception) { "" }
                    binding.tvStreamInfo.text = buildString {
                        append("Motor: LibVLC 3.6.5 ($dec)\n")
                        append("Vídeo: $res • $fps • $codec\n")
                        append("Bitrate: $bitrate • Proto: $proto\n")
                        val aInfo = describeActiveAudio(mp)
                        val aMode = if (streamType == StreamType.LIVE) "Live" else vodAudioModeLabel(prefs.getVodAudioOutputMode())
                        append("Áudio: ${mp.audioTracksCount} faixas • $aInfo • $aMode (${formatDelaySec(mp.audioDelay)})\n")
                        append("Legendas: ${mp.spuTracksCount} faixas (${formatDelaySec(mp.spuDelay)})\n")
                        if (host.isNotBlank()) append("Servidor: $host")
                    }
                }
                delay(1000)
            }
        }
    }
}
