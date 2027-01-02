package com.example.ui.tv

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.example.model.EngineType

/**
 * Root Jetpack Compose for TV shell replacing legacy activity_main.xml and ViewBinding completely.
 * Hosts the dual-engine Media3 PlayerView + WebView surfaces underneath adaptive TV/mobile Liquid Glass overlays.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TiviTvRoot(
    state: TiviUiState,
    actions: TiviActions,
    playerView: PlayerView,
    webView: WebView
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TiviColors.BgDark)
            .testTag("tivi_tv_root")
    ) {
        // Dual-Engine Video Layer (Media3 ExoPlayer + Cronet QUIC / WebView fallback).
        // CRITICAL: Never reset playerView/webView visibility to View.GONE inside factory,
        // because DualEngineManager may already have started playback before AndroidView mounts.
        AndroidView(
            factory = { ctx ->
                FrameLayout(ctx).apply {
                    isClickable = false
                    isFocusable = false
                    isFocusableInTouchMode = false
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    (playerView.parent as? ViewGroup)?.removeView(playerView)
                    (webView.parent as? ViewGroup)?.removeView(webView)
                    playerView.isClickable = false
                    playerView.isFocusable = false
                    playerView.isFocusableInTouchMode = false
                    playerView.layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    webView.layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    addView(playerView)
                    addView(webView)
                }
            },
            update = { container ->
                if (playerView.parent !== container) {
                    (playerView.parent as? ViewGroup)?.removeView(playerView)
                    container.addView(playerView, 0)
                }
                if (webView.parent !== container) {
                    (webView.parent as? ViewGroup)?.removeView(webView)
                    container.addView(webView)
                }
                // Keep video surfaces non-focusable & non-clickable outside interactive Raw Mode
                // so Compose overlays and touch gestures always receive events cleanly.
                container.isClickable = false
                container.isFocusable = false
                playerView.isClickable = false
                playerView.isFocusable = false
                playerView.isFocusableInTouchMode = false
                if (!state.isRawMode) {
                    webView.isFocusable = false
                    webView.isFocusableInTouchMode = false
                }
                // Strict single-active-surface visibility so opaque black WebView never covers PlayerView
                // and heavyweight SurfaceView + WebView never overlap on real devices.
                when {
                    state.currentChannel == null -> {
                        if (webView.visibility != View.GONE) webView.visibility = View.GONE
                    }
                    state.currentEngineType == EngineType.WEB -> {
                        if (webView.visibility != View.VISIBLE) webView.visibility = View.VISIBLE
                        if (playerView.visibility != View.GONE) playerView.visibility = View.GONE
                    }
                    else -> {
                        if (playerView.visibility != View.VISIBLE) playerView.visibility = View.VISIBLE
                        if (webView.visibility != View.GONE) webView.visibility = View.GONE
                    }
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Video gesture layer when no modal overlay is covering the screen and not in interactive raw WebView mode.
        if (!state.isInPip && !state.isRawMode && state.overlay == OverlayMode.None) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(state.isTouchLocked) {
                        detectTapGestures(
                            onTap = { actions.onShowHud() },
                            onDoubleTap = {
                                if (!state.isTouchLocked) actions.onDoubleTapVideo()
                            }
                        )
                    }
                    .pointerInput(state.isTouchLocked) {
                        if (state.isTouchLocked) return@pointerInput
                        var dragAccum = 0f
                        var isLeftSide = true
                        detectVerticalDragGestures(
                            onDragStart = { offset ->
                                dragAccum = 0f
                                isLeftSide = offset.x < size.width / 2f
                            },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                dragAccum += -dragAmount
                                val stepPx = (size.height / 36f).coerceAtLeast(10f)
                                if (kotlin.math.abs(dragAccum) >= stepPx) {
                                    val delta = (dragAccum / stepPx).toInt()
                                    dragAccum -= delta * stepPx
                                    if (isLeftSide) actions.onBrightnessDelta(delta * 3)
                                    else actions.onVolumeDelta(delta * 3)
                                }
                            },
                            onDragEnd = { actions.onGestureEnd() },
                            onDragCancel = { actions.onGestureEnd() }
                        )
                    }
                    .pointerInput(state.isTouchLocked) {
                        if (state.isTouchLocked) return@pointerInput
                        var startX = 0f
                        var totalDragX = 0f
                        var opened = false
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                startX = offset.x
                                totalDragX = 0f
                                opened = false
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                totalDragX += dragAmount
                                val fromLeftEdge = startX <= (size.width * 0.28f)
                                val threshold = 56.dp.toPx()
                                if (!opened && fromLeftEdge && totalDragX >= threshold) {
                                    opened = true
                                    change.consume()
                                    actions.onOpenDrawer()
                                }
                            }
                        )
                    }
            )
        }

        // Loading indicator capsule (only animates arc while state.isLoading == true)
        AnimatedVisibility(
            visible = state.isLoading && !state.isInPip,
            enter = fadeIn(tween(160)) + scaleIn(TiviMotion.SpatialPop, initialScale = 0.92f),
            exit = fadeOut(tween(160)) + scaleOut(targetScale = 0.95f),
            modifier = Modifier.align(Alignment.Center)
        ) {
            LiquidLoadingCapsule(
                channelName = state.loadingChannelName.ifBlank { state.currentChannel?.name.orEmpty() },
                statusText = state.loadingStatus,
                transportLabel = state.networkTransportLabel
            )
        }

        // Empty channel list / init error state card (prevents silent pitch-black screen)
        if (!state.isInPip && !state.isRawMode && state.overlay == OverlayMode.None &&
            !state.isLoading && state.totalChannels == 0
        ) {
            val hasError = state.channelsLoadError.isNotBlank()
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
                    .widthIn(max = 420.dp)
                    .liquidGlass(shape = RoundedCornerShape(TiviRadii.Panel), tier = GlassTier.Sheet)
                    .padding(horizontal = 26.dp, vertical = 22.dp)
                    .testTag("empty_channels_card"),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(
                            if (hasError) TiviColors.AccentRose.copy(alpha = 0.18f)
                            else TiviColors.AccentBlue.copy(alpha = 0.18f)
                        )
                        .border(
                            0.65.dp,
                            if (hasError) TiviColors.AccentRose.copy(alpha = 0.40f)
                            else TiviColors.AccentBlueSoft.copy(alpha = 0.35f),
                            CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (hasError) Icons.Rounded.ErrorOutline else Icons.Rounded.LiveTv,
                        contentDescription = null,
                        tint = if (hasError) TiviColors.AccentRose else TiviColors.AccentBlueSoft,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = if (hasError) "频道列表加载失败" else "正在准备频道列表…",
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TiviColors.TextPrimary,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = state.channelsLoadError.ifBlank { "正在读取内置直播源与配置，请稍候" },
                    fontSize = 12.5.sp,
                    color = TiviColors.TextSecondary,
                    textAlign = TextAlign.Center
                )
                if (hasError) {
                    Spacer(modifier = Modifier.height(16.dp))
                    GlassActionButton(
                        onClick = actions::onRetryLoadChannels,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("retry_init_button"),
                        shape = CircleShape,
                        containerColor = TiviColors.AccentBlue,
                        borderColor = Color.White.copy(alpha = 0.28f),
                        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 0.dp)
                    ) {
                        Text("重试加载", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                    }
                }
            }
        }

        // Playback error recovery card (non-blocking, with instant retry / next / drawer actions)
        if (!state.isInPip && !state.isRawMode && state.overlay == OverlayMode.None &&
            !state.isLoading && state.totalChannels > 0 && state.playbackError.isNotBlank()
        ) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
                    .widthIn(max = 448.dp)
                    .liquidGlass(shape = RoundedCornerShape(TiviRadii.Panel), tier = GlassTier.Sheet)
                    .padding(horizontal = 24.dp, vertical = 20.dp)
                    .testTag("playback_error_card"),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(TiviColors.AccentRose.copy(alpha = 0.18f))
                        .border(0.65.dp, TiviColors.AccentRose.copy(alpha = 0.42f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = TiviColors.AccentRose,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = state.currentChannel?.name?.ifBlank { "当前频道" } ?: "当前频道",
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TiviColors.TextPrimary,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = state.playbackError,
                    fontSize = 12.5.sp,
                    color = TiviColors.AccentRose,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    GlassActionButton(
                        onClick = actions::onRetryPlayback,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("playback_retry_button"),
                        shape = CircleShape,
                        containerColor = TiviColors.AccentBlue,
                        borderColor = Color.White.copy(alpha = 0.28f),
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 0.dp)
                    ) {
                        Text("重试", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                    }
                    GlassActionButton(
                        onClick = { actions.onStepChannel(1) },
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("playback_next_button"),
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp)
                    ) {
                        Text("下一频道", fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                    }
                    GlassActionButton(
                        onClick = actions::onOpenDrawer,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("playback_drawer_button"),
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp)
                    ) {
                        Text("频道列表", fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }

        // HUD Overlays (hidden during PiP or Raw Mode)
        if (!state.isInPip && !state.isRawMode && state.overlay == OverlayMode.None) {
            AnimatedVisibility(
                visible = state.isHudVisible,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(220)),
                modifier = Modifier.fillMaxSize()
            ) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color(0x5E000000),
                                0.22f to Color.Transparent,
                                0.68f to Color.Transparent,
                                1.0f to Color(0x7A000000)
                            )
                        )
                        .safeDrawingPadding()
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                ) {
                    val isCompactHeight = maxHeight < 420.dp
                    val isNarrowWidth = maxWidth < 460.dp

                    if (isNarrowWidth) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.TopEnd),
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            QuickBarCapsule(
                                state = state,
                                actions = actions
                            )
                            RecStatusPill(
                                state = state,
                                onClick = actions::onOpenDvr,
                                modifier = Modifier.align(Alignment.Start)
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.TopCenter),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RecStatusPill(
                                state = state,
                                onClick = actions::onOpenDvr,
                                modifier = Modifier.padding(end = 8.dp)
                            )
                            Spacer(modifier = Modifier.weight(1f))
                            QuickBarCapsule(
                                state = state,
                                actions = actions
                            )
                        }
                    }

                    LeftDrawerHandle(
                        totalChannels = state.totalChannels,
                        onClick = actions::onOpenDrawer,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .then(
                                if (isCompactHeight) {
                                    Modifier.padding(bottom = 26.dp)
                                } else {
                                    Modifier
                                }
                            )
                    )

                    BottomLeftOsdCard(
                        state = state,
                        actions = actions,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .then(
                                if (isCompactHeight) {
                                    Modifier.padding(end = 72.dp)
                                } else {
                                    Modifier.fillMaxWidth()
                                }
                            )
                    )
                    MobileRightDock(
                        state = state,
                        actions = actions,
                        modifier = if (isCompactHeight) {
                            Modifier.align(Alignment.BottomEnd)
                        } else {
                            Modifier.align(Alignment.CenterEnd)
                        }
                    )
                }
            }

            // Subtle frosted pull tab remains accessible on the left edge even when HUD auto-hides
            if (!state.isHudVisible && !state.isTouchLocked) {
                LeftEdgeDrawerTab(
                    onClick = actions::onOpenDrawer,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .safeDrawingPadding()
                )
            }
        }

        // Raw-mode exit / Touch-lock unlock floating pill
        if (!state.isInPip && (state.isRawMode || state.isTouchLocked) && state.overlay == OverlayMode.None) {
            GlassActionButton(
                onClick = {
                    if (state.isTouchLocked) actions.onToggleTouchLock()
                    else actions.onToggleRawMode()
                },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .safeDrawingPadding()
                    .padding(16.dp)
                    .height(48.dp),
                containerColor = if (state.isTouchLocked) TiviColors.AccentAmber.copy(alpha = 0.24f) else TiviColors.GlassFloatingTop,
                borderColor = if (state.isTouchLocked) TiviColors.AccentAmber.copy(alpha = 0.55f) else TiviColors.GlassStrokeStrong,
                contentColor = if (state.isTouchLocked) TiviColors.AccentAmber else TiviColors.TextPrimary,
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Icon(
                        imageVector = if (state.isTouchLocked) Icons.Rounded.LockOpen else Icons.Rounded.FullscreenExit,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        if (state.isTouchLocked) "轻触解锁触控" else "退出纯净观影",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // Numeric Jump & Gesture HUD
        NumericJumpCard(
            buffer = state.numericBuffer,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .safeDrawingPadding()
                .padding(top = 76.dp, end = 80.dp)
        )
        FloatingPillBanner(
            text = state.gestureHudText,
            testTag = "gesture_hud_banner",
            modifier = Modifier.align(Alignment.Center)
        )

        // Modal Sheets & Overlays
        if (!state.isInPip) {
            when (state.overlay) {
                OverlayMode.Drawer -> TiviTvDrawer(state = state, actions = actions)
                OverlayMode.ControlCenter -> TiviTvControlCenter(state = state, actions = actions)
                OverlayMode.SourcePicker -> TiviTvSourcePicker(state = state, actions = actions)
                OverlayMode.NativeImport -> TiviTvImportSheet(state = state, actions = actions)
                OverlayMode.Dvr -> TiviTvDvrSheet(state = state, actions = actions)
                OverlayMode.QrZoom -> TiviTvQrZoomOverlay(state = state, onClose = actions::onCloseOverlay)
                OverlayMode.YouTubeHub -> TiviTvYouTubeHub(state = state, actions = actions)
                OverlayMode.EpisodePicker -> TiviTvEpisodePicker(state = state, actions = actions)
                OverlayMode.None -> Unit
            }
        }

        // Modal Dialog
        state.dialog?.let { dlg ->
            TiviTvDialogOverlay(dialog = dlg, onDismiss = actions::onDismissDialog)
        }

        // Toast Banner
        FloatingPillBanner(
            text = state.toastText,
            testTag = "toast_banner",
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .safeDrawingPadding()
                .padding(bottom = 28.dp)
        )
    }
}

@Composable
private fun LiquidLoadingCapsule(
    channelName: String,
    statusText: String,
    transportLabel: String
) {
    val spin = rememberInfiniteTransition(label = "liquid_loader")
    val angle by spin.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing)
        ),
        label = "liquid_loader_angle"
    )
    Row(
        modifier = Modifier
            .liquidGlass(shape = RoundedCornerShape(TiviRadii.Panel), tier = GlassTier.Floating)
            .padding(horizontal = 22.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        GlassBrandMark(sizeDp = 30.dp)
        Canvas(modifier = Modifier.size(20.dp)) {
            drawCircle(
                color = Color.White.copy(alpha = 0.16f),
                style = Stroke(width = 2.5.dp.toPx())
            )
            drawArc(
                brush = Brush.sweepGradient(
                    colors = listOf(
                        Color.Transparent,
                        TiviColors.AccentBlueSoft,
                        Color.White
                    )
                ),
                startAngle = angle,
                sweepAngle = 220f,
                useCenter = false,
                style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (channelName.isNotBlank()) {
                Text(
                    text = channelName,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TiviColors.TextPrimary
                )
            }
            Text(
                text = "$statusText · $transportLabel",
                fontSize = 11.5.sp,
                color = TiviColors.AccentBlueSoft
            )
        }
    }
}
