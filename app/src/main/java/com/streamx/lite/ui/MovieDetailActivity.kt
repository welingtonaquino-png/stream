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
import com.streamx.lite.R
import com.streamx.lite.StreamXApp
import com.streamx.lite.data.ArtworkFallbackResolver
import com.streamx.lite.data.IptvDatabase
import com.streamx.lite.data.PrefsManager
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ActivityMovieDetailBinding
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MovieDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMovieDetailBinding
    private lateinit var prefs: PrefsManager
    private lateinit var db: IptvDatabase
    private lateinit var repo: XtreamRepository
    private lateinit var artworkResolver: ArtworkFallbackResolver

    private var vodId: String = ""
    private var vodTitle: String = ""
    private var vodCover: String = ""
    private var vodExt: String = "mp4"
    private var categoryId: String = ""
    private var isFav: Boolean = false
    private var hideBlocked: Boolean = false
    private var savedPosMs: Long = 0L
    private var currentPlot: String = ""

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeUtils.wrapContextWithFontScale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DeviceUtils.applyOrientationForDevice(this)
        binding = ActivityMovieDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.movieDetailRoot.setBackgroundColor(ThemeUtils.bgColor(this))
        binding.movieDetailScroll.setBackgroundColor(ThemeUtils.bgColor(this))
        if (DeviceUtils.isCompactMobile(this)) {
            val dp = resources.displayMetrics.density
            binding.ivMoviePoster.layoutParams = binding.ivMoviePoster.layoutParams.apply {
                width = (88 * dp).toInt()
                height = (130 * dp).toInt()
            }
            binding.tvMovieTitle.textSize = 18f
        }

        val app = application as StreamXApp
        prefs = PrefsManager(this)
        db = app.database
        repo = XtreamRepository(app.okHttpClient, db)
        artworkResolver = ArtworkFallbackResolver(app.imageOkHttpClient, db)

        vodId = intent.getStringExtra(EXTRA_VOD_ID).orEmpty()
        vodTitle = intent.getStringExtra(EXTRA_VOD_TITLE).orEmpty()
        vodCover = intent.getStringExtra(EXTRA_VOD_COVER).orEmpty()
        vodExt = intent.getStringExtra(EXTRA_VOD_EXT).orEmpty().ifBlank { "mp4" }
        categoryId = intent.getStringExtra(EXTRA_CATEGORY_ID).orEmpty()
        isFav = intent.getBooleanExtra(EXTRA_IS_FAV, false)
        hideBlocked = intent.getBooleanExtra(EXTRA_HIDE_BLOCKED, prefs.hasParentalPin())

        binding.tvMovieTitle.text = vodTitle
        updateFavButton()
        if (vodCover.isNotBlank()) {
            binding.ivMoviePoster.load(vodCover) {
                placeholder(R.drawable.ic_placeholder_tv)
                error(R.drawable.ic_placeholder_tv)
            }
            binding.ivMovieBackdrop.load(vodCover) { crossfade(true) }
        }

        binding.btnMoviePlay.setOnClickListener { launchMovie(startFromBeginning = false) }
        binding.btnMovieRestart.setOnClickListener { launchMovie(startFromBeginning = true) }
        binding.btnMovieFav.setOnClickListener {
            lifecycleScope.launch {
                val nowFav = withContext(Dispatchers.IO) { db.toggleFavorite(vodId, StreamType.VOD) }
                isFav = nowFav
                updateFavButton()
                AppToast.show(this@MovieDetailActivity, if (nowFav) "Adicionado aos Favoritos" else "Removido dos Favoritos", longDuration = false)
            }
        }

        binding.rvRelatedMovies.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvRelatedMovies.setItemViewCacheSize(16)
        binding.btnMoviePlay.post { binding.btnMoviePlay.requestFocus() }

        loadDetailsAndRelated()
    }

    override fun onResume() {
        super.onResume()
        refreshWatchProgress()
    }

    override fun finish() {
        super.finish()
        MotionUtils.applyCloseTransition(this)
    }

    private fun updateFavButton() {
        binding.btnMovieFav.text = if (isFav) "★ Favorito" else "☆ Favoritar"
    }

    private fun refreshWatchProgress() {
        lifecycleScope.launch {
            savedPosMs = withContext(Dispatchers.IO) { db.getWatchPosition(vodId, StreamType.VOD) }
            if (savedPosMs > 15_000L) {
                val mins = (savedPosMs / 60_000L).coerceAtLeast(1L)
                binding.btnMoviePlay.text = "▶ Continuar (${mins} min)"
                binding.btnMovieRestart.visibility = View.VISIBLE
            } else {
                binding.btnMoviePlay.text = "▶ Assistir"
                binding.btnMovieRestart.visibility = View.GONE
            }
        }
    }

    private fun loadDetailsAndRelated() {
        val creds = prefs.getCredentials() ?: return
        binding.progressMovie.visibility = View.VISIBLE
        lifecycleScope.launch {
            val details = repo.getVodDetails(creds, vodId)
            binding.progressMovie.visibility = View.GONE

            val resolvedTitle = details?.title?.ifBlank { vodTitle } ?: vodTitle
            binding.tvMovieTitle.text = resolvedTitle
            currentPlot = details?.plot.orEmpty()
            binding.tvMoviePlot.text = currentPlot.ifBlank { "Sem sinopse disponível para este filme." }

            val metaParts = mutableListOf<String>()
            val rating = details?.rating.orEmpty()
            val year = details?.year.orEmpty()
            val duration = details?.duration.orEmpty()
            val genre = details?.genre.orEmpty()
            if (rating.isNotBlank() && rating != "0") metaParts.add("★ $rating")
            if (year.isNotBlank()) metaParts.add(year)
            if (duration.isNotBlank()) metaParts.add(duration)
            if (genre.isNotBlank()) metaParts.add(genre)
            metaParts.add(vodExt.uppercase())
            binding.tvMovieMeta.text = metaParts.joinToString("  •  ")

            val credits = listOfNotNull(
                details?.director?.takeIf { it.isNotBlank() }?.let { "Dir.: $it" },
                details?.cast?.takeIf { it.isNotBlank() }?.let { "Elenco: $it" }
            ).joinToString("  •  ")
            if (credits.isNotBlank()) {
                binding.tvMovieCredits.text = credits
                binding.tvMovieCredits.visibility = View.VISIBLE
            }

            val resolvedCover = details?.coverUrl.orEmpty()
            if (resolvedCover.isNotBlank()) {
                binding.ivMoviePoster.load(resolvedCover) {
                    placeholder(R.drawable.ic_placeholder_tv)
                    error(R.drawable.ic_placeholder_tv)
                }
            }
            val resolvedBackdrop = details?.backdropUrl.orEmpty()
            if (resolvedBackdrop.isNotBlank()) {
                binding.ivMovieBackdrop.load(resolvedBackdrop) { crossfade(true) }
            }

            // Related movies from same category
            if (categoryId.isNotBlank() && categoryId != "ALL") {
                val related = withContext(Dispatchers.IO) {
                    db.getStreamsPaged(StreamType.VOD, categoryId, "", false, hideBlocked, 18, 0)
                        .filter { it.streamId != vodId }
                }
                val progressMap = withContext(Dispatchers.IO) { db.getWatchProgressMap() }
                if (related.isNotEmpty()) {
                    binding.tvRelatedHeader.visibility = View.VISIBLE
                    val adapter = PosterGridAdapter(
                        scope = lifecycleScope,
                        artworkResolver = artworkResolver,
                        onClick = { picked ->
                            val i = Intent(this@MovieDetailActivity, MovieDetailActivity::class.java).apply {
                                putExtra(EXTRA_VOD_ID, picked.streamId)
                                putExtra(EXTRA_VOD_TITLE, picked.name)
                                putExtra(EXTRA_VOD_COVER, picked.iconUrl)
                                putExtra(EXTRA_VOD_EXT, picked.containerExtension)
                                putExtra(EXTRA_CATEGORY_ID, picked.categoryId)
                                putExtra(EXTRA_IS_FAV, picked.isFavorite)
                                putExtra(EXTRA_HIDE_BLOCKED, hideBlocked)
                            }
                            startActivity(i)
                            MotionUtils.applyOpenTransition(this@MovieDetailActivity)
                            finish()
                        },
                        onToggleFavorite = { item, pos ->
                            lifecycleScope.launch {
                                val fav = withContext(Dispatchers.IO) { db.toggleFavorite(item.streamId, StreamType.VOD) }
                                (binding.rvRelatedMovies.adapter as? PosterGridAdapter)?.updateFavoriteAt(pos, fav)
                            }
                        }
                    ).apply {
                        setWatchProgress(progressMap)
                        setHorizontalMode(true)
                        replaceAll(related)
                    }
                    binding.rvRelatedMovies.adapter = adapter
                }
            }
        }
    }

    private fun launchMovie(startFromBeginning: Boolean) {
        val creds = prefs.getCredentials() ?: return
        val url = creds.buildVodUrl(vodId, vodExt)
        val i = Intent(this, PlayerActivity::class.java).apply {
            putExtra("title", vodTitle)
            putExtra("url", url)
            putExtra("stream_type", StreamType.VOD)
            putExtra("stream_id", vodId)
            putExtra("plot", currentPlot)
            putExtra("start_from_beginning", startFromBeginning)
        }
        startActivity(i)
        MotionUtils.applyOpenTransition(this)
    }

    companion object {
        const val EXTRA_VOD_ID = "vod_id"
        const val EXTRA_VOD_TITLE = "vod_title"
        const val EXTRA_VOD_COVER = "vod_cover"
        const val EXTRA_VOD_EXT = "vod_ext"
        const val EXTRA_CATEGORY_ID = "category_id"
        const val EXTRA_IS_FAV = "is_fav"
        const val EXTRA_HIDE_BLOCKED = "hide_blocked"
    }
}
