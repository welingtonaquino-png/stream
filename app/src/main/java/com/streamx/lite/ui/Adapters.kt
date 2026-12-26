package com.streamx.lite.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.streamx.lite.R
import com.streamx.lite.databinding.ItemCategoryBinding
import com.streamx.lite.databinding.ItemStreamBinding
import com.streamx.lite.model.CategoryItem
import com.streamx.lite.model.EpisodeItem
import com.streamx.lite.model.StreamItem
import com.streamx.lite.model.StreamType

class CategoryAdapter(
    private val onSelect: (CategoryItem) -> Unit
) : RecyclerView.Adapter<CategoryAdapter.VH>() {

    private val items = ArrayList<CategoryItem>()
    private var selectedId: String = "ALL"

    fun submit(list: List<CategoryItem>, selected: String = "ALL") {
        items.clear()
        items.addAll(list)
        selectedId = selected
        notifyDataSetChanged()
    }

    inner class VH(val binding: ItemCategoryBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemCategoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.binding.tvCategoryName.text = item.name
        holder.binding.tvCategoryName.isSelected = item.id == selectedId
        holder.binding.tvCategoryName.setOnClickListener {
            selectedId = item.id
            notifyDataSetChanged()
            onSelect(item)
        }
    }

    override fun getItemCount(): Int = items.size
}

class StreamAdapter(
    private val onClick: (StreamItem) -> Unit,
    private val onToggleFavorite: (StreamItem, Int) -> Unit
) : RecyclerView.Adapter<StreamAdapter.VH>() {

    private val items = ArrayList<StreamItem>()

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

    inner class VH(val binding: ItemStreamBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemStreamBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.binding.tvName.text = item.name
        holder.binding.tvSubtitle.text = when (item.type) {
            StreamType.LIVE -> "TV Ao Vivo"
            StreamType.VOD -> "Filme (${item.containerExtension.uppercase().ifBlank { "MP4" }})"
            StreamType.SERIES -> "Série"
            else -> ""
        }
        holder.binding.btnFavorite.text = if (item.isFavorite) "★" else "☆"

        if (item.iconUrl.isNotBlank()) {
            holder.binding.ivLogo.load(item.iconUrl) {
                size(120, 120)
                placeholder(R.drawable.ic_placeholder_tv)
                error(R.drawable.ic_placeholder_tv)
            }
        } else {
            holder.binding.ivLogo.setImageResource(R.drawable.ic_placeholder_tv)
        }

        holder.binding.root.setOnClickListener { onClick(item) }
        holder.binding.btnFavorite.setOnClickListener {
            onToggleFavorite(item, holder.bindingAdapterPosition)
        }
    }

    override fun getItemCount(): Int = items.size
}

class EpisodeAdapter(
    private val items: List<EpisodeItem>,
    private val onClick: (EpisodeItem) -> Unit
) : RecyclerView.Adapter<EpisodeAdapter.VH>() {

    inner class VH(val binding: ItemStreamBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemStreamBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val ep = items[position]
        holder.binding.tvName.text = "T${ep.season}E${ep.episodeNum} - ${ep.title}"
        holder.binding.tvSubtitle.text = "Formato: ${ep.containerExtension.uppercase()}"
        holder.binding.ivLogo.setImageResource(R.drawable.ic_placeholder_tv)
        holder.binding.btnFavorite.text = "▶"
        holder.binding.root.setOnClickListener { onClick(ep) }
        holder.binding.btnFavorite.setOnClickListener { onClick(ep) }
    }

    override fun getItemCount(): Int = items.size
}
