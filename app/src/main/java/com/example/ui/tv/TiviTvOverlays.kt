package com.example.ui.tv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Text
import com.example.dvr.StreamRecorderMath
import com.example.model.EngineType
import com.example.ui.ChannelLogoDrawable

/**
 * Unified Apple Liquid Glass interactive surface supporting BOTH physical touch/pointer input
 * and D-pad remote focus with calibrated spring physics and specular edge highlights.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun HybridGlassSurface(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(TiviRadii.Control),
    containerColor: Color = TiviColors.GlassCardElevated,
    focusedContainerColor: Color = TiviColors.FocusSurface,
    contentColor: Color = TiviColors.TextPrimary,
    focusedContentColor: Color = TiviColors.TextOnFocus,
    border: BorderStroke? = BorderStroke(0.65.dp, TiviColors.GlassStroke),
    focusedBorder: BorderStroke? = BorderStroke(1.2.dp, TiviColors.GlassStrokeFocused),
    focusedScale: Float = 1.035f,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    val isHovered by interactionSource.collectIsHoveredAsState()

    val targetScale = when {
        !enabled -> 1f
        isPressed -> 0.94f
        isFocused -> focusedScale
        isHovered -> 1.022f
        else -> 1f
    }
    val scale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = TiviMotion.InteractiveScale,
        label = "hybrid_surface_scale"
    )

    val resolvedBg = when {
        !enabled -> containerColor.copy(alpha = containerColor.alpha * 0.42f)
        isFocused -> focusedContainerColor
        isPressed -> Color(0x42FFFFFF).compositeOver(containerColor)
        isHovered -> Color(0x20FFFFFF).compositeOver(containerColor)
        else -> containerColor
    }
    val resolvedContent = when {
        !enabled -> contentColor.copy(alpha = 0.38f)
        isFocused -> focusedContentColor
        else -> contentColor
    }
    val resolvedBorder = when {
        !enabled -> border?.copy(brush = SolidColor(Color(0x18FFFFFF)))
        isFocused -> focusedBorder
        isPressed -> BorderStroke(0.9.dp, TiviColors.GlassStrokeStrong)
        isHovered -> BorderStroke(0.8.dp, TiviColors.GlassStrokeStrong)
        else -> border
    }

    val borderMod = if (resolvedBorder != null) {
        Modifier.border(resolvedBorder, shape)
    } else {
        Modifier
    }
    val showTopSpecular = enabled && !isFocused && containerColor.alpha > 0.04f

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(resolvedBg, shape)
            .drawWithContent {
                if (showTopSpecular) {
                    drawLine(
                        brush = Brush.horizontalGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.White.copy(alpha = 0.24f),
                                Color.Transparent
                            )
                        ),
                        start = Offset(size.width * 0.14f, 0.75f),
                        end = Offset(size.width * 0.86f, 0.75f),
                        strokeWidth = 1f
                    )
                }
                drawContent()
            }
            .then(borderMod)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = contentAlignment
    ) {
        CompositionLocalProvider(LocalContentColor provides resolvedContent) {
            content()
        }
    }
}

@Composable
fun GlassActionButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = TiviColors.GlassCardElevated,
    focusedContainerColor: Color = TiviColors.FocusSurface,
    contentColor: Color = TiviColors.TextPrimary,
    focusedContentColor: Color = TiviColors.TextOnFocus,
    shape: Shape = RoundedCornerShape(TiviRadii.Control),
    borderColor: Color = TiviColors.GlassStroke,
    enabled: Boolean = true,
    fillMaxSize: Boolean = false,
    fillMaxWidth: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(horizontal = 13.dp, vertical = 7.dp),
    content: @Composable () -> Unit
) {
    val baseBorder = if (borderColor == Color.Transparent) {
        null
    } else {
        BorderStroke(0.65.dp, borderColor)
    }
    val innerModifier = when {
        fillMaxSize -> Modifier.fillMaxSize().padding(contentPadding)
        fillMaxWidth -> Modifier.fillMaxWidth().padding(contentPadding)
        else -> Modifier.padding(contentPadding)
    }
    HybridGlassSurface(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = shape,
        containerColor = containerColor,
        focusedContainerColor = focusedContainerColor,
        contentColor = contentColor,
        focusedContentColor = focusedContentColor,
        border = baseBorder,
        focusedBorder = BorderStroke(1.15.dp, TiviColors.GlassStrokeFocused),
        focusedScale = 1.045f,
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = innerModifier,
            contentAlignment = Alignment.Center
        ) {
            content()
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun GlassEmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String = "",
    tint: Color = TiviColors.TextMuted,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null
) {
    Column(
        modifier = modifier.padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(60.dp)
                .liquidGlass(shape = RoundedCornerShape(20.dp), tier = GlassTier.Module),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint.copy(alpha = 0.88f),
                modifier = Modifier.size(28.dp)
            )
        }
        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = title,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (tint == TiviColors.AccentRose) TiviColors.AccentRose else TiviColors.TextPrimary,
            textAlign = TextAlign.Center
        )
        if (subtitle.isNotBlank()) {
            Spacer(modifier = Modifier.height(5.dp))
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = TiviColors.TextMuted,
                textAlign = TextAlign.Center
            )
        }
        if (action != null) {
            Spacer(modifier = Modifier.height(16.dp))
            action()
        }
    }
}

/**
 * Top-right floating Liquid Glass capsule menu (macOS/iOS 27.3.1 toolbar aesthetic).
 * Grouped cleanly into navigation (channels/sources), tools (import/PiP), and system (reload/control center).
 */
@Composable
fun QuickBarCapsule(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier = modifier) {
        val needsScroll = maxWidth < 388.dp
        val scrollMod = if (needsScroll) Modifier.horizontalScroll(rememberScrollState()) else Modifier
        Row(
            modifier = Modifier
                .liquidGlass(shape = CircleShape, tier = GlassTier.Floating)
                .then(scrollMod)
                .padding(horizontal = 5.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            QuickIconBtn(
                icon = Icons.AutoMirrored.Rounded.List,
                desc = "频道列表",
                tag = "quick_drawer_button",
                onClick = actions::onOpenDrawer
            )
            QuickIconBtn(
                icon = Icons.AutoMirrored.Rounded.PlaylistPlay,
                desc = "选集",
                tag = "quick_episodes_button",
                tint = if (state.isCurrentChannelYouTube || state.currentChannelEpisodeCount > 0) {
                    TiviColors.AccentRose
                } else {
                    TiviColors.TextPrimary
                },
                badgeCount = state.currentChannelEpisodeCount.takeIf { it > 1 },
                onClick = actions::onOpenEpisodes
            )
            QuickIconBtn(
                icon = Icons.Rounded.Tune,
                desc = "切换线路",
                tag = "quick_sources_button",
                badgeCount = state.sourceEntries.size.takeIf { it > 1 },
                onClick = actions::onOpenSources
            )
            CapsuleDividerVertical()
            QuickIconBtn(
                icon = Icons.Rounded.Add,
                desc = "导入直播源",
                tag = "quick_import_button",
                tint = TiviColors.AccentBlueSoft,
                onClick = actions::onOpenImport
            )
            QuickIconBtn(
                icon = Icons.Rounded.PictureInPictureAlt,
                desc = "画中画",
                tag = "quick_pip_button",
                onClick = actions::onTogglePip
            )
            CapsuleDividerVertical()
            QuickIconBtn(
                icon = Icons.Rounded.Refresh,
                desc = "刷新当前台",
                tag = "quick_reload_button",
                onClick = actions::onReload
            )
            QuickIconBtn(
                icon = Icons.Rounded.Widgets,
                desc = "控制中心",
                tag = "quick_manage_button",
                containerColor = Color(0x1EFFFFFF),
                borderColor = TiviColors.GlassStroke,
                onClick = actions::onOpenControlCenter
            )
        }
    }
}

@Composable
private fun CapsuleDividerVertical() {
    Box(
        modifier = Modifier
            .padding(horizontal = 3.dp)
            .width(0.7.dp)
            .height(20.dp)
            .background(TiviColors.GlassDividerStrong)
    )
}

@Composable
private fun CapsuleDividerHorizontal() {
    Box(
        modifier = Modifier
            .padding(vertical = 3.dp)
            .width(24.dp)
            .height(0.7.dp)
            .background(TiviColors.GlassDividerStrong)
    )
}

@Composable
private fun QuickIconBtn(
    icon: ImageVector,
    desc: String,
    tag: String,
    onClick: () -> Unit,
    tint: Color = TiviColors.TextPrimary,
    containerColor: Color = Color.Transparent,
    borderColor: Color = Color.Transparent,
    badgeCount: Int? = null
) {
    Box(contentAlignment = Alignment.Center) {
        GlassActionButton(
            onClick = onClick,
            modifier = Modifier
                .size(48.dp)
                .testTag(tag),
            shape = CircleShape,
            containerColor = containerColor,
            borderColor = borderColor,
            contentColor = tint,
            fillMaxSize = true,
            contentPadding = PaddingValues(0.dp)
        ) {
            Icon(imageVector = icon, contentDescription = desc, modifier = Modifier.size(19.dp))
        }
        if (badgeCount != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 6.dp, end = 6.dp)
                    .clip(CircleShape)
                    .background(TiviColors.AccentBlue)
                    .border(0.8.dp, Color.White.copy(alpha = 0.5f), CircleShape)
                    .padding(horizontal = 4.dp, vertical = 0.5.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = badgeCount.coerceAtMost(99).toString(),
                    style = TextStyle(
                        fontFamily = TiviInterFamily,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        fontFeatureSettings = TABULAR_NUMS
                    ),
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * Dynamic-Island inspired live recording capsule with soft glowing beacon.
 */
@Composable
fun RecStatusPill(
    state: TiviUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val active = state.activeRecording ?: return
    val dur = StreamRecorderMath.formatDuration(active.durationSec)
    val size = StreamRecorderMath.formatBytes(active.bytesWritten)
    val pulse = rememberInfiniteTransition(label = "rec_pulse")
    val dotAlpha by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 0.28f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 720),
            repeatMode = RepeatMode.Reverse
        ),
        label = "rec_dot_alpha"
    )
    GlassActionButton(
        onClick = onClick,
        modifier = modifier
            .height(48.dp)
            .testTag("rec_status_badge"),
        containerColor = Color(0xD42A0B10),
        borderColor = TiviColors.AccentRose.copy(alpha = 0.65f),
        shape = CircleShape,
        contentPadding = PaddingValues(horizontal = 15.dp, vertical = 0.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier.size(14.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .alpha(dotAlpha * 0.42f)
                        .clip(CircleShape)
                        .background(TiviColors.AccentRose)
                )
                Box(
                    modifier = Modifier
                        .size(7.5.dp)
                        .alpha(dotAlpha.coerceAtLeast(0.55f))
                        .clip(CircleShape)
                        .background(TiviColors.AccentRose)
                )
            }
            Text(
                text = "REC  $dur · $size",
                style = TextStyle(
                    fontFamily = TiviInterFamily,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TiviColors.TextPrimary,
                    fontFeatureSettings = TABULAR_NUMS
                ),
                maxLines = 1
            )
        }
    }
}

/**
 * Bottom-left Now Playing platter (iOS 27.3.1 Live Activity / Apple TV OSD card).
 */
@Composable
fun BottomLeftOsdCard(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
    val channel = state.currentChannel ?: return
    val logoBitmap = remember(channel.id, channel.name, channel.group) {
        ChannelLogoDrawable(ChannelLogoDrawable.resolveSpec(channel.name, channel.group))
            .toBitmap(width = 120, height = 120)
            .asImageBitmap()
    }
    val engineLabel = when (state.currentEngineType) {
        EngineType.EXO -> "高清直连"
        EngineType.WEB -> "网页直播"
        EngineType.AUTO -> "智能双核"
    }
    val isQuic = state.networkTransportLabel.contains("QUIC")

    BoxWithConstraints(
        modifier = modifier
            .widthIn(min = 236.dp, max = 472.dp)
            .liquidGlass(shape = RoundedCornerShape(TiviRadii.Panel), tier = GlassTier.Floating)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        val useCompactTwoRow = maxWidth < 396.dp
        if (useCompactTwoRow) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    ChannelLogoGlassFrame(
                        bitmap = logoBitmap,
                        contentDescription = channel.name,
                        sizeDp = 46.dp
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        OsdTitleRow(
                            channelNumber = state.currentChannelNumber,
                            channelName = channel.name,
                            isPaused = state.isPaused
                        )
                        OsdBadgesRow(
                            engineLabel = engineLabel,
                            transportLabel = state.networkTransportLabel,
                            isQuic = isQuic,
                            sourceLabel = state.currentSourceLabel
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        val subtitle = state.osdNotice.ifBlank { state.epgCurrentTitle.ifBlank { channel.group } }
                        Text(
                            text = subtitle,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (state.osdNotice.isNotBlank()) TiviColors.AccentAmber else TiviColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (state.epgProgressPercent > 0) {
                            GlassProgressBar(percent = state.epgProgressPercent)
                        }
                    }
                    OsdActionButtons(state = state, actions = actions)
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(13.dp)
            ) {
                ChannelLogoGlassFrame(
                    bitmap = logoBitmap,
                    contentDescription = channel.name,
                    sizeDp = 54.dp
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.5.dp)
                ) {
                    OsdTitleRow(
                        channelNumber = state.currentChannelNumber,
                        channelName = channel.name,
                        isPaused = state.isPaused
                    )
                    OsdBadgesRow(
                        engineLabel = engineLabel,
                        transportLabel = state.networkTransportLabel,
                        isQuic = isQuic,
                        sourceLabel = state.currentSourceLabel
                    )
                    val subtitle = state.osdNotice.ifBlank {
                        state.epgCurrentTitle.ifBlank { channel.group }
                    }
                    Text(
                        text = subtitle,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (state.osdNotice.isNotBlank()) TiviColors.AccentAmber else TiviColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (state.epgProgressPercent > 0) {
                        GlassProgressBar(percent = state.epgProgressPercent)
                    }
                }
                OsdActionButtons(state = state, actions = actions)
            }
        }
    }
}

@Composable
private fun ChannelLogoGlassFrame(
    bitmap: ImageBitmap,
    contentDescription: String,
    sizeDp: Dp
) {
    val shape = RoundedCornerShape(15.dp)
    Box(
        modifier = Modifier
            .size(sizeDp)
            .clip(shape)
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0x28FFFFFF), Color(0x10FFFFFF))
                )
            )
            .border(0.75.dp, TiviColors.GlassStrokeStrong, shape)
    ) {
        Image(
            bitmap = bitmap,
            contentDescription = contentDescription,
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
private fun OsdTitleRow(
    channelNumber: Int,
    channelName: String,
    isPaused: Boolean
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(7.5.dp))
                .background(TiviColors.AccentBlue.copy(alpha = 0.28f))
                .border(0.6.dp, TiviColors.AccentBlueSoft.copy(alpha = 0.42f), RoundedCornerShape(7.5.dp))
                .padding(horizontal = 6.5.dp, vertical = 1.5.dp)
        ) {
            Text(
                text = channelNumber.toString().padStart(2, '0'),
                style = TextStyle(
                    fontFamily = TiviInterFamily,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = TiviColors.AccentBlueSoft,
                    fontFeatureSettings = TABULAR_NUMS
                )
            )
        }
        Text(
            text = channelName,
            fontSize = 15.5.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.28).sp,
            color = TiviColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(if (isPaused) TiviColors.AccentAmber else TiviColors.AccentEmerald)
        )
    }
}

@Composable
private fun OsdBadgesRow(
    engineLabel: String,
    transportLabel: String,
    isQuic: Boolean,
    sourceLabel: String
) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        TinyBadge(
            text = engineLabel,
            bg = TiviColors.AccentBlue.copy(alpha = 0.22f),
            fg = TiviColors.AccentBlueSoft,
            borderColor = TiviColors.AccentBlueSoft.copy(alpha = 0.30f)
        )
        TinyBadge(
            text = transportLabel,
            bg = if (isQuic) TiviColors.AccentEmerald.copy(alpha = 0.20f) else Color(0x1EFFFFFF),
            fg = if (isQuic) TiviColors.AccentEmerald else TiviColors.TextSecondary,
            borderColor = if (isQuic) TiviColors.AccentEmerald.copy(alpha = 0.34f) else Color(0x1CFFFFFF),
            dotColor = if (isQuic) TiviColors.AccentEmerald else null
        )
        if (sourceLabel.isNotBlank()) {
            Text(
                text = sourceLabel,
                fontSize = 10.5.sp,
                color = TiviColors.TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun GlassProgressBar(percent: Int, heightDp: Dp = 4.dp) {
    val ratio = (percent.coerceIn(0, 100) / 100f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(heightDp)
            .clip(CircleShape)
            .background(Color(0x2EFFFFFF))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(ratio)
                .height(heightDp)
                .clip(CircleShape)
                .background(TiviColors.ProgressFillBrush)
        )
    }
}

@Composable
private fun OsdActionButtons(
    state: TiviUiState,
    actions: TiviActions
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        GlassActionButton(
            onClick = actions::onToggleMute,
            modifier = Modifier
                .size(48.dp)
                .testTag("osd_mute_button"),
            containerColor = if (state.isMuted) TiviColors.AccentRose.copy(alpha = 0.28f) else Color(0x20FFFFFF),
            borderColor = if (state.isMuted) TiviColors.AccentRose.copy(alpha = 0.60f) else TiviColors.GlassStrokeStrong,
            shape = CircleShape,
            fillMaxSize = true,
            contentPadding = PaddingValues(0.dp)
        ) {
            Icon(
                imageVector = if (state.isMuted || state.volumePercent <= 0) {
                    Icons.AutoMirrored.Rounded.VolumeOff
                } else {
                    Icons.AutoMirrored.Rounded.VolumeUp
                },
                contentDescription = "静音切换",
                modifier = Modifier.size(18.dp)
            )
        }
        GlassActionButton(
            onClick = actions::onToggleFavoriteCurrent,
            modifier = Modifier
                .size(48.dp)
                .testTag("osd_favorite_button"),
            containerColor = if (state.isFavorite) TiviColors.AccentAmber.copy(alpha = 0.24f) else Color(0x20FFFFFF),
            borderColor = if (state.isFavorite) TiviColors.AccentAmber.copy(alpha = 0.56f) else TiviColors.GlassStrokeStrong,
            contentColor = if (state.isFavorite) TiviColors.AccentAmber else TiviColors.TextPrimary,
            shape = CircleShape,
            fillMaxSize = true,
            contentPadding = PaddingValues(0.dp)
        ) {
            Icon(
                imageVector = if (state.isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                contentDescription = "收藏当前频道",
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/**
 * Floating left-edge handle inside the HUD with luminous icon well and tabular count.
 */
@Composable
fun LeftDrawerHandle(
    totalChannels: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    GlassActionButton(
        onClick = onClick,
        modifier = modifier
            .widthIn(min = 50.dp)
            .testTag("left_drawer_button"),
        shape = RoundedCornerShape(24.dp),
        containerColor = TiviColors.GlassFloatingTop,
        borderColor = TiviColors.GlassStrokeStrong,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 14.dp)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(TiviColors.AccentBlue.copy(alpha = 0.26f))
                    .border(0.6.dp, TiviColors.AccentBlueSoft.copy(alpha = 0.40f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.List,
                    contentDescription = "打开频道列表",
                    tint = TiviColors.AccentBlueSoft,
                    modifier = Modifier.size(17.dp)
                )
            }
            Text(
                text = "频道",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
            if (totalChannels > 0) {
                Text(
                    text = totalChannels.toString(),
                    style = TextStyle(
                        fontFamily = TiviInterFamily,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = TiviColors.AccentBlueSoft,
                        fontFeatureSettings = TABULAR_NUMS
                    ),
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * Subtle frosted left-edge pull tab remaining accessible even when the HUD auto-hides.
 */
@Composable
fun LeftEdgeDrawerTab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tabShape = RoundedCornerShape(topEnd = 18.dp, bottomEnd = 18.dp)
    HybridGlassSurface(
        onClick = onClick,
        modifier = modifier
            .width(48.dp)
            .height(92.dp)
            .testTag("left_edge_drawer_tab"),
        shape = tabShape,
        containerColor = Color.Transparent,
        focusedContainerColor = TiviColors.FocusSurface,
        contentColor = TiviColors.TextPrimary,
        focusedContentColor = TiviColors.TextOnFocus,
        border = null,
        focusedBorder = BorderStroke(1.dp, TiviColors.GlassStrokeFocused),
        focusedScale = 1.03f,
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .width(18.dp)
                .height(74.dp)
                .liquidGlass(shape = tabShape, tier = GlassTier.Floating),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .width(3.2.dp)
                    .height(32.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.82f))
            )
        }
    }
}

/**
 * Right vertical Liquid Glass dock (iOS 27.3.1 floating rail):
 * Record/DVR trigger, Volume +/- with live tabular percentage readout, and Touch Lock toggle.
 */
@Composable
fun MobileRightDock(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
    val isRec = state.activeRecording != null
    Column(
        modifier = modifier
            .liquidGlass(shape = CircleShape, tier = GlassTier.Floating)
            .padding(horizontal = 4.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (isRec) {
            ActiveRecordDockButton(onClick = actions::onOpenDvr)
        } else {
            QuickIconBtn(
                icon = Icons.Rounded.FiberManualRecord,
                desc = "录像中心",
                tag = "dock_dvr_button",
                tint = TiviColors.AccentRose,
                containerColor = TiviColors.AccentRose.copy(alpha = 0.14f),
                borderColor = TiviColors.AccentRose.copy(alpha = 0.28f),
                onClick = actions::onOpenDvr
            )
        }
        CapsuleDividerHorizontal()
        QuickIconBtn(Icons.AutoMirrored.Rounded.VolumeUp, "音量加", "dock_vol_up", { actions.onAdjustVolume(1) })
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(if (state.isMuted) TiviColors.AccentRose.copy(alpha = 0.20f) else Color(0x16FFFFFF))
                .padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (state.isMuted) "静音" else "${state.volumePercent}",
                style = TextStyle(
                    fontFamily = if (state.isMuted) FontFamily.SansSerif else TiviInterFamily,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (state.isMuted) TiviColors.AccentRose else TiviColors.TextSecondary,
                    fontFeatureSettings = TABULAR_NUMS
                ),
                maxLines = 1
            )
        }
        QuickIconBtn(Icons.AutoMirrored.Rounded.VolumeDown, "音量减", "dock_vol_down", { actions.onAdjustVolume(-1) })
        CapsuleDividerHorizontal()
        QuickIconBtn(
            icon = if (state.isTouchLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
            desc = "锁屏开关",
            tag = "dock_lock_button",
            tint = if (state.isTouchLocked) TiviColors.AccentAmber else TiviColors.TextPrimary,
            containerColor = if (state.isTouchLocked) TiviColors.AccentAmber.copy(alpha = 0.24f) else Color.Transparent,
            borderColor = if (state.isTouchLocked) TiviColors.AccentAmber.copy(alpha = 0.54f) else Color.Transparent,
            onClick = actions::onToggleTouchLock
        )
    }
}

@Composable
private fun ActiveRecordDockButton(onClick: () -> Unit) {
    val pulse = rememberInfiniteTransition(label = "dock_rec_pulse")
    val recAlpha by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 0.42f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 720),
            repeatMode = RepeatMode.Reverse
        ),
        label = "dock_rec_alpha"
    )
    QuickIconBtn(
        icon = Icons.Rounded.FiberManualRecord,
        desc = "录制中，打开录像中心",
        tag = "dock_dvr_button",
        tint = TiviColors.AccentRose.copy(alpha = recAlpha),
        containerColor = TiviColors.AccentRose.copy(alpha = 0.26f),
        borderColor = TiviColors.AccentRose.copy(alpha = 0.65f),
        onClick = onClick
    )
}

@Composable
fun NumericJumpCard(buffer: String, modifier: Modifier = Modifier) {
    AnimatedVisibility(
        visible = buffer.isNotEmpty(),
        enter = fadeIn(tween(140)) + scaleIn(TiviMotion.SpatialPop, initialScale = 0.90f),
        exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.94f),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .liquidGlass(
                    shape = RoundedCornerShape(TiviRadii.Panel),
                    tier = GlassTier.Floating,
                    accentRim = TiviColors.AccentBlueSoft.copy(alpha = 0.58f)
                )
                .padding(horizontal = 26.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "频道跳转",
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = TiviColors.AccentBlueSoft,
                letterSpacing = 0.8.sp
            )
            Text(
                text = buffer,
                style = TiviType.NumericHero
            )
        }
    }
}

@Composable
fun FloatingPillBanner(text: String, modifier: Modifier = Modifier, testTag: String = "floating_banner") {
    AnimatedVisibility(
        visible = text.isNotBlank(),
        enter = fadeIn(tween(150)) + scaleIn(TiviMotion.SpatialPop, initialScale = 0.92f),
        exit = fadeOut(tween(160)) + scaleOut(targetScale = 0.94f),
        modifier = modifier
    ) {
        Box(
            modifier = Modifier
                .testTag(testTag)
                .liquidGlass(shape = CircleShape, tier = GlassTier.Floating)
                .padding(horizontal = 20.dp, vertical = 10.dp)
        ) {
            Text(
                text = text,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = TiviColors.TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun TinyBadge(
    text: String,
    bg: Color,
    fg: Color,
    borderColor: Color? = null,
    dotColor: Color? = null
) {
    val borderMod = if (borderColor != null) {
        Modifier.border(0.6.dp, borderColor, CircleShape)
    } else {
        Modifier
    }
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .then(borderMod)
            .padding(horizontal = 7.5.dp, vertical = 2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
        }
        Text(
            text = text,
            style = TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = fg,
                fontFeatureSettings = TABULAR_NUMS
            ),
            maxLines = 1
        )
    }
}
