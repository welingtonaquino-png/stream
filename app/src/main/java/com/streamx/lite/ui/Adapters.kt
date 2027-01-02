package com.streamx.lite.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.streamx.lite.R
import com.streamx.lite.data.ArtworkFallbackResolver
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ItemCategoryBinding
import com.streamx.lite.databinding.ItemChannelEpgBinding
import com.streamx.lite.databinding.ItemEpisodeBinding
import com.streamx.lite.databinding.ItemPosterBinding
import com.streamx.lite.databinding.ItemQuickChannelBinding
import com.streamx.lite.model.CategoryItem
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.EpgNowNext
import com.streamx.lite.model.EpisodeItem
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

class CategoryAdapter(
    private val onSelect: (CategoryItem) -> Unit,
    private val onLongClick: (CategoryItem) -> Unit = {}
) : RecyclerView.Adapter<CategoryAdapter.VH>() {

    companion object {
        internal val CLEAN_CAT_PREFIX_RE = Regex("""(?i)^(?:\[?\s*(?:CANAIS|CANAL|TV|LIVE|BR|BRA|BRASIL)\s*\]?\s*[\|\-:•/]+\s*)+""")
        internal fun cleanCategoryDisplayName(raw: String): String {
            val cleaned = CLEAN_CAT_PREFIX_RE.replace(raw, "").trim()
            return if (cleaned.isNotEmpty()) cleaned else raw.trim()
        }
    }

    private val items = ArrayList<CategoryItem>()
    private var selectedId: String = "ALL"

    fun submit(list: List<CategoryItem>, selected: String = "ALL") {
        items.clear()
        items.addAll(list)
        selectedId = selected
        notifyDataSetChanged()
    }

    fun setSelected(id: String) {
        if (selectedId == id) return
        val oldId = selectedId
        selectedId = id
        val oldIdx = items.indexOfFirst { it.id == oldId }
        val newIdx = items.indexOfFirst { it.id == id }
        if (oldIdx >= 0) notifyItemChanged(oldIdx, "SELECTED")
        if (newIdx >= 0) notifyItemChanged(newIdx, "SELECTED")
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains("SELECTED")) {
            val isSel = items[position].id == selectedId
            holder.binding.root.isSelected = isSel
            holder.binding.viewCatAccentBar.visibility = if (isSel) View.VISIBLE else View.INVISIBLE
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    inner class VH(val binding: ItemCategoryBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemCategoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val pinPrefix = if (item.isPinned) "📌 " else ""
        val lockPrefix = if (item.isLocked) "🔒 " else ""
        val displayName = cleanCategoryDisplayName(item.name)
        holder.binding.tvCategoryName.text = "$pinPrefix$lockPrefix$displayName"
        if (item.count > 0) {
            holder.binding.tvCategoryCount.text = item.count.toString()
            holder.binding.tvCategoryCount.visibility = View.VISIBLE
        } else {
            holder.binding.tvCategoryCount.visibility = View.GONE
        }
        val isSel = item.id == selectedId
        holder.binding.root.isSelected = isSel
        holder.binding.viewCatAccentBar.visibility = if (isSel) View.VISIBLE else View.INVISIBLE
        holder.binding.root.setOnClickListener {
            onSelect(item)
        }
        MotionUtils.resetTransforms(holder.binding.root)
        holder.binding.root.setOnFocusChangeListener { v, hasFocus ->
            MotionUtils.animateFocusShift(v, hasFocus, shiftDp = 3f)
        }
        holder.binding.root.setOnLongClickListener {
            onLongClick(item)
            true
        }
    }

    override fun getItemCount(): Int = items.size
}

class QuickChannelAdapter(
    private val scope: CoroutineScope,
    private val repo: XtreamRepository,
    private val creds: Credentials,
    items: List<StreamItem>,
    private var activeId: String,
    private val onPick: (StreamItem) -> Unit,
    private val onLongClickFav: (StreamItem) -> Unit
) : RecyclerView.Adapter<QuickChannelAdapter.VH>() {

    private val itemList = ArrayList<StreamItem>(items)
    private val activeJobs = ConcurrentHashMap.newKeySet<Job>()
    private val epgLimiter = Semaphore(1)
    private var settleJob: Job? = null
    private var attachedRv: RecyclerView? = null

    @Volatile
    private var bindGeneration = 0

    @Volatile
    private var lastScrollAtMs = 0L

    @Volatile
    private var scrollingFast = false

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState != RecyclerView.SCROLL_STATE_IDLE) {
                markScrolling()
            } else {
                scheduleVisibleEpgAfterSettle(420L)
            }
        }

        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            if (dy != 0 || dx != 0) {
                markScrolling()
                scheduleVisibleEpgAfterSettle(450L)
            }
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRv = recyclerView
        recyclerView.removeOnScrollListener(scrollListener)
        recyclerView.addOnScrollListener(scrollListener)
        scheduleVisibleEpgAfterSettle(380L)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        recyclerView.removeOnScrollListener(scrollListener)
        if (attachedRv == recyclerView) attachedRv = null
        cancelPendingLoads()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    fun notifyKeyScroll() {
        markScrolling()
        scheduleVisibleEpgAfterSettle(480L)
    }

    private fun markScrolling() {
        scrollingFast = true
        lastScrollAtMs = android.os.SystemClock.elapsedRealtime()
        settleJob?.cancel()
        cancelEpgJobsOnly()
    }

    private fun cancelEpgJobsOnly() {
        bindGeneration++
        for (j in activeJobs) j.cancel()
        activeJobs.clear()
    }

    fun updateItems(newItems: List<StreamItem>, newActiveId: String) {
        cancelPendingLoads()
        scrollingFast = true
        lastScrollAtMs = android.os.SystemClock.elapsedRealtime()
        activeId = newActiveId
        itemList.clear()
        itemList.addAll(newItems)
        notifyDataSetChanged()
        scheduleVisibleEpgAfterSettle(420L)
    }

    fun cancelPendingLoads() {
        settleJob?.cancel()
        settleJob = null
        cancelEpgJobsOnly()
    }

    private fun scheduleVisibleEpgAfterSettle(delayMs: Long) {
        settleJob?.cancel()
        settleJob = scope.launch {
            delay(delayMs)
            val elapsed = android.os.SystemClock.elapsedRealtime() - lastScrollAtMs
            if (elapsed < 380L) {
                delay(400L - elapsed)
            }
            scrollingFast = false
            loadVisibleRowsEpg()
        }
    }

    private fun loadVisibleRowsEpg() {
        val rv = attachedRv ?: return
        val lm = rv.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        if (first < 0 || last < first) return

        val gen = bindGeneration
        val job = scope.launch {
            for (pos in first..last) {
                if (gen != bindGeneration || scrollingFast) return@launch
                val item = itemList.getOrNull(pos) ?: continue
                val fastCached = repo.getCachedEpg(item.streamId, item.name)
                if (fastCached?.now != null) {
                    val vh = rv.findViewHolderForAdapterPosition(pos) as? VH
                    if (vh != null && vh.bindingAdapterPosition == pos) {
                        bindEpg(vh.binding, fastCached)
                    }
                    continue
                }
                val epg = epgLimiter.withPermit {
                    if (gen != bindGeneration || scrollingFast) return@withPermit null
                    repo.getShortEpgNowNext(creds, item.streamId, item.name)
                } ?: continue
                if (gen != bindGeneration || scrollingFast) return@launch
                val vh = rv.findViewHolderForAdapterPosition(pos) as? VH
                if (vh != null && vh.bindingAdapterPosition == pos) {
                    bindEpg(vh.binding, epg)
                }
                if (epg.now != null) {
                    for (otherPos in first..last) {
                        if (otherPos == pos) continue
                        val otherItem = itemList.getOrNull(otherPos) ?: continue
                        val otherCached = repo.getCachedEpg(otherItem.streamId, otherItem.name)
                        if (otherCached?.now != null) {
                            val ovh = rv.findViewHolderForAdapterPosition(otherPos) as? VH
                            if (ovh != null && ovh.bindingAdapterPosition == otherPos) {
                                bindEpg(ovh.binding, otherCached)
                            }
                        }
                    }
                }
            }
        }
        activeJobs.add(job)
        job.invokeOnCompletion { activeJobs.remove(job) }
    }

    inner class VH(val binding: ItemQuickChannelBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemQuickChannelBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = itemList[position]

        val isActive = item.streamId == activeId
        holder.binding.root.isSelected = isActive
        holder.binding.tvQuickLiveDot.visibility = if (isActive) View.VISIBLE else View.GONE
        holder.binding.tvQuickNum.text = String.format(java.util.Locale.US, "%03d", position + 1)
        holder.binding.tvQuickName.text = item.name

        val quickMonogram = ArtworkFallbackResolver.createMonogramDrawable(item.name, isPoster = false)
        if (item.iconUrl.isNotBlank()) {
            holder.binding.ivQuickLogo.load(item.iconUrl) {
                size(64, 64)
                crossfade(false)
                placeholder(quickMonogram)
                error(quickMonogram)
            }
        } else {
            holder.binding.ivQuickLogo.setImageDrawable(quickMonogram)
        }

        val cached = repo.getCachedEpg(item.streamId, item.name)
        if (cached?.now != null) {
            bindEpg(holder.binding, cached)
        } else {
            holder.binding.tvQuickEpg.text = "Ao vivo"
            holder.binding.tvQuickTime.text = ""
            holder.binding.progressQuickEpg.visibility = View.INVISIBLE
        }

        holder.binding.root.setOnClickListener {
            activeId = item.streamId
            cancelPendingLoads()
            onPick(item)
        }
        holder.binding.root.setOnLongClickListener {
            onLongClickFav(item)
            true
        }
    }

    private fun bindEpg(b: ItemQuickChannelBinding, epg: EpgNowNext) {
        val now = epg.now
        if (now != null) {
            b.tvQuickEpg.text = now.title
            b.tvQuickTime.text = if (now.startLabel.isNotEmpty()) "${now.startLabel}-${now.endLabel}" else ""
            b.progressQuickEpg.progress = now.progressPercent()
            b.progressQuickEpg.visibility = View.VISIBLE
        } else {
            b.tvQuickEpg.text = "Programação ao vivo"
            b.tvQuickTime.text = ""
            b.progressQuickEpg.visibility = View.INVISIBLE
        }
    }

    override fun getItemCount(): Int = itemList.size
}

class ChannelGuideAdapter(
    private val scope: CoroutineScope,
    private val repo: XtreamRepository,
    private val artworkResolver: ArtworkFallbackResolver,
    private val creds: Credentials,
    private val onFocusChannel: (StreamItem, EpgNowNext?) -> Unit,
    private val onClickChannel: (StreamItem, EpgNowNext?) -> Unit,
    private val onToggleFavorite: (StreamItem, Int) -> Unit,
    private val onLongClickChannel: ((StreamItem, Int) -> Unit)? = null
) : RecyclerView.Adapter<ChannelGuideAdapter.VH>() {

    companion object {
        private val QUAL_4K_RE = Regex("""(?:^|[\s\[\(\|\-])(4K|UHD|2160P)(?:$|[\s\]\)\|\-])""")
        private val QUAL_FHD_RE = Regex("""(?:^|[\s\[\(\|\-])(FHD|FULL\s*HD|1080P)(?:$|[\s\]\)\|\-])""")
        private val QUAL_HD_RE = Regex("""(?:^|[\s\[\(\|\-])(HD|720P)(?:$|[\s\]\)\|\-])""")
        private val QUAL_SD_RE = Regex("""(?:^|[\s\[\(\|\-])(SD|480P)(?:$|[\s\]\)\|\-])""")
        private val QUAL_STRIP_RE = Regex("""(?i)[\s\[\(\|\-]*(?:4K|UHD|2160P|FULL\s*HD|FHD|1080P|720P|480P| HD | SD )[\s\]\)\|\-]*""")
        private val MULTI_SPACE_RE = Regex("""\s+""")
    }

    private val items = ArrayList<StreamItem>()
    private var activeStreamId: String = ""

    fun replaceAll(newItems: List<StreamItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun append(moreItems: List<StreamItem>) {
        val start = items.size
        items.addAll(moreItems)
        notifyItemRangeInserted(start, moreItems.size)
    }

    fun setActiveStream(streamId: String) {
        if (activeStreamId == streamId) return
        val oldId = activeStreamId
        activeStreamId = streamId
        val oldIdx = items.indexOfFirst { it.streamId == oldId }
        val newIdx = items.indexOfFirst { it.streamId == streamId }
        if (oldIdx >= 0) notifyItemChanged(oldIdx, "ACTIVE")
        if (newIdx >= 0) notifyItemChanged(newIdx, "ACTIVE")
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains("ACTIVE")) {
            val item = items.getOrNull(position) ?: return
            val isPlayingNow = item.streamId == activeStreamId
            holder.binding.root.isSelected = isPlayingNow
            holder.binding.dotLivePlaying.visibility = if (isPlayingNow && item.type == StreamType.LIVE) View.VISIBLE else View.GONE
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    fun findPositionByStreamId(streamId: String): Int =
        items.indexOfFirst { it.streamId == streamId }

    fun updateFavoriteAt(position: Int, isFav: Boolean) {
        if (position in items.indices) {
            items[position] = items[position].copy(isFavorite = isFav)
            notifyItemChanged(position)
        }
    }

    fun removeAt(position: Int) {
        if (position in items.indices) {
            items.removeAt(position)
            notifyItemRemoved(position)
            notifyItemRangeChanged(position, (items.size - position).coerceAtLeast(0))
        }
    }

    inner class VH(val binding: ItemChannelEpgBinding) : RecyclerView.ViewHolder(binding.root) {
        var epgJob: Job? = null
        var logoJob: Job? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemChannelEpgBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.epgJob?.cancel()
        holder.logoJob?.cancel()

        val isPlayingNow = item.streamId == activeStreamId
        holder.binding.root.isSelected = isPlayingNow
        holder.binding.dotLivePlaying.visibility = if (isPlayingNow && item.type == StreamType.LIVE) View.VISIBLE else View.GONE
        holder.binding.tvChannelNum.text = String.format(java.util.Locale.US, "%03d", position + 1)
        val (cleanName, qualityTag) = splitChannelQuality(item.name)
        holder.binding.tvName.text = if (item.tvArchive && item.type == StreamType.LIVE) "↺ $cleanName" else cleanName
        if (qualityTag != null && item.type == StreamType.LIVE) {
            holder.binding.tvQualityBadge.text = qualityTag
            holder.binding.tvQualityBadge.visibility = View.VISIBLE
            when (qualityTag) {
                "4K" -> {
                    holder.binding.tvQualityBadge.setBackgroundResource(R.drawable.bg_badge_4k)
                    holder.binding.tvQualityBadge.setTextColor(Color.parseColor("#FBBF24"))
                }
                "FHD" -> {
                    holder.binding.tvQualityBadge.setBackgroundResource(R.drawable.bg_badge_fhd)
                    holder.binding.tvQualityBadge.setTextColor(Color.parseColor("#38BDF8"))
                }
                "HD" -> {
                    holder.binding.tvQualityBadge.setBackgroundResource(R.drawable.bg_badge_hd)
                    holder.binding.tvQualityBadge.setTextColor(Color.parseColor("#60A5FA"))
                }
                else -> {
                    holder.binding.tvQualityBadge.setBackgroundResource(R.drawable.bg_badge_sd)
                    holder.binding.tvQualityBadge.setTextColor(Color.parseColor("#CBD5E1"))
                }
            }
        } else {
            holder.binding.tvQualityBadge.visibility = View.GONE
        }
        holder.binding.btnFavorite.text = if (item.isFavorite) "★" else "☆"

        val monogram = ArtworkFallbackResolver.createMonogramDrawable(item.name, isPoster = false)
        val boundId = item.streamId

        fun isStillBound(): Boolean {
            val idx = holder.bindingAdapterPosition
            return idx != RecyclerView.NO_POSITION && idx < items.size && items[idx].streamId == boundId
        }

        fun triggerLogoFallback() {
            if (!isStillBound()) return
            val cachedFallback = artworkResolver.getCachedFallback(item)
            if (!cachedFallback.isNullOrBlank()) {
                val idx = holder.bindingAdapterPosition
                if (idx != RecyclerView.NO_POSITION && idx < items.size && items[idx].streamId == boundId) {
                    items[idx] = items[idx].copy(iconUrl = cachedFallback)
                    holder.binding.ivLogo.load(cachedFallback) {
                        size(96, 96)
                        crossfade(false)
                        placeholder(monogram)
                        error(monogram)
                    }
                }
                return
            }
            holder.logoJob?.cancel()
            holder.logoJob = scope.launch {
                delay(240L)
                if (!isStillBound()) return@launch
                val fallback = artworkResolver.resolveFallback(item)
                val idx = holder.bindingAdapterPosition
                if (!fallback.isNullOrBlank() && idx != RecyclerView.NO_POSITION && idx < items.size && items[idx].streamId == boundId) {
                    items[idx] = items[idx].copy(iconUrl = fallback)
                    holder.binding.ivLogo.load(fallback) {
                        size(96, 96)
                        crossfade(false)
                        placeholder(monogram)
                        error(monogram)
                    }
                }
            }
        }

        if (item.iconUrl.isNotBlank()) {
            holder.binding.ivLogo.load(item.iconUrl) {
                size(96, 96)
                crossfade(false)
                placeholder(monogram)
                error(monogram)
                listener(onError = { _, _ -> triggerLogoFallback() })
            }
        } else {
            holder.binding.ivLogo.setImageDrawable(monogram)
            triggerLogoFallback()
        }

        if (item.type == StreamType.LIVE) {
            val cached = repo.getCachedEpg(item.streamId, item.name)
            if (cached != null) {
                bindEpg(holder.binding, cached)
            } else {
                holder.binding.tvEpgNow.text = "Sem guia no momento"
                holder.binding.tvEpgTime.text = ""
                holder.binding.progressEpg.visibility = View.GONE
                holder.binding.tvEpgNext.text = ""

                holder.epgJob = scope.launch {
                    delay(200L)
                    if (!isStillBound()) return@launch
                    val epg = repo.getShortEpgNowNext(creds, item.streamId, item.name)
                    if (isStillBound()) {
                        bindEpg(holder.binding, epg)
                        if (holder.binding.root.hasFocus() || item.streamId == activeStreamId) {
                            onFocusChannel(item, epg)
                        }
                    }
                }
            }
        } else {
            holder.binding.tvEpgNow.text = if (item.type == StreamType.VOD) "Filme Sob Demanda" else "Série"
            holder.binding.tvEpgTime.text = item.containerExtension.uppercase()
            holder.binding.progressEpg.progress = 0
            holder.binding.tvEpgNext.text = ""
        }

        MotionUtils.resetTransforms(holder.binding.root)
        holder.binding.tvName.isSelected = holder.binding.root.hasFocus()
        holder.binding.root.setOnFocusChangeListener { v, hasFocus ->
            holder.binding.tvName.isSelected = hasFocus
            MotionUtils.animateFocusShift(v, hasFocus, shiftDp = 4f)
            if (hasFocus) {
                onFocusChannel(item, repo.getCachedEpg(item.streamId, item.name))
            }
        }
        holder.binding.root.setOnClickListener {
            onClickChannel(item, repo.getCachedEpg(item.streamId, item.name))
        }
        holder.binding.root.isLongClickable = true
        holder.binding.root.setOnLongClickListener {
            val idx = holder.bindingAdapterPosition
            if (idx != RecyclerView.NO_POSITION && onLongClickChannel != null) {
                onLongClickChannel.invoke(item, idx)
                true
            } else false
        }
        holder.binding.btnFavorite.setOnClickListener {
            val idx = holder.bindingAdapterPosition
            if (idx != RecyclerView.NO_POSITION) onToggleFavorite(item, idx)
        }
    }

    override fun onViewRecycled(holder: VH) {
        holder.epgJob?.cancel()
        holder.epgJob = null
        holder.logoJob?.cancel()
        holder.logoJob = null
        super.onViewRecycled(holder)
    }

    private fun splitChannelQuality(raw: String): Pair<String, String?> {
        val u = raw.uppercase()
        val tag = when {
            QUAL_4K_RE.containsMatchIn(u) -> "4K"
            QUAL_FHD_RE.containsMatchIn(u) -> "FHD"
            QUAL_HD_RE.containsMatchIn(u) -> "HD"
            QUAL_SD_RE.containsMatchIn(u) -> "SD"
            else -> null
        }
        if (tag == null) return raw to null
        val cleaned = MULTI_SPACE_RE.replace(QUAL_STRIP_RE.replace(raw, " "), " ").trim()
        return (if (cleaned.isNotEmpty()) cleaned else raw) to tag
    }

    private fun bindEpg(b: ItemChannelEpgBinding, epg: EpgNowNext) {
        val now = epg.now
        if (now != null) {
            b.tvEpgNow.text = now.title
            b.tvEpgTime.text = if (now.startLabel.isNotEmpty()) "${now.startLabel} - ${now.endLabel}" else ""
            b.progressEpg.progress = now.progressPercent()
            b.progressEpg.visibility = View.VISIBLE
        } else {
            b.tvEpgNow.text = "Programação ao vivo"
            b.tvEpgTime.text = ""
            b.progressEpg.visibility = View.GONE
        }

        val next = epg.next
        b.tvEpgNext.text = if (next != null) {
            "A seguir (${next.startLabel}): ${next.title}"
        } else {
            ""
        }
    }

    override fun getItemCount(): Int = items.size
}

class PosterGridAdapter(
    private val scope: CoroutineScope,
    private val artworkResolver: ArtworkFallbackResolver,
    private val onClick: (StreamItem) -> Unit,
    private val onToggleFavorite: (StreamItem, Int) -> Unit,
    private val onFocusItem: (StreamItem) -> Unit = {}
) : RecyclerView.Adapter<PosterGridAdapter.VH>() {

    private val items = ArrayList<StreamItem>()
    private var watchProgress: Map<String, Int> = emptyMap()
    private var horizontalMode: Boolean = false

    fun setHorizontalMode(enabled: Boolean) {
        horizontalMode = enabled
    }

    fun setWatchProgress(progressMap: Map<String, Int>) {
        watchProgress = progressMap
    }

    fun replaceAll(newItems: List<StreamItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun append(moreItems: List<StreamItem>) {
        val start = items.size
        items.addAll(moreItems)
        notifyItemRangeInserted(start, moreItems.size)
    }

    fun updateFavoriteAt(position: Int, isFav: Boolean) {
        if (position in items.indices) {
            items[position] = items[position].copy(isFavorite = isFav)
            notifyItemChanged(position)
        }
    }

    inner class VH(val binding: ItemPosterBinding) : RecyclerView.ViewHolder(binding.root) {
        var artJob: Job? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemPosterBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        if (horizontalMode) {
            val w = (132 * parent.resources.displayMetrics.density).toInt()
            b.root.layoutParams = RecyclerView.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (10 * parent.resources.displayMetrics.density).toInt()
            }
        }
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.binding.tvPosterTitle.text = item.name
        holder.binding.tvBadge.text = if (item.type == StreamType.SERIES) "SÉRIE"
            else item.containerExtension.uppercase().ifBlank { "HD" }
        holder.binding.btnPosterFav.text = if (item.isFavorite) "★" else "☆"

        val pct = watchProgress["${item.type}:${item.streamId}"] ?: 0
        if (pct in 1..89) {
            holder.binding.progressPosterWatch.visibility = View.VISIBLE
            holder.binding.progressPosterWatch.progress = pct
            holder.binding.tvPosterWatched.visibility = View.GONE
        } else if (pct >= 90) {
            holder.binding.progressPosterWatch.visibility = View.GONE
            holder.binding.tvPosterWatched.visibility = View.VISIBLE
        } else {
            holder.binding.progressPosterWatch.visibility = View.GONE
            holder.binding.tvPosterWatched.visibility = View.GONE
        }

        val monogram = ArtworkFallbackResolver.createMonogramDrawable(item.name, isPoster = true)
        val boundId = item.streamId
        holder.artJob?.cancel()

        fun isStillBound(): Boolean {
            val idx = holder.bindingAdapterPosition
            return idx != RecyclerView.NO_POSITION && idx < items.size && items[idx].streamId == boundId
        }

        fun triggerPosterFallback() {
            if (!isStillBound()) return
            val cachedFallback = artworkResolver.getCachedFallback(item)
            if (!cachedFallback.isNullOrBlank()) {
                val idx = holder.bindingAdapterPosition
                if (idx != RecyclerView.NO_POSITION && idx < items.size && items[idx].streamId == boundId) {
                    items[idx] = items[idx].copy(iconUrl = cachedFallback)
                    holder.binding.ivPoster.load(cachedFallback) {
                        size(220, 330)
                        crossfade(false)
                        placeholder(monogram)
                        error(monogram)
                    }
                }
                return
            }
            holder.artJob?.cancel()
            holder.artJob = scope.launch {
                delay(240L)
                if (!isStillBound()) return@launch
                val fallback = artworkResolver.resolveFallback(item)
                val idx = holder.bindingAdapterPosition
                if (!fallback.isNullOrBlank() && idx != RecyclerView.NO_POSITION && idx < items.size && items[idx].streamId == boundId) {
                    items[idx] = items[idx].copy(iconUrl = fallback)
                    holder.binding.ivPoster.load(fallback) {
                        size(220, 330)
                        crossfade(false)
                        placeholder(monogram)
                        error(monogram)
                    }
                }
            }
        }

        if (item.iconUrl.isNotBlank()) {
            holder.binding.ivPoster.load(item.iconUrl) {
                size(220, 330)
                crossfade(false)
                placeholder(monogram)
                error(monogram)
                listener(onError = { _, _ -> triggerPosterFallback() })
            }
        } else {
            holder.binding.ivPoster.setImageDrawable(monogram)
            triggerPosterFallback()
        }

        MotionUtils.resetTransforms(holder.binding.root)
        holder.binding.root.setOnFocusChangeListener { v, hasFocus ->
            MotionUtils.animateFocusScale(v, hasFocus, scale = 1.07f, liftDp = 8f)
            if (hasFocus) onFocusItem(item)
        }
        holder.binding.root.setOnClickListener { onClick(item) }
        holder.binding.btnPosterFav.setOnClickListener {
            val idx = holder.bindingAdapterPosition
            if (idx != RecyclerView.NO_POSITION) onToggleFavorite(item, idx)
        }
    }

    override fun onViewRecycled(holder: VH) {
        holder.artJob?.cancel()
        holder.artJob = null
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = items.size
}

class SeasonTabAdapter(
    private val seasons: List<Int>,
    initialSeason: Int = seasons.firstOrNull() ?: 1,
    private val countsBySeason: Map<Int, Int> = emptyMap(),
    private val onSelect: (Int) -> Unit
) : RecyclerView.Adapter<SeasonTabAdapter.VH>() {

    private var selected = initialSeason

    inner class VH(val binding: ItemCategoryBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemCategoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        b.root.setBackgroundResource(R.drawable.bg_nav_pill)
        b.root.setPadding(28, 0, 28, 0)
        b.tvCategoryCount.visibility = View.GONE
        b.root.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ).apply { marginEnd = 10 }
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains("SELECTED")) {
            holder.binding.root.isSelected = seasons[position] == selected
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val season = seasons[position]
        val cnt = countsBySeason[season]
        holder.binding.tvCategoryName.text = if (cnt != null) "Temporada $season ($cnt)" else "Temporada $season"
        holder.binding.tvCategoryCount.visibility = View.GONE
        holder.binding.root.isSelected = season == selected
        holder.binding.root.setOnClickListener {
            if (selected != season) {
                val oldIdx = seasons.indexOf(selected)
                val newIdx = seasons.indexOf(season)
                selected = season
                if (oldIdx >= 0) notifyItemChanged(oldIdx, "SELECTED")
                if (newIdx >= 0) notifyItemChanged(newIdx, "SELECTED")
            }
            onSelect(season)
        }
    }

    override fun getItemCount(): Int = seasons.size
}

class EpisodeAdapter(
    private val onClick: (EpisodeItem, Int) -> Unit
) : RecyclerView.Adapter<EpisodeAdapter.VH>() {

    private val items = ArrayList<EpisodeItem>()
    private var watchedIds: Set<String> = emptySet()
    private var progressByEpId: Map<String, Int> = emptyMap()
    private var fallbackCoverUrl: String = ""

    fun submit(
        list: List<EpisodeItem>,
        watched: Set<String> = watchedIds,
        progressMap: Map<String, Int> = progressByEpId,
        seriesCover: String = fallbackCoverUrl
    ) {
        items.clear()
        items.addAll(list)
        watchedIds = watched
        progressByEpId = progressMap
        fallbackCoverUrl = seriesCover
        notifyDataSetChanged()
    }

    inner class VH(val binding: ItemEpisodeBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemEpisodeBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val ep = items[position]
        val watched = watchedIds.contains(ep.id)
        val pct = if (watched) 100 else (progressByEpId["${StreamType.SERIES}:${ep.id}"] ?: 0)

        val cleanTitle = ep.title.trim().ifBlank { "Episódio ${ep.episodeNum}" }
        holder.binding.tvEpTitle.text = "${ep.episodeNum}. $cleanTitle"
        holder.binding.tvEpWatchedBadge.visibility = if (watched) View.VISIBLE else View.GONE

        val metaParts = ArrayList<String>()
        metaParts.add("T${ep.season} • E${String.format(java.util.Locale.US, "%02d", ep.episodeNum)}")
        if (ep.duration.isNotBlank()) metaParts.add(ep.duration)
        if (!watched && pct > 0) metaParts.add("Em $pct%")
        holder.binding.tvEpMeta.text = metaParts.joinToString("  •  ")

        if (ep.plot.isNotBlank()) {
            holder.binding.tvEpPlot.text = ep.plot
            holder.binding.tvEpPlot.visibility = View.VISIBLE
        } else {
            holder.binding.tvEpPlot.visibility = View.GONE
        }

        if (pct > 0) {
            holder.binding.progressEp.progress = pct.coerceIn(1, 100)
            holder.binding.progressEp.visibility = View.VISIBLE
        } else {
            holder.binding.progressEp.visibility = View.GONE
        }

        val thumb = ep.thumbUrl.ifBlank { fallbackCoverUrl }
        val monogram = ArtworkFallbackResolver.createMonogramDrawable("E${ep.episodeNum}", isPoster = false)
        if (thumb.isNotBlank()) {
            holder.binding.ivEpThumb.load(thumb) {
                size(264, 152)
                placeholder(monogram)
                error(monogram)
            }
        } else {
            holder.binding.ivEpThumb.setImageDrawable(monogram)
        }

        MotionUtils.resetTransforms(holder.binding.root)
        holder.binding.root.setOnFocusChangeListener { v, hasFocus ->
            MotionUtils.animateFocusScale(v, hasFocus, scale = 1.025f, liftDp = 5f)
        }
        holder.binding.root.setOnClickListener { onClick(ep, position) }
    }

    override fun getItemCount(): Int = items.size
}
