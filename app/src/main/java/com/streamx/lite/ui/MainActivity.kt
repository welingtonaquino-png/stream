package com.streamx.lite.ui

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.streamx.lite.BuildConfig
import com.streamx.lite.R
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.ArtworkFallbackResolver
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivityMainBinding
import com.streamx.lite.model.CategoryItem
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.ProfileEntry
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import com.streamx.lite.tv.TvLauncherChannelHelper
import com.streamx.lite.ui.main.LivePreviewController
import com.streamx.lite.ui.main.MainCatalogViewModel
import com.streamx.lite.ui.main.MainDialogsController
import com.streamx.lite.updater.AppUpdater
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
    private lateinit var vm: MainCatalogViewModel
    private lateinit var prefs: PrefsManager
    private lateinit var db: IptvDatabase
    private lateinit var repo: XtreamRepository
    private lateinit var artworkResolver: ArtworkFallbackResolver
    private lateinit var updater: AppUpdater
    private lateinit var creds: Credentials

    private lateinit var liveController: LivePreviewController
    private lateinit var dialogsController: MainDialogsController

    private lateinit var categoryAdapter: CategoryAdapter
    private lateinit var channelGuideAdapter: ChannelGuideAdapter
    private lateinit var posterGridAdapter: PosterGridAdapter
    private lateinit var continueShelfAdapter: PosterGridAdapter
    private lateinit var timelineEpgAdapter: TimelineEpgAdapter

    private var lastBackPressMs = 0L
    private var lastFocusBeforeMenu: View? = null
    private var consumedLongPressOk: Boolean = false
    private var mobileSplitActive: Boolean = false
    private var searchJob: Job? = null
    private var suggestionJob: Job? = null
    private var suppressSuggestionsOnce = false
    private var suppressSearchReloadOnce = false
    private var clockJob: Job? = null
    private var pendingDeepLinkUri: Uri? = null

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val scanned = result.contents?.trim().orEmpty()
        if (scanned.isNotBlank()) {
            dialogsController.handleQrScanResult(scanned)
        }
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeUtils.wrapContextWithFontScale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeviceUtils.applyOrientationForDevice(this)
        vm = ViewModelProvider(this)[MainCatalogViewModel::class.java]
        prefs = vm.prefs

        pendingDeepLinkUri = intent?.data?.takeIf {
            it.scheme == TvLauncherChannelHelper.DEEP_LINK_SCHEME &&
                it.host == TvLauncherChannelHelper.DEEP_LINK_HOST
        }
        pendingDeepLinkUri?.getQueryParameter("profile")?.takeIf { it.isNotBlank() }?.let { targetProfile ->
            if (targetProfile != prefs.getActiveProfileId()) {
                prefs.switchActiveProfile(targetProfile)
            }
        }

        val saved = prefs.getCredentials()
        if (saved == null) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        creds = saved
        val app = application as StreamXApp
        db = app.database
        repo = XtreamRepository(app.okHttpClient, db)
        artworkResolver = ArtworkFallbackResolver(app.imageOkHttpClient, db)
        updater = AppUpdater(this, app.okHttpClient)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyCurrentThemeVisuals()
        binding.tvVersion.text = "v${BuildConfig.VERSION_NAME}"

        initControllers()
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
                if (DeviceUtils.isCompactMobile(this@MainActivity) && mobileSplitActive) {
                    closeMobileSplitPlayer()
                    return
                }
                if (liveController.handleBackInFullscreen()) return
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    liveController.releaseMiniPlayer()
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
        dialogsController.checkAccountExpirationSilently()
        bootstrapCatalog()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val uri = intent.data ?: return
        if (uri.scheme == TvLauncherChannelHelper.DEEP_LINK_SCHEME &&
            uri.host == TvLauncherChannelHelper.DEEP_LINK_HOST
        ) {
            handleDeepLinkUri(uri)
        }
    }

    private fun initControllers() {
        liveController = LivePreviewController(
            activity = this,
            binding = binding,
            prefs = prefs,
            dbProvider = { db },
            repoProvider = { repo },
            credsProvider = { creds },
            host = object : LivePreviewController.Host {
                override fun getCurrentCategories(): List<CategoryItem> = vm.currentCategories
                override fun getSelectedCategoryId(): String = vm.selectedCategoryId
                override fun shouldHideBlocked(): Boolean = vm.shouldHideBlocked()
                override fun onActiveChannelUpdated(item: StreamItem) {
                    channelGuideAdapter.setActiveStream(item.streamId)
                    timelineEpgAdapter.setActiveStream(item.streamId)
                }

                override fun onExitFullscreenSyncList(activeChannel: StreamItem?) {
                    if (activeChannel == null) return
                    val pos = channelGuideAdapter.findPositionByStreamId(activeChannel.streamId)
                    if (pos >= 0) {
                        (binding.rvStreams.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(pos, dpToPx(80))
                        binding.rvStreams.post {
                            binding.rvStreams.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
                        }
                    } else {
                        val targetCat = vm.currentCategories.firstOrNull { it.id == activeChannel.categoryId }
                            ?: vm.currentCategories.firstOrNull { it.id == "ALL" }
                        if (targetCat != null && targetCat.id != vm.selectedCategoryId) {
                            vm.selectedCategoryId = targetCat.id
                            vm.selectedCategoryName = targetCat.name
                            binding.btnMobileCategory.text = "Categoria: ${targetCat.name} ▾"
                            categoryAdapter.setSelected(targetCat.id)
                            resetAndLoadStreams()
                        }
                    }
                }

                override fun onApplyModeLayout() = applyModeLayout()
                override fun onResetStreams(focusStreamId: String?) = resetAndLoadStreams(focusStreamId)
                override fun onOpenFullDayEpg(item: StreamItem) = dialogsController.showFullDayEpgDialog(item)
                override fun onOpenExternalFullPlayer(item: StreamItem) = openFullPlayer(item)
                override fun onFavoriteToggled(item: StreamItem, nowFav: Boolean) {
                    TvLauncherChannelHelper.syncAsync(applicationContext)
                }

                override fun findGuidePositionByStreamId(streamId: String): Int =
                    channelGuideAdapter.findPositionByStreamId(streamId)

                override fun onReloadCategoriesAndStreams() = loadCategoriesAndResetStreams()
            }
        )

        dialogsController = MainDialogsController(
            activity = this,
            prefs = prefs,
            updater = updater,
            dbProvider = { db },
            repoProvider = { repo },
            credsProvider = { creds },
            host = object : MainDialogsController.Host {
                override fun onReleaseMiniPlayer() = liveController.releaseMiniPlayer()
                override fun onThemeChanged() = applyCurrentThemeVisuals()
                override fun onFontScaleChanged() {
                    AppToast.show(this@MainActivity, "Fonte: ${ThemeUtils.fontScaleName(prefs.getFontScaleMode())}", longDuration = false)
                    recreate()
                }

                override fun onCredentialsUpdated(newCreds: Credentials, triggerSync: Boolean) {
                    prefs.saveCredentials(newCreds)
                    creds = newCreds
                    rebindActiveProfileAdapters()
                    if (triggerSync) {
                        runSync()
                    } else {
                        loadCategoriesAndResetStreams()
                    }
                }

                override fun onProfileSwitched(entry: ProfileEntry) {
                    creds = entry.credentials
                    vm.resetStateForProfileSwitch()
                    rebindActiveProfileAdapters()
                    bootstrapCatalog()
                }

                override fun onReloadCategoriesAndStreams(focusStreamId: String?) =
                    loadCategoriesAndResetStreams(focusStreamId = focusStreamId)

                override fun onResetStreamsOnly(focusStreamId: String?) =
                    resetAndLoadStreams(focusStreamId = focusStreamId)

                override fun onOpenChannelFullscreen(item: StreamItem) =
                    liveController.openLiveChannelFullscreen(item)

                override fun onParentalLockStateChanged(unlocked: Boolean) {
                    vm.parentalUnlocked = unlocked
                }

                override fun shouldHideBlocked(): Boolean = vm.shouldHideBlocked()
                override fun getPreviewStreamId(): String? = liveController.previewChannel?.streamId
                override fun onLaunchQrScanner(opts: ScanOptions) = qrScanLauncher.launch(opts)
            }
        )
    }

    private fun rebindActiveProfileAdapters() {
        val app = application as StreamXApp
        db = app.database
        repo = XtreamRepository(app.okHttpClient, db)
        artworkResolver = ArtworkFallbackResolver(app.imageOkHttpClient, db)
        liveController.previewChannel = null
        liveController.focusedChannel = null
        buildStreamAdapters()
        applyModeLayout()
        refreshMainMenuDrawerLabels()
        TvLauncherChannelHelper.syncAsync(applicationContext)
    }

    private fun bootstrapCatalog() {
        lifecycleScope.launch {
            val hasData = withContext(Dispatchers.IO) { db.hasData() }
            if (!hasData) {
                runSync()
                return@launch
            }

            val deepLink = pendingDeepLinkUri
            pendingDeepLinkUri = null
            if (deepLink != null) {
                loadCategoriesAndResetStreams()
                handleDeepLinkUri(deepLink)
                return@launch
            }

            val lastId = prefs.getLastLiveChannelId()
            val lastCh = if (lastId.isNotBlank()) {
                withContext(Dispatchers.IO) { db.getStreamById(lastId, StreamType.LIVE) }
            } else null

            if (lastCh != null) {
                liveController.fsExitedAtMs = SystemClock.elapsedRealtime()
                liveController.previewChannel = lastCh
                liveController.focusedChannel = lastCh
                channelGuideAdapter.setActiveStream(lastCh.streamId)
                timelineEpgAdapter.setActiveStream(lastCh.streamId)
                liveController.updatePreviewPanelInfo(lastCh, repo.getCachedEpg(lastCh.streamId, lastCh.name))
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
                    val silentRes = vm.syncCatalog(creds) {}
                    if (silentRes.isSuccess) {
                        prefs.setLastSyncMs(System.currentTimeMillis())
                        withContext(Dispatchers.Main) {
                            AppToast.show(this@MainActivity, "Lista atualizada em segundo plano.", longDuration = false)
                            loadCategoriesAndResetStreams(
                                preferredCategoryId = vm.selectedCategoryId.takeIf { it != "ALL" },
                                focusStreamId = liveController.previewChannel?.streamId
                            )
                        }
                    }
                }
            }

            TvLauncherChannelHelper.syncAsync(applicationContext)

            if (lastCh != null) {
                if (prefs.isAutoStartTv()) {
                    liveController.openLiveChannelFullscreen(lastCh)
                } else if (!DeviceUtils.isCompactMobile(this@MainActivity)) {
                    liveController.playInMiniPlayer(lastCh)
                    lifecycleScope.launch {
                        val epg = repo.getShortEpgNowNext(creds, lastCh.streamId, lastCh.name)
                        if (liveController.previewChannel?.streamId == lastCh.streamId) {
                            liveController.updatePreviewPanelInfo(lastCh, epg)
                        }
                    }
                }
            }
        }
    }

    private fun handleDeepLinkUri(uri: Uri) {
        val type = uri.getQueryParameter("type").orEmpty()
        val id = uri.getQueryParameter("id").orEmpty()
        if (id.isBlank() || type.isBlank()) return
        val fallbackItem = StreamItem(
            streamId = id,
            name = uri.getQueryParameter("title").orEmpty().ifBlank { "Stream" },
            type = type,
            categoryId = uri.getQueryParameter("cat").orEmpty().ifBlank { "ALL" },
            iconUrl = uri.getQueryParameter("icon").orEmpty(),
            containerExtension = uri.getQueryParameter("ext").orEmpty().ifBlank { "mp4" }
        )
        lifecycleScope.launch {
            val resolved = withContext(Dispatchers.IO) { db.getStreamById(id, type) } ?: fallbackItem
            openVodOrSeries(resolved)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyModeLayout()
    }

    override fun onResume() {
        super.onResume()
        if (vm.isPosterGridMode()) {
            resetAndLoadStreams()
        }
        if (DeviceUtils.isCompactMobile(this)) {
            if (mobileSplitActive && !liveController.isMiniPlayerActive()) {
                mobileSplitActive = false
                applyModeLayout()
            } else if (!mobileSplitActive) {
                liveController.releaseMiniPlayer()
            }
            return
        }
        val lastId = prefs.getLastLiveChannelId()
        if (!vm.isPosterGridMode() && lastId.isNotBlank()) {
            lifecycleScope.launch {
                val ch = withContext(Dispatchers.IO) { db.getStreamById(lastId, StreamType.LIVE) }
                if (ch != null) {
                    liveController.previewChannel = ch
                    liveController.focusedChannel = ch
                    channelGuideAdapter.setActiveStream(ch.streamId)
                    liveController.updatePreviewPanelInfo(ch, repo.getCachedEpg(ch.streamId, ch.name))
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
        liveController.releaseMiniPlayer()
    }

    override fun onStop() {
        super.onStop()
        liveController.releaseMiniPlayer()
    }

    override fun onDestroy() {
        clockJob?.cancel()
        searchJob?.cancel()
        suggestionJob?.cancel()
        liveController.cancelAllJobs()
        liveController.releaseMiniPlayer()
        dialogsController.dispose()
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
            onLongClick = { cat -> showCategoryOptionsDialog(cat) }
        )
        binding.rvCategories.layoutManager = createTvLinearLayoutManager(triggerPaging = false)
        binding.rvCategories.setHasFixedSize(true)
        binding.rvCategories.setItemViewCacheSize(16)
        binding.rvCategories.itemAnimator = null
        binding.rvCategories.adapter = categoryAdapter

        binding.rvStreams.setItemViewCacheSize(24)
        binding.rvStreams.itemAnimator = null

        binding.rvMiniSideGuide.layoutManager = createTvLinearLayoutManager(triggerPaging = false)
        binding.rvMiniSideGuide.setHasFixedSize(true)
        binding.rvMiniSideGuide.setItemViewCacheSize(20)
        binding.rvMiniSideGuide.itemAnimator = null

        binding.rvContinueShelf.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvContinueShelf.setItemViewCacheSize(12)
        binding.rvContinueShelf.itemAnimator = null

        buildStreamAdapters()

        binding.rvStreams.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || vm.isLoadingPage || vm.endReached) return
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

    private fun buildStreamAdapters() {
        channelGuideAdapter = ChannelGuideAdapter(
            scope = lifecycleScope,
            repo = repo,
            artworkResolver = artworkResolver,
            creds = creds,
            onFocusChannel = { item, epg -> liveController.onChannelFocused(item, epg) },
            onClickChannel = { item, epg ->
                liveController.focusedChannel = item
                if (item.type == StreamType.LIVE) {
                    if (DeviceUtils.isCompactMobile(this)) {
                        if (prefs.isMobileSplitPlayerEnabled()) {
                            if (mobileSplitActive && liveController.previewChannel?.streamId == item.streamId) {
                                openFullPlayer(item)
                            } else {
                                openInMobileSplitPlayer(item, epg)
                            }
                        } else {
                            openFullPlayer(item)
                        }
                    } else if (liveController.previewChannel?.streamId == item.streamId) {
                        liveController.openLiveChannelFullscreen(item)
                    } else {
                        liveController.previewChannel = item
                        channelGuideAdapter.setActiveStream(item.streamId)
                        liveController.updatePreviewPanelInfo(item, epg)
                        liveController.playInMiniPlayer(item)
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
                        if (liveController.previewChannel?.streamId == item.streamId) {
                            liveController.previewChannel = liveController.previewChannel?.copy(isFavorite = nowFav)
                            binding.btnPreviewFav.text = if (nowFav) "★" else "☆"
                        }
                        TvLauncherChannelHelper.syncAsync(applicationContext)
                    }
                }
            },
            onLongClickChannel = { item, pos -> showChannelOptionsDialog(item, pos) }
        )

        timelineEpgAdapter = TimelineEpgAdapter(
            scope = lifecycleScope,
            repo = repo,
            artworkResolver = artworkResolver,
            creds = creds,
            onFocusChannel = { item, epg -> liveController.onChannelFocused(item, epg) },
            onClickChannel = { item, epg ->
                liveController.focusedChannel = item
                if (DeviceUtils.isCompactMobile(this)) {
                    if (prefs.isMobileSplitPlayerEnabled()) {
                        if (mobileSplitActive && liveController.previewChannel?.streamId == item.streamId) {
                            openFullPlayer(item)
                        } else {
                            openInMobileSplitPlayer(item, epg)
                        }
                    } else {
                        openFullPlayer(item)
                    }
                } else if (liveController.previewChannel?.streamId == item.streamId) {
                    liveController.openLiveChannelFullscreen(item)
                } else {
                    liveController.previewChannel = item
                    channelGuideAdapter.setActiveStream(item.streamId)
                    timelineEpgAdapter.setActiveStream(item.streamId)
                    liveController.updatePreviewPanelInfo(item, epg)
                    liveController.playInMiniPlayer(item)
                }
            },
            onLongClickEpg = { item -> dialogsController.showFullDayEpgDialog(item) }
        )

        posterGridAdapter = PosterGridAdapter(
            scope = lifecycleScope,
            artworkResolver = artworkResolver,
            onClick = { item -> openVodOrSeries(item) },
            onToggleFavorite = { item, pos ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val nowFav = db.toggleFavorite(item.streamId, item.type)
                    withContext(Dispatchers.Main) {
                        posterGridAdapter.updateFavoriteAt(pos, nowFav)
                        TvLauncherChannelHelper.syncAsync(applicationContext)
                    }
                }
            },
            onFocusItem = { item ->
                val tag = if (item.type == StreamType.SERIES) "SÉRIE" else item.containerExtension.uppercase().ifBlank { "FILME" }
                binding.tvPosterFocusBar.text = "${item.name}  •  $tag"
            }
        )

        continueShelfAdapter = PosterGridAdapter(
            scope = lifecycleScope,
            artworkResolver = artworkResolver,
            onClick = { item -> openVodOrSeries(item) },
            onToggleFavorite = { item, pos ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val nowFav = db.toggleFavorite(item.streamId, item.type)
                    withContext(Dispatchers.Main) {
                        continueShelfAdapter.updateFavoriteAt(pos, nowFav)
                        TvLauncherChannelHelper.syncAsync(applicationContext)
                    }
                }
            },
            onFocusItem = { item ->
                val tag = if (item.type == StreamType.SERIES) "CONTINUAR SÉRIE" else "CONTINUAR FILME"
                binding.tvPosterFocusBar.text = "${item.name}  •  $tag"
            }
        ).apply { setHorizontalMode(true) }
        binding.rvContinueShelf.adapter = continueShelfAdapter
    }

    private fun createTvLinearLayoutManager(triggerPaging: Boolean): LinearLayoutManager {
        return object : LinearLayoutManager(this) {
            override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
                if (direction == View.FOCUS_DOWN) {
                    val itemView = findContainingItemView(focused) ?: return super.onInterceptFocusSearch(focused, direction)
                    val pos = getPosition(itemView)
                    if (pos != RecyclerView.NO_POSITION) {
                        if (triggerPaging && !vm.isLoadingPage && !vm.endReached && pos >= itemCount - 30) {
                            loadNextPage()
                        }
                        if (pos >= itemCount - 1) return focused
                        val nextView = findViewByPosition(pos + 1)
                        if (nextView != null) return nextView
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
                        if (!vm.isLoadingPage && !vm.endReached && pos >= itemCount - 30) {
                            loadNextPage()
                        }
                        val nextRowPos = pos + spans
                        if (nextRowPos >= itemCount) {
                            val lastRowStart = ((itemCount - 1) / spans) * spans
                            return if (pos >= lastRowStart) focused else (findViewByPosition(itemCount - 1) ?: focused)
                        }
                        val nextView = findViewByPosition(nextRowPos)
                        if (nextView != null) return nextView
                        scrollToPosition(nextRowPos)
                        return focused
                    }
                }
                return super.onInterceptFocusSearch(focused, direction)
            }
        }
    }

    private fun clearSearchQuietly() {
        if (vm.searchQuery.isNotEmpty() || binding.etSearch.text?.isNotEmpty() == true) {
            searchJob?.cancel()
            vm.searchQuery = ""
            suppressSearchReloadOnce = true
            suppressSuggestionsOnce = true
            binding.etSearch.setText("")
        }
        hideSearchSuggestions()
        hideSoftKeyboard()
    }

    private fun selectCategory(cat: CategoryItem) {
        val applySelection = {
            clearSearchQuietly()
            vm.selectedCategoryId = cat.id
            vm.selectedCategoryName = cat.name
            binding.btnMobileCategory.text = "Categoria: ${cat.name} ▾"
            categoryAdapter.setSelected(cat.id)
            refreshMobileCategoryChips()
            updateActiveCategoryHeader()
            resetAndLoadStreams()
        }
        if (cat.isLocked && prefs.hasParentalPin() && !vm.parentalUnlocked) {
            dialogsController.promptPin {
                vm.parentalUnlocked = true
                applySelection()
            }
        } else {
            applySelection()
        }
    }

    private fun applyModeLayout() {
        val gridMode = vm.isPosterGridMode()
        val compactMobile = DeviceUtils.isCompactMobile(this)
        val uniTvMode = prefs.getUiLayoutMode() == 1 && !compactMobile
        val uniTvLiveSplit = uniTvMode && !gridMode && !vm.guideMode
        val hideCats = vm.favoritesMode || vm.continueMode || vm.guideMode || uniTvLiveSplit

        val showMobileSplit = compactMobile && mobileSplitActive
        binding.categoriesPanel.visibility = if (hideCats || compactMobile) View.GONE else View.VISIBLE
        binding.btnMobileCategory.visibility = if (!vm.favoritesMode && !vm.continueMode && compactMobile) View.VISIBLE else View.GONE
        binding.previewPanel.visibility = if (showMobileSplit) View.VISIBLE else if (gridMode || compactMobile) View.GONE else View.VISIBLE
        binding.timelineHeaderRow.visibility = if (vm.guideMode && !compactMobile) View.VISIBLE else View.GONE
        binding.uniTvChannelListHeader.visibility = if (uniTvLiveSplit) View.VISIBLE else View.GONE
        binding.tvActiveCategoryHeader.visibility = if (uniTvLiveSplit) View.GONE else View.VISIBLE
        binding.tvFooterHints.visibility = if (compactMobile || liveController.isInstantFullscreen) View.GONE else View.VISIBLE
        binding.tvPosterFocusBar.visibility = if (gridMode && !compactMobile) View.VISIBLE else View.GONE
        binding.tvFooterHints.text = when {
            vm.guideMode -> "OK: Assistir / Tela Cheia   •   ▲▼: Canais   •   Segurar OK: Lembrete / Replay ↺   •   ⚙ Config"
            gridMode -> "OK: Detalhes / Assistir   •   ▲▼◀▶: Navegar   •   ★: Favoritar   •   ⚙ Config"
            uniTvLiveSplit -> "OK: Assistir / Tela Cheia   •   Segurar OK: Remover Canal / Categoria   •   Menu: Opções   •   ⚙ Config"
            else -> "OK: Prévia / Tela Cheia   •   ▲▼: Canais   •   ◀: Categorias   •   Segurar OK: Fixar Categoria"
        }

        // Authentic UniTV uses top horizontal tabs (not a left vertical rail)
        binding.uniTvRail.visibility = View.GONE
        binding.rvCategories.nextFocusLeftId = View.NO_ID
        binding.mobileBottomNav.visibility = if (compactMobile) View.VISIBLE else View.GONE
        val topTabVis = if (compactMobile) View.GONE else View.VISIBLE

        if (!liveController.isInstantFullscreen) {
            val dp = resources.displayMetrics.density
            val streamsLp = binding.streamsContainer.layoutParams as? android.widget.LinearLayout.LayoutParams
            val previewLp = binding.previewPanel.layoutParams as? android.widget.LinearLayout.LayoutParams
            val miniLp = binding.miniPlayerContainer.layoutParams as? android.widget.LinearLayout.LayoutParams
            val infoLp = binding.previewInfoContainer.layoutParams as? android.widget.LinearLayout.LayoutParams
            if (compactMobile) {
                binding.mainWorkspace.orientation = android.widget.LinearLayout.VERTICAL
                if (showMobileSplit) {
                    if (binding.mainWorkspace.indexOfChild(binding.previewPanel) != 0) {
                        binding.mainWorkspace.removeView(binding.previewPanel)
                        binding.mainWorkspace.addView(binding.previewPanel, 0)
                    }
                    val targetH = (resources.displayMetrics.widthPixels * 9 / 16)
                        .coerceIn((185 * dp).toInt(), (resources.displayMetrics.heightPixels * 0.40f).toInt())
                    previewLp?.let {
                        it.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
                        it.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                        it.weight = 0f
                        binding.previewPanel.layoutParams = it
                    }
                    binding.previewPanel.setPadding(0, 0, 0, 0)
                    miniLp?.let {
                        it.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
                        it.height = targetH
                        it.weight = 0f
                        binding.miniPlayerContainer.layoutParams = it
                    }
                    binding.previewInfoContainer.visibility = View.GONE
                } else {
                    binding.previewInfoContainer.visibility = View.VISIBLE
                }
                streamsLp?.let {
                    it.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
                    it.height = 0
                    it.weight = 1f
                    binding.streamsContainer.layoutParams = it
                }
            } else {
                binding.mainWorkspace.orientation = android.widget.LinearLayout.HORIZONTAL
                binding.previewInfoContainer.visibility = View.VISIBLE
                if (uniTvLiveSplit) {
                streamsLp?.let {
                    it.width = (370 * dp).toInt()
                    it.weight = 0f
                    binding.streamsContainer.layoutParams = it
                }
                previewLp?.let {
                    it.width = 0
                    it.weight = 1f
                    binding.previewPanel.layoutParams = it
                }
                binding.previewPanel.setPadding((12 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
                miniLp?.let {
                    it.height = 0
                    it.weight = 1f
                    binding.miniPlayerContainer.layoutParams = it
                }
                infoLp?.let {
                    it.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    it.weight = 0f
                    binding.previewInfoContainer.layoutParams = it
                }
                binding.tvPreviewDesc.visibility = View.GONE
            } else {
                streamsLp?.let {
                    it.width = 0
                    it.weight = 1f
                    binding.streamsContainer.layoutParams = it
                }
                previewLp?.let {
                    it.width = (324 * dp).toInt()
                    it.weight = 0f
                    binding.previewPanel.layoutParams = it
                }
                binding.previewPanel.setPadding((10 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
                miniLp?.let {
                    it.height = (174 * dp).toInt()
                    it.weight = 0f
                    binding.miniPlayerContainer.layoutParams = it
                }
                infoLp?.let {
                    it.height = 0
                    it.weight = 1f
                    binding.previewInfoContainer.layoutParams = it
                }
                binding.tvPreviewDesc.visibility = View.VISIBLE
            }
            }
        }
        binding.tabLive.visibility = topTabVis
        binding.tabGuide.visibility = topTabVis
        binding.tabVod.visibility = topTabVis
        binding.tabSeries.visibility = topTabVis
        binding.tabFavorites.visibility = topTabVis
        binding.tabContinue.visibility = topTabVis

        val showSort = !vm.favoritesMode && !vm.continueMode && !vm.guideMode &&
            (vm.currentType == StreamType.VOD || vm.currentType == StreamType.SERIES)
        binding.btnSort.visibility = if (showSort) View.VISIBLE else View.GONE
        binding.btnRecentChannels.visibility = View.GONE
        val showQuality = !vm.favoritesMode && !vm.continueMode && vm.currentType == StreamType.LIVE
        binding.btnQualityFilter.visibility = View.GONE
        binding.btnQualityFilter.text = qualityFilterShortLabel(prefs.getLiveQualityFilter())
        binding.liveQualityChipsBar.visibility = if (showQuality && !vm.guideMode && !uniTvLiveSplit) View.VISIBLE else View.GONE
        binding.tvMiniFsIcon.visibility = if ((uniTvLiveSplit || showMobileSplit) && !liveController.isInstantFullscreen) View.VISIBLE else View.GONE
        binding.tvMiniCloseIcon.visibility = if (showMobileSplit && !liveController.isInstantFullscreen) View.VISIBLE else View.GONE
        syncLiveQualityChips(prefs.getLiveQualityFilter())
        binding.btnSort.text = if (prefs.isSortAlphabetical()) "Ordem: A–Z" else "Ordem: Padrão"
        if (!gridMode || vm.continueMode) {
            binding.continueWatchingShelf.visibility = View.GONE
        }
        MotionUtils.fadeInSoft(binding.rvStreams, 170L, fromAlpha = 0.3f)

        binding.mobileCategoryChipsScroll.visibility =
            if (!vm.favoritesMode && !vm.continueMode && compactMobile && vm.currentCategories.size > 1) View.VISIBLE else View.GONE

        binding.rvStreams.recycledViewPool.clear()
        if (gridMode) {
            liveController.releaseMiniPlayer()
            val spans = when {
                compactMobile -> 2
                !DeviceUtils.isTv(this) -> if (uniTvMode) 4 else 3
                else -> if (uniTvMode) 5 else 4
            }
            binding.rvStreams.adapter = null
            binding.rvStreams.layoutManager = createTvGridLayoutManager(spans)
            binding.rvStreams.adapter = posterGridAdapter
        } else if (vm.guideMode) {
            if (compactMobile) liveController.releaseMiniPlayer()
            binding.rvStreams.adapter = null
            binding.rvStreams.layoutManager = createTvLinearLayoutManager(triggerPaging = true)
            binding.rvStreams.adapter = timelineEpgAdapter
        } else {
            if (compactMobile) liveController.releaseMiniPlayer()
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
        val isUniTv = prefs.getUiLayoutMode() == 1 || prefs.getAppTheme() == ThemeUtils.THEME_UNITV
        binding.previewInfoContainer.setBackgroundColor(if (isUniTv) android.graphics.Color.parseColor("#CC0C0D0F") else header)
        binding.tvPreviewNowTitle.setTextColor(if (isUniTv) android.graphics.Color.parseColor("#E51923") else accent)
        binding.tvFooterHints.setBackgroundColor(header)
        binding.syncBanner.setBackgroundColor(surface)
        binding.searchSuggestionsScroll.setBackgroundColor(header)
        binding.miniFullscreenOsd.setBackgroundColor(osd)
        binding.miniSideGuide.setBackgroundColor(osd)

        binding.tvBrandName.setTextColor(accent)
        binding.tvContinueShelfTitle.setTextColor(accent)
        binding.tvPreviewChannel.setTextColor(accent)
        binding.tvSideGuideCat.setTextColor(accent)
        binding.tvFsChannelNum.setTextColor(accent)

        binding.tvTimelineNowPill.background = ThemeUtils.makePillDrawable(this, ThemeUtils.accentFillColor(this), accent, 6f)
        binding.etSearch.background = ThemeUtils.makeFocusableButtonBackground(this, isAccent = false, radiusDp = 8f)
        binding.btnMobileCategory.background = ThemeUtils.makeFocusableButtonBackground(this, isAccent = false, radiusDp = 8f)
        ThemeUtils.styleAccentButton(this, binding.btnPreviewFullscreen)
        binding.btnPreviewEpg24h.background = ThemeUtils.makeFocusableButtonBackground(this, isAccent = false, radiusDp = 8f)
        binding.btnPreviewFav.background = ThemeUtils.makeFocusableButtonBackground(this, isAccent = false, radiusDp = 8f)
        binding.btnSettings.background = ThemeUtils.makeFocusableButtonBackground(this, isAccent = false, radiusDp = 8f)
        binding.btnSort.background = ThemeUtils.makeFocusableButtonBackground(this, isAccent = false, radiusDp = 8f)
        binding.btnQualityFilter.background = ThemeUtils.makeFocusableButtonBackground(this, isAccent = false, radiusDp = 8f)
        binding.btnUniTvCatPrev.background = ThemeUtils.makeTabBackground(this, 6f)
        binding.tvUniTvListTitle.background = ThemeUtils.makeTabBackground(this, 6f)
        binding.btnUniTvCatNext.background = ThemeUtils.makeTabBackground(this, 6f)

        ThemeUtils.tintProgressBar(this, binding.progressPreviewEpg)
        ThemeUtils.tintProgressBar(this, binding.progressFsEpg)

        binding.uniTvRail.setBackgroundColor(header)
        binding.uniTvChannelListHeader.background = ThemeUtils.makeUniTvListHeaderDrawable(this)
        val tabs = listOf(
            binding.tabLive, binding.tabGuide, binding.tabVod,
            binding.tabSeries, binding.tabFavorites, binding.tabContinue
        )
        for (tab in tabs) {
            tab.background = ThemeUtils.makeTabBackground(this, 8f)
        }
        val railItems = listOf(
            binding.railLive, binding.railVod, binding.railSeries,
            binding.railGuide, binding.railFavs, binding.railContinue,
            binding.railSearch, binding.railSettings
        )
        for (item in railItems) {
            item.background = ThemeUtils.makeTabBackground(this, 10f)
        }
        if (::liveController.isInitialized && ::channelGuideAdapter.isInitialized) {
            applyModeLayout()
        }
        refreshTabAccentColors()
    }

    private fun refreshTabAccentColors() {
        val accent = ThemeUtils.accentColor(this)
        val muted = ContextCompat.getColor(this, R.color.text_secondary)
        val primary = ContextCompat.getColor(this, R.color.text_primary)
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
            tab.setTextColor(if (tab.isSelected) Color.WHITE else primary)
        }
        val railPairs = listOf(
            binding.railLive to binding.tabLive.isSelected,
            binding.railVod to binding.tabVod.isSelected,
            binding.railSeries to binding.tabSeries.isSelected,
            binding.railGuide to binding.tabGuide.isSelected,
            binding.railFavs to binding.tabFavorites.isSelected,
            binding.railContinue to binding.tabContinue.isSelected
        )
        for ((railView, active) in railPairs) {
            railView.isSelected = active
            railView.setTextColor(if (active) Color.WHITE else muted)
        }
        binding.railSearch.setTextColor(muted)
        binding.railSettings.setTextColor(muted)
    }

    private fun setupTabs() {
        fun updateTabUi() {
            binding.tabLive.isSelected = !vm.favoritesMode && !vm.continueMode && !vm.guideMode && vm.currentType == StreamType.LIVE
            binding.tabGuide.isSelected = vm.guideMode
            binding.tabVod.isSelected = !vm.favoritesMode && !vm.continueMode && !vm.guideMode && vm.currentType == StreamType.VOD
            binding.tabSeries.isSelected = !vm.favoritesMode && !vm.continueMode && !vm.guideMode && vm.currentType == StreamType.SERIES
            binding.tabFavorites.isSelected = vm.favoritesMode
            binding.tabContinue.isSelected = vm.continueMode
            applyModeLayout()
            refreshTabAccentColors()
        }

        val selectLive = {
            vm.favoritesMode = false; vm.continueMode = false; vm.guideMode = false; vm.currentType = StreamType.LIVE
            updateTabUi(); loadCategoriesAndResetStreams()
        }
        val selectGuide = {
            vm.favoritesMode = false; vm.continueMode = false; vm.guideMode = true; vm.currentType = StreamType.LIVE
            updateTabUi(); loadCategoriesAndResetStreams()
        }
        val selectVod = {
            vm.favoritesMode = false; vm.continueMode = false; vm.guideMode = false; vm.currentType = StreamType.VOD
            updateTabUi(); loadCategoriesAndResetStreams()
        }
        val selectSeries = {
            vm.favoritesMode = false; vm.continueMode = false; vm.guideMode = false; vm.currentType = StreamType.SERIES
            updateTabUi(); loadCategoriesAndResetStreams()
        }
        val selectFavs = {
            vm.favoritesMode = true; vm.continueMode = false; vm.guideMode = false
            updateTabUi(); resetAndLoadStreams()
        }
        val selectContinue = {
            vm.favoritesMode = false; vm.continueMode = true; vm.guideMode = false
            updateTabUi(); resetAndLoadStreams()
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

        binding.railLive.setOnClickListener { selectLive() }
        binding.railGuide.setOnClickListener { selectGuide() }
        binding.railVod.setOnClickListener { selectVod() }
        binding.railSeries.setOnClickListener { selectSeries() }
        binding.railFavs.setOnClickListener { selectFavs() }
        binding.railContinue.setOnClickListener { selectContinue() }
        binding.railSearch.setOnClickListener { openTvSearchOverlay() }
        binding.railSettings.setOnClickListener { showQuickMainMenuDialog() }

        updateTabUi()
    }

    private fun openTvSearchOverlay(initialScope: String? = null) {
        hideSoftKeyboard()
        TvSearchDialog(
            activity = this,
            db = db,
            prefs = prefs,
            artworkResolver = artworkResolver,
            hideBlocked = vm.shouldHideBlocked(),
            initialQuery = binding.etSearch.text?.toString().orEmpty(),
            initialTypeFilter = initialScope
        ) { picked ->
            when (picked.type) {
                StreamType.LIVE -> liveController.openLiveChannelFullscreen(picked)
                StreamType.VOD -> openMovieDetail(picked)
                else -> openVodOrSeries(picked)
            }
        }.show()
    }

    private fun setupSearch() {
        if (!DeviceUtils.isCompactMobile(this)) {
            binding.etSearch.showSoftInputOnFocus = false
            binding.etSearch.setOnClickListener {
                openTvSearchOverlay(if (vm.globalSearchMode) null else vm.currentType)
            }
            binding.etSearch.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                ) {
                    openTvSearchOverlay(if (vm.globalSearchMode) null else vm.currentType)
                    return@setOnKeyListener true
                }
                false
            }
        }
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                vm.searchQuery = s?.toString().orEmpty()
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
                    refreshSearchSuggestions(vm.searchQuery)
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
        if (q.length < 2 || liveController.isInstantFullscreen) {
            hideSearchSuggestions()
            return
        }
        val typeFilter = if (vm.globalSearchMode) null else vm.currentType
        suggestionJob = lifecycleScope.launch {
            delay(180L)
            val suggestions = withContext(Dispatchers.IO) {
                db.getSearchSuggestions(q, typeFilter, vm.shouldHideBlocked(), limit = 10)
            }
            if (liveController.isInstantFullscreen || vm.searchQuery.trim() != q || suggestions.isEmpty()) {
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
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dpToPx(240)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(padH, 0, padH, 0)
                setBackgroundResource(R.drawable.bg_suggestion_chip)
                isFocusable = true
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, chipH).apply {
                    setMargins(0, 0, marginEnd, 0)
                }
                setOnClickListener { onClick() }
            }
        }

        container.addView(
            makeChip("✕ Limpar", ContextCompat.getColor(this, R.color.live_red)) {
                suppressSuggestionsOnce = true
                binding.etSearch.setText("")
                hideSearchSuggestions()
                hideSoftKeyboard()
            }
        )

        val primaryColor = ContextCompat.getColor(this, R.color.text_primary)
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
                    vm.searchQuery = title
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
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    private fun setupActions() {
        val focusPopViews = listOf(
            binding.btnPreviewFullscreen,
            binding.btnPreviewEpg24h,
            binding.btnPreviewFav,
            binding.btnSettings,
            binding.btnSort,
            binding.btnUniTvCatPrev,
            binding.tvUniTvListTitle,
            binding.btnUniTvCatNext
        )
        for (v in focusPopViews) {
            v.setOnFocusChangeListener { view, hasFocus ->
                val sc = if (hasFocus) 1.06f else 1.0f
                view.animate().scaleX(sc).scaleY(sc).setDuration(110L).start()
                view.elevation = if (hasFocus) 8f else 0f
            }
        }
        binding.miniPlayerContainer.setOnFocusChangeListener { view, hasFocus ->
            if (liveController.isInstantFullscreen) return@setOnFocusChangeListener
            if (hasFocus) {
                val d = resources.displayMetrics.density
                val ring = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = 8f * d
                    setColor(android.graphics.Color.BLACK)
                    setStroke((3f * d).toInt().coerceAtLeast(3), ThemeUtils.accentColor(this@MainActivity))
                }
                view.background = ring
                view.setPadding((3 * d).toInt(), (3 * d).toInt(), (3 * d).toInt(), (3 * d).toInt())
            } else {
                view.setBackgroundResource(R.drawable.bg_mini_player_frame)
                view.setPadding(0, 0, 0, 0)
            }
        }
        binding.tvMiniFsIcon.setOnClickListener {
            val ch = liveController.previewChannel ?: liveController.focusedChannel ?: return@setOnClickListener
            if (DeviceUtils.isCompactMobile(this)) {
                openFullPlayer(ch)
            } else if (ch.type == StreamType.LIVE) {
                liveController.openLiveChannelFullscreen(ch)
            }
        }
        binding.tvMiniCloseIcon.setOnClickListener {
            closeMobileSplitPlayer()
        }
        binding.tvUniTvListTitle.setOnClickListener {
            binding.btnMobileCategory.performClick()
        }
        binding.tvUniTvListTitle.setOnLongClickListener {
            val currentCat = vm.currentCategories.firstOrNull { it.id == vm.selectedCategoryId }
            if (currentCat != null && currentCat.id != "ALL") {
                showCategoryOptionsDialog(currentCat)
            } else {
                showBulkRemoveCategoriesDialog()
            }
            true
        }
        binding.btnUniTvCatPrev.setOnClickListener { cycleUniTvCategory(-1) }
        binding.btnUniTvCatNext.setOnClickListener { cycleUniTvCategory(+1) }
        binding.btnMobileCategory.setOnClickListener {
            if (vm.currentCategories.isEmpty()) return@setOnClickListener
            val catLabels = vm.currentCategories.map { c ->
                val lock = if (c.isLocked) "🔒 " else ""
                val cnt = if (c.count > 0) " (${c.count})" else ""
                "$lock${c.name}$cnt"
            }
            val names = (listOf("🗑 Remover / Gerenciar categorias...") + catLabels).toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Selecionar Categoria")
                .setItems(names) { _, which ->
                    if (which == 0) {
                        showBulkRemoveCategoriesDialog()
                    } else {
                        vm.currentCategories.getOrNull(which - 1)?.let { selectCategory(it) }
                    }
                }
                .setNegativeButton("Fechar", null)
                .show()
        }
        binding.btnGlobalSearch.setOnClickListener {
            if (!DeviceUtils.isCompactMobile(this)) {
                openTvSearchOverlay(initialScope = null)
                return@setOnClickListener
            }
            vm.globalSearchMode = !vm.globalSearchMode
            binding.btnGlobalSearch.isSelected = vm.globalSearchMode
            binding.etSearch.hint = if (vm.globalSearchMode) "Buscar em TUDO (TV, Filmes, Séries)..." else getString(R.string.search_hint)
            if (vm.searchQuery.isNotBlank()) {
                resetAndLoadStreams()
            } else {
                val msg = if (vm.globalSearchMode) "Busca Global ativada (TV + Filmes + Séries)." else "Busca apenas na aba atual."
                AppToast.show(this, msg, longDuration = false)
            }
        }
        binding.btnRecentChannels.setOnClickListener { dialogsController.showRecentChannelsDialog() }
        binding.btnSort.setOnClickListener {
            val nextAlpha = !prefs.isSortAlphabetical()
            prefs.setSortAlphabetical(nextAlpha)
            binding.btnSort.text = if (nextAlpha) "Ordem: A–Z" else "Ordem: Padrão"
            resetAndLoadStreams()
        }
        binding.btnSync.setOnClickListener { runSync() }
        binding.btnQualityFilter.setOnClickListener { showLiveQualityFilterDialog() }
        binding.chipLiveFavs.setOnClickListener { binding.tabFavorites.performClick() }
        binding.chipLiveRecents.setOnClickListener { dialogsController.showRecentChannelsDialog() }
        binding.chipQualAll.setOnClickListener { applyLiveQualityFilter(0) }
        binding.chipQualBest.setOnClickListener { applyLiveQualityFilter(1) }
        binding.chipQual4k.setOnClickListener { applyLiveQualityFilter(2) }
        binding.chipQualFhd.setOnClickListener { applyLiveQualityFilter(3) }
        binding.chipQualHd.setOnClickListener { applyLiveQualityFilter(4) }
        binding.chipQualSd.setOnClickListener { applyLiveQualityFilter(5) }

        binding.btnCloseMainMenu.setOnClickListener { closeMainMenuDrawer() }
        binding.menuItemTheme.setOnClickListener {
            val next = when (prefs.getAppTheme()) {
                ThemeUtils.THEME_UNITV -> ThemeUtils.THEME_SKY
                ThemeUtils.THEME_SKY -> ThemeUtils.THEME_CINEMA_DARK
                ThemeUtils.THEME_CINEMA_DARK -> ThemeUtils.THEME_AMOLED
                ThemeUtils.THEME_AMOLED -> ThemeUtils.THEME_CINEMA
                else -> ThemeUtils.THEME_UNITV
            }
            prefs.setAppTheme(next)
            applyCurrentThemeVisuals()
            refreshMainMenuDrawerLabels()
            AppToast.show(this, "Tema: ${ThemeUtils.themeName(next)}", longDuration = false)
        }
        binding.menuItemQuality.setOnClickListener {
            closeMainMenuDrawer()
            showLiveQualityFilterDialog()
        }
        binding.menuItemRemoveCategories.setOnClickListener {
            closeMainMenuDrawer()
            showBulkRemoveCategoriesDialog()
        }
        binding.menuItemRemoveChannel.setOnClickListener {
            closeMainMenuDrawer()
            val target = liveController.focusedChannel ?: liveController.previewChannel
            if (target == null) {
                AppToast.show(this, "Selecione um canal primeiro.", longDuration = false)
                return@setOnClickListener
            }
            val pos = channelGuideAdapter.findPositionByStreamId(target.streamId)
            AlertDialog.Builder(this)
                .setTitle("Remover canal?")
                .setMessage("Remover '${target.name}' da lista? (Você pode restaurar em ⚙ Config → Reexibir Canais Ocultos)")
                .setPositiveButton("Remover") { _, _ ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        db.setStreamHidden(target.streamId, target.type, true)
                        withContext(Dispatchers.Main) {
                            if (pos >= 0) channelGuideAdapter.removeAt(pos) else resetAndLoadStreams()
                            AppToast.show(this@MainActivity, "Canal '${target.name}' removido.", longDuration = false)
                        }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }
        binding.menuItemRecents.setOnClickListener {
            closeMainMenuDrawer()
            dialogsController.showRecentChannelsDialog()
        }
        binding.menuItemGlobalSearch.setOnClickListener {
            vm.globalSearchMode = !vm.globalSearchMode
            binding.btnGlobalSearch.isSelected = vm.globalSearchMode
            refreshMainMenuDrawerLabels()
            AppToast.show(this, if (vm.globalSearchMode) "Busca Global ativada (TV + Filmes + Séries)" else "Busca na aba atual", longDuration = false)
            if (vm.searchQuery.isNotBlank()) resetAndLoadStreams()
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
            dialogsController.showSettingsDialog()
        }
        binding.menuItemLogout.setOnClickListener {
            closeMainMenuDrawer()
            binding.btnLogout.performClick()
        }
        binding.btnSettings.setOnClickListener { showQuickMainMenuDialog() }
        binding.btnUpdate.setOnClickListener {
            updater.checkForUpdate(lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = false)
        }
        binding.btnLogout.setOnClickListener {
            liveController.releaseMiniPlayer()
            lifecycleScope.launch(Dispatchers.IO) { db.clearCatalog() }
            prefs.clearCredentials()
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
        }

        binding.miniPlayerContainer.setOnClickListener { liveController.onMiniContainerClicked() }
        binding.btnPreviewFullscreen.setOnClickListener {
            val ch = liveController.previewChannel ?: liveController.focusedChannel ?: return@setOnClickListener
            if (ch.type == StreamType.LIVE) liveController.openLiveChannelFullscreen(ch) else openFullPlayer(ch)
        }
        binding.btnFsExit.setOnClickListener { liveController.onFsExitClicked() }
        binding.btnSideCatPrev.setOnClickListener { liveController.cycleSideGuideCategory(-1) }
        binding.btnSideCatNext.setOnClickListener { liveController.cycleSideGuideCategory(+1) }
        binding.btnFsAdvanced.setOnClickListener { liveController.onFsAdvancedClicked() }
        binding.btnFsFav.setOnClickListener { liveController.onFsFavClicked() }
        binding.btnPreviewEpg24h.setOnClickListener {
            val ch = liveController.focusedChannel ?: liveController.previewChannel ?: return@setOnClickListener
            if (ch.type == StreamType.LIVE) dialogsController.showFullDayEpgDialog(ch)
        }
        binding.btnPreviewFav.setOnClickListener {
            val ch = liveController.focusedChannel ?: liveController.previewChannel ?: return@setOnClickListener
            lifecycleScope.launch(Dispatchers.IO) {
                val nowFav = db.toggleFavorite(ch.streamId, ch.type)
                withContext(Dispatchers.Main) {
                    if (liveController.previewChannel?.streamId == ch.streamId) {
                        liveController.previewChannel = ch.copy(isFavorite = nowFav)
                    }
                    if (liveController.focusedChannel?.streamId == ch.streamId) {
                        liveController.focusedChannel = ch.copy(isFavorite = nowFav)
                    }
                    binding.btnPreviewFav.text = if (nowFav) "★" else "☆"
                    TvLauncherChannelHelper.syncAsync(applicationContext)
                }
            }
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
        AppToast.show(this, "Filtro: ${qualityFilterShortLabel(mode)}", longDuration = false)
        MotionUtils.fadeInSoft(binding.rvStreams, 160L, fromAlpha = 0.25f)
        resetAndLoadStreams()
    }

    private fun showCategoryOptionsDialog(cat: CategoryItem) {
        if (cat.id == "ALL") {
            showBulkRemoveCategoriesDialog()
            return
        }
        val pinLabel = if (cat.isPinned) "Desafixar do topo" else "Fixar no topo 📌"
        val actions = arrayOf(pinLabel, "🗑 Remover / Ocultar categoria", "📋 Remover várias categorias...")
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
                                AppToast.show(this@MainActivity, "'${cat.name}' removida. (Restaure em ⚙ Config)", longDuration = false)
                                loadCategoriesAndResetStreams()
                            }
                        }
                    }
                    2 -> showBulkRemoveCategoriesDialog()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showBulkRemoveCategoriesDialog() {
        val removable = vm.currentCategories.filter { it.id != "ALL" }
        if (removable.isEmpty()) {
            AppToast.show(this, "Nenhuma categoria disponível para remover.", longDuration = false)
            return
        }
        val labels = removable.map { CategoryAdapter.cleanCategoryDisplayName(it.name) }.toTypedArray()
        val checked = BooleanArray(removable.size) { false }
        AlertDialog.Builder(this)
            .setTitle("Remover Categorias")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Remover selecionadas") { _, _ ->
                val toHide = removable.filterIndexed { idx, _ -> checked[idx] }
                if (toHide.isEmpty()) return@setPositiveButton
                lifecycleScope.launch(Dispatchers.IO) {
                    for (cat in toHide) {
                        db.setCategoryHidden(cat.id, cat.type, true)
                    }
                    withContext(Dispatchers.Main) {
                        AppToast.show(this@MainActivity, "${toHide.size} categoria(s) removida(s). (Restaure em ⚙ Config)", longDuration = false)
                        loadCategoriesAndResetStreams()
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showChannelOptionsDialog(item: StreamItem, pos: Int) {
        val favLabel = if (item.isFavorite) "☆ Remover dos Favoritos" else "★ Adicionar aos Favoritos"
        val actions = if (item.type == StreamType.LIVE) {
            arrayOf(favLabel, "📺 Programação 24h (EPG)", "🗑 Remover / Ocultar canal")
        } else {
            arrayOf(favLabel, "🗑 Remover / Ocultar item")
        }
        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setItems(actions) { _, which ->
                when {
                    which == 0 -> {
                        lifecycleScope.launch(Dispatchers.IO) {
                            val nowFav = db.toggleFavorite(item.streamId, item.type)
                            withContext(Dispatchers.Main) {
                                channelGuideAdapter.updateFavoriteAt(pos, nowFav)
                                if (liveController.previewChannel?.streamId == item.streamId) {
                                    liveController.previewChannel = liveController.previewChannel?.copy(isFavorite = nowFav)
                                    binding.btnPreviewFav.text = if (nowFav) "★" else "☆"
                                }
                                TvLauncherChannelHelper.syncAsync(applicationContext)
                            }
                        }
                    }
                    item.type == StreamType.LIVE && which == 1 -> {
                        dialogsController.showFullDayEpgDialog(item)
                    }
                    else -> {
                        lifecycleScope.launch(Dispatchers.IO) {
                            db.setStreamHidden(item.streamId, item.type, true)
                            withContext(Dispatchers.Main) {
                                channelGuideAdapter.removeAt(pos)
                                AppToast.show(this@MainActivity, "Canal '${item.name}' removido. (Restaure em ⚙ Config)", longDuration = false)
                            }
                        }
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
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
        val activeProfile = prefs.getActiveProfile()
        val profileTag = if (activeProfile != null) {
            if (activeProfile.isKids) "👶 ${activeProfile.name}" else "👤 ${activeProfile.name}"
        } else "Welington IPTV"
        binding.tvMenuAccountInfo.text = "$profileTag • v${BuildConfig.VERSION_NAME}"
        binding.menuItemTheme.text = "🎨 Tema: ${ThemeUtils.themeName(prefs.getAppTheme())}"
        binding.menuItemQuality.text = "📺 Qualidade: ${qualityFilterShortLabel(prefs.getLiveQualityFilter())}"
        val focusedCh = liveController.focusedChannel ?: liveController.previewChannel
        binding.menuItemRemoveChannel.text = if (focusedCh != null) "🗑 Remover: ${focusedCh.name}" else "🗑 Remover Canal Atual"
        binding.menuItemGlobalSearch.text = "🔍 Busca Global: ${if (vm.globalSearchMode) "Ativada" else "Desativada"}"
    }

    private fun showQuickMainMenuDialog() {
        if (binding.mainMenuDrawerPanel.visibility == View.VISIBLE) {
            closeMainMenuDrawer()
        } else {
            lastFocusBeforeMenu = currentFocus
            refreshMainMenuDrawerLabels()
            MotionUtils.slideInFromRight(binding.mainMenuDrawerPanel)
            binding.menuItemTheme.post { binding.menuItemTheme.requestFocus() }
        }
    }

    private fun closeMainMenuDrawer() {
        val targetFocus = lastFocusBeforeMenu
        lastFocusBeforeMenu = null
        MotionUtils.slideOutToRight(binding.mainMenuDrawerPanel) {
            if (targetFocus != null && targetFocus.isAttachedToWindow && targetFocus.visibility == View.VISIBLE && targetFocus.isFocusable) {
                targetFocus.requestFocus()
            } else {
                binding.btnSettings.requestFocus()
            }
        }
    }

    private fun runSync() {
        binding.syncBanner.visibility = View.VISIBLE
        binding.btnSync.isEnabled = false

        lifecycleScope.launch {
            val res = vm.syncCatalog(creds) { msg ->
                launch(Dispatchers.Main) {
                    binding.tvSyncStatus.text = msg
                }
            }
            binding.syncBanner.visibility = View.GONE
            binding.btnSync.isEnabled = true

            res.onSuccess {
                prefs.setLastSyncMs(System.currentTimeMillis())
                if (prefs.getActiveProfile()?.isKids == true) {
                    withContext(Dispatchers.IO) { db.autoBlockAdultCategories() }
                }
                AppToast.show(this@MainActivity, "Lista atualizada!", longDuration = false)
                TvLauncherChannelHelper.syncAsync(applicationContext)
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
        vm.selectedCategoryId = "ALL"
        vm.selectedCategoryName = getString(R.string.all_categories)
        lifecycleScope.launch {
            val cats = vm.loadCategories(getString(R.string.all_categories))
            vm.currentCategories = cats
            val matchedCat = preferredCategoryId?.let { targetId ->
                cats.firstOrNull { it.id == targetId && !(it.isLocked && vm.shouldHideBlocked()) }
            }
            if (matchedCat != null) {
                vm.selectedCategoryId = matchedCat.id
                vm.selectedCategoryName = matchedCat.name
            }
            binding.btnMobileCategory.text = "Categoria: ${vm.selectedCategoryName} ▾"
            categoryAdapter.submit(cats, vm.selectedCategoryId)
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

    private fun updateActiveCategoryHeader() {
        val tabLabel = when {
            vm.favoritesMode -> "★ Favoritos"
            vm.continueMode -> "▶ Continuar Assistindo"
            vm.guideMode -> "Guia TV"
            vm.currentType == StreamType.VOD -> "Filmes"
            vm.currentType == StreamType.SERIES -> "Séries"
            else -> "TV Ao Vivo"
        }
        val catObj = vm.currentCategories.firstOrNull { it.id == vm.selectedCategoryId }
        val cleanCat = CategoryAdapter.cleanCategoryDisplayName(vm.selectedCategoryName)
        val countSuffix = if (!vm.favoritesMode && !vm.continueMode && (catObj?.count ?: 0) > 0) "  •  ${catObj!!.count} itens" else ""
        binding.tvActiveCategoryHeader.text = if (vm.favoritesMode || vm.continueMode) {
            tabLabel
        } else {
            "$tabLabel  ›  $cleanCat$countSuffix"
        }
        binding.tvUniTvListTitle.text = if (vm.favoritesMode || vm.continueMode) {
            tabLabel
        } else {
            "Lista de Canais • $cleanCat"
        }
    }

    private fun cycleUniTvCategory(delta: Int) {
        val cats = vm.currentCategories
        if (cats.size <= 1) return
        val curIdx = cats.indexOfFirst { it.id == vm.selectedCategoryId }.coerceAtLeast(0)
        val nextIdx = (curIdx + delta + cats.size) % cats.size
        selectCategory(cats[nextIdx])
    }

    private fun refreshMobileCategoryChips() {
        val compactMobile = DeviceUtils.isCompactMobile(this)
        if (!compactMobile || vm.favoritesMode || vm.continueMode || vm.currentCategories.size <= 1) {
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
        val primary = ContextCompat.getColor(this, R.color.text_primary)
        for (cat in vm.currentCategories.take(18)) {
            val cleanName = CategoryAdapter.cleanCategoryDisplayName(cat.name)
            val isSel = cat.id == vm.selectedCategoryId
            val chip = TextView(this).apply {
                text = if (cat.isLocked) "🔒 $cleanName" else cleanName
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (isSel) Color.WHITE else primary)
                background = ThemeUtils.makePillDrawable(
                    this@MainActivity,
                    if (isSel) accent else surface,
                    if (isSel) accent else border,
                    14f
                )
                setPadding((12 * dp).toInt(), (4 * dp).toInt(), (12 * dp).toInt(), (4 * dp).toInt())
                gravity = Gravity.CENTER
                setOnClickListener { selectCategory(cat) }
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (28 * dp).toInt()).apply {
                marginEnd = (6 * dp).toInt()
            }
            container.addView(chip, lp)
        }
    }

    private fun resetAndLoadStreams(focusStreamId: String? = null) {
        updateActiveCategoryHeader()
        lifecycleScope.launch {
            val res = vm.loadInitialPage(focusStreamId)
            if (res.generation != vm.streamsLoadGen) return@launch
            if (!focusStreamId.isNullOrBlank()) {
                liveController.fsExitedAtMs = SystemClock.elapsedRealtime()
            }
            if (vm.isPosterGridMode()) {
                posterGridAdapter.setWatchProgress(res.progressMap)
                posterGridAdapter.replaceAll(res.items)
                binding.rvStreams.scrollToPosition(0)
                if (res.continueShelfItems.isNotEmpty() && !vm.continueMode) {
                    binding.tvContinueShelfTitle.text = if (vm.currentType == StreamType.SERIES) {
                        "▶ Continuar Assistindo — Séries"
                    } else {
                        "▶ Continuar Assistindo — Filmes"
                    }
                    continueShelfAdapter.setWatchProgress(res.progressMap)
                    continueShelfAdapter.replaceAll(res.continueShelfItems)
                    binding.continueWatchingShelf.visibility = View.VISIBLE
                } else {
                    binding.continueWatchingShelf.visibility = View.GONE
                }
            } else if (vm.guideMode) {
                binding.continueWatchingShelf.visibility = View.GONE
                timelineEpgAdapter.replaceAll(res.items)
                binding.rvStreams.scrollToPosition(0)
            } else {
                binding.continueWatchingShelf.visibility = View.GONE
                channelGuideAdapter.replaceAll(res.items)
            }

            if (res.items.isEmpty() && !vm.favoritesMode && !vm.continueMode && vm.searchQuery.isBlank() &&
                vm.selectedCategoryId == "ALL" && vm.currentType == StreamType.VOD && !vm.autoSyncedVodOnce
            ) {
                val vodTotal = withContext(Dispatchers.IO) { db.getStreamCount(StreamType.VOD) }
                if (vodTotal == 0) {
                    vm.autoSyncedVodOnce = true
                    binding.tvEmpty.text = "Sincronizando catálogo de filmes..."
                    binding.tvEmpty.visibility = View.VISIBLE
                    runSync()
                } else {
                    binding.tvEmpty.text = "Nenhum item encontrado."
                    binding.tvEmpty.visibility = View.VISIBLE
                }
            } else {
                binding.tvEmpty.text = "Nenhum item encontrado."
                binding.tvEmpty.visibility = if (res.items.isEmpty()) View.VISIBLE else View.GONE
            }
            vm.currentOffset = res.items.size
            vm.endReached = res.endReached
            vm.isLoadingPage = false

            if (!focusStreamId.isNullOrBlank() && !vm.isPosterGridMode() && !vm.guideMode) {
                channelGuideAdapter.setActiveStream(focusStreamId)
                val pos = channelGuideAdapter.findPositionByStreamId(focusStreamId)
                if (pos >= 0 && !liveController.isInstantFullscreen) {
                    val lm = binding.rvStreams.layoutManager as? LinearLayoutManager
                    lm?.scrollToPositionWithOffset(pos, (binding.rvStreams.height / 3).coerceAtLeast(80))
                    binding.rvStreams.post {
                        if (!liveController.isInstantFullscreen) {
                            binding.rvStreams.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
                        }
                    }
                }
                liveController.previewChannel?.takeIf { it.streamId == focusStreamId }?.let { ch ->
                    liveController.focusedChannel = ch
                    liveController.updatePreviewPanelInfo(ch, repo.getCachedEpg(ch.streamId, ch.name))
                }
            }
        }
    }

    private fun loadNextPage() {
        lifecycleScope.launch {
            val (myGen, page) = vm.loadMorePage()
            if (myGen != vm.streamsLoadGen) return@launch
            if (page.isEmpty()) {
                vm.endReached = true
            } else {
                if (vm.isPosterGridMode()) {
                    posterGridAdapter.append(page)
                } else if (vm.guideMode) {
                    timelineEpgAdapter.append(page)
                } else {
                    channelGuideAdapter.append(page)
                }
                vm.currentOffset += page.size
                if (page.size < vm.pageSize) vm.endReached = true
            }
            vm.isLoadingPage = false
        }
    }

    private fun openVodOrSeries(item: StreamItem) {
        if (item.type == StreamType.SERIES) {
            liveController.releaseMiniPlayer()
            val i = Intent(this, SeriesActivity::class.java).apply {
                putExtra("series_id", item.streamId)
                putExtra("series_name", item.name)
                putExtra("series_cover", item.iconUrl)
            }
            startActivity(i)
        } else if (item.type == StreamType.VOD) {
            if (DeviceUtils.isCompactMobile(this) && prefs.isMobileSplitPlayerEnabled()) {
                if (mobileSplitActive && liveController.previewChannel?.streamId == item.streamId) {
                    openFullPlayer(item)
                } else {
                    openInMobileSplitPlayer(item, null)
                }
            } else {
                openMovieDetail(item)
            }
        } else if (item.type == StreamType.LIVE && !DeviceUtils.isCompactMobile(this)) {
            liveController.openLiveChannelFullscreen(item)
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
            putExtra(MovieDetailActivity.EXTRA_HIDE_BLOCKED, vm.shouldHideBlocked())
        }
        startActivity(i)
        MotionUtils.applyOpenTransition(this)
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun isHomeMenuKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_SETTINGS,
        KeyEvent.KEYCODE_BOOKMARK,
        KeyEvent.KEYCODE_TV_CONTENTS_MENU,
        KeyEvent.KEYCODE_TV_MEDIA_CONTEXT_MENU -> true
        else -> false
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (VolumeHudHelper.handleKeyEvent(this, event)) return true
        if (liveController.handleFullscreenKeyEvent(event)) return true
        if (!liveController.isInstantFullscreen && isHomeMenuKey(event.keyCode)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                showQuickMainMenuDialog()
            }
            return true
        }
        if (!liveController.isInstantFullscreen &&
            binding.mainMenuDrawerPanel.visibility != View.VISIBLE &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)
        ) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                if (event.repeatCount == 0) {
                    consumedLongPressOk = false
                } else if (event.repeatCount == 5 && !consumedLongPressOk) {
                    val focused = currentFocus
                    if (focused != null && focused.isLongClickable) {
                        consumedLongPressOk = true
                        focused.performLongClick()
                        return true
                    }
                } else if (consumedLongPressOk) {
                    return true
                }
            } else if (event.action == KeyEvent.ACTION_UP && consumedLongPressOk) {
                consumedLongPressOk = false
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun openInMobileSplitPlayer(item: StreamItem, epg: EpgNowNext?) {
        mobileSplitActive = true
        liveController.previewChannel = item
        liveController.focusedChannel = item
        channelGuideAdapter.setActiveStream(item.streamId)
        timelineEpgAdapter.setActiveStream(item.streamId)
        applyModeLayout()
        liveController.updatePreviewPanelInfo(item, epg)
        liveController.playInMiniPlayer(item)
    }

    private fun closeMobileSplitPlayer() {
        mobileSplitActive = false
        liveController.releaseMiniPlayer()
        applyModeLayout()
    }

    private fun openFullPlayer(item: StreamItem, forceAdvancedPlayer: Boolean = false) {
        if (item.type == StreamType.LIVE && !DeviceUtils.isCompactMobile(this) && !forceAdvancedPlayer) {
            liveController.openLiveChannelFullscreen(item)
            return
        }
        val doingHandoff = item.type == StreamType.LIVE && liveController.takeMiniPlayerForHandoff(item.streamId)
        if (!doingHandoff) {
            liveController.releaseMiniPlayer()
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
            putExtra("category_id", vm.selectedCategoryId)
            putExtra("category_name", vm.selectedCategoryName)
            putExtra("hide_blocked", vm.shouldHideBlocked())
        }
        startActivity(i)
        if (doingHandoff) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
