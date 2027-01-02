package com.example.ui.tv

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Search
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
import androidx.core.graphics.drawable.toBitmap
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.example.ui.ChannelLogoDrawable

/**
 * macOS / iPadOS / tvOS Liquid Glass two-pane channel browser sheet.
 * Uses a single LazyVerticalGrid switching between adaptive columns and fixed 1 column
 * to guarantee zero dropped/unplaced rows when toggling card vs list mode.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TiviTvDrawer(
    state: TiviUiState,
    actions: TiviActions,
    modifier: Modifier = Modifier
) {
    val drawerShape = RoundedCornerShape(topEnd = TiviRadii.Sheet, bottomEnd = TiviRadii.Sheet)
    val panelInteraction = remember { MutableInteractionSource() }
    val scrimInteraction = remember { MutableInteractionSource() }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(TiviColors.GlassScrim)
            .clickable(
                interactionSource = scrimInteraction,
                indication = null,
                onClick = actions::onCloseOverlay
            )
    ) {
        val isCompactWidth = maxWidth < 680.dp
        val drawerWidthModifier = if (isCompactWidth) {
            Modifier.fillMaxWidth(0.92f).widthIn(max = 640.dp)
        } else {
            Modifier.fillMaxWidth(0.68f).widthIn(min = 440.dp, max = 700.dp)
        }
        val sidebarWidth = if (isCompactWidth) 114.dp else 150.dp

        Column(
            modifier = Modifier
                .fillMaxHeight()
                .then(drawerWidthModifier)
                .liquidGlass(shape = drawerShape, tier = GlassTier.Sheet)
                .clickable(
                    interactionSource = panelInteraction,
                    indication = null
                ) {}
                .safeDrawingPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("channel_drawer_panel")
        ) {
            // Sheet Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Text(
                    text = "频道",
                    style = TiviType.SheetTitle
                )
                TinyBadge(
                    text = "${state.totalChannels}",
                    bg = TiviColors.GlassCardElevated,
                    fg = TiviColors.TextSecondary,
                    borderColor = TiviColors.GlassStroke
                )
                Spacer(modifier = Modifier.weight(1f))
                GlassActionButton(
                    onClick = actions::onToggleCardMode,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("drawer_view_mode_button"),
                    shape = CircleShape,
                    containerColor = TiviColors.GlassCard,
                    fillMaxSize = true,
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(
                        imageVector = if (state.isCardMode) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView,
                        contentDescription = "切换卡片/列表视图",
                        modifier = Modifier.size(18.dp)
                    )
                }
                GlassActionButton(
                    onClick = actions::onCloseOverlay,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("drawer_close_button"),
                    shape = CircleShape,
                    containerColor = TiviColors.GlassCard,
                    fillMaxSize = true,
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭频道列表",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Recessed Apple capsule search field
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(CircleShape)
                    .background(TiviColors.GlassRecessed)
                    .border(0.65.dp, TiviColors.GlassStroke, CircleShape)
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = "搜索",
                    tint = TiviColors.TextMuted,
                    modifier = Modifier.size(18.dp)
                )
                BasicTextField(
                    value = state.searchQuery,
                    onValueChange = actions::onSearchQueryChanged,
                    singleLine = true,
                    textStyle = TextStyle(
                        fontFamily = FontFamily.SansSerif,
                        fontSize = 13.5.sp,
                        color = TiviColors.TextPrimary
                    ),
                    cursorBrush = SolidColor(TiviColors.AccentBlueSoft),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("drawer_search_input"),
                    decorationBox = { inner ->
                        if (state.searchQuery.isEmpty()) {
                            Text("搜索频道名称或分组…", fontSize = 13.sp, color = TiviColors.TextMuted)
                        }
                        inner()
                    }
                )
                if (state.searchQuery.isNotEmpty()) {
                    GlassActionButton(
                        onClick = { actions.onSearchQueryChanged("") },
                        modifier = Modifier.size(48.dp),
                        containerColor = Color.Transparent,
                        borderColor = Color.Transparent,
                        shape = CircleShape,
                        fillMaxSize = true,
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Icon(Icons.Rounded.Close, "清空搜索", modifier = Modifier.size(16.dp))
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Two-Pane Split Browser: Sidebar Groups + Channel Content Grid/List
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                LazyColumn(
                    modifier = Modifier
                        .width(sidebarWidth)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    contentPadding = PaddingValues(vertical = 2.dp)
                ) {
                    itemsIndexed(state.groups, key = { idx, g -> "${g.name}_$idx" }) { idx, group ->
                        val selected = idx == state.selectedGroupIndex && state.searchQuery.isBlank()
                        HybridGlassSurface(
                            onClick = { actions.onSelectGroup(idx) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("drawer_group_$idx"),
                            shape = RoundedCornerShape(TiviRadii.Control),
                            containerColor = if (selected) TiviColors.AccentBlue.copy(alpha = 0.28f) else Color.Transparent,
                            focusedContainerColor = TiviColors.FocusSurface,
                            contentColor = if (selected) TiviColors.TextPrimary else TiviColors.TextSecondary,
                            focusedContentColor = TiviColors.TextOnFocus,
                            border = if (selected) {
                                BorderStroke(0.65.dp, TiviColors.AccentBlueSoft.copy(alpha = 0.50f))
                            } else null,
                            focusedBorder = BorderStroke(1.dp, TiviColors.GlassStrokeFocused),
                            focusedScale = 1.025f,
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (selected) {
                                    Box(
                                        modifier = Modifier
                                            .width(3.dp)
                                            .height(14.dp)
                                            .clip(CircleShape)
                                            .background(TiviColors.AccentBlueSoft)
                                    )
                                }
                                Text(
                                    text = group.name,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(if (selected) Color(0x28FFFFFF) else Color(0x14FFFFFF))
                                        .padding(horizontal = 6.dp, vertical = 1.5.dp)
                                ) {
                                    Text(
                                        text = group.count.toString(),
                                        style = TextStyle(
                                            fontFamily = TiviInterFamily,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            fontFeatureSettings = TABULAR_NUMS,
                                            color = if (selected) TiviColors.TextPrimary else TiviColors.TextMuted
                                        )
                                    )
                                }
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .width(0.65.dp)
                        .fillMaxHeight()
                        .background(TiviColors.GlassDividerStrong)
                )

                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                ) {
                    val useGrid = state.isCardMode && maxWidth >= 260.dp
                    when {
                        state.drawerChannels.isEmpty() -> {
                            val hasErr = state.totalChannels == 0 && state.channelsLoadError.isNotBlank()
                            GlassEmptyState(
                                icon = Icons.Rounded.LiveTv,
                                title = when {
                                    hasErr -> state.channelsLoadError
                                    state.totalChannels == 0 -> "正在加载频道列表…"
                                    state.searchQuery.isNotBlank() -> "没有找到匹配的频道"
                                    else -> "该分组暂无频道"
                                },
                                subtitle = when {
                                    state.searchQuery.isNotBlank() -> "尝试更换关键词或清除搜索条件"
                                    else -> ""
                                },
                                tint = if (hasErr) TiviColors.AccentRose else TiviColors.TextMuted,
                                modifier = Modifier.fillMaxSize()
                            ) {
                                if (hasErr) {
                                    GlassActionButton(
                                        onClick = actions::onRetryLoadChannels,
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("drawer_retry_init_button"),
                                        shape = CircleShape,
                                        containerColor = TiviColors.AccentBlue,
                                        borderColor = Color.White.copy(alpha = 0.28f),
                                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 0.dp)
                                    ) {
                                        Text("重试加载", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                                    }
                                } else if (state.searchQuery.isNotBlank()) {
                                    GlassActionButton(
                                        onClick = { actions.onSearchQueryChanged("") },
                                        modifier = Modifier.height(48.dp),
                                        shape = CircleShape,
                                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 0.dp)
                                    ) {
                                        Text("清除搜索", fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                        }
                        else -> {
                            LazyVerticalGrid(
                                columns = if (useGrid) GridCells.Adaptive(minSize = 164.dp) else GridCells.Fixed(1),
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(if (useGrid) 9.dp else 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(9.dp),
                                contentPadding = PaddingValues(vertical = 2.dp)
                            ) {
                                gridItemsIndexed(state.drawerChannels, key = { idx, item -> "${item.channel.id}_$idx" }) { _, item ->
                                    if (useGrid) {
                                        ChannelCardTile(
                                            item = item,
                                            isPlaying = item.channel.id == state.currentChannel?.id,
                                            isFavorite = item.channel.id in state.favoriteChannelIds,
                                            epgPreview = actions.getEpgPreview(item.channel),
                                            onClick = { actions.onClickChannel(item) },
                                            onMore = { actions.onChannelOptions(item) }
                                        )
                                    } else {
                                        ChannelRowTile(
                                            item = item,
                                            isPlaying = item.channel.id == state.currentChannel?.id,
                                            isFavorite = item.channel.id in state.favoriteChannelIds,
                                            epgPreview = actions.getEpgPreview(item.channel),
                                            onClick = { actions.onClickChannel(item) },
                                            onMore = { actions.onChannelOptions(item) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Card tile with sibling (non-nested) primary click surface and More action button
 * so D-Pad navigation and touch targets never conflict or clip channel titles.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ChannelCardTile(
    item: ChannelDisplayItem,
    isPlaying: Boolean,
    isFavorite: Boolean,
    epgPreview: Pair<String, Int>?,
    onClick: () -> Unit,
    onMore: () -> Unit
) {
    val logo = remember(item.channel.id, item.channel.name, item.channel.group) {
        ChannelLogoDrawable(ChannelLogoDrawable.resolveSpec(item.channel.name, item.channel.group))
            .toBitmap(width = 80, height = 80)
            .asImageBitmap()
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(TiviRadii.Card))
    ) {
        HybridGlassSurface(
            onClick = onClick,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("channel_card_${item.channel.id}"),
            shape = RoundedCornerShape(TiviRadii.Card),
            containerColor = if (isPlaying) TiviColors.AccentBlue.copy(alpha = 0.26f) else TiviColors.GlassCard,
            focusedContainerColor = TiviColors.FocusSurface,
            contentColor = TiviColors.TextPrimary,
            focusedContentColor = TiviColors.TextOnFocus,
            border = BorderStroke(
                0.65.dp,
                if (isPlaying) TiviColors.AccentBlueSoft.copy(alpha = 0.65f) else TiviColors.GlassStroke
            ),
            focusedBorder = BorderStroke(1.1.dp, TiviColors.GlassStrokeFocused),
            focusedScale = 1.022f,
            contentAlignment = Alignment.CenterStart
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 11.dp, end = 48.dp, top = 11.dp, bottom = 11.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0x18FFFFFF))
                            .border(0.6.dp, TiviColors.GlassStroke, RoundedCornerShape(10.dp))
                    ) {
                        Image(
                            bitmap = logo,
                            contentDescription = item.channel.name,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (isPlaying) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(TiviColors.AccentEmerald)
                                )
                            }
                            Text(
                                text = "${item.globalNumber.toString().padStart(2, '0')} · ${item.channel.sources.size}线",
                                style = TextStyle(
                                    fontFamily = TiviInterFamily,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = if (isPlaying) TiviColors.AccentEmerald else TiviColors.AccentBlueSoft,
                                    fontFeatureSettings = TABULAR_NUMS
                                ),
                                maxLines = 1
                            )
                            if (isFavorite) {
                                Icon(
                                    imageVector = Icons.Rounded.Favorite,
                                    contentDescription = "已收藏",
                                    tint = TiviColors.AccentAmber,
                                    modifier = Modifier.size(11.dp)
                                )
                            }
                        }
                        Text(
                            text = item.channel.name,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.15).sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (epgPreview != null) {
                    Text(
                        text = epgPreview.first,
                        fontSize = 11.sp,
                        color = TiviColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Sibling button (not nested inside primary surface) keeps exact 48.dp touch area.
        GlassActionButton(
            onClick = onMore,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(48.dp),
            containerColor = Color.Transparent,
            borderColor = Color.Transparent,
            shape = CircleShape,
            fillMaxSize = true,
            contentPadding = PaddingValues(0.dp)
        ) {
            Icon(Icons.Rounded.MoreHoriz, "频道操作", modifier = Modifier.size(17.dp))
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ChannelRowTile(
    item: ChannelDisplayItem,
    isPlaying: Boolean,
    isFavorite: Boolean,
    epgPreview: Pair<String, Int>?,
    onClick: () -> Unit,
    onMore: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        HybridGlassSurface(
            onClick = onClick,
            modifier = Modifier
                .weight(1f)
                .testTag("channel_row_${item.channel.id}"),
            shape = RoundedCornerShape(TiviRadii.Control),
            containerColor = if (isPlaying) TiviColors.AccentBlue.copy(alpha = 0.26f) else TiviColors.GlassCard,
            focusedContainerColor = TiviColors.FocusSurface,
            contentColor = TiviColors.TextPrimary,
            focusedContentColor = TiviColors.TextOnFocus,
            border = BorderStroke(
                0.65.dp,
                if (isPlaying) TiviColors.AccentBlueSoft.copy(alpha = 0.60f) else TiviColors.GlassStroke
            ),
            focusedBorder = BorderStroke(1.1.dp, TiviColors.GlassStrokeFocused),
            focusedScale = 1.018f,
            contentAlignment = Alignment.CenterStart
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (isPlaying) TiviColors.AccentEmerald.copy(alpha = 0.20f) else Color(0x18FFFFFF))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = item.globalNumber.toString().padStart(2, '0'),
                        style = TextStyle(
                            fontFamily = TiviInterFamily,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isPlaying) TiviColors.AccentEmerald else TiviColors.AccentBlueSoft,
                            fontFeatureSettings = TABULAR_NUMS
                        )
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
                    Text(
                        text = item.channel.name,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.15).sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = epgPreview?.first ?: "${item.channel.group} · ${item.channel.sources.size} 线",
                        fontSize = 11.sp,
                        color = TiviColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (isPlaying) {
                    TinyBadge(
                        text = "播放中",
                        bg = TiviColors.AccentEmerald.copy(alpha = 0.20f),
                        fg = TiviColors.AccentEmerald,
                        dotColor = TiviColors.AccentEmerald
                    )
                }
                if (isFavorite) {
                    Icon(
                        imageVector = Icons.Rounded.Favorite,
                        contentDescription = "已收藏",
                        tint = TiviColors.AccentAmber,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        }
        GlassActionButton(
            onClick = onMore,
            modifier = Modifier.size(48.dp),
            containerColor = TiviColors.GlassCard,
            borderColor = TiviColors.GlassStroke,
            shape = CircleShape,
            fillMaxSize = true,
            contentPadding = PaddingValues(0.dp)
        ) {
            Icon(Icons.Rounded.MoreHoriz, "频道操作", modifier = Modifier.size(17.dp))
        }
    }
}
