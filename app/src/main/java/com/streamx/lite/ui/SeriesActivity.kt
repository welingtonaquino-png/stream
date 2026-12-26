package com.streamx.lite.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivitySeriesBinding
import com.streamx.lite.model.EpisodeItem
import com.streamx.lite.model.StreamType
import kotlinx.coroutines.launch

class SeriesActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySeriesBinding
    private var allEpisodes: List<EpisodeItem> = emptyList()
    private var currentSeasonEpisodes: List<EpisodeItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySeriesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val creds = PrefsManager(this).getCredentials() ?: run {
            finish()
            return
        }
        val seriesId = intent.getStringExtra("series_id").orEmpty()
        val seriesName = intent.getStringExtra("series_name").orEmpty()

        binding.tvSeriesTitle.text = seriesName
        binding.rvSeasons.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvEpisodes.layoutManager = LinearLayoutManager(this)

        val epAdapter = EpisodeAdapter { ep, idx ->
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

        val repo = XtreamRepository((application as StreamXApp).okHttpClient, IptvDatabase(this))
        lifecycleScope.launch {
            val res = repo.getSeriesDetails(creds, seriesId)
            binding.progressSeries.visibility = View.GONE

            res.onSuccess { details ->
                binding.tvSeriesPlot.text = details.plot.ifBlank { "Selecione a temporada e o episódio:" }
                allEpisodes = details.episodes
                val seasons = allEpisodes.map { it.season }.distinct().sorted()
                binding.rvSeasons.adapter = SeasonTabAdapter(seasons) { selectedSeason ->
                    currentSeasonEpisodes = allEpisodes.filter { it.season == selectedSeason }
                    epAdapter.submit(currentSeasonEpisodes)
                }
                val firstSeason = seasons.firstOrNull()
                if (firstSeason != null) {
                    currentSeasonEpisodes = allEpisodes.filter { it.season == firstSeason }
                    epAdapter.submit(currentSeasonEpisodes)
                }
            }.onFailure { err ->
                Toast.makeText(this@SeriesActivity, "Erro: ${err.message}", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }
}
