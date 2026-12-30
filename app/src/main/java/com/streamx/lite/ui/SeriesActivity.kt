package com.streamx.lite.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import coil.load
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.ArtworkFallbackResolver
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivitySeriesBinding
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.EpisodeItem
import com.streamx.lite.model.StreamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SeriesActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySeriesBinding
    private lateinit var db: IptvDatabase
    private lateinit var epAdapter: EpisodeAdapter
    private lateinit var creds: Credentials
    private var seriesId: String = ""
    private var seriesName: String = ""
    private var resolvedCoverUrl: String = ""
    private var allEpisodes: List<EpisodeItem> = emptyList()
    private var currentSeasonEpisodes: List<EpisodeItem> = emptyList()
    private var watchedIds: Set<String> = emptySet()
    private var progressMap: Map<String, Int> = emptyMap()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeUtils.wrapContextWithFontScale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeviceUtils.applyOrientationForDevice(this)
        binding = ActivitySeriesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.setBackgroundColor(ThemeUtils.bgColor(this))

        creds = PrefsManager(this).getCredentials() ?: run {
            finish()
            return
        }
        val app = application as StreamXApp
        db = app.database
        seriesId = intent.getStringExtra("series_id").orEmpty()
        seriesName = intent.getStringExtra("series_name").orEmpty()
        val seriesCover = intent.getStringExtra("series_cover").orEmpty()
        resolvedCoverUrl = seriesCover

        binding.tvSeriesTitle.text = seriesName
        binding.tvSeriesMeta.text = "Carregando episódios..."

        val artworkResolver = ArtworkFallbackResolver(app.imageOkHttpClient, db)
        val monogram = ArtworkFallbackResolver.createMonogramDrawable(seriesName, isPoster = true)

        fun applyHeroCover(url: String) {
            resolvedCoverUrl = url
            binding.ivSeriesPoster.load(url) {
                size(220, 330)
                placeholder(monogram)
                error(monogram)
            }
            if (binding.ivSeriesBackdrop.drawable == null) {
                binding.ivSeriesBackdrop.load(url) { size(640, 360) }
            }
        }

        fun resolveSeriesHeroCover() {
            lifecycleScope.launch {
                val found = artworkResolver.resolveCoverByName(seriesName, StreamType.SERIES)
                if (!found.isNullOrBlank()) {
                    applyHeroCover(found)
                    if (currentSeasonEpisodes.isNotEmpty()) {
                        epAdapter.submit(currentSeasonEpisodes, watchedIds, progressMap, resolvedCoverUrl)
                    }
                    if (seriesId.isNotBlank()) {
                        withContext(Dispatchers.IO) { db.updateStreamIcon(seriesId, StreamType.SERIES, found) }
                    }
                }
            }
        }

        if (seriesCover.isNotBlank()) {
            binding.ivSeriesPoster.load(seriesCover) {
                size(220, 330)
                placeholder(monogram)
                error(monogram)
                listener(onError = { _, _ -> resolveSeriesHeroCover() })
            }
            binding.ivSeriesBackdrop.load(seriesCover) { size(640, 360) }
        } else {
            binding.ivSeriesPoster.setImageDrawable(monogram)
            resolveSeriesHeroCover()
        }

        binding.rvSeasons.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvEpisodes.layoutManager = LinearLayoutManager(this)
        binding.rvEpisodes.setItemViewCacheSize(20)
        binding.rvEpisodes.clipChildren = false
        binding.rvEpisodes.clipToPadding = false

        epAdapter = EpisodeAdapter { ep, idx -> launchEpisode(ep, currentSeasonEpisodes, idx) }
        binding.rvEpisodes.adapter = epAdapter

        val repo = XtreamRepository(app.okHttpClient, db)
        lifecycleScope.launch {
            watchedIds = withContext(Dispatchers.IO) { db.getWatchedEpisodeIds(seriesId) }
            progressMap = withContext(Dispatchers.IO) { db.getWatchProgressMap() }
            val res = repo.getSeriesDetails(creds, seriesId)
            binding.progressSeries.visibility = View.GONE

            res.onSuccess { details ->
                if (details.backdropUrl.isNotBlank()) {
                    binding.ivSeriesBackdrop.load(details.backdropUrl) { size(800, 450) }
                }
                binding.tvSeriesPlot.text = details.plot.ifBlank { "Selecione a temporada e o episódio abaixo." }
                allEpisodes = details.episodes
                val seasons = allEpisodes.map { it.season }.distinct().sorted()
                val counts = allEpisodes.groupingBy { it.season }.eachCount()

                val metaBits = ArrayList<String>()
                if (details.rating.isNotBlank() && details.rating != "0") metaBits.add("★ ${details.rating}")
                if (details.year.isNotBlank()) metaBits.add(details.year)
                if (details.genre.isNotBlank()) metaBits.add(details.genre.substringBefore(","))
                metaBits.add("${seasons.size} temp. • ${allEpisodes.size} ep.")
                binding.tvSeriesMeta.text = metaBits.joinToString("  •  ")

                val resumeEp = findResumeOrNextEpisode()
                val targetSeason = resumeEp?.season ?: seasons.firstOrNull()

                binding.rvSeasons.adapter = SeasonTabAdapter(
                    seasons = seasons,
                    initialSeason = targetSeason ?: 1,
                    countsBySeason = counts
                ) { selectedSeason ->
                    currentSeasonEpisodes = allEpisodes.filter { it.season == selectedSeason }
                    epAdapter.submit(currentSeasonEpisodes, watchedIds, progressMap, resolvedCoverUrl)
                }

                if (targetSeason != null) {
                    currentSeasonEpisodes = allEpisodes.filter { it.season == targetSeason }
                    epAdapter.submit(currentSeasonEpisodes, watchedIds, progressMap, resolvedCoverUrl)
                    val targetIdx = resumeEp?.let { r -> currentSeasonEpisodes.indexOfFirst { it.id == r.id } }?.coerceAtLeast(0) ?: 0
                    val lm = binding.rvEpisodes.layoutManager as? LinearLayoutManager
                    lm?.scrollToPositionWithOffset(targetIdx, 80)
                }

                updateContinueHeroButton()
                if (binding.btnContinueSeries.visibility == View.VISIBLE) {
                    binding.btnContinueSeries.post { binding.btnContinueSeries.requestFocus() }
                }
            }.onFailure { err ->
                AppToast.show(this@SeriesActivity, "Erro: ${err.message}", longDuration = true)
                finish()
            }
        }
    }

    private fun findResumeOrNextEpisode(): EpisodeItem? {
        if (allEpisodes.isEmpty()) return null
        // 1. Prefer an episode currently in progress (not yet finished)
        val inProgress = allEpisodes.lastOrNull {
            !watchedIds.contains(it.id) && (progressMap["${StreamType.SERIES}:${it.id}"] ?: 0) > 0
        }
        if (inProgress != null) return inProgress
        // 2. Otherwise first unwatched episode
        return allEpisodes.firstOrNull { !watchedIds.contains(it.id) } ?: allEpisodes.firstOrNull()
    }

    private fun updateContinueHeroButton() {
        val target = findResumeOrNextEpisode()
        if (target == null) {
            binding.btnContinueSeries.visibility = View.GONE
            return
        }
        val hasProgress = watchedIds.isNotEmpty() || (progressMap["${StreamType.SERIES}:${target.id}"] ?: 0) > 0
        val verb = if (hasProgress) "Continuar" else "Assistir"
        val epPct = progressMap["${StreamType.SERIES}:${target.id}"] ?: 0
        binding.btnContinueSeries.text = "▶ $verb T${target.season} • E${String.format(java.util.Locale.US, "%02d", target.episodeNum)}"
        binding.btnContinueSeries.visibility = View.VISIBLE
        if (epPct > 0) {
            binding.btnRestartSeries.visibility = View.VISIBLE
            binding.btnRestartSeries.setOnClickListener {
                val seasonEps = allEpisodes.filter { it.season == target.season }
                val idx = seasonEps.indexOfFirst { it.id == target.id }.coerceAtLeast(0)
                launchEpisode(target, seasonEps, idx, startFromBeginning = true)
            }
        } else {
            binding.btnRestartSeries.visibility = View.GONE
        }
        binding.btnContinueSeries.setOnClickListener {
            val seasonEps = allEpisodes.filter { it.season == target.season }
            val idx = seasonEps.indexOfFirst { it.id == target.id }.coerceAtLeast(0)
            launchEpisode(target, seasonEps, idx)
        }
    }

    private fun launchEpisode(ep: EpisodeItem, @Suppress("UNUSED_PARAMETER") seasonEpisodes: List<EpisodeItem>, @Suppress("UNUSED_PARAMETER") idx: Int, startFromBeginning: Boolean = false) {
        val playlist = if (allEpisodes.isNotEmpty()) allEpisodes else seasonEpisodes
        val globalIdx = playlist.indexOfFirst { it.id == ep.id }.coerceAtLeast(0)
        val url = creds.buildEpisodeUrl(ep.id, ep.containerExtension)
        val ids = ArrayList(playlist.map { it.id })
        val titles = ArrayList(playlist.map { "$seriesName — T${it.season}E${it.episodeNum}" })
        val exts = ArrayList(playlist.map { it.containerExtension })

        val i = Intent(this@SeriesActivity, PlayerActivity::class.java).apply {
            putExtra("title", "$seriesName — T${ep.season}E${ep.episodeNum}")
            putExtra("url", url)
            putExtra("stream_id", ep.id)
            putExtra("series_id", seriesId)
            putExtra("stream_type", StreamType.SERIES)
            putStringArrayListExtra("ep_ids", ids)
            putStringArrayListExtra("ep_titles", titles)
            putStringArrayListExtra("ep_exts", exts)
            putExtra("ep_index", globalIdx)
            putExtra("plot", ep.plot.ifBlank { binding.tvSeriesPlot.text?.toString().orEmpty() })
            putExtra("start_from_beginning", startFromBeginning)
        }
        startActivity(i)
        MotionUtils.applyOpenTransition(this)
    }

    override fun finish() {
        super.finish()
        MotionUtils.applyCloseTransition(this)
    }

    override fun onResume() {
        super.onResume()
        if (seriesId.isNotBlank() && allEpisodes.isNotEmpty()) {
            lifecycleScope.launch {
                watchedIds = withContext(Dispatchers.IO) { db.getWatchedEpisodeIds(seriesId) }
                progressMap = withContext(Dispatchers.IO) { db.getWatchProgressMap() }
                if (currentSeasonEpisodes.isNotEmpty()) {
                    epAdapter.submit(currentSeasonEpisodes, watchedIds, progressMap, resolvedCoverUrl)
                }
                updateContinueHeroButton()
            }
        }
    }
}
