package com.example.ui.tv

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BrightnessMedium
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.EventNote
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text

/**
 * Apple Control Center (iOS / macOS / tvOS Liquid Glass HIG) modular bento sheet.
 * Combines icon-paired squircle control tiles, continuous thick optical sliders,
 * segmented sleep timer control, and LAN remote QR module.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TiviTvControlCenter(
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
                .widthIn(min = 320.dp, max = 940.dp)
                .fillMaxWidth(0.94f)
                .liquidGlass(shape = RoundedCornerShape(TiviRadii.Sheet), tier = GlassTier.Sheet)
                .clickable(interactionSource = panelInteraction, indication = null) {}
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .testTag("control_center_panel"),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header + live transport badges
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "控制中心",
                    style = TiviType.SheetTitle
                )
                val isQuic = state.networkTransportLabel.contains("QUIC")
                TinyBadge(
                    text = state.networkTransportLabel,
                    bg = if (isQuic) TiviColors.AccentEmerald.copy(alpha = 0.20f) else TiviColors.AccentBlue.copy(alpha = 0.20f),
                    fg = if (isQuic) TiviColors.AccentEmerald else TiviColors.AccentBlueSoft,
                    borderColor = if (isQuic) TiviColors.AccentEmerald.copy(alpha = 0.35f) else TiviColors.AccentBlueSoft.copy(alpha = 0.30f),
                    dotColor = if (isQuic) TiviColors.AccentEmerald else TiviColors.AccentBlueSoft
                )
                TinyBadge(
                    text = state.decoderLabel,
                    bg = Color(0x1CFFFFFF),
                    fg = TiviColors.TextSecondary,
                    borderColor = TiviColors.GlassStroke
                )
                Spacer(modifier = Modifier.weight(1f))
                if (state.currentChannel?.name?.isNotBlank() == true) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0x14FFFFFF))
                            .border(0.6.dp, TiviColors.GlassStroke, CircleShape)
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .widthIn(max = 180.dp)
                    ) {
                        Text(
                            text = state.currentChannel.name,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = TiviColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                GlassActionButton(
                    onClick = actions::onCloseOverlay,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("cc_close_button"),
                    shape = CircleShape,
                    containerColor = TiviColors.GlassCard,
                    fillMaxSize = true,
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(Icons.Rounded.Close, "关闭控制中心", modifier = Modifier.size(18.dp))
                }
            }

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val useThreeColumns = maxWidth >= 760.dp
                if (useThreeColumns) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        PlaybackModule(
                            state = state,
                            actions = actions,
                            modifier = Modifier.weight(1.42f)
                        )
                        SourcesModule(
                            state = state,
                            actions = actions,
                            modifier = Modifier.weight(1.06f)
                        )
                        QrModuleVertical(
                            state = state,
                            actions = actions,
                            modifier = Modifier.width(176.dp)
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        PlaybackModule(
                            state = state,
                            actions = actions,
                            modifier = Modifier.fillMaxWidth()
                        )
                        SourcesModule(
                            state = state,
                            actions = actions,
                            modifier = Modifier.fillMaxWidth()
                        )
                        QrModuleCompact(
                            state = state,
                            actions = actions,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaybackModule(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .liquidGlass(shape = RoundedCornerShape(TiviRadii.Module), tier = GlassTier.Module)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Text(
            text = "播放与画质",
            style = TiviType.SectionHeader
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CcTile(
                icon = if (state.isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                title = if (state.isPaused) "继续播放" else "暂停",
                subtitle = if (state.isPaused) "已暂停" else "播放中",
                active = state.isPaused,
                accentColor = TiviColors.AccentBlue,
                modifier = Modifier.weight(1f).testTag("cc_play_pause")
            ) { actions.onTogglePlayPause() }
            CcTile(
                icon = if (state.isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                title = "静音",
                subtitle = if (state.isMuted) "已静音" else "${state.volumePercent}%",
                active = state.isMuted,
                accentColor = TiviColors.AccentRose,
                modifier = Modifier.weight(1f).testTag("cc_mute")
            ) { actions.onToggleMute() }
            CcTile(
                icon = Icons.Rounded.AspectRatio,
                title = "画面比例",
                subtitle = state.resizeModeLabel,
                active = false,
                modifier = Modifier.weight(1f).testTag("cc_resize")
            ) { actions.onCycleResizeMode() }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CcTile(
                icon = Icons.Rounded.Memory,
                title = "解码模式",
                subtitle = state.decoderLabel,
                active = false,
                modifier = Modifier.weight(1f).testTag("cc_decoder")
            ) { actions.onToggleDecoderMode() }
            CcTile(
                icon = Icons.Rounded.Language,
                title = "网页内核",
                subtitle = state.webRenderLabel,
                active = false,
                modifier = Modifier.weight(1f).testTag("cc_web_render")
            ) { actions.onToggleWebRenderMode() }
            CcTile(
                icon = Icons.Rounded.HighQuality,
                title = "YT 画质",
                subtitle = state.youtubeQualityLabel,
                active = false,
                modifier = Modifier.weight(1f).testTag("cc_yt_quality")
            ) { actions.onCycleYouTubeQuality() }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CcTile(
                icon = Icons.Rounded.AutoAwesome,
                title = "自动接管",
                subtitle = if (state.autoTakeoverEnabled) "开启" else "关闭",
                active = state.autoTakeoverEnabled,
                accentColor = TiviColors.AccentEmerald,
                modifier = Modifier.weight(1f).testTag("cc_auto_takeover")
            ) { actions.onToggleAutoTakeover() }
            CcTile(
                icon = Icons.Rounded.Fullscreen,
                title = "纯净观影",
                subtitle = if (state.isRawMode) "开启" else "关闭",
                active = state.isRawMode,
                accentColor = TiviColors.AccentIndigo,
                modifier = Modifier.weight(1f).testTag("cc_raw_mode")
            ) { actions.onToggleRawMode() }
            CcTile(
                icon = Icons.Rounded.PictureInPictureAlt,
                title = "画中画",
                subtitle = "PiP",
                active = false,
                modifier = Modifier.weight(1f).testTag("cc_pip")
            ) { actions.onTogglePip() }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp)
        ) {
            GlassCapsuleSlider(
                label = "音量",
                percent = state.volumePercent,
                icon = Icons.AutoMirrored.Rounded.VolumeUp,
                onChange = actions::onSetVolumePercent,
                modifier = Modifier.weight(1f)
            )
            GlassCapsuleSlider(
                label = "亮度",
                percent = state.brightnessPercent,
                icon = Icons.Rounded.BrightnessMedium,
                onChange = actions::onSetBrightnessPercent,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun SourcesModule(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .liquidGlass(shape = RoundedCornerShape(TiviRadii.Module), tier = GlassTier.Module)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Text(
            text = "片源与维护 · ${state.lastSyncLabel}",
            style = TiviType.SectionHeader,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CcTile(
                icon = Icons.Rounded.Add,
                title = "导入源",
                subtitle = "M3U / YT",
                active = false,
                modifier = Modifier.weight(1f).testTag("cc_import")
            ) { actions.onOpenImport() }
            CcTile(
                icon = Icons.Rounded.FiberManualRecord,
                title = "录像中心",
                subtitle = if (state.activeRecording != null) "录制中" else "${state.recordings.size} 段",
                active = state.activeRecording != null,
                accentColor = TiviColors.AccentRose,
                iconTintOverride = if (state.activeRecording == null) TiviColors.AccentRose else null,
                modifier = Modifier.weight(1f).testTag("cc_dvr")
            ) { actions.onOpenDvr() }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CcTile(
                icon = Icons.Rounded.Sync,
                title = "同步订阅",
                subtitle = "${state.subscriptionCount} 个",
                active = false,
                modifier = Modifier.weight(1f).testTag("cc_sync_sub")
            ) { actions.onSyncSubscriptions() }
            CcTile(
                icon = Icons.Rounded.EventNote,
                title = "同步 EPG",
                subtitle = "节目单",
                active = false,
                modifier = Modifier.weight(1f).testTag("cc_sync_epg")
            ) { actions.onSyncEpg() }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CcTile(
                icon = Icons.Rounded.Speed,
                title = "重置测速",
                subtitle = "清除缓存",
                active = false,
                modifier = Modifier.weight(1f).testTag("cc_reset_health")
            ) { actions.onResetSourceHealth() }
            CcTile(
                icon = Icons.Rounded.Restore,
                title = "恢复内置源",
                subtitle = "补全官方",
                active = false,
                modifier = Modifier.weight(1f).testTag("cc_restore_builtin")
            ) { actions.onRestoreBuiltinSources() }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.padding(top = 2.dp)
        ) {
            Icon(
                Icons.Rounded.Schedule,
                contentDescription = null,
                tint = TiviColors.TextMuted,
                modifier = Modifier.size(13.dp)
            )
            Text(
                text = "定时休眠",
                style = TiviType.Caption
            )
        }
        val timers = listOf(0, 15, 30, 60, 90, 120)
        Row(
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(TiviColors.GlassRecessed)
                .border(0.6.dp, TiviColors.GlassStroke, CircleShape)
                .padding(3.dp)
        ) {
            timers.forEach { mins ->
                val active = state.sleepTimerMinutes == mins
                GlassActionButton(
                    onClick = { actions.onSetSleepTimer(mins) },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    containerColor = if (active) TiviColors.AccentBlue else Color.Transparent,
                    borderColor = if (active) Color.White.copy(alpha = 0.30f) else Color.Transparent,
                    shape = CircleShape,
                    fillMaxSize = true,
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Text(
                        text = if (mins == 0) "关" else "${mins}m",
                        style = TextStyle(
                            fontFamily = if (mins == 0) FontFamily.SansSerif else TiviInterFamily,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (active) Color.White else TiviColors.TextSecondary,
                            fontFeatureSettings = TABULAR_NUMS
                        ),
                        maxLines = 1
                    )
                }
            }
        }
        if (state.hasCrashReport) {
            GlassActionButton(
                onClick = actions::onShowCrashReport,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                fillMaxWidth = true,
                containerColor = TiviColors.AccentRose.copy(alpha = 0.20f),
                borderColor = TiviColors.AccentRose.copy(alpha = 0.52f),
                shape = RoundedCornerShape(TiviRadii.Control)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = TiviColors.AccentRose,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        "查看上次异常崩溃日志",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TiviColors.TextPrimary
                    )
                }
            }
        }
    }
}

@Composable
private fun QrModuleVertical(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .liquidGlass(shape = RoundedCornerShape(TiviRadii.Module), tier = GlassTier.Module)
            .padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        Text(
            "手机扫码遥控",
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = TiviColors.TextPrimary
        )
        QrButton(state = state, sizeDp = 136.dp, onClick = actions::onOpenQrZoom)
        Text(
            text = state.remoteUrl.ifBlank { "等待局域网连接" },
            style = TextStyle(
                fontFamily = if (state.remoteUrl.isBlank()) FontFamily.SansSerif else TiviInterFamily,
                fontSize = 10.5.sp,
                color = TiviColors.AccentBlueSoft,
                fontFeatureSettings = TABULAR_NUMS
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        TinyBadge(
            text = if (state.remoteClientCount > 0) "已连接 ${state.remoteClientCount} 台" else "轻触放大扫码",
            bg = if (state.remoteClientCount > 0) TiviColors.AccentEmerald.copy(alpha = 0.20f) else Color(0x16FFFFFF),
            fg = if (state.remoteClientCount > 0) TiviColors.AccentEmerald else TiviColors.TextMuted,
            dotColor = if (state.remoteClientCount > 0) TiviColors.AccentEmerald else null
        )
    }
}

@Composable
private fun QrModuleCompact(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .liquidGlass(shape = RoundedCornerShape(TiviRadii.Module), tier = GlassTier.Module)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        QrButton(state = state, sizeDp = 96.dp, onClick = actions::onOpenQrZoom)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                "手机扫码遥控",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = TiviColors.TextPrimary
            )
            Text(
                text = state.remoteUrl.ifBlank { "等待局域网连接" },
                style = TextStyle(
                    fontFamily = if (state.remoteUrl.isBlank()) FontFamily.SansSerif else TiviInterFamily,
                    fontSize = 11.5.sp,
                    color = TiviColors.AccentBlueSoft,
                    fontFeatureSettings = TABULAR_NUMS
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            TinyBadge(
                text = if (state.remoteClientCount > 0) "已连接 ${state.remoteClientCount} 台" else "轻触左侧二维码放大",
                bg = if (state.remoteClientCount > 0) TiviColors.AccentEmerald.copy(alpha = 0.20f) else Color(0x16FFFFFF),
                fg = if (state.remoteClientCount > 0) TiviColors.AccentEmerald else TiviColors.TextMuted,
                dotColor = if (state.remoteClientCount > 0) TiviColors.AccentEmerald else null
            )
        }
    }
}

@Composable
private fun QrButton(
    state: TiviUiState,
    sizeDp: Dp,
    onClick: () -> Unit
) {
    GlassActionButton(
        onClick = onClick,
        modifier = Modifier
            .size(sizeDp)
            .testTag("cc_qr_zoom"),
        containerColor = Color.White,
        borderColor = Color.White.copy(alpha = 0.5f),
        shape = RoundedCornerShape(18.dp),
        fillMaxSize = true,
        contentPadding = PaddingValues(8.dp)
    ) {
        val bmp = state.qrBitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "手机扫码遥控二维码",
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                Icons.Rounded.QrCode2,
                contentDescription = "二维码加载中",
                tint = Color(0xFF111827),
                modifier = Modifier.size(56.dp)
            )
        }
    }
}

/**
 * Apple Control Center squircle icon tile with leading circular icon well and crisp dual-line labels.
 */
@Composable
private fun CcTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    accentColor: Color = TiviColors.AccentBlue,
    iconTintOverride: Color? = null,
    onClick: () -> Unit
) {
    GlassActionButton(
        onClick = onClick,
        modifier = modifier.height(62.dp),
        containerColor = if (active) accentColor.copy(alpha = 0.88f) else TiviColors.GlassCard,
        borderColor = if (active) Color.White.copy(alpha = 0.42f) else TiviColors.GlassStroke,
        shape = RoundedCornerShape(TiviRadii.Card),
        fillMaxSize = true,
        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 7.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(if (active) Color.White.copy(alpha = 0.24f) else Color(0x1EFFFFFF)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTintOverride ?: if (active) Color.White else TiviColors.TextPrimary,
                    modifier = Modifier.size(16.dp)
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text(
                    title,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (active) Color.White else TiviColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    subtitle,
                    style = TextStyle(
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 10.sp,
                        color = if (active) Color(0xEBFFFFFF) else TiviColors.TextMuted,
                        fontFeatureSettings = TABULAR_NUMS
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * Thick continuous Apple Control Center capsule slider with embedded leading icon,
 * luminous white-to-ice progress fill, and exact 48.dp touch target height.
 */
@Composable
private fun GlassCapsuleSlider(
    label: String,
    percent: Int,
    icon: ImageVector,
    onChange: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val safePct = percent.coerceIn(0, 100)
    val ratio = safePct / 100f
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(TiviRadii.Card))
                .background(TiviColors.GlassRecessed)
                .border(0.65.dp, TiviColors.GlassStroke, RoundedCornerShape(TiviRadii.Card))
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val r = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        onChange((r * 100f).toInt())
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures { change, _ ->
                        change.consume()
                        val r = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        onChange((r * 100f).toInt())
                    }
                }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(ratio)
                    .fillMaxHeight()
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(Color(0xD9E6F2FF), Color(0xF5FFFFFF))
                        )
                    )
            )
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val darkInk = ratio > 0.22f
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = if (darkInk) TiviColors.TextOnFocus else TiviColors.TextPrimary,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = label,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (darkInk) TiviColors.TextOnFocus else TiviColors.TextPrimary
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = "$safePct%",
                    style = TextStyle(
                        fontFamily = TiviInterFamily,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (ratio > 0.85f) TiviColors.TextOnFocus else TiviColors.TextPrimary,
                        fontFeatureSettings = TABULAR_NUMS
                    )
                )
            }
        }
    }
}
