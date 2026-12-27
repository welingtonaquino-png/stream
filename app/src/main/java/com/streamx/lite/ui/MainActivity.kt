package com.streamx.lite.ui

import android.content.Intent
import android.content.res.Configuration
import android.widget.LinearLayout
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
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

@OptIn(UnstableApi::class)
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

    private var miniPlayer: ExoPlayer? = null
    private var previewChannel: StreamItem? = null
    private var focusedChannel: StreamItem? = null
    private var previewTriedFallback = false

    private var currentType = StreamType.LIVE
    private var favoritesMode = false
    private var continueMode = false
    private var selectedCategoryId = "ALL"
    private var selectedCategoryName = "Todos"
    private var currentCategories: List<CategoryItem> = emptyList()
    private var handingOffToFullPlayer = false
    private var miniPlayerListener: Player.Listener? = null
    private var lastBackPressMs = 0L
    private var parentalUnlocked = false
    private var searchQuery = ""
    private var globalSearchMode = false

    private var currentOffset = 0
    private var isLoadingPage = false
    private var endReached = false
    private val pageSize = 50

    private var searchJob: Job? = null
    private var clockJob: Job? = null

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
        artworkResolver = ArtworkFallbackResolver(app.okHttpClient, db)
        updater = AppUpdater(this, app.okHttpClient)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.tvVersion.text = "v${BuildConfig.VERSION_NAME}"

        setupLists()
        setupTabs()
        setupSearch()
        setupActions()
        startClock()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs < 2000L) {
                    (application as StreamXApp).releaseSharedPlayer()
                    finish()
                } else {
                    lastBackPressMs = now
                    Toast.makeText(this@MainActivity, "Pressione Voltar novamente para sair", Toast.LENGTH_SHORT).show()
                }
            }
        })

        updater.checkForUpdate(lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = true)
        checkAccountExpirationSilently()

        lifecycleScope.launch {
            val hasData = withContext(Dispatchers.IO) { db.hasData() }
            if (!hasData) {
                runSync()
            } else {
                loadCategoriesAndResetStreams()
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
                                Toast.makeText(this@MainActivity, "Lista atualizada em segundo plano.", Toast.LENGTH_SHORT).show()
                                loadCategoriesAndResetStreams()
                            }
                        }
                    }
                }
                // Auto-start last watched Live channel (TV Box: fullscreen if enabled or Mini-Player; Mobile: only if auto-start enabled)
                val lastId = prefs.getLastLiveChannelId()
                if (lastId.isNotBlank()) {
                    val lastCh = withContext(Dispatchers.IO) { db.getStreamById(lastId, StreamType.LIVE) }
                    if (lastCh != null) {
                        if (prefs.isAutoStartTv()) {
                            openFullPlayer(lastCh)
                        } else if (!DeviceUtils.isCompactMobile(this@MainActivity)) {
                            previewChannel = lastCh
                            focusedChannel = lastCh
                            channelGuideAdapter.setActiveStream(lastCh.streamId)
                            updatePreviewPanelInfo(lastCh, repo.getCachedEpg(lastCh.streamId))
                            playInMiniPlayer(lastCh)
                            lifecycleScope.launch {
                                val epg = repo.getShortEpgNowNext(creds, lastCh.streamId)
                                if (previewChannel?.streamId == lastCh.streamId) {
                                    updatePreviewPanelInfo(lastCh, epg)
                                }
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
        handingOffToFullPlayer = false
        val app = application as StreamXApp
        if (DeviceUtils.isCompactMobile(this)) {
            if (app.sharedPlayer != null) releaseMiniPlayer()
            return
        }
        val sharedId = app.sharedStreamId
        if (!isPosterGridMode() && sharedId.isNotBlank()) {
            lifecycleScope.launch {
                val ch = withContext(Dispatchers.IO) { db.getStreamById(sharedId, StreamType.LIVE) }
                if (ch != null) {
                    previewChannel = ch
                    focusedChannel = ch
                    channelGuideAdapter.setActiveStream(ch.streamId)
                    updatePreviewPanelInfo(ch, repo.getCachedEpg(ch.streamId))
                    if (app.sharedPlayer != null) {
                        playInMiniPlayer(ch)
                    }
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
        if (!handingOffToFullPlayer) {
            detachMiniPlayerViewOnly()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!handingOffToFullPlayer && !isChangingConfigurations) {
            releaseMiniPlayer()
        }
    }

    override fun onDestroy() {
        clockJob?.cancel()
        if (!handingOffToFullPlayer) {
            releaseMiniPlayer()
        }
        super.onDestroy()
    }

    private fun startClock() {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        clockJob = lifecycleScope.launch {
            while (isActive) {
                binding.tvClock.text = fmt.format(Date())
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
                                            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                                            loadCategoriesAndResetStreams()
                                        }
                                    }
                                }
                                1 -> {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        db.setCategoryHidden(cat.id, cat.type, true)
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(this@MainActivity, "'${cat.name}' ocultada.", Toast.LENGTH_SHORT).show()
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
        binding.rvCategories.layoutManager = LinearLayoutManager(this)
        binding.rvCategories.adapter = categoryAdapter

        channelGuideAdapter = ChannelGuideAdapter(
            scope = lifecycleScope,
            repo = repo,
            artworkResolver = artworkResolver,
            creds = creds,
            onFocusChannel = { item, epg ->
                focusedChannel = item
                updatePreviewPanelInfo(item, epg)
            },
            onClickChannel = { item, epg ->
                focusedChannel = item
                if (item.type == StreamType.LIVE) {
                    if (DeviceUtils.isCompactMobile(this) || previewChannel?.streamId == item.streamId) {
                        openFullPlayer(item)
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
                if (lastVisible >= total - 12) {
                    loadNextPage()
                }
            }
        })

        applyModeLayout()
    }

    private fun isPosterGridMode(): Boolean {
        return continueMode || (!favoritesMode && (currentType == StreamType.VOD || currentType == StreamType.SERIES))
    }

    private fun selectCategory(cat: CategoryItem) {
        if (cat.isLocked && prefs.getParentalPin().isNotBlank() && !parentalUnlocked) {
            promptPin {
                parentalUnlocked = true
                selectedCategoryId = cat.id
                selectedCategoryName = cat.name
                binding.btnMobileCategory.text = "Categoria: ${cat.name} ▾"
                categoryAdapter.setSelected(cat.id)
                resetAndLoadStreams()
            }
        } else {
            selectedCategoryId = cat.id
            selectedCategoryName = cat.name
            binding.btnMobileCategory.text = "Categoria: ${cat.name} ▾"
            categoryAdapter.setSelected(cat.id)
            resetAndLoadStreams()
        }
    }

    private fun applyModeLayout() {
        val gridMode = isPosterGridMode()
        val compactMobile = DeviceUtils.isCompactMobile(this)
        val hideCats = favoritesMode || continueMode

        binding.categoriesPanel.visibility = if (hideCats || compactMobile) View.GONE else View.VISIBLE
        binding.btnMobileCategory.visibility = if (!hideCats && compactMobile) View.VISIBLE else View.GONE
        binding.previewPanel.visibility = if (gridMode || compactMobile) View.GONE else View.VISIBLE
        val showSort = !favoritesMode && !continueMode && (currentType == StreamType.VOD || currentType == StreamType.SERIES)
        binding.btnSort.visibility = if (showSort) View.VISIBLE else View.GONE
        binding.btnRecentChannels.visibility = if (!favoritesMode && !continueMode && currentType == StreamType.LIVE) View.VISIBLE else View.GONE
        binding.btnSort.text = if (prefs.isSortAlphabetical()) "Ordem: A–Z" else "Ordem: Padrão"

        if (gridMode) {
            releaseMiniPlayer()
            val spans = when {
                compactMobile -> 2
                !DeviceUtils.isTv(this) -> 3
                else -> 4
            }
            binding.rvStreams.layoutManager = GridLayoutManager(this, spans)
            binding.rvStreams.adapter = posterGridAdapter
        } else {
            if (compactMobile) releaseMiniPlayer()
            binding.rvStreams.layoutManager = LinearLayoutManager(this)
            binding.rvStreams.adapter = channelGuideAdapter
        }
    }

    private fun setupTabs() {
        fun updateTabUi() {
            binding.tabLive.isSelected = !favoritesMode && !continueMode && currentType == StreamType.LIVE
            binding.tabVod.isSelected = !favoritesMode && !continueMode && currentType == StreamType.VOD
            binding.tabSeries.isSelected = !favoritesMode && !continueMode && currentType == StreamType.SERIES
            binding.tabFavorites.isSelected = favoritesMode
            binding.tabContinue.isSelected = continueMode
            binding.categoriesPanel.visibility = if (favoritesMode || continueMode) View.GONE else View.VISIBLE
            applyModeLayout()
        }

        binding.tabLive.setOnClickListener {
            favoritesMode = false
            continueMode = false
            currentType = StreamType.LIVE
            updateTabUi()
            loadCategoriesAndResetStreams()
        }
        binding.tabVod.setOnClickListener {
            favoritesMode = false
            continueMode = false
            currentType = StreamType.VOD
            updateTabUi()
            loadCategoriesAndResetStreams()
        }
        binding.tabSeries.setOnClickListener {
            favoritesMode = false
            continueMode = false
            currentType = StreamType.SERIES
            updateTabUi()
            loadCategoriesAndResetStreams()
        }
        binding.tabFavorites.setOnClickListener {
            favoritesMode = true
            continueMode = false
            updateTabUi()
            resetAndLoadStreams()
        }
        binding.tabContinue.setOnClickListener {
            favoritesMode = false
            continueMode = true
            updateTabUi()
            resetAndLoadStreams()
        }
        updateTabUi()
    }

    private fun setupSearch() {
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                searchJob?.cancel()
                searchJob = lifecycleScope.launch {
                    delay(250)
                    resetAndLoadStreams()
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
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
            globalSearchMode = !globalSearchMode
            binding.btnGlobalSearch.isSelected = globalSearchMode
            binding.etSearch.hint = if (globalSearchMode) "Buscar em TUDO (TV, Filmes, Séries)..." else getString(R.string.search_hint)
            if (searchQuery.isNotBlank()) {
                resetAndLoadStreams()
            } else {
                val msg = if (globalSearchMode) "Busca Global ativada (TV + Filmes + Séries)." else "Busca apenas na aba atual."
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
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
        binding.btnSettings.setOnClickListener { showSettingsDialog() }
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
            (previewChannel ?: focusedChannel)?.let { openFullPlayer(it) }
        }
        binding.btnPreviewFullscreen.setOnClickListener {
            (previewChannel ?: focusedChannel)?.let { openFullPlayer(it) }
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
            Toast.makeText(this@MainActivity, "Carregando guia de ${ch.name}...", Toast.LENGTH_SHORT).show()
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
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this@MainActivity, "Este programa já começou ou terminou.", Toast.LENGTH_SHORT).show()
                    }
                }
                .setPositiveButton("Fechar", null)
                .show()
        }
    }

    private fun showSettingsDialog() {
        val autoStartLabel = if (prefs.isAutoStartTv()) "Abrir direto no último canal: ATIVADO" else "Abrir direto no último canal: DESATIVADO"
        val pinActive = prefs.getParentalPin().isNotBlank()
        val pinLabel = if (pinActive) "Controle Parental (PIN): ATIVADO" else "Controle Parental (PIN): DESATIVADO"

        val maxH = prefs.getMaxVideoHeight()
        val resLabel = when (maxH) {
            720 -> "Limite de resolução: Máx. 720p"
            1080 -> "Limite de resolução: Máx. 1080p"
            else -> "Limite de resolução: Automático"
        }

        val app = application as StreamXApp
        val sleepMin = app.getSleepRemainingMinutes()
        val sleepLabel = if (sleepMin > 0) "Sleep Timer: ${sleepMin} min restantes" else "Sleep Timer: Desativado"

        val subSizeName = when (prefs.getSubtitleSize()) { 0 -> "Pequena"; 2 -> "Grande"; else -> "Média" }
        val subColorName = if (prefs.getSubtitleColor() == 1) "Amarela" else "Branca"
        val subLabel = "Legendas: $subSizeName / $subColorName"

        val engineLabel = if (prefs.isUseVlcForLive()) "Motor Ao Vivo: LibVLC (Recomendado)" else "Motor Ao Vivo: ExoPlayer (Media3)"
        val protoLabel = if (prefs.isPreferHlsLive()) "Protocolo Ao Vivo: HLS (.m3u8)" else "Protocolo Ao Vivo: MPEG-TS (.ts)"
        val decLabel = if (prefs.isSoftwareVideoDecoder()) "Decodificador de Vídeo: Software (SW)" else "Decodificador de Vídeo: Hardware (HW)"
        val bufName = when (prefs.getBufferProfile()) { 1 -> "Normal (2.5s)"; 2 -> "Estável (5s)"; else -> "Rápido (1.5s)" }
        val bufLabel = "Perfil de Buffer: $bufName"
        val clockLabel = if (prefs.isPlayerClockEnabled()) "Relógio no player: ATIVADO" else "Relógio no player: DESATIVADO"
        val bootLabel = if (prefs.isLaunchOnBoot()) "Iniciar ao ligar TV Box: ATIVADO" else "Iniciar ao ligar TV Box: DESATIVADO"

        val options = arrayOf(
            "Status da Conta / Validade da Lista",
            engineLabel,
            protoLabel,
            decLabel,
            autoStartLabel,
            bootLabel,
            bufLabel,
            resLabel,
            clockLabel,
            sleepLabel,
            subLabel,
            "Servidores / Perfis (Multi-lista)",
            "Reexibir categorias ocultas",
            pinLabel,
            "Bloquear categorias +18 automaticamente"
        )

        AlertDialog.Builder(this)
            .setTitle("Configurações — Welington IPTV Player")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showAccountStatusDialog()
                    1 -> {
                        val nextVlc = !prefs.isUseVlcForLive()
                        prefs.setUseVlcForLive(nextVlc)
                        app.releaseSharedPlayer()
                        Toast.makeText(
                            this,
                            if (nextVlc) "Motor Ao Vivo: LibVLC ativado." else "Motor Ao Vivo: ExoPlayer (Media3) ativado.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    2 -> {
                        val nextHls = !prefs.isPreferHlsLive()
                        prefs.setPreferHlsLive(nextHls)
                        app.releaseSharedPlayer()
                        Toast.makeText(
                            this,
                            if (nextHls) "Protocolo padrão alterado para HLS (.m3u8)." else "Protocolo padrão alterado para MPEG-TS (.ts).",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    3 -> {
                        val nextSw = !prefs.isSoftwareVideoDecoder()
                        prefs.setSoftwareVideoDecoder(nextSw)
                        app.releaseSharedPlayer()
                        Toast.makeText(
                            this,
                            if (nextSw) "Decodificador Software (SW) ativado para canais ao vivo." else "Decodificador Hardware (HW) ativado.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    4 -> {
                        val next = !prefs.isAutoStartTv()
                        prefs.setAutoStartTv(next)
                        Toast.makeText(this, if (next) "Abrirá direto no último canal." else "Início normal na grade.", Toast.LENGTH_SHORT).show()
                    }
                    5 -> {
                        val next = !prefs.isLaunchOnBoot()
                        prefs.setLaunchOnBoot(next)
                        Toast.makeText(this, if (next) "O app abrirá ao ligar a TV Box." else "Início no boot desativado.", Toast.LENGTH_SHORT).show()
                    }
                    6 -> {
                        val nextBuf = (prefs.getBufferProfile() + 1) % 3
                        prefs.setBufferProfile(nextBuf)
                        app.releaseSharedPlayer()
                        val msg = when (nextBuf) {
                            1 -> "Buffer Normal (2.5s) ativado."
                            2 -> "Buffer Estável (5s) ativado para internet oscilando."
                            else -> "Buffer Rápido (1.5s) ativado."
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                    7 -> {
                        val nextH = when (prefs.getMaxVideoHeight()) {
                            0 -> 1080
                            1080 -> 720
                            else -> 0
                        }
                        prefs.setMaxVideoHeight(nextH)
                        app.sharedPlayer?.let { app.applyTrackPreferences(it) }
                        val msg = when (nextH) {
                            720 -> "Resolução limitada a 720p (mais leve)."
                            1080 -> "Resolução limitada a 1080p."
                            else -> "Resolução em modo Automático."
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    }
                    8 -> {
                        val next = !prefs.isPlayerClockEnabled()
                        prefs.setPlayerClockEnabled(next)
                        Toast.makeText(this, if (next) "Relógio fixo no player ativado." else "Relógio fixo no player desativado.", Toast.LENGTH_SHORT).show()
                    }
                    9 -> showSleepTimerDialog()
                    10 -> showSubtitleStyleDialog()
                    11 -> showServerProfilesDialog()
                    12 -> {
                        lifecycleScope.launch(Dispatchers.IO) {
                            val restored = db.unhideAllCategories()
                            withContext(Dispatchers.Main) {
                                Toast.makeText(this@MainActivity, "$restored categorias restauradas.", Toast.LENGTH_SHORT).show()
                                loadCategoriesAndResetStreams()
                            }
                        }
                    }
                    13 -> configureParentalPin()
                    14 -> {
                        lifecycleScope.launch {
                            val blocked = withContext(Dispatchers.IO) { db.autoBlockAdultCategories() }
                            if (prefs.getParentalPin().isBlank()) {
                                prefs.setParentalPin("0000")
                                Toast.makeText(this@MainActivity, "$blocked categorias bloqueadas (PIN padrão: 0000).", Toast.LENGTH_LONG).show()
                            } else {
                                Toast.makeText(this@MainActivity, "$blocked categorias bloqueadas.", Toast.LENGTH_SHORT).show()
                            }
                            parentalUnlocked = false
                            loadCategoriesAndResetStreams()
                        }
                    }
                }
            }
            .setNegativeButton("Fechar", null)
            .show()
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
                Toast.makeText(this@MainActivity, "⚠ Sua lista IPTV expirou$dateStr!", Toast.LENGTH_LONG).show()
            } else if (info.expDateMs > 0L) {
                val daysLeft = ((info.expDateMs - now) / 86_400_000L).toInt()
                if (daysLeft <= 3) {
                    val label = if (daysLeft <= 0) "hoje" else "em $daysLeft dia(s)"
                    Toast.makeText(
                        this@MainActivity,
                        "⚠ Sua lista IPTV vence $label (${fmt.format(Date(info.expDateMs))}).",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showAccountStatusDialog() {
        lifecycleScope.launch {
            Toast.makeText(this@MainActivity, "Consultando servidor...", Toast.LENGTH_SHORT).show()
            val info = repo.getAccountInfo(creds)
            if (info == null) {
                Toast.makeText(this@MainActivity, "Não foi possível consultar o status da conta.", Toast.LENGTH_SHORT).show()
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
                Toast.makeText(this@MainActivity, "Nenhum canal recente ainda.", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val names = channels.mapIndexed { idx, c -> "${idx + 1}. ${c.name}" }.toTypedArray()
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Últimos Canais Assistidos")
                .setItems(names) { _, which ->
                    channels.getOrNull(which)?.let { ch -> openFullPlayer(ch) }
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
                Toast.makeText(this, "Estilo de legenda atualizado.", Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(this, "Sleep Timer desativado.", Toast.LENGTH_SHORT).show()
                } else {
                    app.scheduleSleepTimer(m)
                    Toast.makeText(this, "O app fechará automaticamente em $m minutos.", Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(this, "Preencha servidor, usuário e senha.", Toast.LENGTH_SHORT).show()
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
                Toast.makeText(
                    this,
                    if (pin.isBlank()) "Controle parental desativado." else "PIN salvo com sucesso!",
                    Toast.LENGTH_SHORT
                ).show()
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
                    Toast.makeText(this, "PIN incorreto.", Toast.LENGTH_SHORT).show()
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
        val exo = app.getOrCreateLivePlayer()
        val preferHls = prefs.isPreferHlsLive()
        val primaryUrl = creds.buildStreamUrl(item, preferHls = preferHls)
        val fallbackUrl = creds.buildStreamUrl(item, preferHls = !preferHls)

        miniPlayerListener?.let { exo.removeListener(it) }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && !previewTriedFallback) {
                    previewTriedFallback = true
                    app.sharedUsingHls = !preferHls
                    exo.stop()
                    exo.clearMediaItems()
                    exo.setMediaItem(app.buildMediaItem(fallbackUrl))
                    exo.prepare()
                    exo.playWhenReady = true
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (!previewTriedFallback) {
                    previewTriedFallback = true
                    app.sharedUsingHls = !preferHls
                    exo.stop()
                    exo.clearMediaItems()
                    exo.setMediaItem(app.buildMediaItem(fallbackUrl))
                    exo.prepare()
                    exo.playWhenReady = true
                }
            }
        }
        exo.addListener(listener)
        miniPlayerListener = listener
        binding.miniPlayerView.player = exo
        miniPlayer = exo

        val alreadyPlayingSame = app.sharedStreamId == item.streamId &&
            exo.playbackState != Player.STATE_IDLE &&
            exo.playbackState != Player.STATE_ENDED

        if (!alreadyPlayingSame) {
            app.sharedStreamId = item.streamId
            app.sharedUsingHls = preferHls
            exo.stop()
            exo.clearMediaItems()
            exo.setMediaItem(app.buildMediaItem(primaryUrl))
            exo.prepare()
        }
        exo.playWhenReady = true
    }

    private fun detachMiniPlayerViewOnly() {
        miniPlayerListener?.let { miniPlayer?.removeListener(it) }
        miniPlayerListener = null
        binding.miniPlayerView.player = null
        miniPlayer = null
    }

    private fun releaseMiniPlayer() {
        detachMiniPlayerViewOnly()
        (application as StreamXApp).releaseSharedPlayer()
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
                Toast.makeText(this@MainActivity, "Lista atualizada!", Toast.LENGTH_SHORT).show()
                loadCategoriesAndResetStreams()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Erro: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun loadCategoriesAndResetStreams() {
        selectedCategoryId = "ALL"
        selectedCategoryName = getString(R.string.all_categories)
        lifecycleScope.launch {
            val cats = withContext(Dispatchers.IO) {
                val all = CategoryItem("ALL", getString(R.string.all_categories), currentType)
                listOf(all) + db.getCategories(currentType)
            }
            currentCategories = cats
            binding.btnMobileCategory.text = "Categoria: ${selectedCategoryName} ▾"
            categoryAdapter.submit(cats, "ALL")
            resetAndLoadStreams()
        }
    }

    private fun shouldHideBlocked(): Boolean {
        return prefs.getParentalPin().isNotBlank() && !parentalUnlocked
    }

    private fun resetAndLoadStreams() {
        currentOffset = 0
        endReached = false
        isLoadingPage = true

        lifecycleScope.launch {
            val page = withContext(Dispatchers.IO) {
                if (globalSearchMode && searchQuery.isNotBlank()) {
                    db.searchGlobal(searchQuery, shouldHideBlocked(), 80)
                } else if (continueMode) {
                    db.getContinueWatchingStreams(30)
                } else {
                    db.getStreamsPaged(currentType, selectedCategoryId, searchQuery, favoritesMode, shouldHideBlocked(), pageSize, 0, sortAlphabetical = (currentType != StreamType.LIVE && prefs.isSortAlphabetical()))
                }
            }
            if (isPosterGridMode()) {
                posterGridAdapter.replaceAll(page)
            } else {
                channelGuideAdapter.replaceAll(page)
            }
            binding.tvEmpty.visibility = if (page.isEmpty()) View.VISIBLE else View.GONE
            currentOffset = page.size
            endReached = continueMode || (globalSearchMode && searchQuery.isNotBlank()) || page.size < pageSize
            isLoadingPage = false
        }
    }

    private fun loadNextPage() {
        isLoadingPage = true
        lifecycleScope.launch {
            val page = withContext(Dispatchers.IO) {
                db.getStreamsPaged(currentType, selectedCategoryId, searchQuery, favoritesMode, shouldHideBlocked(), pageSize, currentOffset, sortAlphabetical = (currentType != StreamType.LIVE && prefs.isSortAlphabetical()))
            }
            if (page.isEmpty()) {
                endReached = true
            } else {
                if (isPosterGridMode()) {
                    posterGridAdapter.append(page)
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
            }
            startActivity(i)
        } else if (item.type == StreamType.VOD) {
            showVodDetailsDialog(item)
        } else {
            openFullPlayer(item)
        }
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

    private fun openFullPlayer(item: StreamItem) {
        val app = application as StreamXApp
        val canHandoff = item.type == StreamType.LIVE &&
            app.sharedPlayer != null &&
            app.sharedStreamId == item.streamId

        if (canHandoff) {
            handingOffToFullPlayer = true
            detachMiniPlayerViewOnly()
        } else {
            handingOffToFullPlayer = false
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
    }
}
