package com.example.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.example.R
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

private val APPLE_FOCUS_INTERPOLATOR = PathInterpolator(0.22f, 1f, 0.36f, 1f)

private fun animateAppleFocusScale(view: View, hasFocus: Boolean) {
    view.animate().cancel()
    val scale = if (hasFocus) 1.032f else 1f
    val elevation = if (hasFocus) 10f * view.resources.displayMetrics.density else 0f
    view.animate()
        .scaleX(scale)
        .scaleY(scale)
        .translationZ(elevation)
        .setDuration(if (hasFocus) 160L else 120L)
        .setInterpolator(APPLE_FOCUS_INTERPOLATOR)
        .start()
}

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
        val ctx = holder.itemView.context
        holder.binding.tvGroupName.text = item.name
        holder.binding.tvGroupCount.text = item.count.toString()
        holder.binding.tvGroupName.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_primary)
        )
        holder.binding.tvGroupCount.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_badge_text)
        )
        holder.itemView.isSelected = isSelected
        holder.itemView.scaleX = if (holder.itemView.hasFocus()) 1.032f else 1f
        holder.itemView.scaleY = if (holder.itemView.hasFocus()) 1.032f else 1f
        holder.itemView.translationZ = if (holder.itemView.hasFocus()) 8f * ctx.resources.displayMetrics.density else 0f

        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            animateAppleFocusScale(v, hasFocus)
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
        val ctx = holder.itemView.context
        val isPlaying = channel.id == playingChannelId
        val isFavorite = channel.id in favoriteChannelIds
        val density = ctx.resources.displayMetrics.density

        holder.binding.tvChannelNumber.text = String.format(Locale.US, "%03d", entry.globalNumber)
        holder.binding.tvChannelNumber.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_secondary)
        )

        val monogram = buildLogoMonogram(channel.name)
        holder.binding.tvChannelLogo.text = monogram
        val (startColor, endColor, strokeColor) = resolveBadgeColors(channel)
        holder.binding.tvChannelLogo.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(startColor, endColor)
        ).apply {
            cornerRadius = 12f * density
            setStroke(
                (0.75f * density).toInt().coerceAtLeast(1),
                if (isPlaying) 0xCCFFFFFF.toInt() else strokeColor
            )
        }

        if (isFavorite) {
            val label = "★ ${channel.name}"
            val span = SpannableString(label).apply {
                setSpan(
                    ForegroundColorSpan(ContextCompat.getColor(ctx, R.color.tivi_accent_amber)),
                    0,
                    1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            holder.binding.tvChannelName.text = span
        } else {
            holder.binding.tvChannelName.text = channel.name
        }
        holder.binding.tvChannelName.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_primary)
        )

        val primaryEngine = channel.sources.firstOrNull()?.engine ?: EngineType.AUTO
        val engineLabel = when (primaryEngine) {
            EngineType.WEB -> if (isPlaying) "正在播放 · 网页直播" else "网页直播"
            EngineType.EXO -> if (isPlaying) "正在播放 · 高清直连" else "高清直连"
            EngineType.AUTO -> if (isPlaying) "正在播放 · 智能双核" else "智能双核"
        }
        holder.binding.tvChannelEngine.text = engineLabel
        holder.binding.tvChannelEngine.setTextColor(
            if (isPlaying && !holder.itemView.hasFocus()) {
                android.content.res.ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.tivi_accent_emerald))
            } else {
                ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_secondary)
            }
        )

        holder.binding.activeIndicator.visibility = if (isPlaying) View.VISIBLE else View.INVISIBLE
        holder.binding.liveDot.visibility = if (isPlaying) View.VISIBLE else View.GONE

        if (channel.sources.size > 1) {
            holder.binding.tvMultiSourceBadge.visibility = View.VISIBLE
            holder.binding.tvMultiSourceBadge.text = "${channel.sources.size}线"
            holder.binding.tvMultiSourceBadge.setTextColor(
                ContextCompat.getColorStateList(ctx, R.color.selector_tv_badge_text)
            )
        } else {
            holder.binding.tvMultiSourceBadge.visibility = View.GONE
        }

        holder.itemView.isSelected = isPlaying
        holder.itemView.scaleX = if (holder.itemView.hasFocus()) 1.032f else 1f
        holder.itemView.scaleY = if (holder.itemView.hasFocus()) 1.032f else 1f
        holder.itemView.translationZ = if (holder.itemView.hasFocus()) 10f * density else 0f

        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            animateAppleFocusScale(v, hasFocus)
            if (isPlaying) {
                holder.binding.tvChannelEngine.setTextColor(
                    if (hasFocus) {
                        android.content.res.ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.tivi_text_secondary_on_focus))
                    } else {
                        android.content.res.ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.tivi_accent_emerald))
                    }
                )
            }
        }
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

        // Authentic Apple app-icon inspired vibrant top-down squircle gradients
        fun resolveBadgeColors(channel: Channel): Triple<Int, Int, Int> {
            val lower = channel.name.lowercase(Locale.ROOT)
            val group = channel.group
            return when {
                lower.contains("discovery") -> Triple(0xFF0A84FF.toInt(), 0xFF0055B3.toInt(), 0x40FFFFFF)
                lower.contains("国家地理") || lower.contains("nat geo") -> Triple(0xFFFFB300.toInt(), 0xFFB36B00.toInt(), 0x40FFFFFF)
                lower.contains("动物星球") || lower.contains("animal") -> Triple(0xFF30D158.toInt(), 0xFF198537.toInt(), 0x40FFFFFF)
                lower.contains("bbc") -> Triple(0xFF5E5CE6.toInt(), 0xFF3634A3.toInt(), 0x40FFFFFF)
                lower.contains("history") || lower.contains("历史") -> Triple(0xFFFF9F0A.toInt(), 0xFFB85C00.toInt(), 0x40FFFFFF)
                group == "央视" || lower.startsWith("cctv") -> Triple(0xFFFF453A.toInt(), 0xFFB32018.toInt(), 0x40FFFFFF)
                group == "儿童频道" || lower.contains("pbs kids") || lower.contains("disney") -> Triple(0xFFBF5AF2.toInt(), 0xFF7B2CBA.toInt(), 0x40FFFFFF)
                group == "新闻频道" -> Triple(0xFF64D2FF.toInt(), 0xFF0077A8.toInt(), 0x40FFFFFF)
                group == "港台频道" || group == "台湾频道" -> Triple(0xFF007AFF.toInt(), 0xFF004B9E.toInt(), 0x40FFFFFF)
                group == "官方网页" -> Triple(0xFF48484A.toInt(), 0xFF2C2C2E.toInt(), 0x40FFFFFF)
                else -> Triple(Color.parseColor("#FF3A3A3C"), Color.parseColor("#FF1C1C1E"), 0x33FFFFFF)
            }
        }
    }
}
