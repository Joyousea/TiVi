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
import androidx.compose.ui.graphics.Color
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
 * Unified Apple Liquid Glass interactive surface supporting BOTH physical touchscreens / pointers
 * (phones, foldables, tablets) and D-pad / remote control focus (Android TV / Google TV).
 *
 * Keeps indication = null because androidx.tv.material3.MaterialTheme does not provide
 * LocalIndication; tactile feedback is rendered directly via luminous glass tint, rim light,
 * and calibrated spring scale transitions.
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
    focusedBorder: BorderStroke? = BorderStroke(1.1.dp, TiviColors.GlassStrokeFocused),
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
        isPressed -> 0.945f
        isFocused -> focusedScale
        isHovered -> 1.02f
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
        isPressed -> Color(0x3DFFFFFF).compositeOver(containerColor)
        isHovered -> Color(0x1CFFFFFF).compositeOver(containerColor)
        else -> containerColor
    }
    val resolvedContent = when {
        !enabled -> contentColor.copy(alpha = 0.38f)
        isFocused -> focusedContentColor
        else -> contentColor
    }
    val resolvedBorder = when {
        !enabled -> border?.copy(brush = SolidColor(Color(0x1AFFFFFF)))
        isFocused -> focusedBorder
        isPressed -> BorderStroke(0.85.dp, TiviColors.GlassStrokeStrong)
        isHovered -> BorderStroke(0.75.dp, TiviColors.GlassStrokeStrong)
        else -> border
    }

    val borderMod = if (resolvedBorder != null) {
        Modifier.border(resolvedBorder, shape)
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(resolvedBg, shape)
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
        focusedBorder = BorderStroke(1.1.dp, TiviColors.GlassStrokeFocused),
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

/**
 * Shared empty / status placeholder view following Apple HIG centered optical balance.
 */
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
        modifier = modifier.padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .liquidGlass(shape = CircleShape, tier = GlassTier.Card),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint.copy(alpha = 0.85f),
                modifier = Modifier.size(26.dp)
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = title,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (tint == TiviColors.AccentRose) TiviColors.AccentRose else TiviColors.TextPrimary,
            textAlign = TextAlign.Center
        )
        if (subtitle.isNotBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = TiviColors.TextMuted,
                textAlign = TextAlign.Center
            )
        }
        if (action != null) {
            Spacer(modifier = Modifier.height(14.dp))
            action()
        }
    }
}

/**
 * Floating top-right Liquid Glass capsule toolbar.
 * Grouped with subtle hairline dividers matching Apple iOS/macOS floating toolbars.
 * Record/DVR lives cleanly at the top of the right vertical rail (MobileRightDock).
 */
@Composable
fun QuickBarCapsule(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(modifier = modifier) {
        val needsScroll = maxWidth < 316.dp
        val scrollMod = if (needsScroll) Modifier.horizontalScroll(rememberScrollState()) else Modifier
        Row(
            modifier = Modifier
                .liquidGlass(shape = CircleShape, tier = GlassTier.Floating)
                .then(scrollMod)
                .padding(horizontal = 4.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(0.dp)
        ) {
            QuickIconBtn(Icons.AutoMirrored.Rounded.List, "频道列表", "quick_drawer_button", actions::onOpenDrawer)
            QuickIconBtn(Icons.Rounded.Tune, "切换线路", "quick_sources_button", actions::onOpenSources)
            CapsuleDividerVertical()
            QuickIconBtn(Icons.Rounded.Add, "导入直播源", "quick_import_button", actions::onOpenImport)
            QuickIconBtn(Icons.Rounded.PictureInPictureAlt, "画中画", "quick_pip_button", actions::onTogglePip)
            CapsuleDividerVertical()
            QuickIconBtn(Icons.Rounded.Refresh, "刷新当前台", "quick_reload_button", actions::onReload)
            QuickIconBtn(Icons.Rounded.Widgets, "控制中心", "quick_manage_button", actions::onOpenControlCenter)
        }
    }
}

@Composable
private fun CapsuleDividerVertical() {
    Box(
        modifier = Modifier
            .padding(horizontal = 2.dp)
            .width(0.65.dp)
            .height(18.dp)
            .background(TiviColors.GlassDividerStrong)
    )
}

@Composable
private fun CapsuleDividerHorizontal() {
    Box(
        modifier = Modifier
            .padding(vertical = 2.dp)
            .width(22.dp)
            .height(0.65.dp)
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
    borderColor: Color = Color.Transparent
) {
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
}

/**
 * Dynamic-Island inspired live recording capsule.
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
        containerColor = Color(0xC9260B0E),
        borderColor = TiviColors.AccentRose.copy(alpha = 0.58f),
        shape = CircleShape,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier.size(12.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .alpha(dotAlpha * 0.4f)
                        .clip(CircleShape)
                        .background(TiviColors.AccentRose)
                )
                Box(
                    modifier = Modifier
                        .size(7.dp)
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
 * Apple tvOS / iOS Liquid Glass Now Playing platter card in the bottom-left corner.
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
            .toBitmap(width = 108, height = 108)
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
            .widthIn(min = 228.dp, max = 456.dp)
            .liquidGlass(shape = RoundedCornerShape(TiviRadii.Panel), tier = GlassTier.Floating)
            .padding(horizontal = 13.dp, vertical = 11.dp)
    ) {
        val useCompactTwoRow = maxWidth < 388.dp
        if (useCompactTwoRow) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(11.dp)
                ) {
                    ChannelLogoGlassFrame(
                        bitmap = logoBitmap,
                        contentDescription = channel.name,
                        sizeDp = 44.dp
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        OsdTitleRow(
                            channelNumber = state.currentChannelNumber,
                            channelName = channel.name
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
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ChannelLogoGlassFrame(
                    bitmap = logoBitmap,
                    contentDescription = channel.name,
                    sizeDp = 50.dp
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    OsdTitleRow(
                        channelNumber = state.currentChannelNumber,
                        channelName = channel.name
                    )
                    OsdBadgesRow(
                        engineLabel = engineLabel,
                        transportLabel = state.networkTransportLabel,
                        isQuic = isQuic,
                        sourceLabel = state.currentSourceLabel
                    )
                    if (state.epgCurrentTitle.isNotBlank() || state.osdNotice.isNotBlank()) {
                        Text(
                            text = state.osdNotice.ifBlank { state.epgCurrentTitle },
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (state.osdNotice.isNotBlank()) TiviColors.AccentAmber else TiviColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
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
    bitmap: androidx.compose.ui.graphics.ImageBitmap,
    contentDescription: String,
    sizeDp: androidx.compose.ui.unit.Dp
) {
    Box(
        modifier = Modifier
            .size(sizeDp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x1FFFFFFF))
            .border(0.65.dp, TiviColors.GlassStrokeStrong, RoundedCornerShape(14.dp))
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
    channelName: String
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(7.dp))
                .background(TiviColors.AccentBlue.copy(alpha = 0.24f))
                .padding(horizontal = 6.dp, vertical = 1.5.dp)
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
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.25).sp,
            color = TiviColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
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
            borderColor = TiviColors.AccentBlueSoft.copy(alpha = 0.28f)
        )
        TinyBadge(
            text = transportLabel,
            bg = if (isQuic) TiviColors.AccentEmerald.copy(alpha = 0.20f) else Color(0x1FFFFFFF),
            fg = if (isQuic) TiviColors.AccentEmerald else TiviColors.TextSecondary,
            borderColor = if (isQuic) TiviColors.AccentEmerald.copy(alpha = 0.32f) else Color(0x1AFFFFFF),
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
private fun GlassProgressBar(percent: Int) {
    val ratio = (percent.coerceIn(0, 100) / 100f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(3.5.dp)
            .clip(CircleShape)
            .background(Color(0x2BFFFFFF))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(ratio)
                .height(3.5.dp)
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
            containerColor = if (state.isMuted) TiviColors.AccentRose.copy(alpha = 0.28f) else Color(0x1CFFFFFF),
            borderColor = if (state.isMuted) TiviColors.AccentRose.copy(alpha = 0.58f) else TiviColors.GlassStroke,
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
            containerColor = if (state.isFavorite) TiviColors.AccentAmber.copy(alpha = 0.24f) else Color(0x1CFFFFFF),
            borderColor = if (state.isFavorite) TiviColors.AccentAmber.copy(alpha = 0.52f) else TiviColors.GlassStroke,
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
 * Left-side Liquid Glass channel list handle inside the HUD.
 * Provides an unmistakable, ergonomic one-tap entrance into the left channel drawer.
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
            .widthIn(min = 48.dp)
            .testTag("left_drawer_button"),
        shape = RoundedCornerShape(22.dp),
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
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(TiviColors.AccentBlue.copy(alpha = 0.22f)),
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
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
            if (totalChannels > 0) {
                Text(
                    text = totalChannels.toString(),
                    style = TextStyle(
                        fontFamily = TiviInterFamily,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TiviColors.TextMuted,
                        fontFeatureSettings = TABULAR_NUMS
                    ),
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * Ultra-clean frosted left-edge pull tab remaining accessible even when the HUD auto-hides.
 * Keeps a full 48.dp touch target width while staying visually minimal.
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
            .height(88.dp)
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
                .height(70.dp)
                .liquidGlass(shape = tabShape, tier = GlassTier.Floating),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(30.dp)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.78f))
            )
        }
    }
}

/**
 * Right vertical Liquid Glass dock housing the relocated Record/DVR button,
 * Volume +/- steppers, and Touch Lock toggle.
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
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Relocated Record / DVR control at the top of the right rail.
        // Only compose rememberInfiniteTransition while actively recording.
        if (isRec) {
            ActiveRecordDockButton(onClick = actions::onOpenDvr)
        } else {
            QuickIconBtn(
                icon = Icons.Rounded.FiberManualRecord,
                desc = "录像中心",
                tag = "dock_dvr_button",
                tint = TiviColors.AccentRose,
                containerColor = Color.Transparent,
                borderColor = Color.Transparent,
                onClick = actions::onOpenDvr
            )
        }
        CapsuleDividerHorizontal()
        QuickIconBtn(Icons.AutoMirrored.Rounded.VolumeUp, "音量加", "dock_vol_up", { actions.onAdjustVolume(1) })
        QuickIconBtn(Icons.AutoMirrored.Rounded.VolumeDown, "音量减", "dock_vol_down", { actions.onAdjustVolume(-1) })
        CapsuleDividerHorizontal()
        QuickIconBtn(
            icon = if (state.isTouchLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
            desc = "锁屏开关",
            tag = "dock_lock_button",
            tint = if (state.isTouchLocked) TiviColors.AccentAmber else TiviColors.TextPrimary,
            containerColor = if (state.isTouchLocked) TiviColors.AccentAmber.copy(alpha = 0.22f) else Color.Transparent,
            borderColor = if (state.isTouchLocked) TiviColors.AccentAmber.copy(alpha = 0.50f) else Color.Transparent,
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
        containerColor = TiviColors.AccentRose.copy(alpha = 0.24f),
        borderColor = TiviColors.AccentRose.copy(alpha = 0.60f),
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
                    shape = RoundedCornerShape(TiviRadii.Module),
                    tier = GlassTier.Floating,
                    accentRim = TiviColors.AccentBlueSoft.copy(alpha = 0.55f)
                )
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "频道跳转",
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = TiviColors.AccentBlueSoft,
                letterSpacing = 0.6.sp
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
            .padding(horizontal = 7.dp, vertical = 2.5.dp),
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
