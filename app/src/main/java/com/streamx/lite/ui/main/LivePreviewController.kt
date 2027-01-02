package com.streamx.lite.ui.main

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import com.streamx.lite.R
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.ArtworkFallbackResolver
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.LiveProgramInfoFetcher
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XmltvEpgFallback
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivityMainBinding
import com.streamx.lite.model.CategoryItem
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.EpgNowNext
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import com.streamx.lite.player.ReconnectPolicy
import com.streamx.lite.player.TrackLanguageMatcher
import com.streamx.lite.ui.AppToast
import com.streamx.lite.ui.DeviceUtils
import com.streamx.lite.ui.QuickChannelAdapter
import com.streamx.lite.ui.ThemeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer

/**
 * Encapsulates Live TV Mini-Player, Instant Fullscreen playback, Side Mini-Guide,
 * Fullscreen OSD, exponential-backoff auto-reconnect, preferred audio language matching,
 * and Live IMDb Program Info — extracted from MainActivity for maintainability.
 */
class LivePreviewController(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val prefs: PrefsManager,
    private val dbProvider: () -> IptvDatabase,
    private val repoProvider: () -> XtreamRepository,
    private val credsProvider: () -> Credentials,
    private val host: Host
) {
    interface Host {
        fun getCurrentCategories(): List<CategoryItem>
        fun getSelectedCategoryId(): String
        fun shouldHideBlocked(): Boolean
        fun onActiveChannelUpdated(item: StreamItem)
        fun onExitFullscreenSyncList(activeChannel: StreamItem?)
        fun onApplyModeLayout()
        fun onResetStreams(focusStreamId: String?)
        fun onOpenFullDayEpg(item: StreamItem)
        fun onOpenExternalFullPlayer(item: StreamItem)
        fun onFavoriteToggled(item: StreamItem, nowFav: Boolean)
        fun findGuidePositionByStreamId(streamId: String): Int
        fun onReloadCategoriesAndStreams()
    }

    private var miniLibVlc: LibVLC? = null
    private var miniLibVlcIsLive: Boolean = true
    private var miniPlayer: VlcMediaPlayer? = null
    var previewChannel: StreamItem? = null
    var focusedChannel: StreamItem? = null
    var isInstantFullscreen: Boolean = false
        private set

    private var previewTriedFallback = false
    private var previewReconnectAttempts = 0
    private var previewReconnectJob: Job? = null
    private var previewFreezeWatchdogJob: Job? = null
    @Volatile private var previewLastProgressMs = 0L
    @Volatile private var previewLastMediaTimeMs = -1L
    @Volatile private var previewStartedOnce = false
    private var fsOsdOpenedAtMs = 0L
    var fsExitedAtMs: Long = 0L
    private var suppressNextCenterUp = false
    private var sideGuideCatIndex = 0
    private var sideGuideCats: List<CategoryItem> = emptyList()
    private var sideGuideLoadJob: Job? = null
    private var miniSideGuideAdapter: QuickChannelAdapter? = null
    private var miniSideCatsAdapter: SideGuideCategoryAdapter? = null
    private var fsOsdHideJob: Job? = null
    private var fsZapJob: Job? = null
    private var focusUpdateJob: Job? = null
    private var surfaceResyncJob: Job? = null
    private var surfaceLayoutListener: View.OnLayoutChangeListener? = null

    private fun dpToPx(dp: Int): Int = (dp * activity.resources.displayMetrics.density).toInt()

    fun isMiniPlayerActive(): Boolean = miniPlayer != null && previewChannel != null

    fun isMiniPlayerReadyForHandoff(streamId: String): Boolean =
        previewChannel?.streamId == streamId && miniPlayer != null && miniLibVlc != null

    fun takeMiniPlayerForHandoff(streamId: String): Boolean {
        val mp = miniPlayer
        val vlc = miniLibVlc
        if (previewChannel?.streamId == streamId && mp != null && vlc != null) {
            previewReconnectJob?.cancel()
            previewFreezeWatchdogJob?.cancel()
            try {
                mp.setEventListener(null)
            } catch (_: Throwable) {
            }
            miniPlayer = null
            miniLibVlc = null
            binding.tvMiniHint.visibility = View.VISIBLE
            (activity.application as StreamXApp).stashLiveHandoff(vlc, mp, streamId)
            return true
        }
        return false
    }

    fun onChannelFocused(item: StreamItem, epg: EpgNowNext?) {
        if (isInstantFullscreen) return
        if (SystemClock.elapsedRealtime() - fsExitedAtMs < 900L &&
            previewChannel != null && item.streamId != previewChannel?.streamId
        ) {
            return
        }
        focusedChannel = item
        focusUpdateJob?.cancel()
        focusUpdateJob = activity.lifecycleScope.launch {
            delay(140L)
            if (focusedChannel?.streamId == item.streamId) {
                updatePreviewPanelInfo(item, epg ?: repoProvider().getCachedEpg(item.streamId, item.name))
            }
        }
    }

    fun updatePreviewPanelInfo(item: StreamItem, epg: EpgNowNext?) {
        binding.tvPreviewChannel.text = if (item.tvArchive) "↺ ${item.name}" else item.name
        binding.btnPreviewFav.text = if (item.isFavorite) "★" else "☆"

        val now = epg?.now
        if (now != null) {
            binding.tvPreviewNowTitle.text = now.title
            binding.tvPreviewTime.text = if (now.startLabel.isNotEmpty()) "${now.startLabel} - ${now.endLabel}" else ""
            binding.progressPreviewEpg.progress = now.progressPercent()
            binding.progressPreviewEpg.visibility = View.VISIBLE
            binding.tvPreviewDesc.text = now.description.ifBlank { "Transmissão ao vivo em andamento." }
        } else {
            binding.tvPreviewNowTitle.text = "Transmissão ao vivo"
            binding.tvPreviewTime.text = ""
            binding.progressPreviewEpg.visibility = View.GONE
            binding.tvPreviewDesc.text = "Aperte OK uma vez para pré-visualizar ou duas vezes para Tela Cheia."
        }

        val next = epg?.next
        binding.tvPreviewNext.text = if (next != null) {
            "A seguir (${next.startLabel}): ${next.title}"
        } else {
            ""
        }
    }

    fun openLiveChannelFullscreen(ch: StreamItem) {
        if (DeviceUtils.isCompactMobile(activity)) {
            host.onOpenExternalFullPlayer(ch)
            return
        }
        val needPlay = previewChannel?.streamId != ch.streamId || miniPlayer == null
        previewChannel = ch
        focusedChannel = ch
        host.onActiveChannelUpdated(ch)
        if (needPlay) {
            playInMiniPlayer(ch)
        }
        enterInstantLiveFullscreen()
    }

    fun playInMiniPlayer(item: StreamItem) {
        val isLive = (item.type == StreamType.LIVE)
        if (isLive) prefs.recordLiveChannel(item.streamId)
        binding.tvMiniHint.visibility = View.GONE
        if (DeviceUtils.isCompactMobile(activity)) {
            binding.tvMiniLiveBadge.text = if (isLive) "● AO VIVO • ${item.name}" else "▶ ${item.name}"
        } else {
            binding.tvMiniLiveBadge.text = if (isLive) "● AO VIVO" else "▶ FILME"
        }
        previewReconnectJob?.cancel()
        previewFreezeWatchdogJob?.cancel()
        previewTriedFallback = false
        previewReconnectAttempts = 0
        previewStartedOnce = false
        previewLastMediaTimeMs = -1L
        previewLastProgressMs = SystemClock.elapsedRealtime()

        val app = activity.application as StreamXApp
        val creds = credsProvider()
        val preferHls = prefs.isPreferHlsLive()
        val primaryUrl = creds.buildStreamUrl(item, preferHls = preferHls)
        val fallbackUrl = if (isLive) creds.buildStreamUrl(item, preferHls = !preferHls) else ""
        val cacheMs = app.getCacheMs(isLive)

        if (miniLibVlc != null && miniLibVlcIsLive != isLive) {
            releaseMiniPlayer()
        }
        miniLibVlcIsLive = isLive
        val vlc = miniLibVlc ?: app.createLibVlc(activity.applicationContext, isLive).also { miniLibVlc = it }
        val mp = miniPlayer ?: VlcMediaPlayer(vlc).also {
            it.attachViews(binding.miniPlayerView, null, false, false)
            miniPlayer = it
        }

        fun startUrl(u: String) {
            previewLastProgressMs = SystemClock.elapsedRealtime()
            previewLastMediaTimeMs = -1L
            mp.stop()
            val m = Media(vlc, Uri.parse(u)).apply {
                setHWDecoderEnabled(!prefs.isSoftwareVideoDecoder(), false)
                addOption(":network-caching=$cacheMs")
                addOption(":live-caching=$cacheMs")
                addOption(":file-caching=$cacheMs")
                addOption(":http-reconnect")
                addOption(":http-continuous")
                addOption(":http-user-agent=VLC/3.0.20 LibVLC/3.0.20")
            }
            mp.media = m
            m.release()
            mp.play()
        }

        fun applyMiniPreferredAudio() {
            try {
                if (mp.volume in 0..99) mp.volume = 100
                val tracks = mp.audioTracks?.map {
                    TrackLanguageMatcher.TrackEntry(it.id, it.name ?: "")
                }.orEmpty()
                val targetId = TrackLanguageMatcher.chooseBestAudioTrackId(
                    tracks = tracks,
                    currentTrackId = mp.audioTrack,
                    preferredAudioLang = prefs.getPreferredAudioLang()
                )
                if (targetId != null) mp.audioTrack = targetId
            } catch (_: Throwable) {
            }
        }

        mp.setEventListener { ev ->
            when (ev.type) {
                VlcMediaPlayer.Event.TimeChanged -> {
                    val t = ev.timeChanged
                    if (t > 0L && t != previewLastMediaTimeMs) {
                        previewLastMediaTimeMs = t
                        previewLastProgressMs = SystemClock.elapsedRealtime()
                        previewStartedOnce = true
                        previewReconnectAttempts = 0
                    }
                }
                VlcMediaPlayer.Event.Buffering -> {
                    if (ev.buffering >= 99f) {
                        previewLastProgressMs = SystemClock.elapsedRealtime()
                    }
                }
                VlcMediaPlayer.Event.Playing -> activity.runOnUiThread {
                    if (miniPlayer !== mp) return@runOnUiThread
                    previewLastProgressMs = SystemClock.elapsedRealtime()
                    binding.tvMiniHint.visibility = View.GONE
                    applyMiniPreferredAudio()
                    val vw = binding.miniPlayerView.width
                    val vh = binding.miniPlayerView.height
                    if (vw > 0 && vh > 0) {
                        applyMiniSurfaceSize(vw, vh, reattach = false)
                    }
                }
                VlcMediaPlayer.Event.ESAdded -> activity.runOnUiThread {
                    if (miniPlayer !== mp) return@runOnUiThread
                    applyMiniPreferredAudio()
                }
                VlcMediaPlayer.Event.EncounteredError,
                VlcMediaPlayer.Event.EndReached -> activity.runOnUiThread {
                    if (miniPlayer !== mp) return@runOnUiThread
                    val maxAttempts = ReconnectPolicy.maxAttempts(isLive = true)
                    if (previewReconnectAttempts < maxAttempts) {
                        val firstDrop = previewReconnectAttempts == 0
                        previewReconnectAttempts++
                        val targetUrl = if (firstDrop) {
                            primaryUrl
                        } else {
                            previewTriedFallback = ReconnectPolicy.shouldUseFallbackForAttempt(
                                attemptOneBased = previewReconnectAttempts,
                                hasFallbackUrl = fallbackUrl.isNotBlank() && fallbackUrl != primaryUrl,
                                currentlyUsingFallback = previewTriedFallback
                            )
                            if (previewTriedFallback && fallbackUrl.isNotBlank()) fallbackUrl else primaryUrl
                        }
                        val delayMs = if (firstDrop) 250L else 1200L
                        previewStartedOnce = false
                        previewLastProgressMs = SystemClock.elapsedRealtime()
                        previewLastMediaTimeMs = -1L
                        previewReconnectJob?.cancel()
                        previewReconnectJob = activity.lifecycleScope.launch {
                            delay(delayMs)
                            if (miniPlayer === mp && previewChannel?.streamId == item.streamId) {
                                startUrl(targetUrl)
                            }
                        }
                    } else if (isInstantFullscreen) {
                        AppToast.show(activity, "Sinal indisponível. Pressione OK → Opções para trocar protocolo.", longDuration = true)
                    }
                }
            }
        }
        startUrl(primaryUrl)

        previewFreezeWatchdogJob?.cancel()
        if (!isLive) return
        previewFreezeWatchdogJob = activity.lifecycleScope.launch {
            val activeStallLimitMs = 2000L
            val initialStallLimitMs = (cacheMs.toLong() + 6500L).coerceIn(8500L, 18000L)
            while (true) {
                delay(500L)
                if (miniPlayer !== mp || previewChannel?.streamId != item.streamId) return@launch
                if (previewReconnectJob?.isActive == true) continue
                val now = SystemClock.elapsedRealtime()
                val polledTime = try { mp.time } catch (_: Throwable) { -1L }
                if (polledTime > 0L && polledTime != previewLastMediaTimeMs) {
                    previewLastMediaTimeMs = polledTime
                    previewLastProgressMs = now
                    previewStartedOnce = true
                    previewReconnectAttempts = 0
                    continue
                }
                val limit = if (previewStartedOnce) activeStallLimitMs else initialStallLimitMs
                if (now - previewLastProgressMs >= limit) {
                    val maxAttempts = ReconnectPolicy.maxAttempts(isLive = true)
                    if (previewReconnectAttempts < maxAttempts) {
                        val firstStall = previewReconnectAttempts == 0
                        previewReconnectAttempts++
                        val targetUrl = if (firstStall) {
                            // Fresh socket on same URL first (same effect as switching channel & back)
                            primaryUrl
                        } else {
                            previewTriedFallback = ReconnectPolicy.shouldUseFallbackForAttempt(
                                attemptOneBased = previewReconnectAttempts,
                                hasFallbackUrl = fallbackUrl.isNotBlank() && fallbackUrl != primaryUrl,
                                currentlyUsingFallback = previewTriedFallback
                            )
                            if (previewTriedFallback && fallbackUrl.isNotBlank()) fallbackUrl else primaryUrl
                        }
                        previewStartedOnce = false
                        previewLastProgressMs = SystemClock.elapsedRealtime()
                        previewLastMediaTimeMs = -1L
                        if (isInstantFullscreen) {
                            AppToast.show(
                                activity,
                                "🔄 Canal travou — reconectando automaticamente...",
                                longDuration = false
                            )
                        }
                        startUrl(targetUrl)
                    } else {
                        previewLastProgressMs = now
                    }
                }
            }
        }
    }

    fun releaseMiniPlayer() {
        clearSurfaceResync()
        previewFreezeWatchdogJob?.cancel()
        previewFreezeWatchdogJob = null
        previewReconnectJob?.cancel()
        previewReconnectJob = null
        miniPlayer?.let { mp ->
            try {
                mp.setEventListener(null)
                mp.stop()
                mp.detachViews()
                mp.release()
            } catch (_: Throwable) {
            }
        }
        miniPlayer = null
        try {
            miniLibVlc?.release()
        } catch (_: Throwable) {
        }
        miniLibVlc = null
        binding.tvMiniHint.visibility = View.VISIBLE
    }

    fun cancelAllJobs() {
        clearSurfaceResync()
        focusUpdateJob?.cancel()
        sideGuideLoadJob?.cancel()
        fsOsdHideJob?.cancel()
        fsZapJob?.cancel()
        previewFreezeWatchdogJob?.cancel()
        previewReconnectJob?.cancel()
        miniSideGuideAdapter?.cancelPendingLoads()
    }

    private fun clearSurfaceResync() {
        surfaceResyncJob?.cancel()
        surfaceResyncJob = null
        surfaceLayoutListener?.let { listener ->
            binding.miniPlayerView.removeOnLayoutChangeListener(listener)
        }
        surfaceLayoutListener = null
    }

    private fun applyMiniSurfaceSize(w: Int, h: Int, reattach: Boolean) {
        val mp = miniPlayer ?: return
        if (w <= 0 || h <= 0) return
        try {
            if (reattach) {
                mp.detachViews()
                mp.attachViews(binding.miniPlayerView, null, false, false)
            }
            mp.vlcVout.setWindowSize(w, h)
            mp.aspectRatio = null
            mp.scale = 0f
            mp.videoScale = VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
            mp.updateVideoSurfaces()
        } catch (_: Throwable) {
        }
    }

    private fun scheduleMiniSurfaceResync(expectFullscreen: Boolean) {
        clearSurfaceResync()
        var didReattach = false

        fun matchesExpectedSize(w: Int, h: Int): Boolean {
            if (w <= 0 || h <= 0) return false
            val screenW = activity.resources.displayMetrics.widthPixels
            return if (expectFullscreen) {
                w >= (screenW * 0.92f).toInt()
            } else {
                w < (screenW * 0.92f).toInt()
            }
        }

        val listener = View.OnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val w = right - left
            val h = bottom - top
            val changed = w != (oldRight - oldLeft) || h != (oldBottom - oldTop)
            if (changed && isInstantFullscreen == expectFullscreen && matchesExpectedSize(w, h)) {
                v.post {
                    if (isInstantFullscreen == expectFullscreen) {
                        applyMiniSurfaceSize(v.width, v.height, reattach = false)
                    }
                }
            }
        }
        surfaceLayoutListener = listener
        binding.miniPlayerView.addOnLayoutChangeListener(listener)

        binding.previewPanel.requestLayout()
        binding.miniPlayerContainer.requestLayout()
        binding.miniPlayerView.requestLayout()

        surfaceResyncJob = activity.lifecycleScope.launch {
            delay(120L)
            if (isInstantFullscreen != expectFullscreen) return@launch
            val w1 = binding.miniPlayerView.width
            val h1 = binding.miniPlayerView.height
            if (w1 > 0 && h1 > 0) {
                applyMiniSurfaceSize(w1, h1, reattach = false)
            }
            delay(220L)
            if (isInstantFullscreen != expectFullscreen) return@launch
            val w2 = binding.miniPlayerView.width
            val h2 = binding.miniPlayerView.height
            if (w2 > 0 && h2 > 0) {
                // Only reattach when entering fullscreen AND the inner SurfaceView actually got stuck small
                val stuckSmall = if (expectFullscreen && !didReattach) {
                    val child = binding.miniPlayerView.getChildAt(0)
                    child != null && child.width > 0 && child.width < (w2 * 0.85f).toInt()
                } else {
                    false
                }
                if (stuckSmall) didReattach = true
                applyMiniSurfaceSize(w2, h2, reattach = stuckSmall)
            }
            surfaceLayoutListener?.let { binding.miniPlayerView.removeOnLayoutChangeListener(it) }
            surfaceLayoutListener = null
        }
    }

    fun onMiniContainerClicked() {
        if (isInstantFullscreen) {
            if (binding.miniFullscreenOsd.visibility == View.VISIBLE) hideFsOsd() else showFsOsdTemporarily()
        } else {
            val ch = previewChannel ?: focusedChannel ?: return
            if (ch.type == StreamType.LIVE) {
                openLiveChannelFullscreen(ch)
            } else {
                host.onOpenExternalFullPlayer(ch)
            }
        }
    }

    fun onFsExitClicked() {
        if (SystemClock.elapsedRealtime() - fsOsdOpenedAtMs < 280L) return
        exitInstantLiveFullscreen()
    }

    fun onFsAdvancedClicked() {
        if (SystemClock.elapsedRealtime() - fsOsdOpenedAtMs < 280L) return
        showInstantFsOptionsDialog()
    }

    fun onFsFavClicked() {
        if (SystemClock.elapsedRealtime() - fsOsdOpenedAtMs < 280L) return
        val ch = previewChannel ?: return
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val nowFav = dbProvider().toggleFavorite(ch.streamId, ch.type)
            withContext(Dispatchers.Main) {
                previewChannel = ch.copy(isFavorite = nowFav)
                binding.btnFsFav.text = if (nowFav) "★" else "☆"
                binding.btnPreviewFav.text = if (nowFav) "★" else "☆"
                host.onFavoriteToggled(ch, nowFav)
                showFsOsdTemporarily()
            }
        }
    }

    fun handleBackInFullscreen(): Boolean {
        if (!isInstantFullscreen) return false
        if (binding.miniSideGuide.visibility == View.VISIBLE) {
            closeMiniSideGuide()
        } else {
            exitInstantLiveFullscreen()
        }
        return true
    }

    fun handleFullscreenKeyEvent(event: KeyEvent): Boolean {
        if (!isInstantFullscreen) return false

        if (event.action == KeyEvent.ACTION_UP &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) &&
            suppressNextCenterUp
        ) {
            suppressNextCenterUp = false
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false

        if (isMenuToggleKey(event.keyCode)) {
            if (binding.miniSideGuide.visibility == View.VISIBLE) {
                closeMiniSideGuide()
            } else {
                hideFsOsd()
                openMiniSideGuide()
            }
            return true
        }

        if (binding.miniSideGuide.visibility == View.VISIBLE) {
            val uniTvMode = prefs.getUiLayoutMode() == 1 && !DeviceUtils.isCompactMobile(activity)
            val focusInCats = binding.rvMiniSideCats.hasFocus()
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!focusInCats) miniSideGuideAdapter?.notifyKeyScroll()
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (uniTvMode) {
                        if (focusInCats) {
                            binding.rvMiniSideGuide.requestFocus()
                            return true
                        }
                        return true
                    } else if (activity.currentFocus?.id != binding.btnSideCatPrev.id &&
                        activity.currentFocus?.id != binding.btnSideCatNext.id
                    ) {
                        cycleSideGuideCategory(+1)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (uniTvMode) {
                        if (!focusInCats) {
                            focusSideGuideCategoryRow(sideGuideCatIndex)
                            return true
                        }
                        return true
                    } else if (activity.currentFocus?.id != binding.btnSideCatPrev.id &&
                        activity.currentFocus?.id != binding.btnSideCatNext.id
                    ) {
                        cycleSideGuideCategory(-1)
                        return true
                    }
                }
            }
            return false
        }

        val osdBtnFocused = activity.currentFocus?.id == binding.btnFsFav.id ||
            activity.currentFocus?.id == binding.btnFsAdvanced.id ||
            activity.currentFocus?.id == binding.btnFsExit.id

        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                zapInInstantFullscreen(next = true)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                zapInInstantFullscreen(next = false)
                return true
            }
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_LAST_CHANNEL -> {
                val prevId = prefs.getPrevLiveChannelId()
                if (prevId.isNotBlank()) {
                    activity.lifecycleScope.launch {
                        val ch = withContext(Dispatchers.IO) { dbProvider().getStreamById(prevId, StreamType.LIVE) }
                            ?: return@launch
                        previewChannel = ch
                        focusedChannel = ch
                        host.onActiveChannelUpdated(ch)
                        val cached = repoProvider().getCachedEpg(ch.streamId, ch.name)
                        updatePreviewPanelInfo(ch, cached)
                        updateFsOsdInfo(ch, cached)
                        showFsOsdTemporarily()
                        playInMiniPlayer(ch)
                    }
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (!osdBtnFocused) {
                    hideFsOsd()
                    openMiniSideGuide()
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (!osdBtnFocused || binding.miniFullscreenOsd.visibility != View.VISIBLE) {
                    if (binding.miniFullscreenOsd.visibility == View.VISIBLE) {
                        hideFsOsd()
                    } else {
                        suppressNextCenterUp = true
                        showFsOsdTemporarily()
                        binding.btnFsAdvanced.post {
                            if (isInstantFullscreen && binding.miniFullscreenOsd.visibility == View.VISIBLE) {
                                binding.btnFsAdvanced.requestFocus()
                            }
                        }
                    }
                    return true
                }
            }
        }
        return false
    }

    private fun isMenuToggleKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_SETTINGS,
        KeyEvent.KEYCODE_GUIDE,
        KeyEvent.KEYCODE_BOOKMARK,
        KeyEvent.KEYCODE_TV_CONTENTS_MENU,
        KeyEvent.KEYCODE_TV_MEDIA_CONTEXT_MENU -> true
        else -> false
    }

    fun enterInstantLiveFullscreen() {
        val ch = previewChannel ?: return
        if (isInstantFullscreen) return
        isInstantFullscreen = true
        fsOsdOpenedAtMs = SystemClock.elapsedRealtime()
        activity.currentFocus?.clearFocus()

        binding.topHeaderBar.visibility = View.GONE
        binding.searchSuggestionsScroll.visibility = View.GONE
        binding.uniTvRail.visibility = View.GONE
        binding.categoriesPanel.visibility = View.GONE
        binding.streamsContainer.visibility = View.GONE
        binding.previewInfoContainer.visibility = View.GONE
        binding.mobileBottomNav.visibility = View.GONE
        binding.tvFooterHints.visibility = View.GONE
        binding.btnMobileCategory.visibility = View.GONE

        binding.previewPanel.layoutParams = binding.previewPanel.layoutParams.apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            if (this is LinearLayout.LayoutParams) weight = 0f
        }
        binding.previewPanel.setPadding(0, 0, 0, 0)
        binding.previewPanel.setBackgroundColor(Color.BLACK)

        binding.miniPlayerContainer.layoutParams = binding.miniPlayerContainer.layoutParams.apply {
            height = ViewGroup.LayoutParams.MATCH_PARENT
            if (this is LinearLayout.LayoutParams) weight = 0f
        }
        binding.miniPlayerContainer.setBackgroundColor(Color.BLACK)
        binding.miniPlayerContainer.setPadding(0, 0, 0, 0)
        binding.miniPlayerContainer.clipToOutline = false
        binding.miniPlayerContainer.keepScreenOn = true

        @Suppress("DEPRECATION")
        activity.window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )

        val repo = repoProvider()
        val cachedFsEpg = repo.getCachedEpg(ch.streamId, ch.name)
        updateFsOsdInfo(ch, cachedFsEpg)
        if (cachedFsEpg?.now == null) {
            activity.lifecycleScope.launch {
                val freshEpg = repo.getShortEpgNowNext(credsProvider(), ch.streamId, ch.name)
                if (isInstantFullscreen && previewChannel?.streamId == ch.streamId && freshEpg.now != null) {
                    updateFsOsdInfo(ch, freshEpg)
                }
            }
        }
        binding.tvMiniFsIcon.visibility = View.GONE
        applyFullscreenOsdStyle()
        showFsOsdTemporarily()
        scheduleMiniSurfaceResync(expectFullscreen = true)
    }

    fun exitInstantLiveFullscreen(keepPlaying: Boolean = true) {
        if (!isInstantFullscreen) return
        isInstantFullscreen = false
        fsOsdHideJob?.cancel()
        fsZapJob?.cancel()
        closeMiniSideGuide()
        binding.miniFullscreenOsd.visibility = View.GONE

        @Suppress("DEPRECATION")
        activity.window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE

        binding.topHeaderBar.visibility = View.VISIBLE
        binding.streamsContainer.visibility = View.VISIBLE
        binding.previewInfoContainer.visibility = View.VISIBLE

        binding.previewPanel.setBackgroundColor(ThemeUtils.headerColor(activity))
        binding.miniPlayerContainer.setBackgroundResource(R.drawable.bg_mini_player_frame)
        binding.miniPlayerContainer.clipToOutline = true
        binding.miniPlayerContainer.keepScreenOn = false

        host.onApplyModeLayout()

        if (keepPlaying) {
            scheduleMiniSurfaceResync(expectFullscreen = false)
        } else {
            clearSurfaceResync()
        }

        fsExitedAtMs = SystemClock.elapsedRealtime()
        focusUpdateJob?.cancel()
        val activeCh = previewChannel
        if (activeCh != null) {
            focusedChannel = activeCh
            host.onActiveChannelUpdated(activeCh)
            updatePreviewPanelInfo(activeCh, repoProvider().getCachedEpg(activeCh.streamId, activeCh.name))
        }
        host.onExitFullscreenSyncList(activeCh)
    }

    fun updateFsOsdInfo(ch: StreamItem, epg: EpgNowNext?) {
        val pos = host.findGuidePositionByStreamId(ch.streamId)
        binding.tvFsChannelNum.text = if (pos >= 0) String.format(java.util.Locale.US, "%03d", pos + 1) else "TV"
        binding.tvFsChannelName.text = if (ch.tvArchive) "↺ ${ch.name}" else ch.name
        binding.btnFsFav.text = if (ch.isFavorite) "★" else "☆"
        binding.tvFsClock.text = binding.tvClock.text

        val mono = ArtworkFallbackResolver.createMonogramDrawable(ch.name, isPoster = false)
        if (ch.iconUrl.isNotBlank()) {
            binding.ivFsChannelLogo.load(ch.iconUrl) {
                size(96, 96)
                crossfade(false)
                placeholder(mono)
                error(mono)
            }
        } else {
            binding.ivFsChannelLogo.setImageDrawable(mono)
        }

        val now = epg?.now
        if (now != null) {
            binding.tvFsEpgNow.text = now.title
            binding.tvFsEpgStart.text = now.startLabel
            binding.tvFsEpgEnd.text = now.endLabel
            binding.progressFsEpg.progress = now.progressPercent()
            binding.progressFsEpg.visibility = View.VISIBLE
        } else {
            binding.tvFsEpgNow.text = "Programação ao vivo"
            binding.tvFsEpgStart.text = ""
            binding.tvFsEpgEnd.text = ""
            binding.progressFsEpg.progress = 0
            binding.progressFsEpg.visibility = View.GONE
        }
        val next = epg?.next
        binding.tvFsEpgNext.text = if (next != null) "A seguir: ${next.title} • ${next.startLabel}" else ""
    }

    fun openMiniSideGuide() {
        binding.miniSideGuide.visibility = View.VISIBLE
        sideGuideLoadJob?.cancel()
        miniSideGuideAdapter?.cancelPendingLoads()
        val channelCatId = previewChannel?.categoryId.orEmpty()
        val selectedCatId = host.getSelectedCategoryId()
        val hostLiveCats = host.getCurrentCategories().filter { it.type == StreamType.LIVE || it.id == "ALL" }

        applySideGuideStyle()
        fun pickCategoryAndLoad(cats: List<CategoryItem>) {
            sideGuideCats = cats
            val byChannel = if (channelCatId.isNotBlank()) cats.indexOfFirst { it.id == channelCatId } else -1
            val bySelected = if (selectedCatId.isNotBlank()) cats.indexOfFirst { it.id == selectedCatId } else -1
            sideGuideCatIndex = when {
                byChannel >= 0 -> byChannel
                bySelected >= 0 -> bySelected
                else -> 0
            }
            bindSideGuideCategories(cats, sideGuideCatIndex)
            val chosen = cats.getOrNull(sideGuideCatIndex)
            loadMiniSideGuideCategory(
                catId = chosen?.id ?: channelCatId.ifBlank { "ALL" },
                catName = chosen?.name ?: "Todos os Canais",
                debounceMs = 0L
            )
        }

        val needsDbCats = hostLiveCats.isEmpty() ||
            (channelCatId.isNotBlank() && hostLiveCats.none { it.id == channelCatId })
        if (needsDbCats) {
            sideGuideLoadJob = activity.lifecycleScope.launch {
                val dbCats = withContext(Dispatchers.IO) {
                    val raw = dbProvider().getCategories(StreamType.LIVE)
                    val visible = if (host.shouldHideBlocked()) raw.filterNot { it.isLocked } else raw
                    listOf(CategoryItem("ALL", "Todos os Canais", StreamType.LIVE, 0, false)) + visible
                }
                if (binding.miniSideGuide.visibility != View.VISIBLE) return@launch
                pickCategoryAndLoad(dbCats)
            }
        } else {
            pickCategoryAndLoad(hostLiveCats)
        }
    }

    private fun applyFullscreenOsdStyle() {
        val uniTvMode = prefs.getUiLayoutMode() == 1 && !DeviceUtils.isCompactMobile(activity)
        val lp = binding.miniFullscreenOsd.layoutParams as? FrameLayout.LayoutParams
        if (uniTvMode) {
            lp?.setMargins(0, 0, 0, 0)
            binding.miniFullscreenOsd.layoutParams = lp
            binding.miniFullscreenOsd.setBackgroundColor(Color.parseColor("#E60C0D0F"))
            binding.tvFsEpgNow.setTextColor(Color.parseColor("#E51923"))
            binding.tvFsChannelName.setTextColor(Color.parseColor("#F5F5F5"))
        } else {
            val mh = dpToPx(18)
            val mb = dpToPx(14)
            lp?.setMargins(mh, 0, mh, mb)
            binding.miniFullscreenOsd.layoutParams = lp
            binding.miniFullscreenOsd.setBackgroundResource(R.drawable.bg_sky_banner)
            binding.tvFsEpgNow.setTextColor(ThemeUtils.accentColor(activity))
        }
    }

    private fun applySideGuideStyle() {
        val uniTvMode = prefs.getUiLayoutMode() == 1 && !DeviceUtils.isCompactMobile(activity)
        val lp = binding.miniSideGuide.layoutParams as? FrameLayout.LayoutParams
        if (uniTvMode) {
            lp?.width = dpToPx(525)
            lp?.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp?.setMargins(0, 0, 0, 0)
            binding.miniSideGuide.layoutParams = lp
            binding.miniSideGuide.setPadding(0, 0, 0, 0)
            binding.miniSideGuide.setBackgroundColor(Color.parseColor("#CC090C1C"))
            binding.uniTvSideCatsColumn.visibility = View.VISIBLE
            binding.uniTvSideTopDivider.visibility = View.VISIBLE
            binding.uniTvSideGuideFooter.visibility = View.VISIBLE
            binding.btnSideCatPrev.visibility = View.GONE
            binding.btnSideCatNext.visibility = View.GONE
            binding.tvSideGuideCat.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            binding.tvSideGuideCat.setTextColor(Color.parseColor("#C4C4C4"))
            binding.rvMiniSideGuide.nextFocusLeftId = R.id.rvMiniSideCats
        } else {
            lp?.width = dpToPx(300)
            lp?.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp?.setMargins(dpToPx(14), dpToPx(14), 0, dpToPx(126))
            binding.miniSideGuide.layoutParams = lp
            val pad = dpToPx(10)
            binding.miniSideGuide.setPadding(pad, pad, pad, pad)
            binding.miniSideGuide.setBackgroundResource(R.drawable.bg_sky_glass_panel)
            binding.uniTvSideCatsColumn.visibility = View.GONE
            binding.uniTvSideTopDivider.visibility = View.GONE
            binding.uniTvSideGuideFooter.visibility = View.GONE
            binding.btnSideCatPrev.visibility = View.VISIBLE
            binding.btnSideCatNext.visibility = View.VISIBLE
            binding.tvSideGuideCat.gravity = Gravity.CENTER
            binding.tvSideGuideCat.setTextColor(ThemeUtils.accentColor(activity))
            binding.rvMiniSideGuide.nextFocusLeftId = View.NO_ID
        }
    }

    private fun bindSideGuideCategories(cats: List<CategoryItem>, selectedIdx: Int) {
        if (prefs.getUiLayoutMode() != 1 || DeviceUtils.isCompactMobile(activity)) return
        if (binding.rvMiniSideCats.layoutManager == null) {
            binding.rvMiniSideCats.layoutManager = LinearLayoutManager(activity)
        }
        val existing = miniSideCatsAdapter
        if (existing == null) {
            val adapter = SideGuideCategoryAdapter(
                items = cats,
                selectedIndex = selectedIdx,
                onSelect = { idx, cat ->
                    if (sideGuideCatIndex != idx) {
                        sideGuideCatIndex = idx
                        miniSideCatsAdapter?.setSelectedIndex(idx)
                        loadMiniSideGuideCategory(cat.id, cat.name, debounceMs = 120L, focusChannels = false)
                    }
                },
                onLongClick = { cat ->
                    if (cat.id != "ALL") {
                        val pinLabel = if (cat.isPinned) "Desafixar do topo" else "Fixar no topo 📌"
                        androidx.appcompat.app.AlertDialog.Builder(activity)
                            .setTitle(cat.name)
                            .setItems(arrayOf(pinLabel, "🗑 Remover / Ocultar categoria")) { _, which ->
                                when (which) {
                                    0 -> {
                                        val nextPin = !cat.isPinned
                                        activity.lifecycleScope.launch(Dispatchers.IO) {
                                            dbProvider().setCategoryPinned(cat.id, cat.type, nextPin)
                                            withContext(Dispatchers.Main) {
                                                AppToast.show(activity, if (nextPin) "'${cat.name}' fixada no topo." else "'${cat.name}' desafixada.", longDuration = false)
                                                host.onReloadCategoriesAndStreams()
                                                openMiniSideGuide()
                                            }
                                        }
                                    }
                                    1 -> {
                                        activity.lifecycleScope.launch(Dispatchers.IO) {
                                            dbProvider().setCategoryHidden(cat.id, cat.type, true)
                                            withContext(Dispatchers.Main) {
                                                AppToast.show(activity, "'${cat.name}' removida. (Restaure em ⚙ Config)", longDuration = false)
                                                host.onReloadCategoriesAndStreams()
                                                openMiniSideGuide()
                                            }
                                        }
                                    }
                                }
                            }
                            .setNegativeButton("Cancelar", null)
                            .show()
                    }
                }
            )
            miniSideCatsAdapter = adapter
            binding.rvMiniSideCats.adapter = adapter
        } else {
            existing.update(cats, selectedIdx)
        }
        (binding.rvMiniSideCats.layoutManager as? LinearLayoutManager)
            ?.scrollToPositionWithOffset(selectedIdx.coerceAtLeast(0), dpToPx(80))
    }

    private fun focusSideGuideCategoryRow(idx: Int) {
        val safeIdx = idx.coerceIn(0, (sideGuideCats.size - 1).coerceAtLeast(0))
        val lm = binding.rvMiniSideCats.layoutManager as? LinearLayoutManager
        lm?.scrollToPositionWithOffset(safeIdx, dpToPx(80))
        binding.rvMiniSideCats.post {
            val vh = binding.rvMiniSideCats.findViewHolderForAdapterPosition(safeIdx)
            if (vh != null) vh.itemView.requestFocus() else binding.rvMiniSideCats.requestFocus()
        }
    }

    fun closeMiniSideGuide() {
        sideGuideLoadJob?.cancel()
        miniSideGuideAdapter?.cancelPendingLoads()
        binding.miniSideGuide.visibility = View.GONE
    }

    fun cycleSideGuideCategory(delta: Int) {
        val liveCats = sideGuideCats.ifEmpty {
            host.getCurrentCategories().filter { it.type == StreamType.LIVE || it.id == "ALL" }
        }
        if (liveCats.isEmpty()) return
        sideGuideCats = liveCats
        sideGuideCatIndex = (sideGuideCatIndex + delta + liveCats.size) % liveCats.size
        val cat = liveCats[sideGuideCatIndex]
        loadMiniSideGuideCategory(cat.id, cat.name, debounceMs = 150L)
    }

    private fun loadMiniSideGuideCategory(catId: String, catName: String, debounceMs: Long = 0L, focusChannels: Boolean = true) {
        val uniTvMode = prefs.getUiLayoutMode() == 1 && !DeviceUtils.isCompactMobile(activity)
        binding.tvSideGuideCat.text = if (uniTvMode) "Lista de canais • $catName" else catName.uppercase()
        sideGuideLoadJob?.cancel()
        miniSideGuideAdapter?.cancelPendingLoads()
        sideGuideLoadJob = activity.lifecycleScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val activeId = previewChannel?.streamId.orEmpty()
            val list = withContext(Dispatchers.IO) {
                val filtered = dbProvider().getStreamsPaged(
                    StreamType.LIVE, catId, "", false, host.shouldHideBlocked(), 2000, 0,
                    preferredAffiliates = prefs.getAllPreferredAffiliates(),
                    qualityFilter = prefs.getLiveQualityFilter()
                )
                if (activeId.isNotBlank() && filtered.none { it.streamId == activeId } && prefs.getLiveQualityFilter() != 0) {
                    val unfiltered = dbProvider().getStreamsPaged(
                        StreamType.LIVE, catId, "", false, host.shouldHideBlocked(), 2000, 0,
                        preferredAffiliates = prefs.getAllPreferredAffiliates(),
                        qualityFilter = 0
                    )
                    if (unfiltered.any { it.streamId == activeId }) unfiltered else filtered
                } else {
                    filtered
                }
            }
            if (binding.miniSideGuide.visibility != View.VISIBLE) return@launch
            val adapter = miniSideGuideAdapter
            if (adapter == null) {
                val created = QuickChannelAdapter(
                    scope = activity.lifecycleScope,
                    repo = repoProvider(),
                    creds = credsProvider(),
                    items = list,
                    activeId = activeId,
                    onPick = { picked ->
                        previewChannel = picked
                        focusedChannel = picked
                        host.onActiveChannelUpdated(picked)
                        val epg = repoProvider().getCachedEpg(picked.streamId, picked.name)
                        updatePreviewPanelInfo(picked, epg)
                        updateFsOsdInfo(picked, epg)
                        playInMiniPlayer(picked)
                        closeMiniSideGuide()
                        showFsOsdTemporarily()
                    },
                    onLongClickFav = { picked ->
                        val favLabel = if (picked.isFavorite) "☆ Remover dos Favoritos" else "★ Adicionar aos Favoritos"
                        androidx.appcompat.app.AlertDialog.Builder(activity)
                            .setTitle(picked.name)
                            .setItems(arrayOf(favLabel, "🗑 Remover / Ocultar canal")) { _, which ->
                                when (which) {
                                    0 -> activity.lifecycleScope.launch(Dispatchers.IO) {
                                        val nowFav = dbProvider().toggleFavorite(picked.streamId, picked.type)
                                        withContext(Dispatchers.Main) {
                                            host.onFavoriteToggled(picked, nowFav)
                                            AppToast.show(activity, if (nowFav) "★ Adicionado aos Favoritos" else "Removido dos Favoritos", longDuration = false)
                                        }
                                    }
                                    1 -> activity.lifecycleScope.launch(Dispatchers.IO) {
                                        dbProvider().setStreamHidden(picked.streamId, picked.type, true)
                                        withContext(Dispatchers.Main) {
                                            AppToast.show(activity, "Canal '${picked.name}' removido. (Restaure em ⚙ Config)", longDuration = false)
                                            host.onResetStreams(null)
                                            val curCat = sideGuideCats.getOrNull(sideGuideCatIndex)
                                            if (curCat != null) {
                                                loadMiniSideGuideCategory(curCat.id, curCat.name, debounceMs = 0L, focusChannels = true)
                                            }
                                        }
                                    }
                                }
                            }
                            .setNegativeButton("Cancelar", null)
                            .show()
                    }
                )
                miniSideGuideAdapter = created
                binding.rvMiniSideGuide.adapter = created
            } else {
                adapter.updateItems(list, activeId)
            }
            val idx = list.indexOfFirst { it.streamId == activeId }.coerceAtLeast(0)
            val lm = binding.rvMiniSideGuide.layoutManager as? LinearLayoutManager
            val offset = (binding.rvMiniSideGuide.height / 3).coerceAtLeast(100)
            lm?.scrollToPositionWithOffset(idx, offset)
            val focusActiveItem = {
                if (binding.miniSideGuide.visibility == View.VISIBLE) {
                    val vh = binding.rvMiniSideGuide.findViewHolderForAdapterPosition(idx)
                    if (vh != null) {
                        vh.itemView.requestFocus()
                    } else {
                        lm?.scrollToPositionWithOffset(idx, offset)
                        binding.rvMiniSideGuide.requestFocus()
                    }
                }
            }
            if (focusChannels) {
                binding.rvMiniSideGuide.post { focusActiveItem() }
                binding.rvMiniSideGuide.postDelayed({ focusActiveItem() }, 90L)
            }
        }
    }

    fun showFsOsdTemporarily() {
        val wasHidden = binding.miniFullscreenOsd.visibility != View.VISIBLE
        binding.miniFullscreenOsd.visibility = View.VISIBLE
        if (wasHidden) {
            fsOsdOpenedAtMs = SystemClock.elapsedRealtime()
        }
        fsOsdHideJob?.cancel()
        fsOsdHideJob = activity.lifecycleScope.launch {
            delay(4500L)
            if (isInstantFullscreen) {
                binding.miniFullscreenOsd.visibility = View.GONE
                activity.currentFocus?.clearFocus()
            }
        }
    }

    fun hideFsOsd() {
        fsOsdHideJob?.cancel()
        binding.miniFullscreenOsd.visibility = View.GONE
        activity.currentFocus?.clearFocus()
    }

    private fun zapInInstantFullscreen(next: Boolean) {
        val currentId = previewChannel?.streamId ?: return
        activity.lifecycleScope.launch {
            val adj = withContext(Dispatchers.IO) {
                dbProvider().getAdjacentLiveStream(
                    currentStreamId = currentId,
                    categoryId = host.getSelectedCategoryId(),
                    next = next,
                    hideBlocked = host.shouldHideBlocked(),
                    preferredAffiliates = prefs.getAllPreferredAffiliates(),
                    qualityFilter = prefs.getLiveQualityFilter()
                )
            } ?: return@launch
            previewChannel = adj
            focusedChannel = adj
            host.onActiveChannelUpdated(adj)
            val cached = repoProvider().getCachedEpg(adj.streamId, adj.name)
            updatePreviewPanelInfo(adj, cached)
            updateFsOsdInfo(adj, cached)
            showFsOsdTemporarily()
            activity.currentFocus?.clearFocus()

            fsZapJob?.cancel()
            val targetId = adj.streamId
            fsZapJob = activity.lifecycleScope.launch {
                delay(260L)
                if (isInstantFullscreen && previewChannel?.streamId == targetId) {
                    playInMiniPlayer(adj)
                    val epg = repoProvider().getShortEpgNowNext(credsProvider(), targetId, adj.name)
                    if (previewChannel?.streamId == targetId) {
                        updatePreviewPanelInfo(adj, epg)
                        updateFsOsdInfo(adj, epg)
                    }
                }
            }
        }
    }

    fun showInstantFsOptionsDialog() {
        val ch = previewChannel ?: return
        fsOsdHideJob?.cancel()

        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val bg = ThemeUtils.osdColor(activity)
        val surface = ThemeUtils.surfaceColor(activity)
        val accent = ThemeUtils.accentColor(activity)
        val accentFill = ThemeUtils.accentFillColor(activity)
        val border = ThemeUtils.borderColor(activity)
        val epgNowTitle = repoProvider().getCachedEpg(ch.streamId, ch.name)?.now?.title?.trim().orEmpty()

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeUtils.makePillDrawable(activity, bg, border, 16f).apply {
                setStroke(px(1).coerceAtLeast(1), border)
            }
            setPadding(px(18), px(16), px(18), px(14))
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(2), 0, px(2), px(12))
        }
        val logoIv = ImageView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(px(42), px(42)).apply { marginEnd = px(12) }
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = ThemeUtils.makePillDrawable(activity, surface, border, 10f)
            setPadding(px(4), px(4), px(4), px(4))
            val logoUrl = ch.iconUrl.trim()
            if (logoUrl.isNotEmpty()) load(logoUrl) { crossfade(false) }
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "OPÇÕES DO CANAL"
            setTextColor(accent)
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            letterSpacing = 0.08f
        })
        titleCol.addView(TextView(activity).apply {
            text = ch.name
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (epgNowTitle.isNotBlank()) {
            titleCol.addView(TextView(activity).apply {
                text = "Agora: $epgNowTitle"
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        headerRow.addView(logoIv)
        headerRow.addView(titleCol)
        card.addView(headerRow)

        card.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(1)).apply { bottomMargin = px(10) }
            setBackgroundColor(border)
        })

        data class OptEntry(val icon: String, val title: String, val subtitle: String, val action: () -> Unit)

        val favTitle = if (ch.isFavorite) "Remover dos Favoritos" else "Adicionar aos Favoritos"
        val favSub = if (ch.isFavorite) "Tirar este canal da sua lista rápida" else "Salvar este canal nos seus favoritos"
        val famKey = XmltvEpgFallback.getNetworkFamilyKey(ch.name)
        val entries = ArrayList<OptEntry>()
        entries.add(
            OptEntry("🔄", "Reconectar Sinal", "Reinicia o canal e alterna entre TS/HLS se travar") {
                playInMiniPlayer(ch)
                if (isInstantFullscreen) hideFsOsd()
            }
        )
        entries.add(
            OptEntry("🎬", "Info do Filme / Programa", "Nota no IMDb, elenco, direção e sinopse") {
                showLiveProgramImdbInfo(ch)
            }
        )
        if (famKey != null) {
            val netName = XmltvEpgFallback.getNetworkDisplayName(famKey)
            val currentPinned = prefs.getPreferredAffiliateId(famKey)
            if (currentPinned == ch.streamId) {
                entries.add(
                    OptEntry("📍", "Mostrar todas as filiais ($netName)", "Voltar a exibir todas as afiliadas da rede na lista") {
                        prefs.clearPreferredAffiliate(famKey)
                        AppToast.show(activity, "Todas as filiais da $netName agora estão visíveis.", longDuration = false)
                        host.onResetStreams(ch.streamId)
                        if (isInstantFullscreen) hideFsOsd()
                    }
                )
            } else {
                entries.add(
                    OptEntry("📍", "Deixar só esta filial ($netName)", "Ocultar as outras filiais da $netName no scroll de canais") {
                        prefs.setPreferredAffiliate(famKey, ch.streamId, ch.name)
                        AppToast.show(activity, "Mantida apenas '${ch.name}' para $netName.", longDuration = true)
                        host.onResetStreams(ch.streamId)
                        if (isInstantFullscreen) hideFsOsd()
                    }
                )
            }
        }
        val epgSub = if (ch.tvArchive) "Grade completa, lembretes e Replay (Catch-up)" else "Grade completa de horários e lembretes"
        entries.addAll(listOf(
            OptEntry("📅", if (ch.tvArchive) "Programação 24h & Replay ↺" else "Programação 24h (EPG)", epgSub) {
                host.onOpenFullDayEpg(ch)
                if (isInstantFullscreen) hideFsOsd()
            },
            OptEntry("🔊", "Faixa de Áudio", "Alternar idioma ou trilha de som") {
                showMiniAudioTracksDialog()
            },
            OptEntry("💬", "Legendas", "Ativar, desativar ou trocar legenda") {
                showMiniSubtitleTracksDialog()
            },
            OptEntry("📐", "Proporção da Tela", "Ajustar zoom e enquadramento do vídeo") {
                showMiniAspectRatioDialog()
            },
            OptEntry(if (ch.isFavorite) "★" else "☆", favTitle, favSub) {
                binding.btnFsFav.performClick()
                if (isInstantFullscreen) showFsOsdTemporarily()
            }
        ))

        var firstRow: View? = null
        val rowsScroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            isVerticalScrollBarEnabled = false
        }
        val rowsContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        for (entry in entries) {
            val rowNormal = ThemeUtils.makePillDrawable(activity, surface, Color.TRANSPARENT, 10f).apply {
                setStroke(px(1).coerceAtLeast(1), Color.argb(40, 255, 255, 255))
            }
            val rowFocused = ThemeUtils.makePillDrawable(activity, accentFill, accent, 10f).apply {
                setStroke(px(2), accent)
            }
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                background = rowNormal
                setPadding(px(12), px(10), px(12), px(10))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = px(7)
                }
                setOnFocusChangeListener { v, hasFocus ->
                    v.background = if (hasFocus) rowFocused else rowNormal
                    v.animate().scaleX(if (hasFocus) 1.02f else 1f).scaleY(if (hasFocus) 1.02f else 1f).setDuration(110).start()
                }
                setOnClickListener {
                    dialog.dismiss()
                    entry.action()
                }
            }
            val iconBadge = TextView(activity).apply {
                text = entry.icon
                textSize = 16f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(px(36), px(36)).apply { marginEnd = px(12) }
                background = ThemeUtils.makePillDrawable(activity, Color.argb(45, 255, 255, 255), Color.TRANSPARENT, 9f)
                setTextColor(accent)
            }
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(activity).apply {
                text = entry.title
                setTextColor(Color.WHITE)
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
            })
            textCol.addView(TextView(activity).apply {
                text = entry.subtitle
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val chevron = TextView(activity).apply {
                text = "›"
                setTextColor(accent)
                textSize = 20f
                setPadding(px(8), 0, px(2), 0)
            }
            row.addView(iconBadge)
            row.addView(textCol)
            row.addView(chevron)
            rowsContainer.addView(row)
            if (firstRow == null) firstRow = row
        }
        rowsScroll.addView(rowsContainer)
        card.addView(rowsScroll)

        val hintRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(2), px(6), px(2), 0)
        }
        hintRow.addView(TextView(activity).apply {
            text = "▲▼ Navegar   •   OK Selecionar   •   Voltar Fechar"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 10.5f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        hintRow.addView(TextView(activity).apply {
            text = "Fechar"
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            isFocusable = true
            isClickable = true
            val cNormal = ThemeUtils.makePillDrawable(activity, surface, border, 8f)
            val cFocus = ThemeUtils.makePillDrawable(activity, accentFill, accent, 8f)
            background = cNormal
            setPadding(px(14), px(6), px(14), px(6))
            setOnFocusChangeListener { v, f -> v.background = if (f) cFocus else cNormal }
            setOnClickListener {
                dialog.dismiss()
                if (isInstantFullscreen) hideFsOsd()
            }
        })
        card.addView(hintRow)

        dialog.setContentView(card)
        dialog.setOnCancelListener { if (isInstantFullscreen) showFsOsdTemporarily() }
        dialog.show()

        val maxW = (activity.resources.displayMetrics.widthPixels * 0.56f).toInt().coerceIn(px(340), px(520))
        val mobileW = (activity.resources.displayMetrics.widthPixels * 0.90f).toInt()
        dialog.window?.setLayout(if (DeviceUtils.isCompactMobile(activity)) mobileW else maxW, ViewGroup.LayoutParams.WRAP_CONTENT)
        firstRow?.requestFocus()
    }

    private fun showLiveProgramImdbInfo(ch: StreamItem, customQuery: String? = null) {
        val epgNow = repoProvider().getCachedEpg(ch.streamId, ch.name)?.now
        val queryTitle = customQuery?.trim()?.ifBlank { null } ?: epgNow?.title?.trim().orEmpty()
        if (queryTitle.isBlank()) {
            promptLiveImdbManualSearch(ch, "")
            return
        }
        AppToast.show(activity, "Buscando info no IMDb para \"$queryTitle\"...", longDuration = false)
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val client = (activity.application as StreamXApp).okHttpClient
            val info = LiveProgramInfoFetcher.fetch(
                client = client,
                rawTitle = queryTitle,
                fallbackEpgDesc = epgNow?.description.orEmpty()
            )
            withContext(Dispatchers.Main) {
                if (activity.isFinishing || activity.isDestroyed) return@withContext
                if (info == null) {
                    AlertDialog.Builder(activity)
                        .setTitle(queryTitle)
                        .setMessage("Não encontramos detalhes no IMDb para \"$queryTitle\". Deseja buscar com outro nome?")
                        .setPositiveButton("Digitar nome") { _, _ -> promptLiveImdbManualSearch(ch, queryTitle) }
                        .setNegativeButton("Fechar") { _, _ -> if (isInstantFullscreen) hideFsOsd() }
                        .setOnDismissListener { if (isInstantFullscreen) hideFsOsd() }
                        .show()
                    return@withContext
                }
                val dp = activity.resources.displayMetrics.density
                val root = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    setBackgroundColor(ContextCompat.getColor(activity, R.color.surface_dark))
                    setPadding((16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
                }
                if (info.posterUrl.isNotBlank()) {
                    root.addView(ImageView(activity).apply {
                        layoutParams = LinearLayout.LayoutParams((100 * dp).toInt(), (148 * dp).toInt()).apply {
                            setMargins(0, 0, (14 * dp).toInt(), 0)
                        }
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        load(info.posterUrl) { crossfade(false) }
                    })
                }
                val details = StringBuilder()
                val headerMeta = listOfNotNull(
                    info.imdbRating.takeIf { it.isNotBlank() }?.let { "★ $it / 10 IMDb" },
                    info.year.takeIf { it.isNotBlank() },
                    info.runtime.takeIf { it.isNotBlank() }
                ).joinToString("  •  ")
                if (headerMeta.isNotBlank()) details.append(headerMeta).append("\n")
                if (info.genres.isNotBlank()) details.append("Gênero: ${info.genres}\n")
                if (info.director.isNotBlank()) details.append("Direção: ${info.director}\n")
                if (info.cast.isNotBlank()) details.append("Elenco: ${info.cast}\n")
                if (info.synopsis.isNotBlank()) {
                    if (details.isNotEmpty()) details.append("\n")
                    details.append(info.synopsis)
                }
                val bodyText = details.toString().trim().ifBlank {
                    "Nenhuma sinopse ou elenco encontrado para \"${info.title}\". Use 'Outro nome' para buscar pelo título original."
                }
                val scroll = ScrollView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    minimumWidth = (220 * dp).toInt()
                }
                scroll.addView(TextView(activity).apply {
                    layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    text = bodyText
                    setTextColor(Color.parseColor("#F4F7FC"))
                    textSize = 14f
                    setLineSpacing(0f, 1.22f)
                })
                root.addView(scroll)

                AlertDialog.Builder(activity)
                    .setTitle("🎬 ${info.title}")
                    .setView(root)
                    .setNeutralButton("Outro nome") { _, _ -> promptLiveImdbManualSearch(ch, queryTitle) }
                    .setNegativeButton("Fechar") { _, _ -> if (isInstantFullscreen) hideFsOsd() }
                    .setOnDismissListener { if (isInstantFullscreen) hideFsOsd() }
                    .show()
            }
        }
    }

    private fun promptLiveImdbManualSearch(ch: StreamItem, prefill: String) {
        val input = EditText(activity).apply {
            hint = "Digite o nome do filme ou série"
            setText(prefill)
            setSingleLine(true)
        }
        AlertDialog.Builder(activity)
            .setTitle("Buscar Filme / Série no IMDb")
            .setView(input)
            .setPositiveButton("Buscar") { _, _ ->
                val q = input.text?.toString().orEmpty().trim()
                if (q.isNotBlank()) showLiveProgramImdbInfo(ch, q)
            }
            .setNegativeButton("Cancelar") { _, _ -> if (isInstantFullscreen) hideFsOsd() }
            .show()
    }

    private fun showMiniAudioTracksDialog() {
        val mp = miniPlayer
        val tracks = try { mp?.audioTracks } catch (_: Throwable) { null }
        if (tracks.isNullOrEmpty()) {
            AppToast.show(activity, "Nenhuma faixa de áudio adicional disponível", longDuration = false)
            if (isInstantFullscreen) hideFsOsd()
            return
        }
        val currentId = try { mp?.audioTrack ?: -1 } catch (_: Throwable) { -1 }
        val names = tracks.map { t ->
            val mark = if (t.id == currentId) "✓ " else ""
            "$mark${t.name ?: "Áudio ${t.id}"}"
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("Faixa de Áudio")
            .setItems(names) { _, idx ->
                val chosen = tracks.getOrNull(idx) ?: return@setItems
                try {
                    mp?.setAudioTrack(chosen.id)
                    AppToast.show(activity, "Áudio: ${chosen.name ?: chosen.id}", longDuration = false)
                } catch (_: Throwable) {
                }
            }
            .setNegativeButton("Voltar", null)
            .setOnDismissListener { if (isInstantFullscreen) hideFsOsd() }
            .show()
    }

    private fun showMiniSubtitleTracksDialog() {
        val mp = miniPlayer
        val tracks = try { mp?.spuTracks } catch (_: Throwable) { null }
        if (tracks.isNullOrEmpty()) {
            AppToast.show(activity, "Nenhuma legenda disponível neste canal", longDuration = false)
            if (isInstantFullscreen) hideFsOsd()
            return
        }
        val currentId = try { mp?.spuTrack ?: -1 } catch (_: Throwable) { -1 }
        val names = tracks.map { t ->
            val mark = if (t.id == currentId) "✓ " else ""
            "$mark${t.name ?: "Legenda ${t.id}"}"
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("Legendas")
            .setItems(names) { _, idx ->
                val chosen = tracks.getOrNull(idx) ?: return@setItems
                try {
                    mp?.setSpuTrack(chosen.id)
                    AppToast.show(activity, "Legenda: ${chosen.name ?: chosen.id}", longDuration = false)
                } catch (_: Throwable) {
                }
            }
            .setNegativeButton("Voltar", null)
            .setOnDismissListener { if (isInstantFullscreen) hideFsOsd() }
            .show()
    }

    private fun showMiniAspectRatioDialog() {
        val mp = miniPlayer ?: run {
            if (isInstantFullscreen) hideFsOsd()
            return
        }
        val labels = arrayOf("Ajustar (Padrão)", "Preencher Tela (Zoom)", "16:9", "4:3", "Original")
        val scales = arrayOf(
            VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT,
            VlcMediaPlayer.ScaleType.SURFACE_FILL,
            VlcMediaPlayer.ScaleType.SURFACE_16_9,
            VlcMediaPlayer.ScaleType.SURFACE_4_3,
            VlcMediaPlayer.ScaleType.SURFACE_ORIGINAL
        )
        AlertDialog.Builder(activity)
            .setTitle("Proporção da Tela")
            .setItems(labels) { _, idx ->
                try {
                    mp.videoScale = scales[idx]
                    mp.updateVideoSurfaces()
                    AppToast.show(activity, "Proporção: ${labels[idx]}", longDuration = false)
                } catch (_: Throwable) {
                }
            }
            .setNegativeButton("Voltar", null)
            .setOnDismissListener { if (isInstantFullscreen) hideFsOsd() }
            .show()
    }

    private class SideGuideCategoryAdapter(
        private var items: List<CategoryItem>,
        private var selectedIndex: Int,
        private val onSelect: (Int, CategoryItem) -> Unit,
        private val onLongClick: (CategoryItem) -> Unit = {}
    ) : androidx.recyclerview.widget.RecyclerView.Adapter<SideGuideCategoryAdapter.VH>() {

        class VH(val tv: TextView) : androidx.recyclerview.widget.RecyclerView.ViewHolder(tv)

        fun update(newItems: List<CategoryItem>, newSelected: Int) {
            items = newItems
            selectedIndex = newSelected
            notifyDataSetChanged()
        }

        fun setSelectedIndex(newSelected: Int) {
            val prev = selectedIndex
            selectedIndex = newSelected
            if (prev in items.indices) notifyItemChanged(prev)
            if (newSelected in items.indices) notifyItemChanged(newSelected)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val d = parent.resources.displayMetrics.density
            val tv = TextView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (46 * d).toInt()
                )
                gravity = Gravity.CENTER_VERTICAL
                setPadding((14 * d).toInt(), 0, (10 * d).toInt(), 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textSize = 12.5f
                isFocusable = true
                isClickable = true
            }
            return VH(tv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val cat = items[position]
            val isSel = position == selectedIndex
            holder.tv.text = com.streamx.lite.ui.CategoryAdapter.cleanCategoryDisplayName(cat.name)
            holder.tv.typeface = if (isSel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            fun applyBg(focused: Boolean) {
                when {
                    focused -> {
                        holder.tv.setBackgroundColor(Color.parseColor("#C61B27"))
                        holder.tv.setTextColor(Color.WHITE)
                    }
                    isSel -> {
                        holder.tv.setBackgroundColor(Color.parseColor("#66C61B27"))
                        holder.tv.setTextColor(Color.WHITE)
                    }
                    else -> {
                        holder.tv.setBackgroundColor(Color.TRANSPARENT)
                        holder.tv.setTextColor(Color.parseColor("#C4C4C4"))
                    }
                }
            }
            applyBg(holder.tv.hasFocus())
            holder.tv.setOnFocusChangeListener { _, hasFocus ->
                applyBg(hasFocus)
                if (hasFocus) {
                    val pos = holder.bindingAdapterPosition
                    if (pos in items.indices) onSelect(pos, items[pos])
                }
            }
            holder.tv.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in items.indices) onSelect(pos, items[pos])
            }
            holder.tv.setOnLongClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in items.indices) {
                    onLongClick(items[pos])
                    true
                } else false
            }
        }
    }
}
