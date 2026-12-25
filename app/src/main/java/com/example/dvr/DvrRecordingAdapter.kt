package com.example.dvr

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DvrRecordingAdapter(
    private val onPlayClick: (RecordingItem) -> Unit,
    private val onExportMp4Click: (RecordingItem) -> Unit,
    private val onDeleteClick: (RecordingItem) -> Unit,
    private val onItemMoreClick: (RecordingItem) -> Unit = {}
) : RecyclerView.Adapter<DvrRecordingAdapter.Holder>() {

    private val items = mutableListOf<RecordingItem>()
    private var remuxProgressMap: Map<String, Int> = emptyMap()
    private val dateFmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)

    fun submitList(newItems: List<RecordingItem>, progressMap: Map<String, Int> = remuxProgressMap) {
        items.clear()
        items.addAll(newItems)
        remuxProgressMap = progressMap
        notifyDataSetChanged()
    }

    fun updateRemuxProgress(progressMap: Map<String, Int>) {
        if (remuxProgressMap == progressMap) return
        remuxProgressMap = progressMap
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_dvr_recording, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val title = if (item.programTitle.isNotBlank()) {
            "${item.channelName} · ${item.programTitle}"
        } else {
            item.channelName
        }
        holder.tvChannel.text = title
        holder.tvFormat.text = item.displayFormatTag()

        val remuxPct = remuxProgressMap[item.id]
        val isRemuxing = remuxPct != null
        val isActive = item.status == RecordingStatus.RECORDING || item.status == RecordingStatus.RECONNECTING

        holder.tvStatus.text = when {
            isRemuxing -> "转 MP4 ${remuxPct}%"
            item.status == RecordingStatus.RECORDING -> "录制中"
            item.status == RecordingStatus.RECONNECTING -> "续录中"
            item.status == RecordingStatus.COMPLETED -> "已完成"
            item.status == RecordingStatus.PARTIAL -> "已保留"
            else -> "已中断"
        }

        val timeText = if (item.startedAtMs > 0L) dateFmt.format(Date(item.startedAtMs)) else ""
        val durText = StreamRecorderMath.formatDuration(item.durationSec)
        val sizeText = StreamRecorderMath.formatBytes(item.bytesWritten)
        val parts = listOf(timeText, durText, sizeText, item.storageLabel).filter { it.isNotBlank() }
        holder.tvMeta.text = parts.joinToString(" · ")

        val stitchParts = buildList {
            if (isRemuxing) add("正在无损封装为 MP4… ${remuxPct}%")
            if (!item.lastExportNote.isNullOrBlank()) add(item.lastExportNote)
            if (item.reconnectCount > 0) add("断流自动续录 ${item.reconnectCount} 次")
            if (item.extraPartUris.isNotEmpty()) add("无缝分段 ${item.extraPartUris.size + 1} 段")
            else if (item.segmentsStitched > 1) add("无缝拼接 ${item.segmentsStitched} 片")
            if (item.errorMessage.isNotBlank()) add(item.errorMessage)
        }
        if (stitchParts.isNotEmpty()) {
            holder.tvStitchInfo.text = stitchParts.joinToString(" · ")
            holder.tvStitchInfo.visibility = View.VISIBLE
        } else {
            holder.tvStitchInfo.visibility = View.GONE
        }

        val canOperate = !isActive && !isRemuxing && item.bytesWritten > 0L
        holder.btnExportMp4.text = when {
            isRemuxing -> "${remuxPct}%"
            item.isMp4Container() && item.extraPartUris.isEmpty() -> "导出"
            else -> "转 MP4"
        }
        holder.btnExportMp4.isEnabled = canOperate
        holder.btnExportMp4.alpha = if (canOperate) 1f else 0.45f
        holder.btnExportMp4.setOnClickListener { onExportMp4Click(item) }

        holder.btnPlay.isEnabled = canOperate
        holder.btnPlay.alpha = if (canOperate) 1f else 0.45f
        holder.btnPlay.setOnClickListener { onPlayClick(item) }

        val canDelete = !isActive && !isRemuxing
        holder.btnDelete.isEnabled = canDelete
        holder.btnDelete.alpha = if (canDelete) 1f else 0.4f
        holder.btnDelete.setOnClickListener { onDeleteClick(item) }

        holder.itemView.setOnClickListener {
            if (!isActive && !isRemuxing) onItemMoreClick(item)
        }
        holder.itemView.setOnLongClickListener {
            if (!isActive && !isRemuxing) onItemMoreClick(item)
            true
        }
    }

    override fun getItemCount(): Int = items.size

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val tvChannel: TextView = view.findViewById(R.id.tvRecItemChannel)
        val tvFormat: TextView = view.findViewById(R.id.tvRecItemFormat)
        val tvStatus: TextView = view.findViewById(R.id.tvRecItemStatus)
        val tvMeta: TextView = view.findViewById(R.id.tvRecItemMeta)
        val tvStitchInfo: TextView = view.findViewById(R.id.tvRecItemStitchInfo)
        val btnExportMp4: Button = view.findViewById(R.id.btnRecItemExportMp4)
        val btnPlay: Button = view.findViewById(R.id.btnRecItemPlay)
        val btnDelete: ImageButton = view.findViewById(R.id.btnRecItemDelete)
    }
}
