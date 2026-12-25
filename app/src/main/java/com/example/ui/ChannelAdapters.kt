package com.example.ui

import android.content.res.ColorStateList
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
import com.example.databinding.ItemChannelCardBinding
import com.example.databinding.ItemGroupBinding
import com.example.databinding.ItemSourcePickerBinding
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.StreamSource
import java.net.URI
import java.util.Locale

data class GroupEntry(
    val name: String,
    val count: Int
)

data class ChannelDisplayItem(
    val globalNumber: Int,
    val channel: Channel
)

data class SourcePickerEntry(
    val index: Int,
    val source: StreamSource,
    val isActive: Boolean,
    val healthLabel: String = ""
)

private val APPLE_FOCUS_INTERPOLATOR = PathInterpolator(0.22f, 1f, 0.36f, 1f)

private fun animateAppleFocusScale(view: View, hasFocus: Boolean, focusedScale: Float = 1.032f) {
    view.animate().cancel()
    val scale = if (hasFocus) focusedScale else 1f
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
    var compactMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }
    var ultraCompact: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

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
        val density = ctx.resources.displayMetrics.density
        val compact = compactMode
        val ultra = ultraCompact

        holder.itemView.setBackgroundResource(
            if (compact || ultra) R.drawable.bg_drawer_item_compact else R.drawable.bg_focus_item
        )
        (holder.itemView.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val targetBottom = ((if (ultra || compact) 2f else 4f) * density).toInt()
            if (lp.bottomMargin != targetBottom) {
                lp.bottomMargin = targetBottom
                holder.itemView.layoutParams = lp
            }
        }
        val padH = ((if (ultra) 6f else if (compact) 9f else 14f) * density).toInt()
        val padV = ((if (ultra) 5f else if (compact) 6f else 10f) * density).toInt()
        holder.itemView.setPadding(padH, padV, padH, padV)
        holder.itemView.minimumHeight = (48f * density).toInt()

        holder.binding.tvGroupName.text = item.name
        holder.binding.tvGroupName.textSize = if (ultra) 11f else if (compact) 12f else 13.5f
        holder.binding.tvGroupName.gravity = if (ultra) android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START else android.view.Gravity.START
        holder.binding.tvGroupCount.visibility = if (ultra) View.GONE else View.VISIBLE
        holder.binding.tvGroupCount.text = item.count.toString()
        holder.binding.tvGroupCount.textSize = if (compact) 10.5f else 12f
        (holder.binding.tvGroupCount.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val startMargin = ((if (compact) 4f else 6f) * density).toInt()
            if (lp.marginStart != startMargin) {
                lp.marginStart = startMargin
                holder.binding.tvGroupCount.layoutParams = lp
            }
        }
        holder.binding.tvGroupName.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_primary)
        )
        holder.binding.tvGroupCount.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_badge_text)
        )
        val focusScale = if (compact) 1.02f else 1.032f
        holder.itemView.isSelected = isSelected
        holder.itemView.scaleX = if (holder.itemView.hasFocus()) focusScale else 1f
        holder.itemView.scaleY = if (holder.itemView.hasFocus()) focusScale else 1f
        holder.itemView.translationZ = if (holder.itemView.hasFocus()) 8f * density else 0f

        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            animateAppleFocusScale(v, hasFocus, focusedScale = focusScale)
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
    private val onItemLongClick: ((ChannelDisplayItem) -> Unit)? = null,
    private val epgPreviewProvider: ((Channel) -> Pair<String, Int>?)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<ChannelDisplayItem>()
    private var playingChannelId: String = ""
    private var favoriteChannelIds: Set<String> = emptySet()
    var isCardMode: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }
    var compactMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }
    var ultraCompact: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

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

    override fun getItemViewType(position: Int): Int =
        if (isCardMode) VIEW_TYPE_CARD else VIEW_TYPE_LIST

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_CARD) {
            ChannelCardViewHolder(ItemChannelCardBinding.inflate(inflater, parent, false))
        } else {
            ChannelViewHolder(ItemChannelBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val entry = items[position]
        if (holder is ChannelCardViewHolder) {
            bindCard(holder, entry)
        } else if (holder is ChannelViewHolder) {
            bindList(holder, entry)
        }
    }

    private fun buildFavoriteLabel(channelName: String, isFavorite: Boolean, ctx: android.content.Context): CharSequence {
        if (!isFavorite) return channelName
        val label = "★ $channelName"
        return SpannableString(label).apply {
            setSpan(
                ForegroundColorSpan(ContextCompat.getColor(ctx, R.color.tivi_accent_amber)),
                0,
                1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }

    private fun buildBadgeDrawable(channel: Channel, density: Float, cornerDp: Float, isPlaying: Boolean): GradientDrawable {
        val (startColor, endColor, strokeColor) = resolveBadgeColors(channel)
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(startColor, endColor)
        ).apply {
            cornerRadius = cornerDp * density
            setStroke(
                (0.75f * density).toInt().coerceAtLeast(1),
                if (isPlaying) 0xCCFFFFFF.toInt() else strokeColor
            )
        }
    }

    private fun bindCard(holder: ChannelCardViewHolder, entry: ChannelDisplayItem) {
        val channel = entry.channel
        val ctx = holder.itemView.context
        val isPlaying = channel.id == playingChannelId
        val isFavorite = channel.id in favoriteChannelIds
        val density = ctx.resources.displayMetrics.density
        val compact = compactMode
        val ultra = ultraCompact

        holder.itemView.setBackgroundResource(
            if (compact || ultra) R.drawable.bg_aptv_card_compact else R.drawable.bg_aptv_card
        )
        (holder.itemView.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val m = ((if (ultra) 2f else if (compact) 3f else 4f) * density).toInt()
            if (lp.leftMargin != m || lp.topMargin != m || lp.rightMargin != m || lp.bottomMargin != m) {
                lp.setMargins(m, m, m, m)
                holder.itemView.layoutParams = lp
            }
        }
        val padH = ((if (ultra) 7f else if (compact) 9f else 12f) * density).toInt()
        val padV = ((if (ultra) 6f else if (compact) 7f else 11f) * density).toInt()
        holder.itemView.setPadding(padH, padV, padH, padV)
        holder.itemView.minimumHeight = ((if (ultra) 62f else if (compact) 76f else 104f) * density).toInt()

        val logoPx = ((if (ultra) 26f else if (compact) 28f else 38f) * density).toInt()
        holder.binding.tvCardLogo.layoutParams?.let { lp ->
            if (lp.width != logoPx || lp.height != logoPx) {
                lp.width = logoPx
                lp.height = logoPx
                holder.binding.tvCardLogo.layoutParams = lp
            }
        }
        holder.binding.tvCardLogo.text = ""
        holder.binding.tvCardLogo.contentDescription = channel.name
        holder.binding.tvCardLogo.background = ChannelLogoDrawable.forChannel(
            channel = channel,
            cornerRatio = 0.27f,
            highlightRim = isPlaying
        )

        holder.binding.tvCardStatusPill.textSize = if (compact) 9.5f else 10.5f
        if (isPlaying) {
            holder.binding.tvCardStatusPill.text = "LIVE"
            holder.binding.tvCardStatusPill.setBackgroundResource(R.drawable.bg_aptv_pill_live)
            holder.binding.tvCardStatusPill.setTextColor(
                if (holder.itemView.hasFocus()) ContextCompat.getColor(ctx, R.color.tivi_text_on_focus)
                else ContextCompat.getColor(ctx, R.color.tivi_accent_emerald)
            )
        } else {
            holder.binding.tvCardStatusPill.text = String.format(Locale.US, "%03d", entry.globalNumber)
            holder.binding.tvCardStatusPill.setBackgroundResource(0)
            holder.binding.tvCardStatusPill.setTextColor(
                ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_secondary)
            )
        }

        if (channel.sources.size > 1) {
            holder.binding.tvCardSourceBadge.visibility = View.VISIBLE
            holder.binding.tvCardSourceBadge.text = "${channel.sources.size}线"
            holder.binding.tvCardSourceBadge.textSize = if (compact) 9f else 10f
            holder.binding.tvCardSourceBadge.setTextColor(
                ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_secondary)
            )
        } else {
            holder.binding.tvCardSourceBadge.visibility = View.GONE
        }

        (holder.binding.tvCardChannelName.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val topM = ((if (compact) 6f else 10f) * density).toInt()
            if (lp.topMargin != topM) {
                lp.topMargin = topM
                holder.binding.tvCardChannelName.layoutParams = lp
            }
        }
        holder.binding.tvCardChannelName.textSize = if (compact) 12.5f else 14f
        holder.binding.tvCardChannelName.text = buildFavoriteLabel(channel.name, isFavorite, ctx)
        holder.binding.tvCardChannelName.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_primary)
        )

        val epgPreview = epgPreviewProvider?.invoke(channel)
        val primaryEngine = channel.sources.firstOrNull()?.engine ?: EngineType.AUTO
        val engineBase = when (primaryEngine) {
            EngineType.WEB -> "网页直播"
            EngineType.EXO -> "高清直连"
            EngineType.AUTO -> "智能双核"
        }
        holder.binding.tvCardSubtitle.textSize = if (compact) 10f else 11f
        if (epgPreview != null) {
            val (programTitle, progress) = epgPreview
            holder.binding.tvCardSubtitle.text = programTitle
            holder.binding.pbCardMiniProgress.progress = progress.coerceIn(0, 100)
            (holder.binding.pbCardMiniProgress.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val targetH = ((if (compact) 2f else 2.5f) * density).toInt().coerceAtLeast(2)
                val targetTop = ((if (compact) 4f else 6f) * density).toInt()
                if (lp.height != targetH || lp.topMargin != targetTop) {
                    lp.height = targetH
                    lp.topMargin = targetTop
                    holder.binding.pbCardMiniProgress.layoutParams = lp
                }
            }
            holder.binding.pbCardMiniProgress.visibility = View.VISIBLE
        } else {
            holder.binding.tvCardSubtitle.text = if (isPlaying) "正在播放 · $engineBase" else engineBase
            holder.binding.pbCardMiniProgress.visibility = View.GONE
        }
        holder.binding.cardLiveDot.visibility = if (isPlaying) View.VISIBLE else View.GONE
        holder.binding.tvCardSubtitle.setTextColor(
            if (isPlaying && !holder.itemView.hasFocus()) {
                ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.tivi_accent_emerald))
            } else {
                ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_secondary)
            }
        )

        val focusScale = if (compact) 1.02f else 1.04f
        holder.itemView.isSelected = isPlaying
        holder.itemView.scaleX = if (holder.itemView.hasFocus()) focusScale else 1f
        holder.itemView.scaleY = if (holder.itemView.hasFocus()) focusScale else 1f
        holder.itemView.translationZ = if (holder.itemView.hasFocus()) 10f * density else 0f

        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            animateAppleFocusScale(v, hasFocus, focusedScale = focusScale)
            if (isPlaying) {
                holder.binding.tvCardStatusPill.setTextColor(
                    if (hasFocus) ContextCompat.getColor(ctx, R.color.tivi_text_on_focus)
                    else ContextCompat.getColor(ctx, R.color.tivi_accent_emerald)
                )
                holder.binding.tvCardSubtitle.setTextColor(
                    if (hasFocus) ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.tivi_text_secondary_on_focus))
                    else ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.tivi_accent_emerald))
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

    private fun bindList(holder: ChannelViewHolder, entry: ChannelDisplayItem) {
        val channel = entry.channel
        val ctx = holder.itemView.context
        val isPlaying = channel.id == playingChannelId
        val isFavorite = channel.id in favoriteChannelIds
        val density = ctx.resources.displayMetrics.density
        val compact = compactMode
        val ultra = ultraCompact

        holder.itemView.setBackgroundResource(
            if (compact || ultra) R.drawable.bg_drawer_item_compact else R.drawable.bg_focus_item
        )
        (holder.itemView.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val targetBottom = ((if (ultra || compact) 2f else 5f) * density).toInt()
            if (lp.bottomMargin != targetBottom) {
                lp.bottomMargin = targetBottom
                holder.itemView.layoutParams = lp
            }
        }
        val padStart = ((if (ultra) 4f else if (compact) 5f else 8f) * density).toInt()
        val padEnd = ((if (ultra) 6f else if (compact) 9f else 14f) * density).toInt()
        val padVert = ((if (ultra) 4f else if (compact) 5f else 9f) * density).toInt()
        holder.itemView.setPaddingRelative(padStart, padVert, padEnd, padVert)
        holder.itemView.minimumHeight = ((if (ultra || compact) 48f else 64f) * density).toInt()

        (holder.binding.activeIndicator.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val indH = ((if (ultra) 18f else if (compact) 22f else 30f) * density).toInt()
            val indEnd = ((if (ultra) 3f else if (compact) 5f else 7f) * density).toInt()
            if (lp.height != indH || lp.marginEnd != indEnd) {
                lp.height = indH
                lp.marginEnd = indEnd
                holder.binding.activeIndicator.layoutParams = lp
            }
        }

        holder.binding.tvChannelNumber.visibility = if (ultra) View.GONE else View.VISIBLE
        holder.binding.tvChannelNumber.layoutParams?.let { lp ->
            val numW = ((if (compact) 24f else 32f) * density).toInt()
            if (lp.width != numW) {
                lp.width = numW
                holder.binding.tvChannelNumber.layoutParams = lp
            }
        }
        holder.binding.tvChannelNumber.textSize = if (compact) 10.5f else 12f
        holder.binding.tvChannelNumber.text = String.format(Locale.US, "%03d", entry.globalNumber)
        holder.binding.tvChannelNumber.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_secondary)
        )

        (holder.binding.tvChannelLogo.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val logoPx = ((if (ultra) 26f else if (compact) 32f else 42f) * density).toInt()
            val logoStart = ((if (ultra) 2f else if (compact) 5f else 8f) * density).toInt()
            if (lp.width != logoPx || lp.height != logoPx || lp.marginStart != logoStart) {
                lp.width = logoPx
                lp.height = logoPx
                lp.marginStart = logoStart
                holder.binding.tvChannelLogo.layoutParams = lp
            }
        }
        holder.binding.tvChannelLogo.text = ""
        holder.binding.tvChannelLogo.contentDescription = channel.name
        holder.binding.tvChannelLogo.background = ChannelLogoDrawable.forChannel(
            channel = channel,
            cornerRatio = 0.27f,
            highlightRim = isPlaying
        )

        val textParent = holder.binding.tvChannelName.parent as? View
        (textParent?.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val startM = ((if (ultra) 6f else if (compact) 8f else 12f) * density).toInt()
            if (lp.marginStart != startM) {
                lp.marginStart = startM
                textParent.layoutParams = lp
            }
        }

        holder.binding.tvChannelName.textSize = if (ultra) 12f else if (compact) 13f else 14.5f
        holder.binding.tvChannelName.text = buildFavoriteLabel(channel.name, isFavorite, ctx)
        holder.binding.tvChannelName.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_primary)
        )

        val epgPreview = epgPreviewProvider?.invoke(channel)
        val primaryEngine = channel.sources.firstOrNull()?.engine ?: EngineType.AUTO
        val engineBase = when (primaryEngine) {
            EngineType.WEB -> "网页直播"
            EngineType.EXO -> "高清直连"
            EngineType.AUTO -> "智能双核"
        }
        holder.binding.tvChannelEngine.textSize = if (ultra) 9.5f else if (compact) 10.5f else 11.5f
        if (epgPreview != null) {
            val (programTitle, progress) = epgPreview
            holder.binding.tvChannelEngine.text = if (isPlaying) "正在播放 · $programTitle" else programTitle
            holder.binding.pbChannelMiniProgress.progress = progress.coerceIn(0, 100)
            (holder.binding.pbChannelMiniProgress.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val targetH = ((if (compact) 2f else 3f) * density).toInt().coerceAtLeast(2)
                val targetTop = ((if (compact) 3f else 4f) * density).toInt()
                if (lp.height != targetH || lp.topMargin != targetTop) {
                    lp.height = targetH
                    lp.topMargin = targetTop
                    holder.binding.pbChannelMiniProgress.layoutParams = lp
                }
            }
            holder.binding.pbChannelMiniProgress.visibility = View.VISIBLE
        } else {
            holder.binding.tvChannelEngine.text = if (isPlaying) "正在播放 · $engineBase" else engineBase
            holder.binding.pbChannelMiniProgress.visibility = View.GONE
        }
        holder.binding.tvChannelEngine.setTextColor(
            if (isPlaying && !holder.itemView.hasFocus()) {
                ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.tivi_accent_emerald))
            } else {
                ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_secondary)
            }
        )

        holder.binding.activeIndicator.visibility = if (isPlaying) View.VISIBLE else View.INVISIBLE
        holder.binding.liveDot.visibility = if (isPlaying) View.VISIBLE else View.GONE

        if (channel.sources.size > 1 && !ultra) {
            holder.binding.tvMultiSourceBadge.visibility = View.VISIBLE
            holder.binding.tvMultiSourceBadge.text = "${channel.sources.size}线"
            holder.binding.tvMultiSourceBadge.textSize = if (compact) 9.5f else 11f
            val bPadH = ((if (compact) 6f else 8f) * density).toInt()
            val bPadV = ((if (compact) 2f else 3f) * density).toInt()
            holder.binding.tvMultiSourceBadge.setPadding(bPadH, bPadV, bPadH, bPadV)
            (holder.binding.tvMultiSourceBadge.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val bStart = ((if (compact) 5f else 8f) * density).toInt()
                if (lp.marginStart != bStart) {
                    lp.marginStart = bStart
                    holder.binding.tvMultiSourceBadge.layoutParams = lp
                }
            }
            holder.binding.tvMultiSourceBadge.setTextColor(
                ContextCompat.getColorStateList(ctx, R.color.selector_tv_badge_text)
            )
        } else {
            holder.binding.tvMultiSourceBadge.visibility = View.GONE
        }

        val focusScale = if (compact) 1.015f else 1.032f
        holder.itemView.isSelected = isPlaying
        holder.itemView.scaleX = if (holder.itemView.hasFocus()) focusScale else 1f
        holder.itemView.scaleY = if (holder.itemView.hasFocus()) focusScale else 1f
        holder.itemView.translationZ = if (holder.itemView.hasFocus()) 10f * density else 0f

        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            animateAppleFocusScale(v, hasFocus, focusedScale = focusScale)
            if (isPlaying) {
                holder.binding.tvChannelEngine.setTextColor(
                    if (hasFocus) {
                        ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.tivi_text_secondary_on_focus))
                    } else {
                        ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.tivi_accent_emerald))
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
    class ChannelCardViewHolder(val binding: ItemChannelCardBinding) : RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val VIEW_TYPE_LIST = 0
        private const val VIEW_TYPE_CARD = 1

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

        // Authentic Apple / APTV app-icon inspired vibrant top-down squircle gradients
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

class SourcePickerAdapter(
    private val onSourceSelected: (Int) -> Unit,
    private val onSourceDeleted: ((Int) -> Unit)? = null
) : RecyclerView.Adapter<SourcePickerAdapter.SourceViewHolder>() {

    private val items = mutableListOf<SourcePickerEntry>()

    fun submitList(newItems: List<SourcePickerEntry>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SourceViewHolder {
        val binding = ItemSourcePickerBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return SourceViewHolder(binding)
    }

    override fun onBindViewHolder(holder: SourceViewHolder, position: Int) {
        val entry = items[position]
        val src = entry.source
        val ctx = holder.itemView.context

        holder.binding.tvSourceIndexPill.text = "L${entry.index + 1}"
        holder.binding.tvSourceLabel.text = src.label.ifBlank { "线路 ${entry.index + 1}" }
        val host = extractHost(src.url)
        val healthSuffix = if (entry.healthLabel.isNotBlank()) " · ${entry.healthLabel}" else ""
        holder.binding.tvSourceMeta.text = when {
            entry.isActive && host.isNotEmpty() -> "当前播放 · $host$healthSuffix"
            entry.isActive -> "当前正在播放$healthSuffix"
            host.isNotEmpty() -> "$host$healthSuffix"
            entry.healthLabel.isNotBlank() -> entry.healthLabel
            else -> "备用直播信号"
        }
        holder.binding.tvSourceEngineBadge.text = when (src.engine) {
            EngineType.EXO -> "高清直连"
            EngineType.WEB -> "网页直播"
            EngineType.AUTO -> "智能双核"
        }
        holder.binding.ivSourceActiveCheck.visibility = if (entry.isActive) View.VISIBLE else View.INVISIBLE
        holder.binding.tvSourceIndexPill.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_badge_text)
        )
        holder.binding.tvSourceLabel.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_primary)
        )
        holder.binding.tvSourceMeta.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_item_text_secondary)
        )
        holder.binding.tvSourceEngineBadge.setTextColor(
            ContextCompat.getColorStateList(ctx, R.color.selector_tv_badge_text)
        )
        holder.itemView.isSelected = entry.isActive
        holder.itemView.setOnFocusChangeListener { v, hasFocus ->
            animateAppleFocusScale(v, hasFocus)
        }
        holder.itemView.setOnClickListener {
            val adapterPos = holder.bindingAdapterPosition
            if (adapterPos != RecyclerView.NO_POSITION) {
                onSourceSelected(items[adapterPos].index)
            }
        }
        holder.binding.btnDeleteSource.visibility = if (onSourceDeleted != null) View.VISIBLE else View.GONE
        holder.binding.btnDeleteSource.setOnClickListener {
            val adapterPos = holder.bindingAdapterPosition
            if (adapterPos != RecyclerView.NO_POSITION && adapterPos in items.indices) {
                onSourceDeleted?.invoke(items[adapterPos].index)
            }
        }
    }

    override fun getItemCount(): Int = items.size

    private fun extractHost(rawUrl: String): String {
        return runCatching {
            val host = URI(rawUrl.trim()).host.orEmpty()
            host.removePrefix("www.")
        }.getOrDefault("")
    }

    class SourceViewHolder(val binding: ItemSourcePickerBinding) : RecyclerView.ViewHolder(binding.root)
}
