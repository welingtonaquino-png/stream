package com.streamx.lite.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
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
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import com.streamx.lite.updater.AppUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private lateinit var db: IptvDatabase
    private lateinit var repo: XtreamRepository
    private lateinit var updater: AppUpdater
    private lateinit var creds: Credentials

    private lateinit var categoryAdapter: CategoryAdapter
    private lateinit var streamAdapter: StreamAdapter

    private var currentType = StreamType.LIVE
    private var favoritesMode = false
    private var selectedCategoryId = "ALL"
    private var searchQuery = ""

    private var currentOffset = 0
    private var isLoadingPage = false
    private var endReached = false
    private val pageSize = 60

    private var searchJob: Job? = null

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

        // Silent background check for app updates on startup
        updater.checkForUpdate(lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = true)

        lifecycleScope.launch {
            val hasData = withContext(Dispatchers.IO) { db.hasData() }
            if (!hasData) {
                runSync()
            } else {
                loadCategoriesAndResetStreams()
            }
        }
    }

    private fun setupLists() {
        categoryAdapter = CategoryAdapter { cat ->
            selectedCategoryId = cat.id
            resetAndLoadStreams()
        }
        binding.rvCategories.layoutManager = LinearLayoutManager(this)
        binding.rvCategories.adapter = categoryAdapter

        streamAdapter = StreamAdapter(
            onClick = { item -> openItem(item) },
            onToggleFavorite = { item, pos ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val nowFav = db.toggleFavorite(item.streamId, item.type)
                    withContext(Dispatchers.Main) {
                        streamAdapter.updateFavoriteAt(pos, nowFav)
                    }
                }
            }
        )
        val lm = LinearLayoutManager(this)
        binding.rvStreams.layoutManager = lm
        binding.rvStreams.adapter = streamAdapter
        binding.rvStreams.setHasFixedSize(true)

        binding.rvStreams.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || isLoadingPage || endReached) return
                val total = lm.itemCount
                val lastVisible = lm.findLastVisibleItemPosition()
                if (lastVisible >= total - 15) {
                    loadNextPage()
                }
            }
        })
    }

    private fun setupTabs() {
        fun updateTabUi() {
            binding.tabLive.isSelected = !favoritesMode && currentType == StreamType.LIVE
            binding.tabVod.isSelected = !favoritesMode && currentType == StreamType.VOD
            binding.tabSeries.isSelected = !favoritesMode && currentType == StreamType.SERIES
            binding.tabFavorites.isSelected = favoritesMode
            binding.rvCategories.visibility = if (favoritesMode) View.INVISIBLE else View.VISIBLE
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
        binding.btnUpdate.setOnClickListener {
            updater.checkForUpdate(lifecycleScope, prefs.getUpdateRepo(), silentIfUpToDate = false)
        }
        binding.btnLogout.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) { db.clearCatalog() }
            prefs.clearCredentials()
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
        }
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
                Toast.makeText(
                    this@MainActivity,
                    "Erro na sincronização: ${err.message}",
                    Toast.LENGTH_LONG
                ).show()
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

    private fun resetAndLoadStreams() {
        currentOffset = 0
        endReached = false
        isLoadingPage = true

        lifecycleScope.launch {
            val page = withContext(Dispatchers.IO) {
                db.getStreamsPaged(currentType, selectedCategoryId, searchQuery, favoritesMode, pageSize, 0)
            }
            streamAdapter.replaceAll(page)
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
                db.getStreamsPaged(currentType, selectedCategoryId, searchQuery, favoritesMode, pageSize, currentOffset)
            }
            if (page.isEmpty()) {
                endReached = true
            } else {
                streamAdapter.append(page)
                currentOffset += page.size
                if (page.size < pageSize) endReached = true
            }
            isLoadingPage = false
        }
    }

    private fun openItem(item: StreamItem) {
        if (item.type == StreamType.SERIES) {
            val i = Intent(this, SeriesActivity::class.java).apply {
                putExtra("series_id", item.streamId)
                putExtra("series_name", item.name)
            }
            startActivity(i)
        } else {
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
}
