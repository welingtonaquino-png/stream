package com.streamx.lite.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.annotation.OptIn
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
    private var selectedCategoryId = "ALL"
    private var parentalUnlocked = false
    private var searchQuery = ""

    private var currentOffset = 0
    private var isLoadingPage = false
    private var endReached = false
    private val pageSize = 50

    private var searchJob: Job? = null
    private var clockJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        updater = AppUpdater(this, app.okHttpClient)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.tvVersion.text = "v${BuildConfig.VERSION_NAME}"

        setupLists()
        setupTabs()
        setupSearch()
        setupActions()
        startClock()

        updater.checkForUpdate(lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = true)

        lifecycleScope.launch {
            val hasData = withContext(Dispatchers.IO) { db.hasData() }
            if (!hasData) {
                runSync()
            } else {
                loadCategoriesAndResetStreams()
                // Auto-start last watched Live channel (fullscreen if enabled in Settings, otherwise Mini-Player)
                val lastId = prefs.getLastLiveChannelId()
                if (lastId.isNotBlank()) {
                    val lastCh = withContext(Dispatchers.IO) { db.getStreamById(lastId, StreamType.LIVE) }
                    if (lastCh != null) {
                        if (prefs.isAutoStartTv()) {
                            openFullPlayer(lastCh)
                        } else {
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

    override fun onPause() {
        super.onPause()
        releaseMiniPlayer()
    }

    override fun onDestroy() {
        clockJob?.cancel()
        releaseMiniPlayer()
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
        categoryAdapter = CategoryAdapter { cat ->
            if (cat.isLocked && prefs.getParentalPin().isNotBlank() && !parentalUnlocked) {
                promptPin {
                    parentalUnlocked = true
                    selectedCategoryId = cat.id
                    categoryAdapter.setSelected(cat.id)
                    resetAndLoadStreams()
                }
            } else {
                selectedCategoryId = cat.id
                categoryAdapter.setSelected(cat.id)
                resetAndLoadStreams()
            }
        }
        binding.rvCategories.layoutManager = LinearLayoutManager(this)
        binding.rvCategories.adapter = categoryAdapter

        channelGuideAdapter = ChannelGuideAdapter(
            scope = lifecycleScope,
            repo = repo,
            creds = creds,
            onFocusChannel = { item, epg ->
                focusedChannel = item
                updatePreviewPanelInfo(item, epg)
            },
            onClickChannel = { item, epg ->
                focusedChannel = item
                if (item.type == StreamType.LIVE) {
                    if (previewChannel?.streamId == item.streamId) {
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
        return !favoritesMode && (currentType == StreamType.VOD || currentType == StreamType.SERIES)
    }

    private fun applyModeLayout() {
        val gridMode = isPosterGridMode()
        binding.previewPanel.visibility = if (gridMode) View.GONE else View.VISIBLE
        if (gridMode) {
            releaseMiniPlayer()
            binding.rvStreams.layoutManager = GridLayoutManager(this, 4)
            binding.rvStreams.adapter = posterGridAdapter
        } else {
            binding.rvStreams.layoutManager = LinearLayoutManager(this)
            binding.rvStreams.adapter = channelGuideAdapter
        }
    }

    private fun setupTabs() {
        fun updateTabUi() {
            binding.tabLive.isSelected = !favoritesMode && currentType == StreamType.LIVE
            binding.tabVod.isSelected = !favoritesMode && currentType == StreamType.VOD
            binding.tabSeries.isSelected = !favoritesMode && currentType == StreamType.SERIES
            binding.tabFavorites.isSelected = favoritesMode
            binding.categoriesPanel.visibility = if (favoritesMode) View.GONE else View.VISIBLE
            applyModeLayout()
        }

        binding.tabLive.setOnClickListener {
            favoritesMode = false
            currentType = StreamType.LIVE
            updateTabUi()
            loadCategoriesAndResetStreams()
        }
        binding.tabVod.setOnClickListener {
            favoritesMode = false
            currentType = StreamType.VOD
            updateTabUi()
            loadCategoriesAndResetStreams()
        }
        binding.tabSeries.setOnClickListener {
            favoritesMode = false
            currentType = StreamType.SERIES
            updateTabUi()
            loadCategoriesAndResetStreams()
        }
        binding.tabFavorites.setOnClickListener {
            favoritesMode = true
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
            val lines = if (list.isEmpty()) {
                arrayOf("Nenhuma programação disponível no servidor para este canal.")
            } else {
                list.map { p ->
                    val time = if (p.startLabel.isNotEmpty()) "${p.startLabel} - ${p.endLabel}  |  " else ""
                    "$time${p.title}"
                }.toTypedArray()
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Programação: ${ch.name}")
                .setItems(lines, null)
                .setPositiveButton("Fechar", null)
                .show()
        }
    }

    private fun showSettingsDialog() {
        val autoStartLabel = if (prefs.isAutoStartTv()) "Abrir direto no último canal: ATIVADO" else "Abrir direto no último canal: DESATIVADO"
        val pinActive = prefs.getParentalPin().isNotBlank()
        val pinLabel = if (pinActive) "Controle Parental (PIN): ATIVADO" else "Controle Parental (PIN): DESATIVADO"

        val options = arrayOf(
            autoStartLabel,
            pinLabel,
            "Bloquear categorias +18 automaticamente"
        )

        AlertDialog.Builder(this)
            .setTitle("Configurações StreamX TV")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val next = !prefs.isAutoStartTv()
                        prefs.setAutoStartTv(next)
                        Toast.makeText(this, if (next) "Abrirá direto no último canal." else "Início normal na grade.", Toast.LENGTH_SHORT).show()
                    }
                    1 -> configureParentalPin()
                    2 -> {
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
            binding.tvPreviewDesc.text = now.description.ifBlank { "Transmissão ao vivo em andamento." }
        } else {
            binding.tvPreviewNowTitle.text = "Transmissão ao vivo"
            binding.tvPreviewTime.text = ""
            binding.progressPreviewEpg.progress = 0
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
        if (item.type == StreamType.LIVE) prefs.recordLiveChannel(item.streamId)
        binding.tvMiniHint.visibility = View.GONE
        previewTriedFallback = false

        val primaryUrl = creds.buildStreamUrl(item, preferHls = false)
        val fallbackUrl = creds.buildStreamUrl(item, preferHls = true)

        if (miniPlayer == null) {
            val app = application as StreamXApp
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(4_000, 10_000, 1_000, 2_000)
                .setTargetBufferBytes(6 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .build()

            val dsFactory = OkHttpDataSource.Factory(app.okHttpClient)
                .setUserAgent("StreamXLiteTV/2.1 (Android)")

            val exo = ExoPlayer.Builder(this)
                .setLoadControl(loadControl)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dsFactory))
                .build()

            exo.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (!previewTriedFallback) {
                        previewTriedFallback = true
                        exo.setMediaItem(MediaItem.fromUri(fallbackUrl))
                        exo.prepare()
                        exo.playWhenReady = true
                    }
                }
            })
            binding.miniPlayerView.player = exo
            miniPlayer = exo
        }

        miniPlayer?.apply {
            setMediaItem(MediaItem.fromUri(primaryUrl))
            prepare()
            playWhenReady = true
        }
    }

    private fun releaseMiniPlayer() {
        miniPlayer?.release()
        miniPlayer = null
        binding.miniPlayerView.player = null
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
                Toast.makeText(this@MainActivity, "Lista atualizada!", Toast.LENGTH_SHORT).show()
                loadCategoriesAndResetStreams()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "Erro: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun loadCategoriesAndResetStreams() {
        selectedCategoryId = "ALL"
        lifecycleScope.launch {
            val cats = withContext(Dispatchers.IO) {
                val all = CategoryItem("ALL", getString(R.string.all_categories), currentType)
                listOf(all) + db.getCategories(currentType)
            }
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
                db.getStreamsPaged(currentType, selectedCategoryId, searchQuery, favoritesMode, shouldHideBlocked(), pageSize, 0)
            }
            if (isPosterGridMode()) {
                posterGridAdapter.replaceAll(page)
            } else {
                channelGuideAdapter.replaceAll(page)
            }
            binding.tvEmpty.visibility = if (page.isEmpty()) View.VISIBLE else View.GONE
            currentOffset = page.size
            endReached = page.size < pageSize
            isLoadingPage = false
        }
    }

    private fun loadNextPage() {
        isLoadingPage = true
        lifecycleScope.launch {
            val page = withContext(Dispatchers.IO) {
                db.getStreamsPaged(currentType, selectedCategoryId, searchQuery, favoritesMode, shouldHideBlocked(), pageSize, currentOffset)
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
        releaseMiniPlayer()
        val url = creds.buildStreamUrl(item, preferHls = false)
        val fallbackUrl = if (item.type == StreamType.LIVE) {
            creds.buildStreamUrl(item, preferHls = true)
        } else ""

        val i = Intent(this, PlayerActivity::class.java).apply {
            putExtra("title", item.name)
            putExtra("url", url)
            putExtra("fallback_url", fallbackUrl)
            putExtra("stream_id", item.streamId)
            putExtra("stream_type", item.type)
            putExtra("category_id", selectedCategoryId)
        }
        startActivity(i)
    }
}
