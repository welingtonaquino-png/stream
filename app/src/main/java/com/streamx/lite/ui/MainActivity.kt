package com.streamx.lite.ui

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.widget.LinearLayout
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.Toast
import coil.load
import android.net.Uri
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcMediaPlayer
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.streamx.lite.BuildConfig
import com.streamx.lite.R
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.ArtworkFallbackResolver
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivityMainBinding
import com.streamx.lite.model.CategoryItem
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.EpgNowNext
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import android.graphics.Color
import android.view.Gravity
import android.widget.ImageView
import android.widget.TextView
import com.streamx.lite.net.QrPairingServer
import com.streamx.lite.updater.AppUpdater
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private lateinit var db: IptvDatabase
    private lateinit var repo: XtreamRepository
    private lateinit var artworkResolver: ArtworkFallbackResolver
    private lateinit var updater: AppUpdater
    private lateinit var creds: Credentials

    private lateinit var categoryAdapter: CategoryAdapter
    private lateinit var channelGuideAdapter: ChannelGuideAdapter
    private lateinit var posterGridAdapter: PosterGridAdapter
    private lateinit var timelineEpgAdapter: TimelineEpgAdapter

    private var miniLibVlc: LibVLC? = null
    private var miniPlayer: VlcMediaPlayer? = null
    private var previewChannel: StreamItem? = null
    private var focusedChannel: StreamItem? = null
    private var previewTriedFallback = false

    private var currentType = StreamType.LIVE
    private var favoritesMode = false
    private var continueMode = false
    private var guideMode = false
    private var sideGuideCatIndex = 0
    private var selectedCategoryId = "ALL"
    private var selectedCategoryName = "Todos"
    private var currentCategories: List<CategoryItem> = emptyList()
    private var lastBackPressMs = 0L
    private var parentalUnlocked = false
    private var searchQuery = ""
    private var globalSearchMode = false

    private var pendingQrSendMode = "full"
    private var pendingQrM3uUrl = ""
    private var tvReceiveServer: QrPairingServer? = null
    private var tvReceiveDialog: AlertDialog? = null

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val scanned = result.contents?.trim().orEmpty()
        if (scanned.isNotBlank()) {
            if (pendingQrSendMode == "pull_from_tv") {
                pullPayloadFromTv(scanned)
            } else {
                sendPayloadToTv(scanned)
            }
        }
    }

    private var currentOffset = 0
    private var isLoadingPage = false
    private var streamsLoadGen = 0L
    private var autoSyncedVodOnce = false
    private var endReached = false
    private val pageSize = 100

    private var searchJob: Job? = null
    private var suggestionJob: Job? = null
    private var suppressSuggestionsOnce = false
    private var suppressSearchReloadOnce = false
    private var focusUpdateJob: Job? = null
    private var isInstantFullscreen: Boolean = false
    private var fsOsdOpenedAtMs = 0L
    private var fsExitedAtMs = 0L
    private var suppressNextCenterUp = false
    private var sideGuideLoadJob: Job? = null
    private var miniSideGuideAdapter: QuickChannelAdapter? = null
    private var fsOsdHideJob: Job? = null
    private var fsZapJob: Job? = null
    private var clockJob: Job? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeUtils.wrapContextWithFontScale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeviceUtils.applyOrientationForDevice(this)
        prefs = PrefsManager(this)
        val saved = prefs.getCredentials()
        if (saved == null) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        creds = saved
        val app = application as StreamXApp
        db = IptvDatabase(this)
        repo = XtreamRepository(app.okHttpClient, db)
        artworkResolver = ArtworkFallbackResolver(app.imageOkHttpClient, db)
        updater = AppUpdater(this, app.okHttpClient)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyCurrentThemeVisuals()
        binding.tvVersion.text = "v${BuildConfig.VERSION_NAME}"

        setupLists()
        setupTabs()
        setupSearch()
        setupActions()
        startClock()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.mainMenuDrawerPanel.visibility == View.VISIBLE) {
                    closeMainMenuDrawer()
                    return
                }
                if (isInstantFullscreen) {
                    if (binding.miniSideGuide.visibility == View.VISIBLE) {
                        closeMiniSideGuide()
                    } else {
                        exitInstantLiveFullscreen()
                    }
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    releaseMiniPlayer()
                    finish()
                } else {
                    lastBackPressMs = now
                    AppToast.show(this@MainActivity, "Pressione Voltar novamente para sair", longDuration = false)
                }
            }
        })

        if (!StartupGateActivity.checkedThisSession) {
            updater.checkForUpdate(lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = true)
        }
        checkAccountExpirationSilently()

        lifecycleScope.launch {
            val hasData = withContext(Dispatchers.IO) { db.hasData() }
            if (!hasData) {
                runSync()
            } else {
                // Resolve last watched Live channel BEFORE loading categories so we open directly in its category with the true name
                val lastId = prefs.getLastLiveChannelId()
                val lastCh = if (lastId.isNotBlank()) {
                    withContext(Dispatchers.IO) { db.getStreamById(lastId, StreamType.LIVE) }
                } else null

                if (lastCh != null) {
                    fsExitedAtMs = android.os.SystemClock.elapsedRealtime()
                    previewChannel = lastCh
                    focusedChannel = lastCh
                    channelGuideAdapter.setActiveStream(lastCh.streamId)
                    timelineEpgAdapter.setActiveStream(lastCh.streamId)
                    updatePreviewPanelInfo(lastCh, repo.getCachedEpg(lastCh.streamId, lastCh.name))
                }

                loadCategoriesAndResetStreams(
                    preferredCategoryId = lastCh?.categoryId?.takeIf { it.isNotBlank() },
                    focusStreamId = lastCh?.streamId
                )

                // 24h silent background playlist refresh
                val lastSync = prefs.getLastSyncMs()
                if (lastSync == 0L) {
                    prefs.setLastSyncMs(System.currentTimeMillis())
                } else if (System.currentTimeMillis() - lastSync > 24L * 3600_000L) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val silentRes = repo.syncAll(creds) {}
                        if (silentRes.isSuccess) {
                            prefs.setLastSyncMs(System.currentTimeMillis())
                            withContext(Dispatchers.Main) {
                                AppToast.show(this@MainActivity, "Lista atualizada em segundo plano.", longDuration = false)
                                loadCategoriesAndResetStreams(
                                    preferredCategoryId = selectedCategoryId.takeIf { it != "ALL" },
                                    focusStreamId = previewChannel?.streamId
                                )
                            }
                        }
                    }
                }

                // Auto-start last watched Live channel (TV Box: fullscreen if enabled or Mini-Player; Mobile: only if auto-start enabled)
                if (lastCh != null) {
                    if (prefs.isAutoStartTv()) {
                        openLiveChannelFullscreen(lastCh)
                    } else if (!DeviceUtils.isCompactMobile(this@MainActivity)) {
                        playInMiniPlayer(lastCh)
                        lifecycleScope.launch {
                            val epg = repo.getShortEpgNowNext(creds, lastCh.streamId, lastCh.name)
                            if (previewChannel?.streamId == lastCh.streamId) {
                                updatePreviewPanelInfo(lastCh, epg)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyModeLayout()
    }

    override fun onResume() {
        super.onResume()
        if (DeviceUtils.isCompactMobile(this)) {
            releaseMiniPlayer()
            return
        }
        val lastId = prefs.getLastLiveChannelId()
        if (!isPosterGridMode() && lastId.isNotBlank()) {
            lifecycleScope.launch {
                val ch = withContext(Dispatchers.IO) { db.getStreamById(lastId, StreamType.LIVE) }
                if (ch != null) {
                    previewChannel = ch
                    focusedChannel = ch
                    channelGuideAdapter.setActiveStream(ch.streamId)
                    updatePreviewPanelInfo(ch, repo.getCachedEpg(ch.streamId, ch.name))
                    val pos = channelGuideAdapter.findPositionByStreamId(ch.streamId)
                    if (pos >= 0) {
                        val lm = binding.rvStreams.layoutManager as? LinearLayoutManager
                        lm?.scrollToPositionWithOffset(pos, (binding.rvStreams.height / 3).coerceAtLeast(80))
                        binding.rvStreams.post {
                            binding.rvStreams.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
                        }
                    }
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        releaseMiniPlayer()
    }

    override fun onStop() {
        super.onStop()
        releaseMiniPlayer()
    }

    override fun onDestroy() {
        clockJob?.cancel()
        tvReceiveDialog?.dismiss()
        tvReceiveServer?.stop()
        tvReceiveServer = null
        releaseMiniPlayer()
        super.onDestroy()
    }

    private fun startClock() {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        clockJob = lifecycleScope.launch {
            while (isActive) {
                val nowStr = fmt.format(Date())
                binding.tvClock.text = nowStr
                binding.tvFsClock.text = nowStr
                binding.tvTimelineNowPill.text = "● $nowStr AGORA"
                delay(15_000)
            }
        }
    }

    private fun setupLists() {
        categoryAdapter = CategoryAdapter(
            onSelect = { cat -> selectCategory(cat) },
            onLongClick = { cat ->
                if (cat.id != "ALL") {
                    val pinLabel = if (cat.isPinned) "Desafixar do topo" else "Fixar no topo 📌"
                    val actions = arrayOf(pinLabel, "Ocultar categoria")
                    AlertDialog.Builder(this)
                        .setTitle(cat.name)
                        .setItems(actions) { _, which ->
                            when (which) {
                                0 -> {
                                    val nextPin = !cat.isPinned
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        db.setCategoryPinned(cat.id, cat.type, nextPin)
                                        withContext(Dispatchers.Main) {
                                            val msg = if (nextPin) "'${cat.name}' fixada no topo." else "'${cat.name}' desafixada."
                                            AppToast.show(this@MainActivity, msg, longDuration = false)
                                            loadCategoriesAndResetStreams()
                                        }
                                    }
                                }
                                1 -> {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        db.setCategoryHidden(cat.id, cat.type, true)
                                        withContext(Dispatchers.Main) {
                                            AppToast.show(this@MainActivity, "'${cat.name}' ocultada.", longDuration = false)
                                            loadCategoriesAndResetStreams()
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
        binding.rvCategories.layoutManager = createTvLinearLayoutManager(triggerPaging = false)
        binding.rvCategories.setHasFixedSize(true)
        binding.rvCategories.setItemViewCacheSize(16)
        binding.rvCategories.itemAnimator = null
        binding.rvCategories.adapter = categoryAdapter

        binding.rvStreams.setItemViewCacheSize(24)
        binding.rvStreams.itemAnimator = null

        channelGuideAdapter = ChannelGuideAdapter(
            scope = lifecycleScope,
            repo = repo,
            artworkResolver = artworkResolver,
            creds = creds,
            onFocusChannel = { item, epg ->
                if (isInstantFullscreen) return@ChannelGuideAdapter
                if (android.os.SystemClock.elapsedRealtime() - fsExitedAtMs < 900L && previewChannel != null && item.streamId != previewChannel?.streamId) {
                    return@ChannelGuideAdapter
                }
                focusedChannel = item
                focusUpdateJob?.cancel()
                focusUpdateJob = lifecycleScope.launch {
                    delay(140L)
                    if (focusedChannel?.streamId == item.streamId) {
                        updatePreviewPanelInfo(item, epg ?: repo.getCachedEpg(item.streamId, item.name))
                    }
                }
            },
            onClickChannel = { item, epg ->
                focusedChannel = item
                if (item.type == StreamType.LIVE) {
                    if (DeviceUtils.isCompactMobile(this)) {
                        openFullPlayer(item)
                    } else if (previewChannel?.streamId == item.streamId) {
                        openLiveChannelFullscreen(item)
                    } else {
                        previewChannel = item
                        channelGuideAdapter.setActiveStream(item.streamId)
                        updatePreviewPanelInfo(item, epg)
                        playInMiniPlayer(item)
                    }
                } else {
                    openVodOrSeries(item)
                }
            },
            onToggleFavorite = { item, pos ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val nowFav = db.toggleFavorite(item.streamId, item.type)
                    withContext(Dispatchers.Main) {
                        channelGuideAdapter.updateFavoriteAt(pos, nowFav)
                        if (previewChannel?.streamId == item.streamId) {
                            previewChannel = previewChannel?.copy(isFavorite = nowFav)
                            binding.btnPreviewFav.text = if (nowFav) "★" else "☆"
                        }
                    }
                }
            }
        )

        timelineEpgAdapter = TimelineEpgAdapter(
            scope = lifecycleScope,
            repo = repo,
            artworkResolver = artworkResolver,
            creds = creds,
            onFocusChannel = { item, epg ->
                if (isInstantFullscreen) return@TimelineEpgAdapter
                if (android.os.SystemClock.elapsedRealtime() - fsExitedAtMs < 900L && previewChannel != null && item.streamId != previewChannel?.streamId) {
                    return@TimelineEpgAdapter
                }
                focusedChannel = item
                focusUpdateJob?.cancel()
                focusUpdateJob = lifecycleScope.launch {
                    delay(140L)
                    if (focusedChannel?.streamId == item.streamId) {
                        updatePreviewPanelInfo(item, epg ?: repo.getCachedEpg(item.streamId, item.name))
                    }
                }
            },
            onClickChannel = { item, epg ->
                focusedChannel = item
                if (DeviceUtils.isCompactMobile(this)) {
                    openFullPlayer(item)
                } else if (previewChannel?.streamId == item.streamId) {
                    openLiveChannelFullscreen(item)
                } else {
                    previewChannel = item
                    channelGuideAdapter.setActiveStream(item.streamId)
                    timelineEpgAdapter.setActiveStream(item.streamId)
                    updatePreviewPanelInfo(item, epg)
                    playInMiniPlayer(item)
                }
            },
            onLongClickEpg = { item -> showFullDayEpgDialog(item) }
        )

        binding.rvMiniSideGuide.layoutManager = createTvLinearLayoutManager(triggerPaging = false)
        binding.rvMiniSideGuide.setHasFixedSize(true)
        binding.rvMiniSideGuide.setItemViewCacheSize(20)
        binding.rvMiniSideGuide.itemAnimator = null

        posterGridAdapter = PosterGridAdapter(
            scope = lifecycleScope,
            artworkResolver = artworkResolver,
            onClick = { item -> openVodOrSeries(item) },
            onToggleFavorite = { item, pos ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val nowFav = db.toggleFavorite(item.streamId, item.type)
                    withContext(Dispatchers.Main) {
                        posterGridAdapter.updateFavoriteAt(pos, nowFav)
                    }
                }
            },
            onFocusItem = { item ->
                val tag = if (item.type == StreamType.SERIES) "SÉRIE" else item.containerExtension.uppercase().ifBlank { "FILME" }
                binding.tvPosterFocusBar.text = "${item.name}  •  $tag"
            }
        )

        binding.rvStreams.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || isLoadingPage || endReached) return
                val lm = rv.layoutManager ?: return
                val total = lm.itemCount
                val lastVisible = when (lm) {
                    is GridLayoutManager -> lm.findLastVisibleItemPosition()
                    is LinearLayoutManager -> lm.findLastVisibleItemPosition()
                    else -> return
                }
                if (lastVisible >= total - 30) {
                    loadNextPage()
                }
            }
        })

        applyModeLayout()
    }

    private fun createTvLinearLayoutManager(triggerPaging: Boolean): LinearLayoutManager {
        return object : LinearLayoutManager(this) {
            override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
                if (direction == View.FOCUS_DOWN) {
                    val itemView = findContainingItemView(focused) ?: return super.onInterceptFocusSearch(focused, direction)
                    val pos = getPosition(itemView)
                    if (pos != RecyclerView.NO_POSITION) {
                        if (triggerPaging && !isLoadingPage && !endReached && pos >= itemCount - 30) {
                            loadNextPage()
                        }
                        if (pos >= itemCount - 1) {
                            // Never wrap focus back to the top of the list when reaching the bottom!
                            return focused
                        }
                        val nextView = findViewByPosition(pos + 1)
                        if (nextView != null) {
                            return nextView
                        }
                        scrollToPosition(pos + 1)
                        return focused
                    }
                }
                return super.onInterceptFocusSearch(focused, direction)
            }
        }
    }

    private fun createTvGridLayoutManager(spans: Int): GridLayoutManager {
        return object : GridLayoutManager(this, spans) {
            override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
                if (direction == View.FOCUS_DOWN) {
                    val itemView = findContainingItemView(focused) ?: return super.onInterceptFocusSearch(focused, direction)
                    val pos = getPosition(itemView)
                    if (pos != RecyclerView.NO_POSITION) {
                        if (!isLoadingPage && !endReached && pos >= itemCount - 30) {
                            loadNextPage()
                        }
                        val nextRowPos = pos + spans
                        if (nextRowPos >= itemCount) {
                            val lastRowStart = ((itemCount - 1) / spans) * spans
                            return if (pos >= lastRowStart) focused else (findViewByPosition(itemCount - 1) ?: focused)
                        }
                        val nextView = findViewByPosition(nextRowPos)
                        if (nextView != null) {
                            return nextView
                        }
                        scrollToPosition(nextRowPos)
                        return focused
                    }
                }
                return super.onInterceptFocusSearch(focused, direction)
            }
        }
    }

    private fun isPosterGridMode(): Boolean {
        return continueMode || (!favoritesMode && (currentType == StreamType.VOD || currentType == StreamType.SERIES))
    }

    private fun clearSearchQuietly() {
        if (searchQuery.isNotEmpty() || binding.etSearch.text?.isNotEmpty() == true) {
            searchJob?.cancel()
            searchQuery = ""
            suppressSearchReloadOnce = true
            suppressSuggestionsOnce = true
            binding.etSearch.setText("")
        }
        hideSearchSuggestions()
        hideSoftKeyboard()
    }

    private fun selectCategory(cat: CategoryItem) {
        if (cat.isLocked && prefs.getParentalPin().isNotBlank() && !parentalUnlocked) {
            promptPin {
                parentalUnlocked = true
                clearSearchQuietly()
                selectedCategoryId = cat.id
                selectedCategoryName = cat.name
                binding.btnMobileCategory.text = "Categoria: ${cat.name} ▾"
                categoryAdapter.setSelected(cat.id)
                refreshMobileCategoryChips()
                updateActiveCategoryHeader()
                resetAndLoadStreams()
            }
        } else {
            clearSearchQuietly()
            selectedCategoryId = cat.id
            selectedCategoryName = cat.name
            binding.btnMobileCategory.text = "Categoria: ${cat.name} ▾"
            categoryAdapter.setSelected(cat.id)
            refreshMobileCategoryChips()
            updateActiveCategoryHeader()
            resetAndLoadStreams()
        }
    }

    private fun applyModeLayout() {
        val gridMode = isPosterGridMode()
        val compactMobile = DeviceUtils.isCompactMobile(this)
        val hideCats = favoritesMode || continueMode || guideMode

        binding.categoriesPanel.visibility = if (hideCats || compactMobile) View.GONE else View.VISIBLE
        binding.btnMobileCategory.visibility = if (!favoritesMode && !continueMode && compactMobile) View.VISIBLE else View.GONE
        binding.previewPanel.visibility = if (gridMode || compactMobile) View.GONE else View.VISIBLE
        binding.timelineHeaderRow.visibility = if (guideMode && !compactMobile) View.VISIBLE else View.GONE
        binding.tvFooterHints.visibility = if (compactMobile || isInstantFullscreen) View.GONE else View.VISIBLE
        binding.tvPosterFocusBar.visibility = if (gridMode && !compactMobile) View.VISIBLE else View.GONE
        binding.tvFooterHints.text = when {
            guideMode -> "OK: Assistir / Tela Cheia   •   ▲▼: Canais   •   Segurar OK: Lembrete 🔔   •   ⚙ Config"
            gridMode -> "OK: Detalhes / Assistir   •   ▲▼◀▶: Navegar   •   ★: Favoritar   •   ⚙ Config"
            else -> "OK: Prévia / Tela Cheia   •   ▲▼: Canais   •   ◀: Categorias   •   Segurar OK: Fixar Categoria"
        }

        binding.mobileBottomNav.visibility = if (compactMobile) View.VISIBLE else View.GONE
        val topTabVis = if (compactMobile) View.GONE else View.VISIBLE
        binding.tabLive.visibility = topTabVis
        binding.tabGuide.visibility = topTabVis
        binding.tabVod.visibility = topTabVis
        binding.tabSeries.visibility = topTabVis
        binding.tabFavorites.visibility = topTabVis
        binding.tabContinue.visibility = topTabVis
        val showSort = !favoritesMode && !continueMode && !guideMode && (currentType == StreamType.VOD || currentType == StreamType.SERIES)
        binding.btnSort.visibility = if (showSort) View.VISIBLE else View.GONE
        binding.btnRecentChannels.visibility = View.GONE
        val showQuality = !favoritesMode && !continueMode && currentType == StreamType.LIVE
        binding.btnQualityFilter.visibility = View.GONE
        binding.btnQualityFilter.text = qualityFilterShortLabel(prefs.getLiveQualityFilter())
        binding.liveQualityChipsBar.visibility = if (showQuality && !guideMode) View.VISIBLE else View.GONE
        syncLiveQualityChips(prefs.getLiveQualityFilter())
        binding.btnSort.text = if (prefs.isSortAlphabetical()) "Ordem: A–Z" else "Ordem: Padrão"
        MotionUtils.fadeInSoft(binding.rvStreams, 170L, fromAlpha = 0.3f)

        binding.mobileCategoryChipsScroll.visibility =
            if (!favoritesMode && !continueMode && compactMobile && currentCategories.size > 1) View.VISIBLE else View.GONE

        binding.rvStreams.recycledViewPool.clear()
        if (gridMode) {
            releaseMiniPlayer()
            val spans = when {
                compactMobile -> 2
                !DeviceUtils.isTv(this) -> 3
                else -> 4
            }
            binding.rvStreams.adapter = null
            binding.rvStreams.layoutManager = createTvGridLayoutManager(spans)
            binding.rvStreams.adapter = posterGridAdapter
        } else if (guideMode) {
            if (compactMobile) releaseMiniPlayer()
            binding.rvStreams.adapter = null
            binding.rvStreams.layoutManager = createTvLinearLayoutManager(triggerPaging = true)
            binding.rvStreams.adapter = timelineEpgAdapter
        } else {
            if (compactMobile) releaseMiniPlayer()
            binding.rvStreams.adapter = null
            binding.rvStreams.layoutManager = createTvLinearLayoutManager(triggerPaging = true)
            binding.rvStreams.adapter = channelGuideAdapter
        }
    }

    private fun applyCurrentThemeVisuals() {
        ThemeUtils.applyMainTheme(
            root = binding.root,
            header = binding.previewPanel,
            sidebar = binding.categoriesPanel,
            topBar = binding.topHeaderBar,
            bottomNav = binding.mobileBottomNav
        )
        val bg = ThemeUtils.bgColor(this)
        val header = ThemeUtils.headerColor(this)
        val surface = ThemeUtils.surfaceColor(this)
        val accent = ThemeUtils.accentColor(this)
        val border = ThemeUtils.borderColor(this)
        val osd = ThemeUtils.osdColor(this)

        binding.streamsContainer.setBackgroundColor(bg)
        binding.timelineHeaderRow.setBackgroundColor(header)
        binding.previewInfoContainer.setBackgroundColor(header)
        binding.tvFooterHints.setBackgroundColor(header)
        binding.syncBanner.setBackgroundColor(surface)
        binding.searchSuggestionsScroll.setBackgroundColor(header)
        binding.miniFullscreenOsd.setBackgroundColor(osd)
        binding.miniSideGuide.setBackgroundColor(osd)

        binding.tvBrandName.setTextColor(accent)
        binding.tvPreviewChannel.setTextColor(accent)
        binding.tvSideGuideCat.setTextColor(accent)
        binding.tvFsChannelNum.setTextColor(accent)

        binding.tvTimelineNowPill.background = ThemeUtils.makePillDrawable(this, ThemeUtils.accentFillColor(this), accent, 6f)
        binding.etSearch.background = ThemeUtils.makePillDrawable(this, surface, border, 8f)
        binding.btnMobileCategory.background = ThemeUtils.makePillDrawable(this, surface, border, 8f)
        ThemeUtils.styleAccentButton(this, binding.btnPreviewFullscreen)
        binding.btnPreviewEpg24h.background = ThemeUtils.makePillDrawable(this, surface, border, 8f)
        binding.btnPreviewFav.background = ThemeUtils.makePillDrawable(this, surface, border, 8f)

        ThemeUtils.tintProgressBar(this, binding.progressPreviewEpg)
        ThemeUtils.tintProgressBar(this, binding.progressFsEpg)

        val tabs = listOf(
            binding.tabLive, binding.tabGuide, binding.tabVod,
            binding.tabSeries, binding.tabFavorites, binding.tabContinue
        )
        for (tab in tabs) {
            tab.background = ThemeUtils.makeTabBackground(this, 8f)
        }
        refreshTabAccentColors()
    }

    private fun refreshTabAccentColors() {
        val accent = ThemeUtils.accentColor(this)
        val muted = androidx.core.content.ContextCompat.getColor(this, R.color.text_secondary)
        val primary = androidx.core.content.ContextCompat.getColor(this, R.color.text_primary)
        val navPairs = listOf(
            binding.navLive to binding.tabLive.isSelected,
            binding.navVod to binding.tabVod.isSelected,
            binding.navSeries to binding.tabSeries.isSelected,
            binding.navFavorites to binding.tabFavorites.isSelected,
            binding.navContinue to binding.tabContinue.isSelected
        )
        for ((navView, active) in navPairs) {
            navView.isSelected = active
            navView.setTextColor(if (active) accent else muted)
        }
        val topTabs = listOf(
            binding.tabLive, binding.tabGuide, binding.tabVod, binding.tabSeries, binding.tabFavorites, binding.tabContinue
        )
        for (tab in topTabs) {
            tab.setTextColor(if (tab.isSelected) android.graphics.Color.WHITE else primary)
        }
    }

    private fun setupTabs() {
        fun updateTabUi() {
            binding.tabLive.isSelected = !favoritesMode && !continueMode && !guideMode && currentType == StreamType.LIVE
            binding.tabGuide.isSelected = guideMode
            binding.tabVod.isSelected = !favoritesMode && !continueMode && !guideMode && currentType == StreamType.VOD
            binding.tabSeries.isSelected = !favoritesMode && !continueMode && !guideMode && currentType == StreamType.SERIES
            binding.tabFavorites.isSelected = favoritesMode
            binding.tabContinue.isSelected = continueMode
            applyModeLayout()
            refreshTabAccentColors()
        }

        val selectLive = {
            favoritesMode = false
            continueMode = false
            guideMode = false
            currentType = StreamType.LIVE
            updateTabUi()
            loadCategoriesAndResetStreams()
        }
        val selectGuide = {
            favoritesMode = false
            continueMode = false
            guideMode = true
            currentType = StreamType.LIVE
            updateTabUi()
            loadCategoriesAndResetStreams()
        }
        val selectVod = {
            favoritesMode = false
            continueMode = false
            guideMode = false
            currentType = StreamType.VOD
            updateTabUi()
            loadCategoriesAndResetStreams()
        }
        val selectSeries = {
            favoritesMode = false
            continueMode = false
            guideMode = false
            currentType = StreamType.SERIES
            updateTabUi()
            loadCategoriesAndResetStreams()
        }
        val selectFavs = {
            favoritesMode = true
            continueMode = false
            guideMode = false
            updateTabUi()
            resetAndLoadStreams()
        }
        val selectContinue = {
            favoritesMode = false
            continueMode = true
            guideMode = false
            updateTabUi()
            resetAndLoadStreams()
        }

        binding.tabLive.setOnClickListener { selectLive() }
        binding.tabGuide.setOnClickListener { selectGuide() }
        binding.tabVod.setOnClickListener { selectVod() }
        binding.tabSeries.setOnClickListener { selectSeries() }
        binding.tabFavorites.setOnClickListener { selectFavs() }
        binding.tabContinue.setOnClickListener { selectContinue() }

        binding.navLive.setOnClickListener { selectLive() }
        binding.navVod.setOnClickListener { selectVod() }
        binding.navSeries.setOnClickListener { selectSeries() }
        binding.navFavorites.setOnClickListener { selectFavs() }
        binding.navContinue.setOnClickListener { selectContinue() }

        updateTabUi()
    }

    private fun openTvSearchOverlay(initialScope: String? = null) {
        hideSoftKeyboard()
        TvSearchDialog(
            activity = this,
            db = db,
            prefs = prefs,
            artworkResolver = artworkResolver,
            hideBlocked = shouldHideBlocked(),
            initialQuery = binding.etSearch.text?.toString().orEmpty(),
            initialTypeFilter = initialScope
        ) { picked ->
            when (picked.type) {
                StreamType.LIVE -> openLiveChannelFullscreen(picked)
                StreamType.VOD -> openMovieDetail(picked)
                else -> openVodOrSeries(picked)
            }
        }.show()
    }

    private fun setupSearch() {
        if (!DeviceUtils.isCompactMobile(this)) {
            binding.etSearch.showSoftInputOnFocus = false
            binding.etSearch.setOnClickListener {
                openTvSearchOverlay(if (globalSearchMode) null else currentType)
            }
            binding.etSearch.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                ) {
                    openTvSearchOverlay(if (globalSearchMode) null else currentType)
                    return@setOnKeyListener true
                }
                false
            }
        }
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                searchJob?.cancel()
                if (suppressSearchReloadOnce) {
                    suppressSearchReloadOnce = false
                } else {
                    searchJob = lifecycleScope.launch {
                        delay(250)
                        resetAndLoadStreams()
                    }
                }
                if (suppressSuggestionsOnce) {
                    suppressSuggestionsOnce = false
                    hideSearchSuggestions()
                } else {
                    refreshSearchSuggestions(searchQuery)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun hideSearchSuggestions() {
        suggestionJob?.cancel()
        binding.searchSuggestionsScroll.visibility = View.GONE
        binding.searchSuggestionsContainer.removeAllViews()
    }

    private fun refreshSearchSuggestions(rawQuery: String) {
        val q = rawQuery.trim()
        suggestionJob?.cancel()
        if (q.length < 2 || isInstantFullscreen) {
            hideSearchSuggestions()
            return
        }
        val typeFilter = if (globalSearchMode) null else currentType
        suggestionJob = lifecycleScope.launch {
            delay(180L)
            val suggestions = withContext(Dispatchers.IO) {
                db.getSearchSuggestions(q, typeFilter, shouldHideBlocked(), limit = 10)
            }
            if (isInstantFullscreen || searchQuery.trim() != q || suggestions.isEmpty()) {
                hideSearchSuggestions()
                return@launch
            }
            renderSearchSuggestions(suggestions)
        }
    }

    private fun renderSearchSuggestions(suggestions: List<Pair<String, String>>) {
        val container = binding.searchSuggestionsContainer
        container.removeAllViews()

        val padH = dpToPx(11)
        val marginEnd = dpToPx(7)
        val chipH = dpToPx(28)

        fun makeChip(label: String, textColor: Int, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                setTextColor(textColor)
                textSize = 11.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dpToPx(240)
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(padH, 0, padH, 0)
                setBackgroundResource(R.drawable.bg_suggestion_chip)
                isFocusable = true
                isClickable = true
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    chipH
                ).apply { setMargins(0, 0, marginEnd, 0) }
                setOnClickListener { onClick() }
            }
        }

        // Quick 1-click clear chip (very handy on TV Box remotes)
        container.addView(
            makeChip("✕ Limpar", androidx.core.content.ContextCompat.getColor(this, R.color.live_red)) {
                suppressSuggestionsOnce = true
                binding.etSearch.setText("")
                hideSearchSuggestions()
                hideSoftKeyboard()
            }
        )

        val primaryColor = androidx.core.content.ContextCompat.getColor(this, R.color.text_primary)
        for ((title, type) in suggestions) {
            val icon = when (type) {
                StreamType.LIVE -> "📺"
                StreamType.VOD -> "🎬"
                else -> "🎞"
            }
            container.addView(
                makeChip("$icon $title", primaryColor) {
                    suppressSuggestionsOnce = true
                    binding.etSearch.setText(title)
                    binding.etSearch.setSelection(title.length)
                    hideSearchSuggestions()
                    hideSoftKeyboard()
                    searchJob?.cancel()
                    searchQuery = title
                    resetAndLoadStreams()
                    binding.rvStreams.post {
                        binding.rvStreams.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    }
                }
            )
        }

        binding.searchSuggestionsScroll.visibility = View.VISIBLE
        binding.searchSuggestionsScroll.scrollTo(0, 0)
    }

    private fun hideSoftKeyboard() {
        try {
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun setupActions() {
        binding.btnMobileCategory.setOnClickListener {
            if (currentCategories.isEmpty()) return@setOnClickListener
            val names = currentCategories.map { c ->
                val lock = if (c.isLocked) "🔒 " else ""
                val cnt = if (c.count > 0) " (${c.count})" else ""
                "$lock${c.name}$cnt"
            }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Selecionar Categoria")
                .setItems(names) { _, which ->
                    currentCategories.getOrNull(which)?.let { selectCategory(it) }
                }
                .setNegativeButton("Fechar", null)
                .show()
        }
        binding.btnGlobalSearch.setOnClickListener {
            if (!DeviceUtils.isCompactMobile(this)) {
                openTvSearchOverlay(initialScope = null)
                return@setOnClickListener
            }
            globalSearchMode = !globalSearchMode
            binding.btnGlobalSearch.isSelected = globalSearchMode
            binding.etSearch.hint = if (globalSearchMode) "Buscar em TUDO (TV, Filmes, Séries)..." else getString(R.string.search_hint)
            if (searchQuery.isNotBlank()) {
                resetAndLoadStreams()
            } else {
                val msg = if (globalSearchMode) "Busca Global ativada (TV + Filmes + Séries)." else "Busca apenas na aba atual."
                AppToast.show(this@MainActivity, msg, longDuration = false)
            }
        }

        binding.btnRecentChannels.setOnClickListener {
            showRecentChannelsDialog()
        }

        binding.btnSort.setOnClickListener {
            val nextAlpha = !prefs.isSortAlphabetical()
            prefs.setSortAlphabetical(nextAlpha)
            binding.btnSort.text = if (nextAlpha) "Ordem: A–Z" else "Ordem: Padrão"
            resetAndLoadStreams()
        }

        binding.btnSync.setOnClickListener { runSync() }
        binding.btnQualityFilter.setOnClickListener { showLiveQualityFilterDialog() }
        binding.chipLiveFavs.setOnClickListener {
            binding.tabFavorites.performClick()
        }
        binding.chipLiveRecents.setOnClickListener {
            showRecentChannelsDialog()
        }
        binding.chipQualAll.setOnClickListener { applyLiveQualityFilter(0) }
        binding.btnCloseMainMenu.setOnClickListener { closeMainMenuDrawer() }
        binding.menuItemTheme.setOnClickListener {
            val next = when (prefs.getAppTheme()) {
                ThemeUtils.THEME_SKY -> ThemeUtils.THEME_CINEMA_DARK
                ThemeUtils.THEME_CINEMA_DARK -> ThemeUtils.THEME_AMOLED
                ThemeUtils.THEME_AMOLED -> ThemeUtils.THEME_CINEMA
                else -> ThemeUtils.THEME_SKY
            }
            prefs.setAppTheme(next)
            applyCurrentThemeVisuals()
            refreshMainMenuDrawerLabels()
            AppToast.show(this@MainActivity, "Tema: ${ThemeUtils.themeName(next)}", longDuration = false)
        }
        binding.menuItemQuality.setOnClickListener {
            closeMainMenuDrawer()
            showLiveQualityFilterDialog()
        }
        binding.menuItemRecents.setOnClickListener {
            closeMainMenuDrawer()
            showRecentChannelsDialog()
        }
        binding.menuItemGlobalSearch.setOnClickListener {
            globalSearchMode = !globalSearchMode
            binding.btnGlobalSearch.isSelected = globalSearchMode
            refreshMainMenuDrawerLabels()
            AppToast.show(this@MainActivity, if (globalSearchMode) "Busca Global ativada (TV + Filmes + Séries)" else "Busca na aba atual", longDuration = false)
            if (searchQuery.isNotBlank()) resetAndLoadStreams()
        }
        binding.menuItemSync.setOnClickListener {
            closeMainMenuDrawer()
            runSync()
        }
        binding.menuItemUpdate.setOnClickListener {
            closeMainMenuDrawer()
            updater.checkForUpdate(lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = false)
        }
        binding.menuItemFullSettings.setOnClickListener {
            closeMainMenuDrawer()
            showSettingsDialog()
        }
        binding.menuItemLogout.setOnClickListener {
            closeMainMenuDrawer()
            binding.btnLogout.performClick()
        }
        binding.chipQualBest.setOnClickListener { applyLiveQualityFilter(1) }
        binding.chipQual4k.setOnClickListener { applyLiveQualityFilter(2) }
        binding.chipQualFhd.setOnClickListener { applyLiveQualityFilter(3) }
        binding.chipQualHd.setOnClickListener { applyLiveQualityFilter(4) }
        binding.chipQualSd.setOnClickListener { applyLiveQualityFilter(5) }
        binding.btnSettings.setOnClickListener { showQuickMainMenuDialog() }
        binding.btnUpdate.setOnClickListener {
            updater.checkForUpdate(lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = false)
        }
        binding.btnLogout.setOnClickListener {
            releaseMiniPlayer()
            lifecycleScope.launch(Dispatchers.IO) { db.clearCatalog() }
            prefs.clearCredentials()
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
        }
        binding.miniPlayerContainer.setOnClickListener {
            if (isInstantFullscreen) {
                if (binding.miniFullscreenOsd.visibility == View.VISIBLE) hideFsOsd() else showFsOsdTemporarily()
            } else {
                val ch = previewChannel ?: focusedChannel ?: return@setOnClickListener
                if (ch.type == StreamType.LIVE) {
                    openLiveChannelFullscreen(ch)
                } else {
                    openFullPlayer(ch)
                }
            }
        }
        binding.btnPreviewFullscreen.setOnClickListener {
            val ch = previewChannel ?: focusedChannel ?: return@setOnClickListener
            if (ch.type == StreamType.LIVE) {
                openLiveChannelFullscreen(ch)
            } else {
                openFullPlayer(ch)
            }
        }
        binding.btnFsExit.setOnClickListener {
            if (android.os.SystemClock.elapsedRealtime() - fsOsdOpenedAtMs < 280L) return@setOnClickListener
            exitInstantLiveFullscreen()
        }
        binding.btnSideCatPrev.setOnClickListener { cycleSideGuideCategory(-1) }
        binding.btnSideCatNext.setOnClickListener { cycleSideGuideCategory(+1) }
        binding.btnFsAdvanced.setOnClickListener {
            if (android.os.SystemClock.elapsedRealtime() - fsOsdOpenedAtMs < 280L) return@setOnClickListener
            showInstantFsOptionsDialog()
        }
        binding.btnFsFav.setOnClickListener {
            if (android.os.SystemClock.elapsedRealtime() - fsOsdOpenedAtMs < 280L) return@setOnClickListener
            val ch = previewChannel ?: return@setOnClickListener
            lifecycleScope.launch(Dispatchers.IO) {
                val nowFav = db.toggleFavorite(ch.streamId, ch.type)
                withContext(Dispatchers.Main) {
                    previewChannel = ch.copy(isFavorite = nowFav)
                    binding.btnFsFav.text = if (nowFav) "★" else "☆"
                    binding.btnPreviewFav.text = if (nowFav) "★" else "☆"
                    showFsOsdTemporarily()
                }
            }
        }
        binding.btnPreviewEpg24h.setOnClickListener {
            val ch = focusedChannel ?: previewChannel ?: return@setOnClickListener
            if (ch.type == StreamType.LIVE) {
                showFullDayEpgDialog(ch)
            }
        }
        binding.btnPreviewFav.setOnClickListener {
            val ch = focusedChannel ?: previewChannel ?: return@setOnClickListener
            lifecycleScope.launch(Dispatchers.IO) {
                val nowFav = db.toggleFavorite(ch.streamId, ch.type)
                withContext(Dispatchers.Main) {
                    if (previewChannel?.streamId == ch.streamId) previewChannel = ch.copy(isFavorite = nowFav)
                    if (focusedChannel?.streamId == ch.streamId) focusedChannel = ch.copy(isFavorite = nowFav)
                    binding.btnPreviewFav.text = if (nowFav) "★" else "☆"
                }
            }
        }
    }

    private fun showFullDayEpgDialog(ch: StreamItem) {
        lifecycleScope.launch {
            AppToast.show(this@MainActivity, "Carregando guia de ${ch.name}...", longDuration = false)
            val list = repo.getFullDayEpg(creds, ch.streamId)
            val nowMs = System.currentTimeMillis()
            val lines = if (list.isEmpty()) {
                arrayOf("Nenhuma programação disponível no servidor para este canal.")
            } else {
                list.map { p ->
                    val time = if (p.startLabel.isNotEmpty()) "${p.startLabel} - ${p.endLabel}  |  " else ""
                    val bell = if (p.startMs > nowMs) "🔔 " else ""
                    "$bell$time${p.title}"
                }.toTypedArray()
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Programação: ${ch.name} (clique para lembrar)")
                .setItems(lines) { _, which ->
                    val prog = list.getOrNull(which) ?: return@setItems
                    if (prog.startMs > System.currentTimeMillis()) {
                        val app = application as StreamXApp
                        val ok = app.scheduleProgramReminder(ch, prog, creds)
                        val msg = if (ok) "🔔 Lembrete agendado para ${prog.startLabel}: ${prog.title}" else "Programa já começou."
                        AppToast.show(this@MainActivity, msg, longDuration = true)
                    } else {
                        AppToast.show(this@MainActivity, "Este programa já começou ou terminou.", longDuration = false)
                    }
                }
                .setPositiveButton("Fechar", null)
                .show()
        }
    }

    private fun qualityFilterShortLabel(mode: Int): String = when (mode) {
        1 -> "Melhor (1x)"
        2 -> "Só 4K"
        3 -> "Só Full HD"
        4 -> "Só HD"
        5 -> "Só SD"
        else -> "Qualidade: Todas"
    }

    private fun syncLiveQualityChips(mode: Int) {
        binding.chipQualAll.isSelected = mode == 0
        binding.chipQualBest.isSelected = mode == 1
        binding.chipQual4k.isSelected = mode == 2
        binding.chipQualFhd.isSelected = mode == 3
        binding.chipQualHd.isSelected = mode == 4
        binding.chipQualSd.isSelected = mode == 5
    }

    private fun applyLiveQualityFilter(mode: Int) {
        prefs.setLiveQualityFilter(mode)
        binding.btnQualityFilter.text = qualityFilterShortLabel(mode)
        syncLiveQualityChips(mode)
        AppToast.show(this@MainActivity, "Filtro: ${qualityFilterShortLabel(mode)}", longDuration = false)
        MotionUtils.fadeInSoft(binding.rvStreams, 160L, fromAlpha = 0.25f)
        resetAndLoadStreams()
    }

    private fun showLiveQualityFilterDialog() {
        val current = prefs.getLiveQualityFilter()
        val options = arrayOf(
            "Todas as qualidades (sem filtro)",
            "Melhor qualidade (sem canais repetidos)",
            "Somente 4K / UHD (sem repetidos)",
            "Somente Full HD / FHD (sem repetidos)",
            "Somente HD (sem repetidos)",
            "Somente SD (sem repetidos)"
        )
        AlertDialog.Builder(this)
            .setTitle("Qualidade dos Canais ao Vivo")
            .setSingleChoiceItems(options, current) { dialog, which ->
                dialog.dismiss()
                applyLiveQualityFilter(which)
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun refreshMainMenuDrawerLabels() {
        binding.tvMenuAccountInfo.text = "Welington IPTV • v${BuildConfig.VERSION_NAME}"
        binding.menuItemTheme.text = "🎨 Tema: ${ThemeUtils.themeName(prefs.getAppTheme())}"
        binding.menuItemQuality.text = "📺 Qualidade: ${qualityFilterShortLabel(prefs.getLiveQualityFilter())}"
        binding.menuItemGlobalSearch.text = "🔍 Busca Global: ${if (globalSearchMode) "Ativada" else "Desativada"}"
    }

    private fun showQuickMainMenuDialog() {
        if (binding.mainMenuDrawerPanel.visibility == View.VISIBLE) {
            closeMainMenuDrawer()
        } else {
            refreshMainMenuDrawerLabels()
            MotionUtils.slideInFromRight(binding.mainMenuDrawerPanel)
            binding.menuItemTheme.post { binding.menuItemTheme.requestFocus() }
        }
    }

    private fun closeMainMenuDrawer() {
        MotionUtils.slideOutToRight(binding.mainMenuDrawerPanel) {
            binding.btnSettings.requestFocus()
        }
    }

    private fun showSettingsDialog() {
        SettingsPanelDialog(
            activity = this,
            prefs = prefs,
            callbacks = object : SettingsPanelDialog.Callbacks {
                override fun onReleaseMiniPlayer() {
                    releaseMiniPlayer()
                }

                override fun onThemeChanged() {
                    applyCurrentThemeVisuals()
                }

                override fun onFontScaleChanged() {
                    AppToast.show(this@MainActivity, "Fonte: ${ThemeUtils.fontScaleName(prefs.getFontScaleMode())}", longDuration = false)
                    recreate()
                }

                override fun onShowAccountStatus() {
                    showAccountStatusDialog()
                }

                override fun onShowQrTransfer() {
                    showQrTransferMenu()
                }

                override fun onShowSleepTimer(onUpdated: () -> Unit) {
                    showSleepTimerDialog()
                    binding.root.postDelayed({ onUpdated() }, 400L)
                }

                override fun onShowSubtitleStyle(onUpdated: () -> Unit) {
                    showSubtitleStyleDialog()
                    binding.root.postDelayed({ onUpdated() }, 400L)
                }

                override fun onShowServerProfiles() {
                    showServerProfilesDialog()
                }

                override fun onManagePreferredAffiliates(onUpdated: () -> Unit) {
                    showPreferredAffiliatesDialog(onUpdated)
                }
                override fun onRestoreHiddenCategories() {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val restored = db.unhideAllCategories()
                        withContext(Dispatchers.Main) {
                            AppToast.show(this@MainActivity, "$restored categorias restauradas.", longDuration = false)
                            loadCategoriesAndResetStreams()
                        }
                    }
                }

                override fun onConfigureParentalPin(onUpdated: () -> Unit) {
                    configureParentalPin()
                    binding.root.postDelayed({ onUpdated() }, 400L)
                }

                override fun onAutoBlockAdultCategories() {
                    lifecycleScope.launch {
                        val blocked = withContext(Dispatchers.IO) { db.autoBlockAdultCategories() }
                        if (prefs.getParentalPin().isBlank()) {
                            prefs.setParentalPin("0000")
                            AppToast.show(this@MainActivity, "$blocked categorias bloqueadas (PIN padrão: 0000).", longDuration = true)
                        } else {
                            AppToast.show(this@MainActivity, "$blocked categorias bloqueadas.", longDuration = false)
                        }
                        parentalUnlocked = false
                        loadCategoriesAndResetStreams()
                    }
                }

                override fun onCheckUpdates() {
                    updater.checkForUpdate(lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = false)
                }
            }
        ).show()
    }

    private fun showQrTransferMenu() {
        if (!DeviceUtils.hasCamera(this)) {
            showTvReceiveQrDialog()
            return
        }
        val items = arrayOf(
            "TV → Celular: Puxar conta + Favoritos da TV (Ler QR)",
            "Celular → TV: Enviar conta atual + Favoritos e Histórico",
            "Celular → TV: Transferir lista M3U para a TV",
            "Celular → TV: Sincronizar apenas Favoritos e Histórico",
            "TV Box: Mostrar QR Code (Enviar ou Receber)"
        )
        AlertDialog.Builder(this)
            .setTitle("Parear Celular ↔ TV (Wi-Fi Local)")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        pendingQrSendMode = "pull_from_tv"
                        pendingQrM3uUrl = ""
                        launchQrScannerForTv()
                    }
                    1 -> {
                        pendingQrSendMode = "full"
                        pendingQrM3uUrl = ""
                        launchQrScannerForTv()
                    }
                    2 -> promptM3uUrlAndScan()
                    3 -> {
                        pendingQrSendMode = "sync_only"
                        pendingQrM3uUrl = ""
                        launchQrScannerForTv()
                    }
                    4 -> showTvReceiveQrDialog()
                }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun promptM3uUrlAndScan() {
        val input = EditText(this).apply {
            hint = "http://servidor.com/lista.m3u"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            if (creds.isM3u) setText(creds.cleanServer)
        }
        AlertDialog.Builder(this)
            .setTitle("Transferir Lista M3U para a TV")
            .setMessage("Confirme ou cole a URL da lista M3U para enviar via QR Code:")
            .setView(input)
            .setPositiveButton("Ler QR Code da TV") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isBlank()) {
                    AppToast.show(this@MainActivity, "Informe a URL da lista M3U.", longDuration = false)
                } else {
                    pendingQrSendMode = "m3u"
                    pendingQrM3uUrl = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
                    launchQrScannerForTv()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showTvReceiveQrDialog() {
        tvReceiveServer?.stop()
        val server = QrPairingServer(
            exportProvider = {
                JSONObject().apply {
                    put("ok", true)
                    put("mode", if (creds.isM3u) "m3u" else "xtream")
                    put("server", creds.serverUrl)
                    put("username", creds.username)
                    put("password", creds.password)
                    put("sync_data", db.exportUserStateJson())
                }
            },
            onExported = {
                tvReceiveDialog?.dismiss()
                tvReceiveServer?.stop()
                tvReceiveServer = null
                AppToast.show(this@MainActivity, "✅ Conta e favoritos enviados para o celular!", longDuration = true)
            }
        ) { payload ->
            tvReceiveDialog?.dismiss()
            tvReceiveServer?.stop()
            tvReceiveServer = null

            lifecycleScope.launch {
                val syncedCount = payload.syncData?.let { data ->
                    withContext(Dispatchers.IO) { db.importUserStateJson(data) }
                } ?: 0
                val newCreds = payload.credentials
                if (newCreds != null) {
                    prefs.saveCredentials(newCreds)
                    creds = newCreds
                    val kind = if (newCreds.isM3u) "Lista M3U" else "Conta"
                    val extra = if (syncedCount > 0) " + $syncedCount itens" else ""
                    AppToast.show(this@MainActivity, "$kind recebida$extra! Sincronizando...", longDuration = true)
                    runSync()
                } else if (syncedCount > 0) {
                    AppToast.show(this@MainActivity, "$syncedCount favoritos/histórico sincronizados!", longDuration = true)
                    loadCategoriesAndResetStreams()
                }
            }
        }
        val pairUrl = server.start()
        if (pairUrl == null) {
            AppToast.show(this@MainActivity, "Conecte a TV Box ao Wi-Fi para gerar o QR Code.", longDuration = true)
            return
        }
        tvReceiveServer = server
        val qrBitmap = try {
            QrPairingServer.generateQrBitmap(pairUrl, 440)
        } catch (e: Exception) {
            server.stop()
            tvReceiveServer = null
            AppToast.show(this@MainActivity, "Erro ao gerar QR Code: ${e.message}", longDuration = false)
            return
        }
        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val qrSize = (220 * dp).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad, pad, pad)
        }
        val ivQr = ImageView(this).apply {
            setImageBitmap(qrBitmap)
            setBackgroundColor(Color.WHITE)
            val qrPad = (8 * dp).toInt()
            setPadding(qrPad, qrPad, qrPad, qrPad)
            layoutParams = LinearLayout.LayoutParams(qrSize, qrSize)
        }
        val tvHelp = TextView(this).apply {
            text = "No celular, leia este QR Code para ENVIAR dados para a TV ou PUXAR a conta desta TV para o celular.\n\nRede local: http://${server.localIp}:${server.port}"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(0, (14 * dp).toInt(), 0, 0)
        }
        container.addView(ivQr)
        container.addView(tvHelp)
        tvReceiveDialog = AlertDialog.Builder(this)
            .setTitle("Parear Celular ↔ TV (QR Code)")
            .setView(container)
            .setNegativeButton("Cancelar") { _, _ ->
                tvReceiveServer?.stop()
                tvReceiveServer = null
            }
            .setOnDismissListener {
                tvReceiveServer?.stop()
                tvReceiveServer = null
            }
            .show()
    }

    private fun launchQrScannerForTv() {
        val opts = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Aponte a câmera para o QR Code na tela da TV")
            setBeepEnabled(true)
            setOrientationLocked(false)
        }
        qrScanLauncher.launch(opts)
    }

    private fun pullPayloadFromTv(scannedUrl: String) {
        val uri = try { Uri.parse(scannedUrl) } catch (_: Exception) { null }
        val host = uri?.host.orEmpty()
        val port = uri?.port ?: -1
        val token = uri?.getQueryParameter("t").orEmpty()

        if (uri == null || !scannedUrl.startsWith("http://") || host.isBlank() || port <= 0 || token.isBlank()) {
            AppToast.show(this@MainActivity, "QR Code inválido. Gere o código na TV Box.", longDuration = true)
            return
        }

        val exportUrl = "http://$host:$port/export?t=$token"
        AppToast.show(this@MainActivity, "Buscando conta e favoritos da TV Box...", longDuration = false)

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val req = okhttp3.Request.Builder().url(exportUrl).get().build()
                val body = (application as StreamXApp).okHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("A TV Box não possui conta ativa ou recusou a conexão (${resp.code}).")
                    }
                    resp.body?.string().orEmpty()
                }
                val obj = JSONObject(body)
                val mode = obj.optString("mode", "xtream")
                val server = obj.optString("server").trim()
                val user = obj.optString("username").trim()
                val pass = obj.optString("password").trim()
                val syncData = obj.optJSONObject("sync_data")

                val newCreds = when {
                    mode == "m3u" || user == Credentials.M3U_USER_SENTINEL -> {
                        if (server.isBlank()) null else Credentials.forM3u(server)
                    }
                    server.isNotBlank() && user.isNotBlank() && pass.isNotBlank() -> {
                        Credentials(server, user, pass)
                    }
                    else -> null
                }

                val syncedCount = syncData?.let { db.importUserStateJson(it) } ?: 0
                withContext(Dispatchers.Main) {
                    if (newCreds != null) {
                        prefs.saveCredentials(newCreds)
                        creds = newCreds
                        val kind = if (newCreds.isM3u) "Lista M3U" else "Conta"
                        val extra = if (syncedCount > 0) " + $syncedCount itens" else ""
                        AppToast.show(this@MainActivity, "✅ $kind recebida da TV$extra! Sincronizando...", longDuration = true)
                        runSync()
                    } else if (syncedCount > 0) {
                        AppToast.show(this@MainActivity, "✅ $syncedCount favoritos/histórico recebidos da TV!", longDuration = true)
                        loadCategoriesAndResetStreams()
                    } else {
                        AppToast.show(this@MainActivity, "Nenhum dado encontrado na TV Box.", longDuration = true)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    AppToast.show(this@MainActivity, "Erro ao puxar da TV: ${e.message}", longDuration = true)
                }
            }
        }
    }

    private fun sendPayloadToTv(scannedUrl: String) {
        val uri = try {
            Uri.parse(scannedUrl)
        } catch (_: Exception) {
            null
        }
        val host = uri?.host.orEmpty()
        val port = uri?.port ?: -1
        val token = uri?.getQueryParameter("t").orEmpty()

        if (uri == null || !scannedUrl.startsWith("http://") || host.isBlank() || port <= 0 || token.isBlank()) {
            AppToast.show(this@MainActivity, "QR Code inválido. Gere o código na TV Box.", longDuration = true)
            return
        }

        val postUrl = "http://$host:$port/pair"
        val mode = pendingQrSendMode
        val m3uUrl = pendingQrM3uUrl
        AppToast.show(this@MainActivity, "Enviando dados para a TV...", longDuration = false)

        lifecycleScope.launch(Dispatchers.IO) {
            val resultMsg = try {
                val syncData = db.exportUserStateJson()
                val payload = JSONObject().apply {
                    put("token", token)
                    when (mode) {
                        "m3u" -> {
                            put("mode", "m3u")
                            put("server", m3uUrl)
                            put("username", Credentials.M3U_USER_SENTINEL)
                            put("password", "")
                            put("sync_data", syncData)
                        }
                        "sync_only" -> {
                            put("mode", "sync_only")
                            put("sync_data", syncData)
                        }
                        else -> {
                            put("mode", if (creds.isM3u) "m3u" else "xtream")
                            put("server", creds.serverUrl)
                            put("username", creds.username)
                            put("password", creds.password)
                            put("sync_data", syncData)
                        }
                    }
                }.toString()

                val body = payload.toRequestBody("application/json; charset=utf-8".toMediaType())
                val req = Request.Builder()
                    .url(postUrl)
                    .post(body)
                    .build()

                val app = application as StreamXApp
                app.okHttpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        when (mode) {
                            "m3u" -> "Lista M3U enviada para a TV com sucesso!"
                            "sync_only" -> "Favoritos e histórico enviados para a TV!"
                            else -> "Conta + favoritos enviados para a TV com sucesso!"
                        }
                    } else {
                        "A TV recusou o código (HTTP ${resp.code}). Gere um novo QR Code na TV."
                    }
                }
            } catch (_: Exception) {
                "Não foi possível conectar à TV. Verifique se o celular e a TV estão no mesmo Wi-Fi."
            }

            withContext(Dispatchers.Main) {
                AppToast.show(this@MainActivity, resultMsg, longDuration = true)
            }
        }
    }

    private fun checkAccountExpirationSilently() {
        lifecycleScope.launch {
            val info = repo.getAccountInfo(creds) ?: return@launch
            val now = System.currentTimeMillis()
            val fmt = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
            val isExpired = !info.status.equals("Active", ignoreCase = true) ||
                (info.expDateMs > 0L && info.expDateMs <= now)
            if (isExpired) {
                val dateStr = if (info.expDateMs > 0L) " em ${fmt.format(Date(info.expDateMs))}" else ""
                AppToast.show(this@MainActivity, "⚠ Sua lista IPTV expirou$dateStr!", longDuration = true)
            } else if (info.expDateMs > 0L) {
                val daysLeft = ((info.expDateMs - now) / 86_400_000L).toInt()
                if (daysLeft <= 3) {
                    val label = if (daysLeft <= 0) "hoje" else "em $daysLeft dia(s)"
                    AppToast.show(this@MainActivity, "⚠ Sua lista IPTV vence $label (${fmt.format(Date(info.expDateMs))}).", longDuration = true)
                }
            }
        }
    }

    private fun showAccountStatusDialog() {
        lifecycleScope.launch {
            AppToast.show(this@MainActivity, "Consultando servidor...", longDuration = false)
            val info = repo.getAccountInfo(creds)
            if (info == null) {
                AppToast.show(this@MainActivity, "Não foi possível consultar o status da conta.", longDuration = false)
                return@launch
            }
            val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())
            val now = System.currentTimeMillis()
            val expText = when {
                info.expDateMs <= 0L -> "Sem data de vencimento (Ilimitada)"
                info.expDateMs <= now -> "EXPIRADA em ${fmt.format(Date(info.expDateMs))}"
                else -> {
                    val days = ((info.expDateMs - now) / 86_400_000L).toInt()
                    "${fmt.format(Date(info.expDateMs))} ($days dias restantes)"
                }
            }
            val statusPt = when {
                info.status.equals("Active", ignoreCase = true) && (info.expDateMs <= 0L || info.expDateMs > now) -> "Ativa"
                info.status.equals("Expired", ignoreCase = true) || (info.expDateMs in 1..now) -> "Expirada"
                else -> info.status
            }
            val tipo = if (info.isTrial) "Teste (Trial)" else "Assinatura"
            val msg = buildString {
                append("Usuário: ${creds.username}\n")
                append("Servidor: ${creds.cleanServer}\n")
                append("Status: $statusPt ($tipo)\n")
                append("Validade: $expText\n")
                append("Conexões: ${info.activeCons} / ${info.maxCons}")
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Status da Conta IPTV")
                .setMessage(msg)
                .setPositiveButton("OK", null)
                .show()
        }
    }

    private fun showRecentChannelsDialog() {
        lifecycleScope.launch {
            val ids = prefs.getRecentLiveChannelIds()
            val channels = withContext(Dispatchers.IO) { db.getLiveStreamsByIds(ids) }
            if (channels.isEmpty()) {
                AppToast.show(this@MainActivity, "Nenhum canal recente ainda.", longDuration = false)
                return@launch
            }
            val names = channels.mapIndexed { idx, c -> "${idx + 1}. ${c.name}" }.toTypedArray()
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Últimos Canais Assistidos")
                .setItems(names) { _, which ->
                    channels.getOrNull(which)?.let { ch -> openLiveChannelFullscreen(ch) }
                }
                .setNegativeButton("Fechar", null)
                .show()
        }
    }

    private fun showSubtitleStyleDialog() {
        val options = arrayOf(
            "Tamanho: Pequena",
            "Tamanho: Média (Padrão)",
            "Tamanho: Grande",
            "Cor: Branca com contorno preto",
            "Cor: Amarela com contorno preto"
        )
        AlertDialog.Builder(this)
            .setTitle("Estilo das Legendas")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> prefs.setSubtitleSize(0)
                    1 -> prefs.setSubtitleSize(1)
                    2 -> prefs.setSubtitleSize(2)
                    3 -> prefs.setSubtitleColor(0)
                    4 -> prefs.setSubtitleColor(1)
                }
                AppToast.show(this@MainActivity, "Estilo de legenda atualizado.", longDuration = false)
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showSleepTimerDialog() {
        val labels = arrayOf("Desativar", "15 minutos", "30 minutos", "60 minutos", "90 minutos")
        val mins = intArrayOf(0, 15, 30, 60, 90)
        AlertDialog.Builder(this)
            .setTitle("Sleep Timer (Desligar automático)")
            .setItems(labels) { _, which ->
                val m = mins[which]
                val app = application as StreamXApp
                if (m == 0) {
                    app.cancelSleepTimer()
                    AppToast.show(this@MainActivity, "Sleep Timer desativado.", longDuration = false)
                } else {
                    app.scheduleSleepTimer(m)
                    AppToast.show(this@MainActivity, "O app fechará automaticamente em $m minutos.", longDuration = false)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showServerProfilesDialog() {
        val profiles = prefs.getProfiles()
        val items = profiles.map { (name, c) ->
            val active = if (c.cleanServer == creds.cleanServer && c.username == creds.username) " ✓" else ""
            "$name (${c.cleanServer.removePrefix("http://").removePrefix("https://")})$active"
        }.toMutableList()
        items.add("+ Adicionar novo servidor")

        AlertDialog.Builder(this)
            .setTitle("Servidores / Perfis")
            .setItems(items.toTypedArray()) { _, which ->
                if (which == profiles.size) {
                    showAddServerDialog()
                } else {
                    val (_, chosen) = profiles[which]
                    switchServerProfile(chosen)
                }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showAddServerDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etName = EditText(this).apply { hint = "Nome do perfil (ex: Backup)" }
        val etSrv = EditText(this).apply { hint = "Servidor (http://exemplo.com:8080)" }
        val etUsr = EditText(this).apply { hint = "Usuário" }
        val etPwd = EditText(this).apply {
            hint = "Senha"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(etName)
        box.addView(etSrv)
        box.addView(etUsr)
        box.addView(etPwd)

        AlertDialog.Builder(this)
            .setTitle("Novo Servidor Xtream")
            .setView(box)
            .setPositiveButton("Conectar") { _, _ ->
                val srvRaw = etSrv.text.toString().trim()
                val usr = etUsr.text.toString().trim()
                val pwd = etPwd.text.toString().trim()
                if (srvRaw.isBlank() || usr.isBlank() || pwd.isBlank()) {
                    AppToast.show(this@MainActivity, "Preencha servidor, usuário e senha.", longDuration = false)
                    return@setPositiveButton
                }
                val srv = if (srvRaw.startsWith("http://") || srvRaw.startsWith("https://")) srvRaw else "http://$srvRaw"
                val newCreds = Credentials(srv, usr, pwd)
                prefs.addOrUpdateProfile(etName.text.toString().trim().ifBlank { usr }, newCreds)
                switchServerProfile(newCreds)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun switchServerProfile(newCreds: Credentials) {
        releaseMiniPlayer()
        creds = newCreds
        prefs.saveCredentials(newCreds)
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { db.clearCatalog() }
            runSync()
        }
    }

    private fun configureParentalPin() {
        val input = EditText(this).apply {
            hint = "PIN de 4 dígitos (deixe vazio para desativar)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("Controle Parental")
            .setView(input)
            .setPositiveButton("Salvar") { _, _ ->
                val pin = input.text.toString().trim()
                prefs.setParentalPin(pin)
                parentalUnlocked = false
                AppToast.show(this@MainActivity, if (pin.isBlank()) "Controle parental desativado." else "PIN salvo com sucesso!", longDuration = false)
                loadCategoriesAndResetStreams()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun promptPin(onSuccess: () -> Unit) {
        val input = EditText(this).apply {
            hint = "Digite o PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("Categoria Protegida")
            .setView(input)
            .setPositiveButton("Desbloquear") { _, _ ->
                if (input.text.toString().trim() == prefs.getParentalPin()) {
                    onSuccess()
                } else {
                    AppToast.show(this@MainActivity, "PIN incorreto.", longDuration = false)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun updatePreviewPanelInfo(item: StreamItem, epg: EpgNowNext?) {
        binding.tvPreviewChannel.text = item.name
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

    private fun playInMiniPlayer(item: StreamItem) {
        if (DeviceUtils.isCompactMobile(this)) return
        if (item.type == StreamType.LIVE) prefs.recordLiveChannel(item.streamId)
        binding.tvMiniHint.visibility = View.GONE
        previewTriedFallback = false

        val app = application as StreamXApp
        val preferHls = prefs.isPreferHlsLive()
        val primaryUrl = creds.buildStreamUrl(item, preferHls = preferHls)
        val fallbackUrl = creds.buildStreamUrl(item, preferHls = !preferHls)
        val cacheMs = app.getCacheMs(true)

        val vlc = miniLibVlc ?: app.createLibVlc(applicationContext, true).also { miniLibVlc = it }
        val mp = miniPlayer ?: VlcMediaPlayer(vlc).also {
            it.attachViews(binding.miniPlayerView, null, false, false)
            miniPlayer = it
        }

        fun startUrl(u: String) {
            mp.stop()
            val m = Media(vlc, Uri.parse(u)).apply {
                setHWDecoderEnabled(!prefs.isSoftwareVideoDecoder(), false)
                addOption(":network-caching=$cacheMs")
                addOption(":live-caching=$cacheMs")
                addOption(":http-reconnect")
                addOption(":http-user-agent=VLC/3.0.20 LibVLC/3.0.20")
            }
            mp.media = m
            m.release()
            mp.play()
        }

        mp.setEventListener { ev ->
            if (ev.type == VlcMediaPlayer.Event.EncounteredError || ev.type == VlcMediaPlayer.Event.EndReached) {
                runOnUiThread {
                    if (miniPlayer === mp && !previewTriedFallback) {
                        previewTriedFallback = true
                        startUrl(fallbackUrl)
                    }
                }
            }
        }
        startUrl(primaryUrl)
    }

    private fun releaseMiniPlayer() {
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

    private fun runSync() {
        binding.syncBanner.visibility = View.VISIBLE
        binding.btnSync.isEnabled = false

        lifecycleScope.launch {
            val res = repo.syncAll(creds) { msg ->
                launch(Dispatchers.Main) {
                    binding.tvSyncStatus.text = msg
                }
            }
            binding.syncBanner.visibility = View.GONE
            binding.btnSync.isEnabled = true

            res.onSuccess {
                prefs.setLastSyncMs(System.currentTimeMillis())
                AppToast.show(this@MainActivity, "Lista atualizada!", longDuration = false)
                loadCategoriesAndResetStreams()
            }.onFailure { err ->
                AppToast.show(this@MainActivity, "Erro: ${err.message}", longDuration = true)
            }
        }
    }

    private fun loadCategoriesAndResetStreams(
        preferredCategoryId: String? = null,
        focusStreamId: String? = null
    ) {
        selectedCategoryId = "ALL"
        selectedCategoryName = getString(R.string.all_categories)
        lifecycleScope.launch {
            val cats = withContext(Dispatchers.IO) {
                val all = CategoryItem("ALL", getString(R.string.all_categories), currentType)
                listOf(all) + db.getCategories(currentType)
            }
            currentCategories = cats
            val matchedCat = preferredCategoryId?.let { targetId ->
                cats.firstOrNull { it.id == targetId && !(it.isLocked && shouldHideBlocked()) }
            }
            if (matchedCat != null) {
                selectedCategoryId = matchedCat.id
                selectedCategoryName = matchedCat.name
            }
            binding.btnMobileCategory.text = "Categoria: ${selectedCategoryName} ▾"
            categoryAdapter.submit(cats, selectedCategoryId)
            refreshMobileCategoryChips()
            updateActiveCategoryHeader()
            if (matchedCat != null) {
                val catIdx = cats.indexOfFirst { it.id == matchedCat.id }
                if (catIdx >= 0) {
                    (binding.rvCategories.layoutManager as? LinearLayoutManager)
                        ?.scrollToPositionWithOffset(catIdx, dpToPx(48))
                }
            }
            resetAndLoadStreams(focusStreamId = focusStreamId)
        }
    }

    private fun shouldHideBlocked(): Boolean {
        return prefs.getParentalPin().isNotBlank() && !parentalUnlocked
    }

    private fun updateActiveCategoryHeader() {
        val tabLabel = when {
            favoritesMode -> "★ Favoritos"
            continueMode -> "▶ Continuar Assistindo"
            guideMode -> "Guia TV"
            currentType == StreamType.VOD -> "Filmes"
            currentType == StreamType.SERIES -> "Séries"
            else -> "TV Ao Vivo"
        }
        val catObj = currentCategories.firstOrNull { it.id == selectedCategoryId }
        val cleanCat = selectedCategoryName
            .replace(Regex("""(?i)^(?:\[?\s*(?:CANAIS|CANAL|TV|LIVE|BR|BRA|BRASIL)\s*\]?\s*[\|\-:•/]+\s*)+"""), "")
            .trim()
            .ifBlank { selectedCategoryName }
        val countSuffix = if (!favoritesMode && !continueMode && (catObj?.count ?: 0) > 0) "  •  ${catObj!!.count} itens" else ""
        binding.tvActiveCategoryHeader.text = if (favoritesMode || continueMode) {
            tabLabel
        } else {
            "$tabLabel  ›  $cleanCat$countSuffix"
        }
    }

    private fun refreshMobileCategoryChips() {
        val compactMobile = DeviceUtils.isCompactMobile(this)
        if (!compactMobile || favoritesMode || continueMode || currentCategories.size <= 1) {
            binding.mobileCategoryChipsScroll.visibility = View.GONE
            return
        }
        binding.mobileCategoryChipsScroll.visibility = View.VISIBLE
        val container = binding.mobileCategoryChipsContainer
        container.removeAllViews()
        val dp = resources.displayMetrics.density
        val accent = ThemeUtils.accentColor(this)
        val surface = ThemeUtils.surfaceColor(this)
        val border = ThemeUtils.borderColor(this)
        val primary = androidx.core.content.ContextCompat.getColor(this, R.color.text_primary)
        for (cat in currentCategories.take(18)) {
            val cleanName = cat.name
                .replace(Regex("""(?i)^(?:\[?\s*(?:CANAIS|CANAL|TV|LIVE|BR|BRA|BRASIL)\s*\]?\s*[\|\-:•/]+\s*)+"""), "")
                .trim()
                .ifBlank { cat.name }
            val isSel = cat.id == selectedCategoryId
            val chip = android.widget.TextView(this).apply {
                text = if (cat.isLocked) "🔒 $cleanName" else cleanName
                textSize = 11f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(if (isSel) android.graphics.Color.WHITE else primary)
                background = ThemeUtils.makePillDrawable(
                    this@MainActivity,
                    if (isSel) accent else surface,
                    if (isSel) accent else border,
                    14f
                )
                setPadding((12 * dp).toInt(), (4 * dp).toInt(), (12 * dp).toInt(), (4 * dp).toInt())
                gravity = android.view.Gravity.CENTER
                setOnClickListener { selectCategory(cat) }
            }
            val lp = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                (28 * dp).toInt()
            ).apply { marginEnd = (6 * dp).toInt() }
            container.addView(chip, lp)
        }
    }

    private fun resetAndLoadStreams(focusStreamId: String? = null) {
        val myGen = ++streamsLoadGen
        currentOffset = 0
        endReached = false
        isLoadingPage = true
        updateActiveCategoryHeader()
        val initialLimit = if (!focusStreamId.isNullOrBlank() && currentType == StreamType.LIVE) 500 else pageSize

        lifecycleScope.launch {
            val page = withContext(Dispatchers.IO) {
                if (globalSearchMode && searchQuery.isNotBlank()) {
                    db.searchGlobal(searchQuery, shouldHideBlocked(), 80)
                } else if (continueMode) {
                    db.getContinueWatchingStreams(30)
                } else {
                    db.getStreamsPaged(currentType, selectedCategoryId, searchQuery, favoritesMode, shouldHideBlocked(), initialLimit, 0, sortAlphabetical = (currentType != StreamType.LIVE && prefs.isSortAlphabetical()), preferredAffiliates = prefs.getAllPreferredAffiliates(), qualityFilter = prefs.getLiveQualityFilter())
                }
            }
            if (myGen != streamsLoadGen) return@launch
            if (!focusStreamId.isNullOrBlank()) {
                fsExitedAtMs = android.os.SystemClock.elapsedRealtime()
            }
            if (isPosterGridMode()) {
                val progressMap = withContext(Dispatchers.IO) { db.getWatchProgressMap() }
                if (myGen != streamsLoadGen) return@launch
                posterGridAdapter.setWatchProgress(progressMap)
                posterGridAdapter.replaceAll(page)
                binding.rvStreams.scrollToPosition(0)
            } else if (guideMode) {
                timelineEpgAdapter.replaceAll(page)
                binding.rvStreams.scrollToPosition(0)
            } else {
                channelGuideAdapter.replaceAll(page)
            }
            if (page.isEmpty() && !favoritesMode && !continueMode && searchQuery.isBlank() &&
                selectedCategoryId == "ALL" && currentType == StreamType.VOD && !autoSyncedVodOnce
            ) {
                val vodTotal = withContext(Dispatchers.IO) { db.getStreamCount(StreamType.VOD) }
                if (vodTotal == 0) {
                    autoSyncedVodOnce = true
                    binding.tvEmpty.text = "Sincronizando catálogo de filmes..."
                    binding.tvEmpty.visibility = View.VISIBLE
                    runSync()
                } else {
                    binding.tvEmpty.text = "Nenhum item encontrado."
                    binding.tvEmpty.visibility = View.VISIBLE
                }
            } else {
                binding.tvEmpty.text = "Nenhum item encontrado."
                binding.tvEmpty.visibility = if (page.isEmpty()) View.VISIBLE else View.GONE
            }
            currentOffset = page.size
            endReached = continueMode || (globalSearchMode && searchQuery.isNotBlank()) || page.size < initialLimit
            isLoadingPage = false

            if (!focusStreamId.isNullOrBlank() && !isPosterGridMode() && !guideMode) {
                channelGuideAdapter.setActiveStream(focusStreamId)
                val pos = channelGuideAdapter.findPositionByStreamId(focusStreamId)
                if (pos >= 0 && !isInstantFullscreen) {
                    val lm = binding.rvStreams.layoutManager as? LinearLayoutManager
                    lm?.scrollToPositionWithOffset(pos, (binding.rvStreams.height / 3).coerceAtLeast(80))
                    binding.rvStreams.post {
                        if (!isInstantFullscreen) {
                            binding.rvStreams.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
                        }
                    }
                }
                previewChannel?.takeIf { it.streamId == focusStreamId }?.let { ch ->
                    focusedChannel = ch
                    updatePreviewPanelInfo(ch, repo.getCachedEpg(ch.streamId, ch.name))
                }
            }
        }
    }

    private fun loadNextPage() {
        isLoadingPage = true
        lifecycleScope.launch {
            val page = withContext(Dispatchers.IO) {
                db.getStreamsPaged(currentType, selectedCategoryId, searchQuery, favoritesMode, shouldHideBlocked(), pageSize, currentOffset, sortAlphabetical = (currentType != StreamType.LIVE && prefs.isSortAlphabetical()), preferredAffiliates = prefs.getAllPreferredAffiliates(), qualityFilter = prefs.getLiveQualityFilter())
            }
            if (page.isEmpty()) {
                endReached = true
            } else {
                if (isPosterGridMode()) {
                    posterGridAdapter.append(page)
                } else if (guideMode) {
                    timelineEpgAdapter.append(page)
                } else {
                    channelGuideAdapter.append(page)
                }
                currentOffset += page.size
                if (page.size < pageSize) endReached = true
            }
            isLoadingPage = false
        }
    }

    private fun openVodOrSeries(item: StreamItem) {
        if (item.type == StreamType.SERIES) {
            releaseMiniPlayer()
            val i = Intent(this, SeriesActivity::class.java).apply {
                putExtra("series_id", item.streamId)
                putExtra("series_name", item.name)
                putExtra("series_cover", item.iconUrl)
            }
            startActivity(i)
        } else if (item.type == StreamType.VOD) {
            openMovieDetail(item)
        } else if (item.type == StreamType.LIVE && !DeviceUtils.isCompactMobile(this)) {
            openLiveChannelFullscreen(item)
        } else {
            openFullPlayer(item)
        }
    }

    private fun openMovieDetail(item: StreamItem) {
        val i = Intent(this, MovieDetailActivity::class.java).apply {
            putExtra(MovieDetailActivity.EXTRA_VOD_ID, item.streamId)
            putExtra(MovieDetailActivity.EXTRA_VOD_TITLE, item.name)
            putExtra(MovieDetailActivity.EXTRA_VOD_COVER, item.iconUrl)
            putExtra(MovieDetailActivity.EXTRA_VOD_EXT, item.containerExtension)
            putExtra(MovieDetailActivity.EXTRA_CATEGORY_ID, item.categoryId)
            putExtra(MovieDetailActivity.EXTRA_IS_FAV, item.isFavorite)
        }
        startActivity(i)
        MotionUtils.applyOpenTransition(this)
    }

    private fun showVodDetailsDialog(item: StreamItem) {
        lifecycleScope.launch {
            val details = repo.getVodDetails(creds, item.streamId)
            val savedPos = withContext(Dispatchers.IO) { db.getWatchPosition(item.streamId, StreamType.VOD) }
            val resumeText = if (savedPos > 0) "Continuar (${formatTime(savedPos)})" else "Assistir agora"

            val msg = buildString {
                if (details != null) {
                    val meta = listOfNotNull(
                        details.year.takeIf { it.isNotBlank() },
                        details.duration.takeIf { it.isNotBlank() },
                        details.rating.takeIf { it.isNotBlank() }?.let { "★ $it" }
                    ).joinToString("  •  ")
                    if (meta.isNotBlank()) append("$meta\n\n")
                    append(details.plot.ifBlank { "Sem sinopse disponível." })
                } else {
                    append("Pronto para reproduzir (${item.containerExtension.uppercase()}).")
                }
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle(item.name)
                .setMessage(msg)
                .setPositiveButton(resumeText) { _, _ -> openFullPlayer(item) }
                .setNegativeButton("Fechar", null)
                .show()
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%02d:%02d", m, s)
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun openLiveChannelFullscreen(ch: StreamItem) {
        if (DeviceUtils.isCompactMobile(this)) {
            openFullPlayer(ch)
            return
        }
        val needPlay = previewChannel?.streamId != ch.streamId || miniPlayer == null
        previewChannel = ch
        focusedChannel = ch
        channelGuideAdapter.setActiveStream(ch.streamId)
        timelineEpgAdapter.setActiveStream(ch.streamId)
        if (needPlay) {
            playInMiniPlayer(ch)
        }
        enterInstantLiveFullscreen()
    }

    private fun showLiveProgramImdbInfo(ch: StreamItem, customQuery: String? = null) {
        val epgNow = repo.getCachedEpg(ch.streamId, ch.name)?.now
        val queryTitle = customQuery?.trim()?.ifBlank { null } ?: epgNow?.title?.trim().orEmpty()
        if (queryTitle.isBlank()) {
            promptLiveImdbManualSearch(ch, "")
            return
        }
        AppToast.show(this@MainActivity, "Buscando info no IMDb para \"$queryTitle\"...", longDuration = false)
        lifecycleScope.launch(Dispatchers.IO) {
            val client = (application as StreamXApp).okHttpClient
            val info = com.streamx.lite.data.LiveProgramInfoFetcher.fetch(
                client = client,
                rawTitle = queryTitle,
                fallbackEpgDesc = epgNow?.description.orEmpty()
            )
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                if (info == null) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(queryTitle)
                        .setMessage("Não encontramos detalhes no IMDb para \"$queryTitle\". Deseja buscar com outro nome?")
                        .setPositiveButton("Digitar nome") { _, _ -> promptLiveImdbManualSearch(ch, queryTitle) }
                        .setNegativeButton("Fechar") { _, _ -> if (isInstantFullscreen) hideFsOsd() }
                        .setOnDismissListener { if (isInstantFullscreen) hideFsOsd() }
                        .show()
                    return@withContext
                }
                val dp = resources.displayMetrics.density
                val root = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setBackgroundColor(androidx.core.content.ContextCompat.getColor(this@MainActivity, R.color.surface_dark))
                    setPadding((16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
                }
                if (info.posterUrl.isNotBlank()) {
                    val iv = ImageView(this@MainActivity).apply {
                        layoutParams = LinearLayout.LayoutParams((100 * dp).toInt(), (148 * dp).toInt()).apply {
                            setMargins(0, 0, (14 * dp).toInt(), 0)
                        }
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        load(info.posterUrl) { crossfade(false) }
                    }
                    root.addView(iv)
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
                val scroll = android.widget.ScrollView(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    minimumWidth = (220 * dp).toInt()
                }
                val tv = TextView(this@MainActivity).apply {
                    layoutParams = android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    text = bodyText
                    setTextColor(android.graphics.Color.parseColor("#F4F7FC"))
                    textSize = 14f
                    setLineSpacing(0f, 1.22f)
                }
                scroll.addView(tv)
                root.addView(scroll)

                AlertDialog.Builder(this@MainActivity)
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
        val input = EditText(this).apply {
            hint = "Digite o nome do filme ou série"
            setText(prefill)
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Buscar Filme / Série no IMDb")
            .setView(input)
            .setPositiveButton("Buscar") { _, _ ->
                val q = input.text?.toString().orEmpty().trim()
                if (q.isNotBlank()) showLiveProgramImdbInfo(ch, q)
            }
            .setNegativeButton("Cancelar") { _, _ -> if (isInstantFullscreen) hideFsOsd() }
            .show()
    }

    private fun showPreferredAffiliatesDialog(onUpdated: (() -> Unit)? = null) {
        val families = com.streamx.lite.data.XmltvEpgFallback.NETWORK_FAMILIES
        val labels = families.map { fam ->
            val net = com.streamx.lite.data.XmltvEpgFallback.getNetworkDisplayName(fam)
            val savedName = prefs.getPreferredAffiliateName(fam)
            if (savedName.isNotBlank()) "📍 $net: só $savedName" else "👁️ $net: Todas visíveis"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Filiais Preferidas por Rede")
            .setItems(labels) { _, idx ->
                val fam = families[idx]
                val net = com.streamx.lite.data.XmltvEpgFallback.getNetworkDisplayName(fam)
                lifecycleScope.launch {
                    val matches = withContext(Dispatchers.IO) {
                        db.getAllLiveStreamsForFamily(fam, shouldHideBlocked())
                    }
                    if (matches.isEmpty()) {
                        AppToast.show(this@MainActivity, "Nenhuma filial da $net encontrada na sua lista.", longDuration = false)
                        return@launch
                    }
                    val curId = prefs.getPreferredAffiliateId(fam)
                    val choices = ArrayList<String>(matches.size + 1)
                    choices.add(if (curId.isBlank()) "✓ Mostrar todas as filiais ($net)" else "👁️ Mostrar todas as filiais ($net)")
                    for (m in matches) {
                        val mark = if (m.streamId == curId) "✓ " else ""
                        choices.add("$mark${m.name}")
                    }
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Escolher filial única • $net")
                        .setItems(choices.toTypedArray()) { _, which ->
                            if (which == 0) {
                                prefs.clearPreferredAffiliate(fam)
                                AppToast.show(this@MainActivity, "Todas as filiais da $net visíveis.", longDuration = false)
                            } else {
                                val chosen = matches.getOrNull(which - 1) ?: return@setItems
                                prefs.setPreferredAffiliate(fam, chosen.streamId, chosen.name)
                                AppToast.show(this@MainActivity, "Exibindo apenas '${chosen.name}' para $net.", longDuration = true)
                            }
                            resetAndLoadStreams(focusStreamId = previewChannel?.streamId)
                            onUpdated?.invoke()
                        }
                        .setNegativeButton("Voltar", null)
                        .show()
                }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showInstantFsOptionsDialog() {
        val ch = previewChannel ?: return
        fsOsdHideJob?.cancel()

        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val bg = ThemeUtils.osdColor(this)
        val surface = ThemeUtils.surfaceColor(this)
        val accent = ThemeUtils.accentColor(this)
        val accentFill = ThemeUtils.accentFillColor(this)
        val border = ThemeUtils.borderColor(this)
        val epgNowTitle = repo.getCachedEpg(ch.streamId, ch.name)?.now?.title?.trim().orEmpty()

        val dialog = android.app.Dialog(this).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeUtils.makePillDrawable(this@MainActivity, bg, border, 16f).apply {
                setStroke(px(1).coerceAtLeast(1), border)
            }
            setPadding(px(18), px(16), px(18), px(14))
        }

        // Header with channel logo + name + currently playing subtitle
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(px(2), 0, px(2), px(12))
        }
        val logoIv = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(px(42), px(42)).apply {
                marginEnd = px(12)
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = ThemeUtils.makePillDrawable(this@MainActivity, surface, border, 10f)
            setPadding(px(4), px(4), px(4), px(4))
            val logoUrl = ch.iconUrl.trim()
            if (logoUrl.isNotEmpty()) {
                load(logoUrl) { crossfade(false) }
            }
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val kLabel = TextView(this).apply {
            text = "OPÇÕES DO CANAL"
            setTextColor(accent)
            textSize = 10f
            setTypeface(null, android.graphics.Typeface.BOLD)
            letterSpacing = 0.08f
        }
        val chNameTv = TextView(this).apply {
            text = ch.name
            setTextColor(android.graphics.Color.WHITE)
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        titleCol.addView(kLabel)
        titleCol.addView(chNameTv)
        if (epgNowTitle.isNotBlank()) {
            val epgTv = TextView(this).apply {
                text = "Agora: $epgNowTitle"
                setTextColor(android.graphics.Color.parseColor("#CBD5E1"))
                textSize = 11.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            titleCol.addView(epgTv)
        }
        headerRow.addView(logoIv)
        headerRow.addView(titleCol)
        card.addView(headerRow)

        val divider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, px(1)).apply {
                bottomMargin = px(10)
            }
            setBackgroundColor(border)
        }
        card.addView(divider)

        data class OptEntry(val icon: String, val title: String, val subtitle: String, val action: () -> Unit)

        val favTitle = if (ch.isFavorite) "Remover dos Favoritos" else "Adicionar aos Favoritos"
        val favSub = if (ch.isFavorite) "Tirar este canal da sua lista rápida" else "Salvar este canal nos seus favoritos"
        val famKey = com.streamx.lite.data.XmltvEpgFallback.getNetworkFamilyKey(ch.name)
        val entries = ArrayList<OptEntry>()
        entries.add(
            OptEntry("🎬", "Info do Filme / Programa", "Nota no IMDb, elenco, direção e sinopse") {
                showLiveProgramImdbInfo(ch)
            }
        )
        if (famKey != null) {
            val netName = com.streamx.lite.data.XmltvEpgFallback.getNetworkDisplayName(famKey)
            val currentPinned = prefs.getPreferredAffiliateId(famKey)
            if (currentPinned == ch.streamId) {
                entries.add(
                    OptEntry("📍", "Mostrar todas as filiais ($netName)", "Voltar a exibir todas as afiliadas da rede na lista") {
                        prefs.clearPreferredAffiliate(famKey)
                        AppToast.show(this@MainActivity, "Todas as filiais da $netName agora estão visíveis.", longDuration = false)
                        resetAndLoadStreams(focusStreamId = ch.streamId)
                        if (isInstantFullscreen) hideFsOsd()
                    }
                )
            } else {
                entries.add(
                    OptEntry("📍", "Deixar só esta filial ($netName)", "Ocultar as outras filiais da $netName no scroll de canais") {
                        prefs.setPreferredAffiliate(famKey, ch.streamId, ch.name)
                        AppToast.show(this@MainActivity, "Mantida apenas '${ch.name}' para $netName.", longDuration = true)
                        resetAndLoadStreams(focusStreamId = ch.streamId)
                        if (isInstantFullscreen) hideFsOsd()
                    }
                )
            }
        }
        entries.addAll(listOf(
            OptEntry("🔊", "Faixa de Áudio", "Alternar idioma ou trilha de som") {
                showMiniAudioTracksDialog()
            },
            OptEntry("💬", "Legendas", "Ativar, desativar ou trocar legenda") {
                showMiniSubtitleTracksDialog()
            },
            OptEntry("📐", "Proporção da Tela", "Ajustar zoom e enquadramento do vídeo") {
                showMiniAspectRatioDialog()
            },
            OptEntry("📅", "Programação 24h (EPG)", "Ver grade completa de horários") {
                showFullDayEpgDialog(ch)
                if (isInstantFullscreen) hideFsOsd()
            },
            OptEntry(if (ch.isFavorite) "★" else "☆", favTitle, favSub) {
                binding.btnFsFav.performClick()
                if (isInstantFullscreen) showFsOsdTemporarily()
            }
        ))

        var firstRow: View? = null
        val rowsScroll = android.widget.ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
            isVerticalScrollBarEnabled = false
        }
        val rowsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        for (entry in entries) {
            val rowNormal = ThemeUtils.makePillDrawable(this, surface, android.graphics.Color.TRANSPARENT, 10f).apply {
                setStroke(px(1).coerceAtLeast(1), android.graphics.Color.argb(40, 255, 255, 255))
            }
            val rowFocused = ThemeUtils.makePillDrawable(this, accentFill, accent, 10f).apply {
                setStroke(px(2), accent)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                background = rowNormal
                setPadding(px(12), px(10), px(12), px(10))
                layoutParams = LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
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
            val iconBadge = TextView(this).apply {
                text = entry.icon
                textSize = 16f
                gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(px(36), px(36)).apply {
                    marginEnd = px(12)
                }
                background = ThemeUtils.makePillDrawable(this@MainActivity, android.graphics.Color.argb(45, 255, 255, 255), android.graphics.Color.TRANSPARENT, 9f)
                setTextColor(accent)
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tView = TextView(this).apply {
                text = entry.title
                setTextColor(android.graphics.Color.WHITE)
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val sView = TextView(this).apply {
                text = entry.subtitle
                setTextColor(android.graphics.Color.parseColor("#CBD5E1"))
                textSize = 11.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val chevron = TextView(this).apply {
                text = "›"
                setTextColor(accent)
                textSize = 20f
                setPadding(px(8), 0, px(2), 0)
            }
            textCol.addView(tView)
            textCol.addView(sView)
            row.addView(iconBadge)
            row.addView(textCol)
            row.addView(chevron)
            rowsContainer.addView(row)
            if (firstRow == null) firstRow = row
        }
        rowsScroll.addView(rowsContainer)
        card.addView(rowsScroll)

        // Subtle footer close hint
        val hintRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(px(2), px(6), px(2), 0)
        }
        val hintTv = TextView(this).apply {
            text = "▲▼ Navegar   •   OK Selecionar   •   Voltar Fechar"
            setTextColor(android.graphics.Color.parseColor("#94A3B8"))
            textSize = 10.5f
            layoutParams = LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(this).apply {
            text = "Fechar"
            setTextColor(android.graphics.Color.WHITE)
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            isFocusable = true
            isClickable = true
            val cNormal = ThemeUtils.makePillDrawable(this@MainActivity, surface, border, 8f)
            val cFocus = ThemeUtils.makePillDrawable(this@MainActivity, accentFill, accent, 8f)
            background = cNormal
            setPadding(px(14), px(6), px(14), px(6))
            setOnFocusChangeListener { v, f -> v.background = if (f) cFocus else cNormal }
            setOnClickListener {
                dialog.dismiss()
                if (isInstantFullscreen) hideFsOsd()
            }
        }
        hintRow.addView(hintTv)
        hintRow.addView(closeBtn)
        card.addView(hintRow)

        dialog.setContentView(card)
        dialog.setOnCancelListener {
            if (isInstantFullscreen) showFsOsdTemporarily()
        }
        dialog.show()

        val maxW = (resources.displayMetrics.widthPixels * 0.56f).toInt().coerceIn(px(340), px(520))
        val mobileW = (resources.displayMetrics.widthPixels * 0.90f).toInt()
        val finalW = if (DeviceUtils.isCompactMobile(this)) mobileW else maxW
        dialog.window?.setLayout(finalW, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        firstRow?.requestFocus()
    }

    private fun showMiniAudioTracksDialog() {
        val mp = miniPlayer
        val tracks = try { mp?.audioTracks } catch (_: Throwable) { null }
        if (tracks.isNullOrEmpty()) {
            AppToast.show(this, "Nenhuma faixa de áudio adicional disponível", longDuration = false)
            if (isInstantFullscreen) hideFsOsd()
            return
        }
        val currentId = try { mp?.audioTrack ?: -1 } catch (_: Throwable) { -1 }
        val names = tracks.map { t ->
            val mark = if (t.id == currentId) "✓ " else ""
            "$mark${t.name ?: "Áudio ${t.id}"}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Faixa de Áudio")
            .setItems(names) { _, idx ->
                val chosen = tracks.getOrNull(idx) ?: return@setItems
                try {
                    mp?.setAudioTrack(chosen.id)
                    AppToast.show(this@MainActivity, "Áudio: ${chosen.name ?: chosen.id}", longDuration = false)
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
            AppToast.show(this@MainActivity, "Nenhuma legenda disponível neste canal", longDuration = false)
            if (isInstantFullscreen) hideFsOsd()
            return
        }
        val currentId = try { mp?.spuTrack ?: -1 } catch (_: Throwable) { -1 }
        val names = tracks.map { t ->
            val mark = if (t.id == currentId) "✓ " else ""
            "$mark${t.name ?: "Legenda ${t.id}"}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Legendas")
            .setItems(names) { _, idx ->
                val chosen = tracks.getOrNull(idx) ?: return@setItems
                try {
                    mp?.setSpuTrack(chosen.id)
                    AppToast.show(this@MainActivity, "Legenda: ${chosen.name ?: chosen.id}", longDuration = false)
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
        AlertDialog.Builder(this)
            .setTitle("Proporção da Tela")
            .setItems(labels) { _, idx ->
                try {
                    mp.videoScale = scales[idx]
                    mp.updateVideoSurfaces()
                    AppToast.show(this@MainActivity, "Proporção: ${labels[idx]}", longDuration = false)
                } catch (_: Throwable) {
                }
            }
            .setNegativeButton("Voltar", null)
            .setOnDismissListener { if (isInstantFullscreen) hideFsOsd() }
            .show()
    }

    private fun enterInstantLiveFullscreen() {
        val ch = previewChannel ?: return
        if (isInstantFullscreen) return
        isInstantFullscreen = true
        fsOsdOpenedAtMs = android.os.SystemClock.elapsedRealtime()
        currentFocus?.clearFocus()

        binding.topHeaderBar.visibility = View.GONE
        hideSearchSuggestions()
        binding.categoriesPanel.visibility = View.GONE
        binding.streamsContainer.visibility = View.GONE
        binding.previewInfoContainer.visibility = View.GONE
        binding.mobileBottomNav.visibility = View.GONE
        binding.tvFooterHints.visibility = View.GONE
        binding.btnMobileCategory.visibility = View.GONE

        binding.previewPanel.layoutParams = binding.previewPanel.layoutParams.apply {
            width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
        }
        binding.previewPanel.setPadding(0, 0, 0, 0)
        binding.previewPanel.setBackgroundColor(android.graphics.Color.BLACK)

        binding.miniPlayerContainer.layoutParams = binding.miniPlayerContainer.layoutParams.apply {
            height = android.view.ViewGroup.LayoutParams.MATCH_PARENT
        }
        binding.miniPlayerContainer.keepScreenOn = true

        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )

        val cachedFsEpg = repo.getCachedEpg(ch.streamId, ch.name)
        updateFsOsdInfo(ch, cachedFsEpg)
        if (cachedFsEpg?.now == null) {
            lifecycleScope.launch {
                val freshEpg = repo.getShortEpgNowNext(creds, ch.streamId, ch.name)
                if (isInstantFullscreen && previewChannel?.streamId == ch.streamId && freshEpg.now != null) {
                    updateFsOsdInfo(ch, freshEpg)
                }
            }
        }
        showFsOsdTemporarily()
        binding.miniPlayerView.post {
            try {
                miniPlayer?.videoScale = VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
                miniPlayer?.updateVideoSurfaces()
            } catch (_: Throwable) {
            }
        }
    }

    private fun exitInstantLiveFullscreen(keepPlaying: Boolean = true) {
        if (!isInstantFullscreen) return
        isInstantFullscreen = false
        fsOsdHideJob?.cancel()
        fsZapJob?.cancel()
        closeMiniSideGuide()
        binding.miniFullscreenOsd.visibility = View.GONE

        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE

        binding.topHeaderBar.visibility = View.VISIBLE
        binding.streamsContainer.visibility = View.VISIBLE
        binding.previewInfoContainer.visibility = View.VISIBLE

        val pad = dpToPx(10)
        binding.previewPanel.layoutParams = binding.previewPanel.layoutParams.apply {
            width = dpToPx(320)
        }
        binding.previewPanel.setPadding(pad, pad, pad, pad)
        binding.previewPanel.setBackgroundColor(ThemeUtils.headerColor(this))

        binding.miniPlayerContainer.layoutParams = binding.miniPlayerContainer.layoutParams.apply {
            height = dpToPx(170)
        }
        binding.miniPlayerContainer.keepScreenOn = false

        applyModeLayout()

        if (keepPlaying) {
            binding.miniPlayerView.post {
                try {
                    miniPlayer?.videoScale = VlcMediaPlayer.ScaleType.SURFACE_BEST_FIT
                    miniPlayer?.updateVideoSurfaces()
                } catch (_: Throwable) {
                }
            }
        }

        fsExitedAtMs = android.os.SystemClock.elapsedRealtime()
        focusUpdateJob?.cancel()
        val activeCh = previewChannel
        if (activeCh != null) {
            focusedChannel = activeCh
            channelGuideAdapter.setActiveStream(activeCh.streamId)
            timelineEpgAdapter.setActiveStream(activeCh.streamId)
            updatePreviewPanelInfo(activeCh, repo.getCachedEpg(activeCh.streamId, activeCh.name))

            val pos = channelGuideAdapter.findPositionByStreamId(activeCh.streamId)
            if (pos >= 0) {
                (binding.rvStreams.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(pos, dpToPx(80))
                binding.rvStreams.post {
                    binding.rvStreams.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
                }
            } else {
                // Channel was switched from another category via Side Mini-Guide: align main list to its category
                val targetCat = currentCategories.firstOrNull { it.id == activeCh.categoryId }
                    ?: currentCategories.firstOrNull { it.id == "ALL" }
                if (targetCat != null && targetCat.id != selectedCategoryId) {
                    selectedCategoryId = targetCat.id
                    selectedCategoryName = targetCat.name
                    binding.btnMobileCategory.text = "Categoria: ${targetCat.name} ▾"
                    categoryAdapter.setSelected(targetCat.id)
                    resetAndLoadStreams()
                }
            }
        }
    }

    private fun updateFsOsdInfo(ch: StreamItem, epg: EpgNowNext?) {
        val pos = channelGuideAdapter.findPositionByStreamId(ch.streamId)
        binding.tvFsChannelNum.text = if (pos >= 0) String.format("%03d", pos + 1) else "TV"
        binding.tvFsChannelName.text = ch.name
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

    private fun openMiniSideGuide() {
        val liveCats = currentCategories.filter { it.type == StreamType.LIVE || it.id == "ALL" }
        val activeCatIdx = liveCats.indexOfFirst { it.id == selectedCategoryId }.coerceAtLeast(0)
        sideGuideCatIndex = activeCatIdx
        binding.miniSideGuide.visibility = View.VISIBLE
        loadMiniSideGuideCategory(
            catId = liveCats.getOrNull(sideGuideCatIndex)?.id ?: "ALL",
            catName = liveCats.getOrNull(sideGuideCatIndex)?.name ?: "Todos os Canais",
            debounceMs = 0L
        )
    }

    private fun closeMiniSideGuide() {
        sideGuideLoadJob?.cancel()
        miniSideGuideAdapter?.cancelPendingLoads()
        binding.miniSideGuide.visibility = View.GONE
    }

    private fun cycleSideGuideCategory(delta: Int) {
        val liveCats = currentCategories.filter { it.type == StreamType.LIVE || it.id == "ALL" }
        if (liveCats.isEmpty()) return
        sideGuideCatIndex = (sideGuideCatIndex + delta + liveCats.size) % liveCats.size
        val cat = liveCats[sideGuideCatIndex]
        loadMiniSideGuideCategory(cat.id, cat.name, debounceMs = 150L)
    }

    private fun loadMiniSideGuideCategory(catId: String, catName: String, debounceMs: Long = 0L) {
        binding.tvSideGuideCat.text = catName.uppercase()
        sideGuideLoadJob?.cancel()
        miniSideGuideAdapter?.cancelPendingLoads()
        sideGuideLoadJob = lifecycleScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val list = withContext(Dispatchers.IO) {
                db.getStreamsPaged(StreamType.LIVE, catId, "", false, shouldHideBlocked(), 250, 0, preferredAffiliates = prefs.getAllPreferredAffiliates(), qualityFilter = prefs.getLiveQualityFilter())
            }
            if (binding.miniSideGuide.visibility != View.VISIBLE) return@launch
            val activeId = previewChannel?.streamId.orEmpty()
            val adapter = miniSideGuideAdapter
            if (adapter == null) {
                val created = QuickChannelAdapter(
                    scope = lifecycleScope,
                    repo = repo,
                    creds = creds,
                    items = list,
                    activeId = activeId,
                    onPick = { picked ->
                        previewChannel = picked
                        focusedChannel = picked
                        channelGuideAdapter.setActiveStream(picked.streamId)
                        timelineEpgAdapter.setActiveStream(picked.streamId)
                        updatePreviewPanelInfo(picked, repo.getCachedEpg(picked.streamId, picked.name))
                        updateFsOsdInfo(picked, repo.getCachedEpg(picked.streamId, picked.name))
                        playInMiniPlayer(picked)
                        closeMiniSideGuide()
                        showFsOsdTemporarily()
                    },
                    onLongClickFav = { picked ->
                        lifecycleScope.launch(Dispatchers.IO) {
                            val nowFav = db.toggleFavorite(picked.streamId, picked.type)
                            withContext(Dispatchers.Main) {
                                AppToast.show(this@MainActivity, if (nowFav) "★ Adicionado aos Favoritos" else "Removido dos Favoritos", longDuration = false)
                            }
                        }
                    }
                )
                miniSideGuideAdapter = created
                binding.rvMiniSideGuide.adapter = created
            } else {
                adapter.updateItems(list, activeId)
            }
            val idx = list.indexOfFirst { it.streamId == activeId }.coerceAtLeast(0)
            val lm = binding.rvMiniSideGuide.layoutManager as? LinearLayoutManager
            lm?.scrollToPositionWithOffset(idx, 100)
            binding.rvMiniSideGuide.post {
                if (binding.miniSideGuide.visibility == View.VISIBLE) {
                    binding.rvMiniSideGuide.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus()
                }
            }
        }
    }

    private fun showFsOsdTemporarily() {
        val wasHidden = binding.miniFullscreenOsd.visibility != View.VISIBLE
        binding.miniFullscreenOsd.visibility = View.VISIBLE
        if (wasHidden) {
            fsOsdOpenedAtMs = android.os.SystemClock.elapsedRealtime()
        }
        fsOsdHideJob?.cancel()
        fsOsdHideJob = lifecycleScope.launch {
            delay(4500L)
            if (isInstantFullscreen) {
                binding.miniFullscreenOsd.visibility = View.GONE
                currentFocus?.clearFocus()
            }
        }
    }

    private fun hideFsOsd() {
        fsOsdHideJob?.cancel()
        binding.miniFullscreenOsd.visibility = View.GONE
        currentFocus?.clearFocus()
    }

    private fun zapInInstantFullscreen(next: Boolean) {
        val currentId = previewChannel?.streamId ?: return
        lifecycleScope.launch {
            val adj = withContext(Dispatchers.IO) {
                db.getAdjacentLiveStream(currentId, selectedCategoryId, next)
            } ?: return@launch
            previewChannel = adj
            focusedChannel = adj
            channelGuideAdapter.setActiveStream(adj.streamId)
            updatePreviewPanelInfo(adj, repo.getCachedEpg(adj.streamId, adj.name))
            updateFsOsdInfo(adj, repo.getCachedEpg(adj.streamId, adj.name))
            showFsOsdTemporarily()
            currentFocus?.clearFocus()

            fsZapJob?.cancel()
            val targetId = adj.streamId
            fsZapJob = lifecycleScope.launch {
                delay(260L)
                if (isInstantFullscreen && previewChannel?.streamId == targetId) {
                    playInMiniPlayer(adj)
                    val epg = repo.getShortEpgNowNext(creds, targetId, adj.name)
                    if (previewChannel?.streamId == targetId) {
                        updatePreviewPanelInfo(adj, epg)
                        updateFsOsdInfo(adj, epg)
                    }
                }
            }
        }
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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (VolumeHudHelper.handleKeyEvent(this, event)) return true
        if (isInstantFullscreen && event.action == KeyEvent.ACTION_UP &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) &&
            suppressNextCenterUp
        ) {
            suppressNextCenterUp = false
            return true
        }
        if (isInstantFullscreen && event.action == KeyEvent.ACTION_DOWN) {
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
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        miniSideGuideAdapter?.notifyKeyScroll()
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (currentFocus?.id != binding.btnSideCatPrev.id && currentFocus?.id != binding.btnSideCatNext.id) {
                            cycleSideGuideCategory(+1)
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (currentFocus?.id != binding.btnSideCatPrev.id && currentFocus?.id != binding.btnSideCatNext.id) {
                            cycleSideGuideCategory(-1)
                            return true
                        }
                    }
                }
                return super.dispatchKeyEvent(event)
            }

            val osdBtnFocused = currentFocus?.id == binding.btnFsFav.id ||
                currentFocus?.id == binding.btnFsAdvanced.id ||
                currentFocus?.id == binding.btnFsExit.id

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
                        lifecycleScope.launch {
                            val ch = withContext(Dispatchers.IO) { db.getStreamById(prevId, StreamType.LIVE) } ?: return@launch
                            previewChannel = ch
                            focusedChannel = ch
                            channelGuideAdapter.setActiveStream(ch.streamId)
                            updatePreviewPanelInfo(ch, repo.getCachedEpg(ch.streamId, ch.name))
                            updateFsOsdInfo(ch, repo.getCachedEpg(ch.streamId, ch.name))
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
        }
        return super.dispatchKeyEvent(event)
    }

    private fun openFullPlayer(item: StreamItem, forceAdvancedPlayer: Boolean = false) {
        if (item.type == StreamType.LIVE && !DeviceUtils.isCompactMobile(this) && !forceAdvancedPlayer) {
            openLiveChannelFullscreen(item)
            return
        }
        val mp = miniPlayer
        val vlc = miniLibVlc
        val doingHandoff = item.type == StreamType.LIVE && previewChannel?.streamId == item.streamId && mp != null && vlc != null
        if (doingHandoff) {
            try {
                mp!!.setEventListener(null)
            } catch (_: Throwable) {
            }
            miniPlayer = null
            miniLibVlc = null
            binding.tvMiniHint.visibility = View.VISIBLE
            (application as StreamXApp).stashLiveHandoff(vlc!!, mp!!, item.streamId)
        } else {
            releaseMiniPlayer()
        }

        val preferHls = prefs.isPreferHlsLive()
        val url = creds.buildStreamUrl(item, preferHls = preferHls)
        val fallbackUrl = if (item.type == StreamType.LIVE) {
            creds.buildStreamUrl(item, preferHls = !preferHls)
        } else ""

        val i = Intent(this, PlayerActivity::class.java).apply {
            putExtra("title", item.name)
            putExtra("url", url)
            putExtra("fallback_url", fallbackUrl)
            putExtra("stream_id", item.streamId)
            putExtra("stream_type", item.type)
            putExtra("category_id", selectedCategoryId)
            putExtra("category_name", selectedCategoryName)
        }
        startActivity(i)
        if (doingHandoff) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
