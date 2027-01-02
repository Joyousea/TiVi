package com.example.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.example.dvr.DvrRecordingFilter
import com.example.dvr.RecordingItem
import com.example.dvr.RecordingStatus
import com.example.dvr.StreamRecorderMath
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Apple Liquid Glass DVR studio sheet featuring live recording indicator,
 * policy capsule strip, HIG segmented filter control, and inset-grouped recording rows.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TiviTvDvrSheet(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
    val active = state.activeRecording
    val filtered = remember(state.recordings, state.dvrFilter) {
        state.recordings.filter { item ->
            when (state.dvrFilter) {
                DvrRecordingFilter.ALL -> true
                DvrRecordingFilter.COMPLETED -> item.status == RecordingStatus.COMPLETED
                DvrRecordingFilter.CONVERTIBLE_TS -> !item.isMp4Container() && item.canExportToMp4()
                DvrRecordingFilter.PARTIAL -> item.status == RecordingStatus.PARTIAL
            }
        }
    }
    val dateFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.US) }
    val panelInteraction = remember { MutableInteractionSource() }
    val scrimInteraction = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(TiviColors.GlassScrim)
            .clickable(
                interactionSource = scrimInteraction,
                indication = null,
                onClick = actions::onCloseOverlay
            )
            .safeDrawingPadding(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 320.dp, max = 760.dp)
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.90f)
                .liquidGlass(shape = RoundedCornerShape(TiviRadii.Sheet), tier = GlassTier.Sheet)
                .clickable(interactionSource = panelInteraction, indication = null) {}
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .testTag("dvr_sheet_panel"),
            verticalArrangement = Arrangement.spacedBy(11.dp)
        ) {
            // Header + Record Start/Stop
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(TiviColors.AccentRose.copy(alpha = 0.20f))
                        .border(0.65.dp, TiviColors.AccentRose.copy(alpha = 0.44f), RoundedCornerShape(13.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Rounded.FiberManualRecord,
                        contentDescription = null,
                        tint = TiviColors.AccentRose,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "录像中心",
                            style = TiviType.SheetTitle
                        )
                        if (active != null) {
                            TinyBadge(
                                text = "录制中",
                                bg = TiviColors.AccentRose.copy(alpha = 0.24f),
                                fg = TiviColors.AccentRose,
                                borderColor = TiviColors.AccentRose.copy(alpha = 0.48f),
                                dotColor = TiviColors.AccentRose
                            )
                        }
                    }
                    Text(
                        if (active != null) {
                            "${active.channelName} · ${StreamRecorderMath.formatDuration(active.durationSec)} · ${StreamRecorderMath.formatBytes(active.bytesWritten)}"
                        } else {
                            "共 ${state.recordings.size} 段录像 · 本地安全存储"
                        },
                        style = TextStyle(
                            fontFamily = FontFamily.SansSerif,
                            fontSize = 11.5.sp,
                            color = if (active != null) TiviColors.AccentRose else TiviColors.TextMuted,
                            fontFeatureSettings = TABULAR_NUMS
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                GlassActionButton(
                    onClick = actions::onToggleRecordCurrent,
                    containerColor = if (active != null) TiviColors.AccentRose else TiviColors.AccentBlue,
                    borderColor = Color.White.copy(alpha = 0.28f),
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("dvr_record_toggle_button")
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(
                            if (active != null) Icons.Rounded.Stop else Icons.Rounded.FiberManualRecord,
                            contentDescription = if (active != null) "停止录制" else "开始录制",
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            if (active != null) "停止录制" else "录制当前台",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            maxLines = 1
                        )
                    }
                }
                GlassActionButton(
                    onClick = actions::onCloseOverlay,
                    modifier = Modifier.size(48.dp),
                    shape = CircleShape,
                    containerColor = TiviColors.GlassCard,
                    fillMaxSize = true,
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(Icons.Rounded.Close, "关闭录像中心", modifier = Modifier.size(18.dp))
                }
            }

            // Policy Capsule Strip
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                GlassActionButton(
                    onClick = actions::onCycleDvrFormat,
                    modifier = Modifier.weight(1f).height(48.dp),
                    containerColor = TiviColors.GlassCard,
                    shape = RoundedCornerShape(TiviRadii.Control),
                    fillMaxSize = true,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(Icons.Rounded.VideoFile, null, tint = TiviColors.AccentBlueSoft, modifier = Modifier.size(14.dp))
                        Text(
                            "格式 · ${state.dvrSettings.format.shortBadge}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                GlassActionButton(
                    onClick = actions::onCycleDvrQuality,
                    modifier = Modifier.weight(1f).height(48.dp),
                    containerColor = TiviColors.GlassCard,
                    shape = RoundedCornerShape(TiviRadii.Control),
                    fillMaxSize = true,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(Icons.Rounded.HighQuality, null, tint = TiviColors.AccentBlueSoft, modifier = Modifier.size(14.dp))
                        Text(
                            "画质 · ${if (state.dvrSettings.qualityPolicy.name == "BEST") "最高" else "均衡"}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                GlassActionButton(
                    onClick = actions::onCycleDvrReconnect,
                    modifier = Modifier.weight(1f).height(48.dp),
                    containerColor = TiviColors.GlassCard,
                    shape = RoundedCornerShape(TiviRadii.Control),
                    fillMaxSize = true,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(Icons.Rounded.Refresh, null, tint = TiviColors.AccentBlueSoft, modifier = Modifier.size(14.dp))
                        Text(
                            "续录 · ${state.dvrSettings.reconnectPolicy.displayName.take(4)}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                GlassActionButton(
                    onClick = actions::onPickSafFolder,
                    modifier = Modifier.height(48.dp),
                    containerColor = TiviColors.GlassCard,
                    shape = RoundedCornerShape(TiviRadii.Control),
                    contentPadding = PaddingValues(horizontal = 13.dp, vertical = 4.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(Icons.Rounded.FolderOpen, "选择保存目录", tint = TiviColors.AccentAmber, modifier = Modifier.size(15.dp))
                        Text("目录", fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                    }
                }
            }

            // Apple Segmented Filter Control
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(CircleShape)
                    .background(TiviColors.GlassRecessed)
                    .border(0.6.dp, TiviColors.GlassStroke, CircleShape)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                DvrRecordingFilter.entries.forEach { f ->
                    val selected = state.dvrFilter == f
                    GlassActionButton(
                        onClick = { actions.onSetDvrFilter(f) },
                        modifier = Modifier.weight(1f).height(48.dp),
                        containerColor = if (selected) TiviColors.GlassCardElevated else Color.Transparent,
                        borderColor = if (selected) TiviColors.GlassStrokeStrong else Color.Transparent,
                        shape = CircleShape,
                        fillMaxSize = true,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                    ) {
                        Text(
                            f.label,
                            fontSize = 12.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (selected) TiviColors.TextPrimary else TiviColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Recordings List
            if (filtered.isEmpty()) {
                GlassEmptyState(
                    icon = Icons.Rounded.FiberManualRecord,
                    title = "当前筛选条件下暂无录像",
                    subtitle = "点击右上角「录制当前台」即可开始保存直播",
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(filtered, key = { idx, item -> "${item.id}_$idx" }) { _, item ->
                        DvrRowCard(
                            item = item,
                            remuxPct = state.remuxProgressMap[item.id],
                            dateText = if (item.startedAtMs > 0L) dateFmt.format(Date(item.startedAtMs)) else "",
                            onPlay = { actions.onPlayRecording(item) },
                            onExport = { actions.onExportRecordingMp4(item) },
                            onDelete = { actions.onDeleteRecording(item) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DvrRowCard(
    item: RecordingItem,
    remuxPct: Int?,
    dateText: String,
    onPlay: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit
) {
    val isActive = item.status == RecordingStatus.RECORDING || item.status == RecordingStatus.RECONNECTING
    val canOperate = !isActive && remuxPct == null && item.bytesWritten > 0L
    val statusText = when {
        remuxPct != null -> "转MP4 $remuxPct%"
        item.status == RecordingStatus.RECORDING -> "录制中"
        item.status == RecordingStatus.RECONNECTING -> "续录中"
        item.status == RecordingStatus.COMPLETED -> "已完成"
        item.status == RecordingStatus.PARTIAL -> "已保留"
        else -> "已中断"
    }
    val statusColor = when {
        isActive -> TiviColors.AccentRose
        item.status == RecordingStatus.COMPLETED -> TiviColors.AccentEmerald
        item.status == RecordingStatus.PARTIAL -> TiviColors.AccentAmber
        else -> TiviColors.AccentBlueSoft
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .liquidGlass(shape = RoundedCornerShape(TiviRadii.Card), tier = GlassTier.Card)
            .padding(horizontal = 13.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (item.programTitle.isNotBlank()) "${item.channelName} · ${item.programTitle}" else item.channelName,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TiviColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                TinyBadge(
                    text = item.displayFormatTag(),
                    bg = TiviColors.GlassCardElevated,
                    fg = TiviColors.TextPrimary,
                    borderColor = TiviColors.GlassStroke
                )
                TinyBadge(
                    text = statusText,
                    bg = statusColor.copy(alpha = 0.20f),
                    fg = statusColor,
                    dotColor = if (isActive) statusColor else null
                )
            }
            Text(
                listOf(
                    dateText,
                    StreamRecorderMath.formatDuration(item.durationSec),
                    StreamRecorderMath.formatBytes(item.bytesWritten),
                    item.storageLabel
                ).filter { it.isNotBlank() }.joinToString(" · "),
                style = TextStyle(
                    fontFamily = FontFamily.SansSerif,
                    fontSize = 11.sp,
                    color = TiviColors.TextMuted,
                    fontFeatureSettings = TABULAR_NUMS
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        GlassActionButton(
            onClick = onExport,
            enabled = canOperate,
            modifier = Modifier.height(48.dp),
            containerColor = TiviColors.GlassCardElevated,
            shape = CircleShape,
            contentPadding = PaddingValues(horizontal = 13.dp, vertical = 0.dp)
        ) {
            Text(
                if (remuxPct != null) "$remuxPct%" else if (item.isMp4Container()) "导出" else "转MP4",
                style = TextStyle(
                    fontFamily = FontFamily.SansSerif,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = TABULAR_NUMS
                ),
                maxLines = 1
            )
        }
        GlassActionButton(
            onClick = onPlay,
            enabled = canOperate,
            containerColor = TiviColors.AccentBlue,
            borderColor = Color.White.copy(alpha = 0.28f),
            modifier = Modifier.size(48.dp),
            shape = CircleShape,
            fillMaxSize = true,
            contentPadding = PaddingValues(0.dp)
        ) {
            Icon(Icons.Rounded.PlayArrow, "回放录像", tint = Color.White, modifier = Modifier.size(20.dp))
        }
        GlassActionButton(
            onClick = onDelete,
            enabled = !isActive && remuxPct == null,
            modifier = Modifier.size(48.dp),
            containerColor = TiviColors.AccentRose.copy(alpha = 0.16f),
            borderColor = TiviColors.AccentRose.copy(alpha = 0.38f),
            shape = CircleShape,
            fillMaxSize = true,
            contentPadding = PaddingValues(0.dp)
        ) {
            Icon(Icons.Rounded.Delete, "删除录像", tint = TiviColors.AccentRose, modifier = Modifier.size(17.dp))
        }
    }
}
