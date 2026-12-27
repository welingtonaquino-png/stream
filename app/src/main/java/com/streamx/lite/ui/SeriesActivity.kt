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
import com.streamx.lite.model.EpisodeItem
import com.streamx.lite.model.StreamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SeriesActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySeriesBinding
    private lateinit var db: IptvDatabase
    private lateinit var epAdapter: EpisodeAdapter
    private var seriesId: String = ""
    private var allEpisodes: List<EpisodeItem> = emptyList()
    private var currentSeasonEpisodes: List<EpisodeItem> = emptyList()
    private var watchedIds: Set<String> = emptySet()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeUtils.wrapContextWithFontScale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeviceUtils.applyOrientationForDevice(this)
        binding = ActivitySeriesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.setBackgroundColor(ThemeUtils.bgColor(this))
        binding.tvSeriesTitle.setTextColor(ThemeUtils.accentColor(this))

        val creds = PrefsManager(this).getCredentials() ?: run {
            finish()
            return
        }
        db = IptvDatabase(this)
        seriesId = intent.getStringExtra("series_id").orEmpty()
        val seriesName = intent.getStringExtra("series_name").orEmpty()
        val seriesCover = intent.getStringExtra("series_cover").orEmpty()

        binding.tvSeriesTitle.text = seriesName
        binding.tvSeriesMeta.text = "Carregando episódios..."

        val app = application as StreamXApp
        val artworkResolver = ArtworkFallbackResolver(app.imageOkHttpClient, db)
        val monogram = ArtworkFallbackResolver.createMonogramDrawable(seriesName, isPoster = true)

        fun resolveSeriesHeroCover() {
            lifecycleScope.launch {
                val found = artworkResolver.resolveCoverByName(seriesName, StreamType.SERIES)
                if (!found.isNullOrBlank()) {
                    binding.ivSeriesPoster.load(found) {
                        size(220, 330)
                        placeholder(monogram)
                        error(monogram)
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
        } else {
            binding.ivSeriesPoster.setImageDrawable(monogram)
            resolveSeriesHeroCover()
        }

        binding.rvSeasons.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvEpisodes.layoutManager = LinearLayoutManager(this)

        epAdapter = EpisodeAdapter { ep, idx ->
            val url = creds.buildEpisodeUrl(ep.id, ep.containerExtension)
            val ids = ArrayList(currentSeasonEpisodes.map { it.id })
            val titles = ArrayList(currentSeasonEpisodes.map { "$seriesName — T${it.season}E${it.episodeNum}" })
            val exts = ArrayList(currentSeasonEpisodes.map { it.containerExtension })

            val i = Intent(this@SeriesActivity, PlayerActivity::class.java).apply {
                putExtra("title", "$seriesName — T${ep.season}E${ep.episodeNum}")
                putExtra("url", url)
                putExtra("stream_id", ep.id)
                putExtra("series_id", seriesId)
                putExtra("stream_type", StreamType.SERIES)
                putStringArrayListExtra("ep_ids", ids)
                putStringArrayListExtra("ep_titles", titles)
                putStringArrayListExtra("ep_exts", exts)
                putExtra("ep_index", idx)
            }
            startActivity(i)
        }
        binding.rvEpisodes.adapter = epAdapter

        val repo = XtreamRepository(app.okHttpClient, db)
        lifecycleScope.launch {
            watchedIds = withContext(Dispatchers.IO) { db.getWatchedEpisodeIds(seriesId) }
            val res = repo.getSeriesDetails(creds, seriesId)
            binding.progressSeries.visibility = View.GONE

            res.onSuccess { details ->
                binding.tvSeriesPlot.text = details.plot.ifBlank { "Selecione a temporada e o episódio abaixo." }
                allEpisodes = details.episodes
                val seasons = allEpisodes.map { it.season }.distinct().sorted()
                binding.tvSeriesMeta.text = "${seasons.size} temporada(s) • ${allEpisodes.size} episódio(s)"
                val nextUnwatched = allEpisodes.firstOrNull { !watchedIds.contains(it.id) }
                val targetSeason = nextUnwatched?.season ?: seasons.firstOrNull()

                binding.rvSeasons.adapter = SeasonTabAdapter(
                    seasons = seasons,
                    initialSeason = targetSeason ?: 1
                ) { selectedSeason ->
                    currentSeasonEpisodes = allEpisodes.filter { it.season == selectedSeason }
                    epAdapter.submit(currentSeasonEpisodes, watchedIds)
                }

                if (targetSeason != null) {
                    currentSeasonEpisodes = allEpisodes.filter { it.season == targetSeason }
                    epAdapter.submit(currentSeasonEpisodes, watchedIds)
                    val nextIdx = currentSeasonEpisodes.indexOfFirst { !watchedIds.contains(it.id) }.coerceAtLeast(0)
                    val lm = binding.rvEpisodes.layoutManager as? LinearLayoutManager
                    lm?.scrollToPositionWithOffset(nextIdx, 80)
                    binding.rvEpisodes.post {
                        binding.rvEpisodes.findViewHolderForAdapterPosition(nextIdx)?.itemView?.requestFocus()
                    }
                }
            }.onFailure { err ->
                Toast.makeText(this@SeriesActivity, "Erro: ${err.message}", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (seriesId.isNotBlank() && currentSeasonEpisodes.isNotEmpty()) {
            lifecycleScope.launch {
                watchedIds = withContext(Dispatchers.IO) { db.getWatchedEpisodeIds(seriesId) }
                epAdapter.submit(currentSeasonEpisodes, watchedIds)
            }
        }
    }
}
