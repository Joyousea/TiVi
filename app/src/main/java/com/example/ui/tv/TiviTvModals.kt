package com.example.ui.tv

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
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
import com.example.model.EngineType
import java.net.URI

/**
 * Apple iOS / macOS 27.3.1 Liquid Glass modal sheets:
 * Source Picker, Native Import Sheet, QR Zoom, and System Alert Dialog.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TiviTvSourcePicker(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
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
                .widthIn(min = 320.dp, max = 560.dp)
                .fillMaxWidth(0.90f)
                .liquidGlass(shape = RoundedCornerShape(TiviRadii.Sheet), tier = GlassTier.Sheet)
                .clickable(interactionSource = panelInteraction, indication = null) {}
                .padding(horizontal = 22.dp, vertical = 18.dp)
                .testTag("source_picker_panel"),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(TiviColors.AccentBlue.copy(alpha = 0.22f))
                        .border(0.65.dp, TiviColors.AccentBlueSoft.copy(alpha = 0.40f), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Rounded.Tune,
                        contentDescription = null,
                        tint = TiviColors.AccentBlueSoft,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "切换播放线路",
                            style = TiviType.ModalTitle
                        )
                        TinyBadge(
                            text = "${state.sourceEntries.size} 线",
                            bg = TiviColors.GlassCardElevated,
                            fg = TiviColors.TextSecondary,
                            borderColor = TiviColors.GlassStroke
                        )
                    }
                    Text(
                        state.currentChannel?.name.orEmpty(),
                        fontSize = 12.sp,
                        color = TiviColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                GlassActionButton(
                    onClick = actions::onCloseOverlay,
                    modifier = Modifier.size(48.dp),
                    containerColor = TiviColors.GlassCard,
                    borderColor = TiviColors.GlassStroke,
                    shape = CircleShape,
                    fillMaxSize = true,
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(Icons.Rounded.Close, "关闭线路选择", modifier = Modifier.size(18.dp))
                }
            }

            LazyColumn(
                modifier = Modifier.heightIn(max = 310.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(state.sourceEntries, key = { it.index }) { entry ->
                    val src = entry.source
                    val host = runCatching { URI(src.url.trim()).host.orEmpty().removePrefix("www.") }.getOrDefault("")
                    val engineText = when (src.engine) {
                        EngineType.EXO -> "高清直连"
                        EngineType.WEB -> "网页直播"
                        EngineType.AUTO -> "智能双核"
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        GlassActionButton(
                            onClick = { actions.onSelectSource(entry.index) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("source_item_${entry.index}"),
                            containerColor = if (entry.isActive) TiviColors.AccentBlue.copy(alpha = 0.30f) else TiviColors.GlassCard,
                            borderColor = if (entry.isActive) TiviColors.AccentBlueSoft.copy(alpha = 0.68f) else TiviColors.GlassStroke,
                            shape = RoundedCornerShape(TiviRadii.Card),
                            fillMaxWidth = true,
                            contentPadding = PaddingValues(horizontal = 13.dp, vertical = 12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                TinyBadge(
                                    text = "L${entry.index + 1}",
                                    bg = if (entry.isActive) TiviColors.AccentBlue.copy(alpha = 0.40f) else Color(0x22FFFFFF),
                                    fg = if (entry.isActive) Color.White else TiviColors.AccentBlueSoft
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
                                    Text(
                                        src.label.ifBlank { "线路 ${entry.index + 1}" },
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        buildString {
                                            if (entry.isActive) append("当前播放 · ")
                                            append(host.ifBlank { "直播源" })
                                            if (entry.healthLabel.isNotBlank()) append(" · ${entry.healthLabel}")
                                        },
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
                                TinyBadge(
                                    text = engineText,
                                    bg = Color(0x1EFFFFFF),
                                    fg = TiviColors.TextSecondary,
                                    borderColor = TiviColors.GlassStroke
                                )
                                if (entry.isActive) {
                                    Box(
                                        modifier = Modifier
                                            .size(22.dp)
                                            .clip(CircleShape)
                                            .background(TiviColors.AccentEmerald.copy(alpha = 0.24f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            Icons.Rounded.Check,
                                            contentDescription = "当前线路",
                                            tint = TiviColors.AccentEmerald,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                            }
                        }
                        if (state.sourceEntries.size > 1) {
                            GlassActionButton(
                                onClick = { actions.onDeleteSource(entry.index) },
                                modifier = Modifier.size(48.dp),
                                containerColor = TiviColors.AccentRose.copy(alpha = 0.16f),
                                borderColor = TiviColors.AccentRose.copy(alpha = 0.40f),
                                shape = CircleShape,
                                fillMaxSize = true,
                                contentPadding = PaddingValues(0.dp)
                            ) {
                                Icon(Icons.Rounded.Delete, "删除该线路", tint = TiviColors.AccentRose, modifier = Modifier.size(17.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TiviTvImportSheet(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
    val importState = state.importState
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
                .widthIn(min = 320.dp, max = 620.dp)
                .fillMaxWidth(0.92f)
                .liquidGlass(shape = RoundedCornerShape(TiviRadii.Sheet), tier = GlassTier.Sheet)
                .clickable(interactionSource = panelInteraction, indication = null) {}
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 20.dp)
                .testTag("native_import_panel"),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(TiviColors.AccentBlue.copy(alpha = 0.24f))
                        .border(0.65.dp, TiviColors.AccentBlueSoft.copy(alpha = 0.44f), RoundedCornerShape(13.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Rounded.AddLink,
                        contentDescription = null,
                        tint = TiviColors.AccentBlueSoft,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
                    Text(
                        "导入直播源",
                        style = TiviType.SheetTitle
                    )
                    Text(
                        "支持本地文件、订阅地址与 YouTube 频道",
                        fontSize = 11.5.sp,
                        color = TiviColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                GlassActionButton(
                    onClick = actions::onPickLocalImportFile,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("import_pick_file_button"),
                    containerColor = TiviColors.GlassCardElevated,
                    borderColor = TiviColors.GlassStrokeStrong,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 15.dp, vertical = 0.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(Icons.Rounded.FolderOpen, "选择本地文件", tint = TiviColors.AccentAmber, modifier = Modifier.size(16.dp))
                        Text("本地文件", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                GlassActionButton(
                    onClick = actions::onCloseOverlay,
                    modifier = Modifier.size(48.dp),
                    containerColor = TiviColors.GlassCard,
                    borderColor = TiviColors.GlassStroke,
                    shape = CircleShape,
                    fillMaxSize = true,
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(Icons.Rounded.Close, "关闭导入窗口", modifier = Modifier.size(18.dp))
                }
            }

            // Format capability chips
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TinyBadge("M3U / TXT", Color(0x18FFFFFF), TiviColors.TextSecondary, TiviColors.GlassStroke)
                TinyBadge("HLS / FLV", Color(0x18FFFFFF), TiviColors.TextSecondary, TiviColors.GlassStroke)
                TinyBadge("YouTube", TiviColors.AccentRose.copy(alpha = 0.16f), Color(0xFFFFC2BF), TiviColors.AccentRose.copy(alpha = 0.34f))
                TinyBadge("网页直播", TiviColors.AccentBlue.copy(alpha = 0.16f), TiviColors.AccentBlueSoft, TiviColors.AccentBlueSoft.copy(alpha = 0.30f))
            }

            // Group input section
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("目标分组", style = TiviType.SectionHeader)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(TiviRadii.Input))
                        .background(TiviColors.GlassRecessed)
                        .border(0.68.dp, TiviColors.GlassStroke, RoundedCornerShape(TiviRadii.Input))
                        .padding(horizontal = 15.dp, vertical = 13.dp)
                ) {
                    BasicTextField(
                        value = importState.groupName,
                        onValueChange = actions::onImportGroupChanged,
                        singleLine = true,
                        textStyle = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 13.5.sp, color = TiviColors.TextPrimary),
                        cursorBrush = SolidColor(TiviColors.AccentBlueSoft),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("import_group_input"),
                        decorationBox = { inner ->
                            if (importState.groupName.isEmpty()) {
                                Text("分组名称（例如：自导入频道）", fontSize = 13.sp, color = TiviColors.TextMuted)
                            }
                            inner()
                        }
                    )
                }
            }

            // Multiline source input section
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("播放列表或链接内容", style = TiviType.SectionHeader)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(132.dp)
                        .clip(RoundedCornerShape(TiviRadii.Input))
                        .background(TiviColors.GlassRecessed)
                        .border(
                            0.68.dp,
                            if (importState.rawText.isNotBlank()) TiviColors.AccentBlueSoft.copy(alpha = 0.45f) else TiviColors.GlassStroke,
                            RoundedCornerShape(TiviRadii.Input)
                        )
                        .padding(15.dp)
                ) {
                    BasicTextField(
                        value = importState.rawText,
                        onValueChange = actions::onImportTextChanged,
                        textStyle = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 13.sp, color = TiviColors.TextPrimary),
                        cursorBrush = SolidColor(TiviColors.AccentBlueSoft),
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("import_text_input"),
                        decorationBox = { inner ->
                            if (importState.rawText.isEmpty()) {
                                Text(
                                    "粘贴 M3U/TXT 列表、直播流 URL，或 YouTube 频道/播放列表链接（支持网页版与移动端链接）",
                                    fontSize = 12.5.sp,
                                    color = TiviColors.TextMuted
                                )
                            }
                            inner()
                        }
                    )
                }
            }

            // Live parse preview banner
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(TiviColors.AccentBlue.copy(alpha = 0.14f))
                    .border(0.65.dp, TiviColors.AccentBlueSoft.copy(alpha = 0.28f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 13.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (importState.isBusy) TiviColors.AccentAmber else TiviColors.AccentBlueSoft)
                )
                Text(
                    text = importState.previewSummary,
                    fontSize = 12.sp,
                    color = TiviColors.AccentBlueSoft,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                horizontalArrangement = Arrangement.End
            ) {
                GlassActionButton(
                    onClick = actions::onCloseOverlay,
                    modifier = Modifier.height(48.dp),
                    containerColor = TiviColors.GlassCard,
                    borderColor = TiviColors.GlassStroke,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 22.dp, vertical = 0.dp)
                ) {
                    Text("取消", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
                Spacer(modifier = Modifier.size(9.dp))
                GlassActionButton(
                    onClick = actions::onConfirmImport,
                    enabled = !importState.isBusy,
                    containerColor = TiviColors.AccentBlue,
                    borderColor = Color.White.copy(alpha = 0.34f),
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 0.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("import_confirm_button")
                ) {
                    Text(
                        if (importState.isBusy) "正在解析导入…" else "确认导入",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TiviTvQrZoomOverlay(
    state: TiviUiState,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val panelInteraction = remember { MutableInteractionSource() }
    val scrimInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(TiviColors.GlassScrimStrong)
            .clickable(
                interactionSource = scrimInteraction,
                indication = null,
                onClick = onClose
            )
            .safeDrawingPadding(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .liquidGlass(shape = RoundedCornerShape(TiviRadii.Sheet), tier = GlassTier.Sheet)
                .clickable(interactionSource = panelInteraction, indication = null) {}
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 32.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                GlassBrandMark(sizeDp = 28.dp)
                Text(
                    "手机扫码控制台",
                    style = TiviType.SheetTitle
                )
            }
            state.qrBitmap?.let { bmp ->
                Box(
                    modifier = Modifier
                        .size(224.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color.White)
                        .border(1.2.dp, Color.White.copy(alpha = 0.7f), RoundedCornerShape(24.dp))
                        .padding(14.dp)
                ) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "放大的扫码遥控二维码",
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(TiviColors.AccentBlue.copy(alpha = 0.18f))
                    .border(0.65.dp, TiviColors.AccentBlueSoft.copy(alpha = 0.36f), CircleShape)
                    .padding(horizontal = 15.dp, vertical = 6.dp)
            ) {
                Text(
                    state.remoteUrl,
                    style = TextStyle(
                        fontFamily = TiviInterFamily,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TiviColors.AccentBlueSoft,
                        fontFeatureSettings = TABULAR_NUMS
                    )
                )
            }
            Text("请确保手机与电视处于同一 Wi-Fi 网络", fontSize = 12.sp, color = TiviColors.TextMuted)
            GlassActionButton(
                onClick = onClose,
                modifier = Modifier.height(48.dp),
                containerColor = TiviColors.GlassCardElevated,
                borderColor = TiviColors.GlassStrokeStrong,
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 30.dp, vertical = 0.dp)
            ) {
                Text("关闭", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TiviTvDialogOverlay(
    dialog: TiviDialogState,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val panelInteraction = remember { MutableInteractionSource() }
    val scrimInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(TiviColors.GlassScrim)
            .clickable(
                interactionSource = scrimInteraction,
                indication = null,
                onClick = {
                    dialog.onDismiss?.invoke()
                    onDismiss()
                }
            )
            .safeDrawingPadding(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 320.dp, max = 500.dp)
                .fillMaxWidth(0.88f)
                .liquidGlass(shape = RoundedCornerShape(TiviRadii.Sheet), tier = GlassTier.Sheet)
                .clickable(interactionSource = panelInteraction, indication = null) {}
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                dialog.title,
                style = TiviType.ModalTitle
            )
            if (dialog.message.isNotBlank()) {
                Column(modifier = Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                    Text(dialog.message, style = TiviType.Body)
                }
            }
            if (dialog.options.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    dialog.options.forEach { opt ->
                        GlassActionButton(
                            onClick = {
                                onDismiss()
                                opt.onSelect()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            fillMaxWidth = true,
                            containerColor = if (opt.destructive) TiviColors.AccentRose.copy(alpha = 0.22f) else TiviColors.GlassCard,
                            borderColor = if (opt.destructive) TiviColors.AccentRose.copy(alpha = 0.48f) else TiviColors.GlassStroke,
                            shape = RoundedCornerShape(TiviRadii.Control),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 13.dp)
                        ) {
                            Text(
                                opt.label,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (opt.destructive) Color(0xFFFFD6D3) else TiviColors.TextPrimary
                            )
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                dialog.secondaryLabel?.let { label ->
                    GlassActionButton(
                        onClick = {
                            onDismiss()
                            dialog.onSecondary?.invoke()
                        },
                        modifier = Modifier.height(48.dp),
                        containerColor = TiviColors.GlassCard,
                        borderColor = TiviColors.GlassStroke,
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 0.dp)
                    ) {
                        Text(label, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }
                dialog.primaryLabel?.let { label ->
                    Spacer(modifier = Modifier.size(8.dp))
                    GlassActionButton(
                        onClick = {
                            onDismiss()
                            dialog.onPrimary?.invoke()
                        },
                        modifier = Modifier.height(48.dp),
                        containerColor = if (dialog.primaryDestructive) TiviColors.AccentRose else TiviColors.AccentBlue,
                        borderColor = Color.White.copy(alpha = 0.34f),
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 0.dp)
                    ) {
                        Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                    }
                }
            }
        }
    }
}
