package com.example.ui.tv

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.example.model.Channel
import com.example.player.NewPipeYouTubeExtractor
import com.example.player.YouTubeStreamResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

private object YouTubeThumbCache {
    private const val MAX_BYTES = 16 * 1024 * 1024 // 16 MB bounded memory cache
    private val cache = object : LruCache<String, ImageBitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap): Int =
            (value.width * value.height * 4).coerceAtLeast(1)
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun get(url: String): ImageBitmap? = cache.get(url)

    suspend fun load(url: String): ImageBitmap? {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return null
        cache.get(url)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body.bytes()
                    if (bytes.isEmpty() || bytes.size > 3 * 1024 * 1024) return@use null
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (bounds.outWidth / sample > 640 || bounds.outHeight / sample > 360) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@use null
                    val img = bmp.asImageBitmap()
                    cache.put(url, img)
                    img
                }
            }.getOrNull()
        }
    }
}

@Composable
fun RemoteThumbnailImage(
    url: String,
    contentDescription: String?,
    modifier: Modifier = Modifier
) {
    var bitmap by remember(url) { mutableStateOf(YouTubeThumbCache.get(url)) }
    LaunchedEffect(url) {
        if (bitmap == null && url.isNotBlank()) {
            bitmap = YouTubeThumbCache.load(url)
        }
    }
    Box(
        modifier = modifier
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFF1A2233), Color(0xFF0E1420), Color(0xFF1C1420))
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = contentDescription,
                tint = Color(0x55FFFFFF),
                modifier = Modifier.size(28.dp)
            )
        }
    }
}

@Composable
private fun YouTubeEmblemBadge(sizeDp: Int = 34) {
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(RoundedCornerShape((sizeDp * 0.28f).dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(Color(0xFFFF453A), Color(0xFFD70015))
                )
            )
            .border(0.7.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape((sizeDp * 0.28f).dp)),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.PlayArrow,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size((sizeDp * 0.60f).dp)
        )
    }
}

/**
 * Fullscreen NewPipe-inspired YouTube Hub styled with Apple iOS/macOS 27.3.1 Liquid Glass.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TiviTvYouTubeHub(
    state: TiviUiState,
    actions: TiviActions
) {
    val hub = state.youtubeHub

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TiviColors.GlassScrimStrong)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = actions::onCloseOverlay
            )
            .safeDrawingPadding()
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .testTag("youtube_hub_overlay")
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 1120.dp)
                .align(Alignment.Center)
        ) {
            val isWide = maxWidth >= 680.dp
            val cardMinWidth = if (isWide) 248.dp else 168.dp

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .liquidGlass(shape = RoundedCornerShape(TiviRadii.Sheet), tier = GlassTier.Sheet)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
                    .padding(horizontal = if (isWide) 20.dp else 14.dp, vertical = 14.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    YouTubeEmblemBadge(sizeDp = 36)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "YouTube 探索",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = TiviColors.TextPrimary,
                            maxLines = 1
                        )
                        Text(
                            text = "NewPipe 无广告直连引擎 · 点击即播",
                            fontSize = 11.5.sp,
                            color = TiviColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    GlassActionButton(
                        onClick = {
                            if (hub.selectedTab == 1 && hub.searchQuery.isNotBlank()) {
                                actions.onYouTubeSubmitSearch()
                            } else {
                                actions.onYouTubeRefreshTrending()
                            }
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("youtube_hub_refresh_button"),
                        shape = CircleShape,
                        containerColor = TiviColors.GlassCard,
                        borderColor = TiviColors.GlassStroke,
                        fillMaxSize = true,
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "刷新 YouTube 列表",
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    GlassActionButton(
                        onClick = actions::onCloseOverlay,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("youtube_hub_close_button"),
                        shape = CircleShape,
                        containerColor = TiviColors.GlassCard,
                        borderColor = TiviColors.GlassStroke,
                        fillMaxSize = true,
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭 YouTube",
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Search bar + Segmented Tabs
                if (isWide) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        YouTubeSearchCapsule(
                            query = hub.searchQuery,
                            onQueryChange = actions::onYouTubeSearchQueryChanged,
                            onSearch = actions::onYouTubeSubmitSearch,
                            modifier = Modifier.weight(1f)
                        )
                        YouTubeTabBar(
                            selectedTab = hub.selectedTab,
                            importedCount = hub.importedChannels.size,
                            onSelectTab = actions::onYouTubeTabSelected
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        YouTubeSearchCapsule(
                            query = hub.searchQuery,
                            onQueryChange = actions::onYouTubeSearchQueryChanged,
                            onSearch = actions::onYouTubeSubmitSearch,
                            modifier = Modifier.fillMaxWidth()
                        )
                        YouTubeTabBar(
                            selectedTab = hub.selectedTab,
                            importedCount = hub.importedChannels.size,
                            onSelectTab = actions::onYouTubeTabSelected,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Body content
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    when (hub.selectedTab) {
                        2 -> ImportedYouTubeChannelsGrid(
                            channels = hub.importedChannels,
                            minCardWidth = cardMinWidth,
                            onSelect = actions::onSelectImportedYouTubeChannel,
                            onOpenImport = actions::onOpenImport
                        )
                        else -> {
                            val items = if (hub.selectedTab == 1) hub.searchResults else hub.trendingItems
                            when {
                                hub.isLoading && items.isEmpty() -> {
                                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(56.dp)
                                                    .liquidGlass(shape = RoundedCornerShape(18.dp), tier = GlassTier.Module),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Explore,
                                                    contentDescription = null,
                                                    tint = TiviColors.AccentRose,
                                                    modifier = Modifier.size(26.dp)
                                                )
                                            }
                                            Text(
                                                text = if (hub.selectedTab == 1) "正在搜索 YouTube 视频…" else "正在加载 YouTube 热门视频…",
                                                fontSize = 13.5.sp,
                                                color = TiviColors.TextSecondary
                                            )
                                        }
                                    }
                                }
                                items.isEmpty() -> {
                                    GlassEmptyState(
                                        icon = if (hub.selectedTab == 1) Icons.Rounded.Search else Icons.Rounded.VideocamOff,
                                        title = when {
                                            hub.errorText.isNotBlank() -> hub.errorText
                                            hub.selectedTab == 1 && hub.searchQuery.isBlank() -> "输入关键词搜索 YouTube 视频"
                                            hub.selectedTab == 1 -> "未找到相关视频，请换个关键词"
                                            else -> "暂无热门视频，点击重试或直接搜索"
                                        },
                                        subtitle = if (hub.selectedTab == 0) "也可切换到「已导入」播放收藏的 YouTube 频道" else "",
                                        tint = if (hub.errorText.isNotBlank()) TiviColors.AccentRose else TiviColors.TextMuted,
                                        modifier = Modifier.align(Alignment.Center),
                                        action = {
                                            GlassActionButton(
                                                onClick = {
                                                    if (hub.selectedTab == 1 && hub.searchQuery.isNotBlank()) {
                                                        actions.onYouTubeSubmitSearch()
                                                    } else {
                                                        actions.onYouTubeRefreshTrending()
                                                    }
                                                },
                                                modifier = Modifier.height(48.dp),
                                                shape = CircleShape,
                                                containerColor = TiviColors.AccentBlue.copy(alpha = 0.28f),
                                                borderColor = TiviColors.AccentBlueSoft.copy(alpha = 0.6f),
                                                contentPadding = PaddingValues(horizontal = 20.dp)
                                            ) {
                                                Text("重新加载", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                            }
                                        }
                                    )
                                }
                                else -> {
                                    LazyVerticalGrid(
                                        columns = GridCells.Adaptive(minSize = cardMinWidth),
                                        modifier = Modifier.fillMaxSize(),
                                        verticalArrangement = Arrangement.spacedBy(12.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        contentPadding = PaddingValues(vertical = 4.dp)
                                    ) {
                                        items(items, key = { it.videoId }) { video ->
                                            YouTubeVideoCard(
                                                item = video,
                                                isActive = video.videoId == hub.activeVideoId,
                                                onClick = { actions.onPlayYouTubeVideo(video) }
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
}

@Composable
private fun YouTubeSearchCapsule(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .height(48.dp)
            .clip(CircleShape)
            .background(TiviColors.GlassRecessed)
            .border(
                0.7.dp,
                if (query.isNotEmpty()) Color(0x99FF453A) else TiviColors.GlassStroke,
                CircleShape
            )
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = "搜索 YouTube",
            tint = if (query.isNotEmpty()) TiviColors.AccentRose else TiviColors.TextMuted,
            modifier = Modifier.size(18.dp)
        )
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch() }),
            textStyle = TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontSize = 13.5.sp,
                color = TiviColors.TextPrimary
            ),
            cursorBrush = SolidColor(TiviColors.AccentRose),
            modifier = Modifier
                .weight(1f)
                .testTag("youtube_search_input"),
            decorationBox = { inner ->
                if (query.isEmpty()) {
                    Text("搜索 YouTube 影片、作者、直播…", fontSize = 13.sp, color = TiviColors.TextMuted, maxLines = 1)
                }
                inner()
            }
        )
        if (query.isNotEmpty()) {
            GlassActionButton(
                onClick = { onQueryChange("") },
                modifier = Modifier.size(48.dp),
                shape = CircleShape,
                containerColor = Color.Transparent,
                borderColor = Color.Transparent,
                fillMaxSize = true,
                contentPadding = PaddingValues(0.dp)
            ) {
                Icon(Icons.Rounded.Close, "清空搜索", modifier = Modifier.size(16.dp))
            }
        }
        GlassActionButton(
            onClick = onSearch,
            modifier = Modifier
                .height(48.dp)
                .testTag("youtube_search_submit"),
            shape = CircleShape,
            containerColor = TiviColors.AccentRose.copy(alpha = 0.28f),
            borderColor = TiviColors.AccentRose.copy(alpha = 0.55f),
            contentPadding = PaddingValues(horizontal = 16.dp)
        ) {
            Text("搜索", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = TiviColors.TextPrimary)
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun YouTubeTabBar(
    selectedTab: Int,
    importedCount: Int,
    onSelectTab: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val tabs = listOf(
        0 to "热门发现",
        1 to "搜索结果",
        2 to "已导入 ($importedCount)"
    )
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(TiviColors.GlassRecessed)
            .border(0.68.dp, TiviColors.GlassStroke, CircleShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        tabs.forEach { (idx, label) ->
            val active = selectedTab == idx
            HybridGlassSurface(
                onClick = { onSelectTab(idx) },
                modifier = Modifier
                    .height(42.dp)
                    .testTag("youtube_tab_$idx"),
                shape = CircleShape,
                containerColor = if (active) Color(0x36FFFFFF) else Color.Transparent,
                focusedContainerColor = TiviColors.FocusSurface,
                contentColor = if (active) TiviColors.TextPrimary else TiviColors.TextMuted,
                focusedContentColor = TiviColors.TextOnFocus,
                border = if (active) BorderStroke(0.68.dp, TiviColors.GlassStrokeStrong) else null,
                focusedBorder = BorderStroke(1.dp, TiviColors.GlassStrokeFocused),
                focusedScale = 1.03f,
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    fontSize = 12.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 13.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun YouTubeVideoCard(
    item: NewPipeYouTubeExtractor.YouTubeBrowseItem,
    isActive: Boolean,
    onClick: () -> Unit
) {
    val pulse = rememberInfiniteTransition(label = "yt_live_pulse")
    val dotAlpha by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 0.3f,
        animationSpec = infiniteRepeatable(tween(720), RepeatMode.Reverse),
        label = "yt_live_dot"
    )
    HybridGlassSurface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("youtube_video_${item.videoId}"),
        shape = RoundedCornerShape(TiviRadii.Module),
        containerColor = if (isActive) TiviColors.AccentEmerald.copy(alpha = 0.18f) else TiviColors.GlassModule,
        focusedContainerColor = TiviColors.FocusSurface,
        contentColor = TiviColors.TextPrimary,
        focusedContentColor = TiviColors.TextOnFocus,
        border = BorderStroke(
            width = if (isActive) 1.dp else 0.65.dp,
            color = if (isActive) TiviColors.AccentEmerald.copy(alpha = 0.72f) else TiviColors.GlassStroke
        ),
        focusedBorder = BorderStroke(1.2.dp, TiviColors.GlassStrokeFocused),
        focusedScale = 1.028f,
        contentAlignment = Alignment.TopStart
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(topStart = TiviRadii.Module, topEnd = TiviRadii.Module))
            ) {
                RemoteThumbnailImage(
                    url = item.thumbnailUrl,
                    contentDescription = item.title,
                    modifier = Modifier.fillMaxSize()
                )
                if (item.isLive) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(7.dp)
                            .clip(CircleShape)
                            .background(Color(0xE0FF3B30))
                            .padding(horizontal = 7.dp, vertical = 2.5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .alpha(dotAlpha)
                                .clip(CircleShape)
                                .background(Color.White)
                        )
                        Text("直播", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                } else if (item.durationText.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(7.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xCE000000))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = item.durationText,
                            style = TextStyle(
                                fontFamily = TiviInterFamily,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = TABULAR_NUMS,
                                color = Color.White
                            )
                        )
                    }
                }
                if (isActive) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(7.dp)
                            .clip(CircleShape)
                            .background(TiviColors.AccentEmerald)
                            .padding(horizontal = 8.dp, vertical = 2.5.dp)
                    ) {
                        Text("播放中", fontSize = 9.5.sp, fontWeight = FontWeight.Bold, color = Color(0xFF06150B))
                    }
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 11.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = item.title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 17.sp
                )
                val metaParts = buildList {
                    if (item.uploaderName.isNotBlank()) add(item.uploaderName)
                    if (item.viewCountText.isNotBlank()) add(item.viewCountText)
                    else if (item.metaText.isNotBlank()) add(item.metaText)
                }.joinToString(" · ")
                if (metaParts.isNotBlank()) {
                    Text(
                        text = metaParts,
                        fontSize = 11.sp,
                        color = TiviColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun ImportedYouTubeChannelsGrid(
    channels: List<Channel>,
    minCardWidth: androidx.compose.ui.unit.Dp,
    onSelect: (Channel) -> Unit,
    onOpenImport: () -> Unit
) {
    if (channels.isEmpty()) {
        GlassEmptyState(
            icon = Icons.Rounded.VideoLibrary,
            title = "还没有已导入的 YouTube 频道",
            subtitle = "点击右上角 + 导入 YouTube 频道或播放列表链接",
            modifier = Modifier.fillMaxSize(),
            action = {
                GlassActionButton(
                    onClick = onOpenImport,
                    modifier = Modifier.height(48.dp),
                    shape = CircleShape,
                    containerColor = TiviColors.AccentBlue.copy(alpha = 0.28f),
                    borderColor = TiviColors.AccentBlueSoft.copy(alpha = 0.6f),
                    contentPadding = PaddingValues(horizontal = 20.dp)
                ) {
                    Text("导入直播源", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        )
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = minCardWidth),
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(vertical = 4.dp)
    ) {
        items(channels, key = { it.id }) { ch ->
            val ytSrc = ch.sources.firstOrNull { YouTubeStreamResolver.isYouTubeUrl(it.url) }
            val isPlaylist = ytSrc != null && YouTubeStreamResolver.isYouTubePlaylistOrVideosUrl(ytSrc.url)
            HybridGlassSurface(
                onClick = { onSelect(ch) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("youtube_imported_${ch.id}"),
                shape = RoundedCornerShape(TiviRadii.Module),
                containerColor = TiviColors.GlassModule,
                focusedContainerColor = TiviColors.FocusSurface,
                contentColor = TiviColors.TextPrimary,
                focusedContentColor = TiviColors.TextOnFocus,
                border = BorderStroke(0.65.dp, TiviColors.GlassStroke),
                focusedBorder = BorderStroke(1.2.dp, TiviColors.GlassStrokeFocused),
                focusedScale = 1.025f,
                contentAlignment = Alignment.CenterStart
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    YouTubeEmblemBadge(sizeDp = 36)
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = ch.name,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (isPlaylist) "播放列表 / 作者合集 · 支持右上角选集" else "YouTube 频道源",
                            fontSize = 11.sp,
                            color = TiviColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * Floating Liquid Glass Episode Picker sheet for YouTube author playlists & channels.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TiviTvEpisodePicker(
    state: TiviUiState,
    actions: TiviActions
) {
    val picker = state.episodePicker
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TiviColors.GlassScrim)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = actions::onCloseOverlay
            )
            .safeDrawingPadding()
            .padding(horizontal = 16.dp, vertical = 18.dp)
            .testTag("episode_picker_overlay"),
        contentAlignment = Alignment.CenterEnd
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(0.94f)
                .widthIn(max = 460.dp)
                .liquidGlass(shape = RoundedCornerShape(TiviRadii.Sheet), tier = GlassTier.Sheet)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .padding(horizontal = 16.dp, vertical = 14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(TiviColors.AccentBlue.copy(alpha = 0.25f))
                        .border(0.7.dp, TiviColors.AccentBlueSoft.copy(alpha = 0.55f), RoundedCornerShape(11.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.PlaylistPlay,
                        contentDescription = null,
                        tint = TiviColors.AccentBlueSoft,
                        modifier = Modifier.size(21.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = picker.playlistTitle.ifBlank { state.currentChannel?.name ?: "选集" },
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = TiviColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = when {
                            picker.isLoading -> "正在获取播放列表剧集…"
                            picker.episodes.isNotEmpty() -> "共 ${picker.episodes.size} 集 · 点击立即切换播放"
                            else -> "YouTube 作者播放列表选集"
                        },
                        fontSize = 11.5.sp,
                        color = TiviColors.TextMuted,
                        maxLines = 1
                    )
                }
                GlassActionButton(
                    onClick = actions::onRefreshEpisodes,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("episode_picker_refresh"),
                    shape = CircleShape,
                    containerColor = TiviColors.GlassCard,
                    borderColor = TiviColors.GlassStroke,
                    fillMaxSize = true,
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(Icons.Rounded.Refresh, "刷新选集", modifier = Modifier.size(18.dp))
                }
                GlassActionButton(
                    onClick = actions::onCloseOverlay,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("episode_picker_close"),
                    shape = CircleShape,
                    containerColor = TiviColors.GlassCard,
                    borderColor = TiviColors.GlassStroke,
                    fillMaxSize = true,
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Icon(Icons.Rounded.Close, "关闭选集", modifier = Modifier.size(18.dp))
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                when {
                    picker.isLoading && picker.episodes.isEmpty() -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("正在解析 YouTube 播放列表…", fontSize = 13.sp, color = TiviColors.TextSecondary)
                        }
                    }
                    picker.episodes.isEmpty() -> {
                        GlassEmptyState(
                            icon = Icons.AutoMirrored.Rounded.PlaylistPlay,
                            title = picker.errorText.ifBlank { "当前频道暂无可选剧集" },
                            subtitle = "导入 YouTube 作者主页或播放列表链接后，即可在此自由选播",
                            tint = if (picker.errorText.isNotBlank()) TiviColors.AccentRose else TiviColors.TextMuted,
                            modifier = Modifier.align(Alignment.Center),
                            action = {
                                GlassActionButton(
                                    onClick = actions::onOpenYouTubeHub,
                                    modifier = Modifier.height(48.dp),
                                    shape = CircleShape,
                                    containerColor = TiviColors.AccentRose.copy(alpha = 0.28f),
                                    borderColor = TiviColors.AccentRose.copy(alpha = 0.55f),
                                    contentPadding = PaddingValues(horizontal = 20.dp)
                                ) {
                                    Text("前往 YouTube 探索", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        )
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(vertical = 2.dp)
                        ) {
                            itemsIndexed(picker.episodes, key = { idx, item -> "${item.videoId}_$idx" }) { idx, ep ->
                                val isActive = ep.videoId == picker.activeVideoId
                                HybridGlassSurface(
                                    onClick = { actions.onSelectEpisode(ep) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("episode_item_$idx"),
                                    shape = RoundedCornerShape(TiviRadii.Control),
                                    containerColor = if (isActive) TiviColors.AccentEmerald.copy(alpha = 0.18f) else TiviColors.GlassModule,
                                    focusedContainerColor = TiviColors.FocusSurface,
                                    contentColor = TiviColors.TextPrimary,
                                    focusedContentColor = TiviColors.TextOnFocus,
                                    border = BorderStroke(
                                        width = if (isActive) 1.dp else 0.6.dp,
                                        color = if (isActive) TiviColors.AccentEmerald.copy(alpha = 0.72f) else TiviColors.GlassStroke
                                    ),
                                    focusedBorder = BorderStroke(1.15.dp, TiviColors.GlassStrokeFocused),
                                    focusedScale = 1.02f,
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .width(104.dp)
                                                .aspectRatio(16f / 9f)
                                                .clip(RoundedCornerShape(8.dp))
                                        ) {
                                            RemoteThumbnailImage(
                                                url = ep.thumbnailUrl.ifBlank { "https://i.ytimg.com/vi/${ep.videoId}/hqdefault.jpg" },
                                                contentDescription = ep.title,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                            if (ep.isLive) {
                                                Box(
                                                    modifier = Modifier
                                                        .align(Alignment.BottomEnd)
                                                        .padding(4.dp)
                                                        .clip(RoundedCornerShape(4.dp))
                                                        .background(Color(0xE0FF3B30))
                                                        .padding(horizontal = 4.dp, vertical = 1.dp)
                                                ) {
                                                    Text("直播", fontSize = 8.5.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                                }
                                            } else if (ep.durationText.isNotBlank()) {
                                                Box(
                                                    modifier = Modifier
                                                        .align(Alignment.BottomEnd)
                                                        .padding(4.dp)
                                                        .clip(RoundedCornerShape(4.dp))
                                                        .background(Color(0xCC000000))
                                                        .padding(horizontal = 4.dp, vertical = 1.dp)
                                                ) {
                                                    Text(ep.durationText, fontSize = 9.sp, color = Color.White)
                                                }
                                            }
                                        }
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Text(
                                                text = "${idx + 1}. ${ep.title}",
                                                fontSize = 12.5.sp,
                                                fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                lineHeight = 16.sp
                                            )
                                            val sub = buildList {
                                                if (isActive) add("正在播放")
                                                if (ep.uploaderName.isNotBlank()) add(ep.uploaderName)
                                                if (ep.metaText.isNotBlank()) add(ep.metaText)
                                            }.joinToString(" · ")
                                            if (sub.isNotBlank()) {
                                                Text(
                                                    text = sub,
                                                    fontSize = 10.5.sp,
                                                    color = if (isActive) TiviColors.AccentEmerald else TiviColors.TextMuted,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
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
    }
}
