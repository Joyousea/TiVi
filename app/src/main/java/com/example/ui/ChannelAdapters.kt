package com.example.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.example.databinding.ItemChannelBinding
import com.example.databinding.ItemGroupBinding
import com.example.model.Channel
import com.example.model.EngineType
import java.util.Locale

data class GroupEntry(
    val name: String,
    val count: Int
)

data class ChannelDisplayItem(
    val globalNumber: Int,
    val channel: Channel
)

class GroupAdapter(
    private val onGroupFocusedOrSelected: (Int, GroupEntry) -> Unit
) : RecyclerView.Adapter<GroupAdapter.GroupViewHolder>() {

    private val items = mutableListOf<GroupEntry>()
    var selectedPosition: Int = 0
        private set

    fun submitList(newItems: List<GroupEntry>, selectedIndex: Int = selectedPosition) {
        items.clear()
        items.addAll(newItems)
        selectedPosition = if (items.isEmpty()) 0 else selectedIndex.coerceIn(0, items.lastIndex)
        notifyDataSetChanged()
    }

    fun setSelectedPosition(position: Int) {
        if (position !in items.indices || position == selectedPosition) return
        val prev = selectedPosition
        selectedPosition = position
        notifyItemChanged(prev)
        notifyItemChanged(position)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupViewHolder {
        val binding = ItemGroupBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return GroupViewHolder(binding)
    }

    override fun onBindViewHolder(holder: GroupViewHolder, position: Int) {
        val item = items[position]
        val isSelected = position == selectedPosition
        holder.binding.tvGroupName.text = item.name
        holder.binding.tvGroupCount.text = item.count.toString()
        holder.itemView.isSelected = isSelected

        holder.itemView.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                val adapterPos = holder.bindingAdapterPosition
                if (adapterPos != RecyclerView.NO_POSITION) {
                    setSelectedPosition(adapterPos)
                    onGroupFocusedOrSelected(adapterPos, items[adapterPos])
                }
            }
        }
        holder.itemView.setOnClickListener {
            val adapterPos = holder.bindingAdapterPosition
            if (adapterPos != RecyclerView.NO_POSITION) {
                setSelectedPosition(adapterPos)
                onGroupFocusedOrSelected(adapterPos, items[adapterPos])
            }
        }
    }

    override fun getItemCount(): Int = items.size

    class GroupViewHolder(val binding: ItemGroupBinding) : RecyclerView.ViewHolder(binding.root)
}

class ChannelAdapter(
    private val onChannelClicked: (ChannelDisplayItem) -> Unit,
    private val onItemLongClick: ((ChannelDisplayItem) -> Unit)? = null
) : RecyclerView.Adapter<ChannelAdapter.ChannelViewHolder>() {

    private val items = mutableListOf<ChannelDisplayItem>()
    private var playingChannelId: String = ""
    private var favoriteChannelIds: Set<String> = emptySet()

    fun submitList(
        newItems: List<ChannelDisplayItem>,
        activeChannelId: String,
        favoriteIds: Set<String> = emptySet()
    ) {
        items.clear()
        items.addAll(newItems)
        playingChannelId = activeChannelId
        favoriteChannelIds = favoriteIds.toSet()
        notifyDataSetChanged()
    }

    fun indexOfChannelId(channelId: String): Int =
        items.indexOfFirst { it.channel.id == channelId }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelViewHolder {
        val binding = ItemChannelBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ChannelViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ChannelViewHolder, position: Int) {
        val entry = items[position]
        val channel = entry.channel
        val isFavorite = channel.id in favoriteChannelIds
        holder.binding.tvChannelNumber.text = String.format(Locale.US, "%03d", entry.globalNumber)
        holder.binding.tvChannelLogo.text = buildLogoMonogram(channel.name)
        holder.binding.tvChannelName.text = if (isFavorite) "★ ${channel.name}" else channel.name

        val primaryEngine = channel.sources.firstOrNull()?.engine ?: EngineType.AUTO
        val engineLabel = when (primaryEngine) {
            EngineType.WEB -> "网页直播"
            EngineType.EXO -> "流媒体"
            EngineType.AUTO -> "智能引擎"
        }
        holder.binding.tvChannelEngine.text = engineLabel

        if (channel.sources.size > 1) {
            holder.binding.tvMultiSourceBadge.visibility = View.VISIBLE
            holder.binding.tvMultiSourceBadge.text = "[${channel.sources.size}线]"
        } else {
            holder.binding.tvMultiSourceBadge.visibility = View.GONE
        }

        holder.itemView.isSelected = channel.id == playingChannelId
        holder.itemView.setOnClickListener {
            val adapterPos = holder.bindingAdapterPosition
            if (adapterPos != RecyclerView.NO_POSITION) {
                onChannelClicked(items[adapterPos])
            }
        }
        holder.itemView.setOnLongClickListener {
            val adapterPos = holder.bindingAdapterPosition
            if (adapterPos != RecyclerView.NO_POSITION && adapterPos in items.indices) {
                onItemLongClick?.invoke(items[adapterPos])
            }
            true
        }
    }

    override fun getItemCount(): Int = items.size

    class ChannelViewHolder(val binding: ItemChannelBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        fun buildLogoMonogram(name: String): String {
            val cleaned = name.trim()
            if (cleaned.isEmpty()) return "TV"
            val upper = cleaned.uppercase(Locale.ROOT)
            return when {
                upper.startsWith("CCTV-") -> {
                    val num = upper.removePrefix("CCTV-").takeWhile { it.isDigit() }
                    if (num.isNotEmpty()) "C$num" else "CC"
                }
                else -> cleaned.take(2)
            }
        }
    }
}
