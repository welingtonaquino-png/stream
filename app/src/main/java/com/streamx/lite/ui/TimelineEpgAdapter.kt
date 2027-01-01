package com.streamx.lite.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.streamx.lite.data.ArtworkFallbackResolver
import com.streamx.lite.data.XtreamRepository
import com.streamx.lite.databinding.ItemTimelineEpgBinding
import com.streamx.lite.model.Credentials
import com.streamx.lite.model.EpgNowNext
import com.streamx.lite.model.StreamItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class TimelineEpgAdapter(
    private val scope: CoroutineScope,
    private val repo: XtreamRepository,
    private val artworkResolver: ArtworkFallbackResolver,
    private val creds: Credentials,
    private val onFocusChannel: (StreamItem, EpgNowNext?) -> Unit,
    private val onClickChannel: (StreamItem, EpgNowNext?) -> Unit,
    private val onLongClickEpg: (StreamItem) -> Unit
) : RecyclerView.Adapter<TimelineEpgAdapter.VH>() {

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
            holder.binding.root.isSelected = items[position].streamId == activeStreamId
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    inner class VH(val binding: ItemTimelineEpgBinding) : RecyclerView.ViewHolder(binding.root) {
        var epgJob: Job? = null
        var logoJob: Job? = null
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemTimelineEpgBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.epgJob?.cancel()
        holder.logoJob?.cancel()

        holder.binding.root.isSelected = item.streamId == activeStreamId
        holder.binding.tvTlNum.text = String.format(java.util.Locale.US, "%03d", position + 1)
        holder.binding.tvTlChannelName.text = if (item.tvArchive) "↺ ${item.name}" else item.name

        val monogram = ArtworkFallbackResolver.createMonogramDrawable(item.name, isPoster = false)
        val boundId = item.streamId

        fun isStillBound(): Boolean {
            val idx = holder.bindingAdapterPosition
            return idx != RecyclerView.NO_POSITION && idx < items.size && items[idx].streamId == boundId
        }

        fun triggerLogoFallback() {
            if (!isStillBound()) return
            val cached = artworkResolver.getCachedFallback(item)
            if (!cached.isNullOrBlank()) {
                val idx = holder.bindingAdapterPosition
                if (idx != RecyclerView.NO_POSITION && idx < items.size && items[idx].streamId == boundId) {
                    items[idx] = items[idx].copy(iconUrl = cached)
                    holder.binding.ivTlLogo.load(cached) {
                        size(72, 72)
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
                    holder.binding.ivTlLogo.load(fallback) {
                        size(72, 72)
                        crossfade(false)
                        placeholder(monogram)
                        error(monogram)
                    }
                }
            }
        }

        if (item.iconUrl.isNotBlank()) {
            holder.binding.ivTlLogo.load(item.iconUrl) {
                size(72, 72)
                crossfade(false)
                placeholder(monogram)
                error(monogram)
                listener(onError = { _, _ -> triggerLogoFallback() })
            }
        } else {
            holder.binding.ivTlLogo.setImageDrawable(monogram)
            triggerLogoFallback()
        }

        val cachedEpg = repo.getCachedEpg(item.streamId, item.name)
        if (cachedEpg != null) {
            bindEpg(holder.binding, cachedEpg)
        } else {
            holder.binding.tvTlNowTime.text = "Ao vivo"
            holder.binding.tvTlNowTitle.text = "Programação ao vivo"
            holder.binding.progressTlNow.visibility = View.GONE
            holder.binding.tvTlNextTime.text = "A seguir"
            holder.binding.tvTlNextTitle.text = "—"

            holder.epgJob = scope.launch {
                delay(220L)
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

        holder.binding.root.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                onFocusChannel(item, repo.getCachedEpg(item.streamId, item.name))
            }
        }
        holder.binding.root.setOnClickListener {
            onClickChannel(item, repo.getCachedEpg(item.streamId, item.name))
        }
        holder.binding.root.setOnLongClickListener {
            onLongClickEpg(item)
            true
        }
    }

    override fun onViewRecycled(holder: VH) {
        holder.epgJob?.cancel()
        holder.epgJob = null
        holder.logoJob?.cancel()
        holder.logoJob = null
        super.onViewRecycled(holder)
    }

    private fun bindEpg(b: ItemTimelineEpgBinding, epg: EpgNowNext) {
        val now = epg.now
        if (now != null) {
            b.tvTlNowTime.text = if (now.startLabel.isNotEmpty()) "${now.startLabel} - ${now.endLabel} • AO VIVO" else "AO VIVO"
            b.tvTlNowTitle.text = now.title
            b.progressTlNow.progress = now.progressPercent()
            b.progressTlNow.visibility = View.VISIBLE
        } else {
            b.tvTlNowTime.text = "AO VIVO"
            b.tvTlNowTitle.text = "Programação ao vivo"
            b.progressTlNow.visibility = View.GONE
        }

        val next = epg.next
        if (next != null) {
            b.tvTlNextTime.text = if (next.startLabel.isNotEmpty()) "${next.startLabel} - ${next.endLabel}" else "A seguir"
            b.tvTlNextTitle.text = next.title
        } else {
            b.tvTlNextTime.text = "A seguir"
            b.tvTlNextTitle.text = "—"
        }
    }

    override fun getItemCount(): Int = items.size
}
