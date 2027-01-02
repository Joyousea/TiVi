package com.example.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cronet.CronetDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.example.model.StreamSource
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

@OptIn(UnstableApi::class)
class ExoPlayerController(
    context: Context,
    private val playerView: PlayerView,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onFirstFrameRendered(sessionId: Long)
        fun onFirstFrameRenderedWithMetrics(sessionId: Long, ttffMs: Long, rebufferCount: Int) {
            onFirstFrameRendered(sessionId)
        }
        fun onRebufferEvent(sessionId: Long) {}
        fun onStreamError(sessionId: Long, reason: String)
        fun onLoadingStateChanged(sessionId: Long, isLoading: Boolean)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val persistentDeviceId: String = loadOrCreateDeviceId(appContext)
    private val okHttpClient: OkHttpClient = buildCustomOkHttpClient()
    private val sharedBandwidthMeter: DefaultBandwidthMeter = DefaultBandwidthMeter.Builder(appContext)
        .setInitialBitrateEstimate(INITIAL_BITRATE_ESTIMATE_BPS)
        .build()
    private val prewarmTimestampsMs = ConcurrentHashMap<String, Long>()

    @Volatile
    private var useSoftwareDecoder: Boolean = loadInitialSoftwareDecoderPref(prefs)

    private var hasAutoFallenBackToSoftware: Boolean = false
    private var resizeModeIndex: Int = 0
    @Volatile
    private var maxVideoHeightOverride: Int? = null
    private var trackSelectorRef: DefaultTrackSelector? = null

    private var exoPlayer: ExoPlayer = createExoPlayer(useSoftwareDecoder)

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var isReleased: Boolean = false

    @Volatile
    private var activeUserAgent: String = DEFAULT_BROWSER_UA

    @Volatile
    private var activeReferer: String = ""

    @Volatile
    private var activeOrigin: String = ""

    @Volatile
    private var activeExtraHeaders: Map<String, String> = emptyMap()

    private var activeResolvedUrl: String = ""
    private var activeCompanionAudioUrl: String? = null
    private var activeMimeType: String? = null
    private var hasRetriedWithoutMimeType: Boolean = false
    private var usedCronetForSession: Boolean = false
    private var bypassCronetForSession: Boolean = false
    private var hasRenderedFirstFrame: Boolean = false
    private var lastObservedVideoWidth: Int = 0
    private var sessionStartTimeMs: Long = 0L
    private var rebufferCountInSession: Int = 0
    private var forbiddenRetryCandidates: List<RequestHeaders> = emptyList()
    private var forbiddenRetryIndex: Int = 0
    private var behindLiveRecoveries: Int = 0
    private var lastObservedPositionMs: Long = C.TIME_UNSET
    private var frozenTickCount: Int = 0
    private var hasPerformedStallReseek: Boolean = false
    private var bufferingTimeoutRunnable: Runnable? = null
    private var stallWatchdogRunnable: Runnable? = null
    private var audioOnlyWatchdogRunnable: Runnable? = null

    private val playerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                lastObservedVideoWidth = videoSize.width
                cancelAudioOnlyWatchdog()
            }
        }

        override fun onRenderedFirstFrame() {
            if (isReleased) return
            val session = activeSessionId
            hasRenderedFirstFrame = true
            frozenTickCount = 0
            lastObservedPositionMs = runCatching { exoPlayer.currentPosition }.getOrDefault(C.TIME_UNSET)
            val ttffMs = if (sessionStartTimeMs > 0L) {
                (System.currentTimeMillis() - sessionStartTimeMs).coerceAtLeast(1L)
            } else {
                0L
            }
            cancelBufferingTimeout()
            cancelAudioOnlyWatchdog()
            scheduleStallWatchdog(session)
            callbacks.onLoadingStateChanged(session, false)
            callbacks.onFirstFrameRenderedWithMetrics(session, ttffMs, rebufferCountInSession)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (isReleased) return
            val session = activeSessionId
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    cancelStallWatchdog()
                    cancelAudioOnlyWatchdog()
                    if (hasRenderedFirstFrame) {
                        rebufferCountInSession += 1
                        callbacks.onRebufferEvent(session)
                    }
                    callbacks.onLoadingStateChanged(session, true)
                    scheduleBufferingTimeout(session)
                }
                Player.STATE_READY -> {
                    cancelBufferingTimeout()
                    callbacks.onLoadingStateChanged(session, false)
                    val readyToPlay = runCatching { exoPlayer.playWhenReady }.getOrDefault(false)
                    if (hasRenderedFirstFrame && readyToPlay) {
                        cancelAudioOnlyWatchdog()
                        scheduleStallWatchdog(session)
                    } else if (!hasRenderedFirstFrame && readyToPlay && lastObservedVideoWidth == 0) {
                        scheduleAudioOnlyWatchdog(session)
                    }
                }
                Player.STATE_ENDED, Player.STATE_IDLE -> {
                    cancelBufferingTimeout()
                    cancelStallWatchdog()
                    cancelAudioOnlyWatchdog()
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (isReleased) return
            val session = activeSessionId
            if (session == 0L) return
            Log.w(
                "ExoPlayerController",
                "onPlayerError code=${error.errorCodeName} msg=${error.message} url=$activeResolvedUrl",
                error
            )
            cancelBufferingTimeout()
            cancelStallWatchdog()
            cancelAudioOnlyWatchdog()

            // Classic live-TV kernel recovery: seek back to live edge when playlist window advances
            if (isBehindLiveWindowError(error) &&
                activeResolvedUrl.isNotBlank() &&
                behindLiveRecoveries < MAX_BEHIND_LIVE_RECOVERIES
            ) {
                behindLiveRecoveries += 1
                frozenTickCount = 0
                lastObservedPositionMs = C.TIME_UNSET
                callbacks.onLoadingStateChanged(session, true)
                runCatching {
                    exoPlayer.seekToDefaultPosition()
                    exoPlayer.prepare()
                    exoPlayer.playWhenReady = true
                }.onFailure { err ->
                    Log.w("ExoPlayerController", "Behind-live recovery failed", err)
                }
                scheduleBufferingTimeout(session)
                return
            }

            // Retry HTTP 403 with alternate Referer/Origin or IPTV player UA (bounded, distinct strategies)
            if (isHttp403Error(error) &&
                activeResolvedUrl.isNotBlank() &&
                forbiddenRetryIndex < forbiddenRetryCandidates.size
            ) {
                val nextHeaders = forbiddenRetryCandidates[forbiddenRetryIndex]
                forbiddenRetryIndex += 1
                activeUserAgent = nextHeaders.userAgent
                activeReferer = nextHeaders.referer
                activeOrigin = nextHeaders.origin
                callbacks.onLoadingStateChanged(session, true)
                prepareAndPlay(session, activeResolvedUrl, activeMimeType)
                return
            }

            // Fallback retry once without explicit MIME type so DefaultExtractorsFactory can probe raw streams (e.g. extensionless TS).
            // Skip retrying when an explicit HLS manifest URL returned non-#EXTM3U content (e.g. HTML error/block page) so failover is instant.
            if (!hasRetriedWithoutMimeType &&
                activeMimeType != null &&
                activeResolvedUrl.isNotBlank() &&
                shouldFallbackWithoutMimeType(error) &&
                !isMalformedExplicitHlsResponse(activeResolvedUrl, error)
            ) {
                hasRetriedWithoutMimeType = true
                activeMimeType = null
                callbacks.onLoadingStateChanged(session, true)
                prepareAndPlay(session, activeResolvedUrl, mimeType = null)
                return
            }

            // One-shot fallback from Cronet (QUIC/HTTP/3) to OkHttp (HTTP/2) when networks/routers drop UDP 443
            if (usedCronetForSession &&
                !bypassCronetForSession &&
                activeResolvedUrl.isNotBlank() &&
                isRetryableCronetFallbackError(error)
            ) {
                bypassCronetForSession = true
                usedCronetForSession = false
                callbacks.onLoadingStateChanged(session, true)
                prepareAndPlay(session, activeResolvedUrl, activeMimeType, activeCompanionAudioUrl)
                return
            }

            // Automatic one-shot fallback from hardware decoder to software decoder on codec failure (fixes green blocks / decode crashes)
            if (!useSoftwareDecoder &&
                !hasAutoFallenBackToSoftware &&
                activeResolvedUrl.isNotBlank() &&
                isDecoderError(error)
            ) {
                hasAutoFallenBackToSoftware = true
                useSoftwareDecoder = true
                callbacks.onLoadingStateChanged(session, true)
                rebuildPlayerAndReload(preferSoftware = true)
                return
            }

            callbacks.onLoadingStateChanged(session, false)
            callbacks.onStreamError(session, formatConciseError(error))
        }
    }

    init {
        playerView.setBackgroundColor(Color.BLACK)
        playerView.alpha = 1f
        playerView.player = exoPlayer
        playerView.useController = false
        playerView.keepScreenOn = true
        playerView.resizeMode = RESIZE_MODES[resizeModeIndex].first
        exoPlayer.addListener(playerListener)
    }

    private fun createExoPlayer(preferSoftware: Boolean): ExoPlayer {
        val codecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val available = MediaCodecSelector.DEFAULT.getDecoderInfos(
                mimeType,
                requiresSecureDecoder,
                requiresTunnelingDecoder
            )
            if (available.isEmpty()) {
                available
            } else if (preferSoftware) {
                val software = available.filter { isSoftwareCodecInfo(it.name, it.softwareOnly) }
                if (software.isNotEmpty()) software + available.filterNot { info -> software.any { s -> s.name == info.name } } else available
            } else {
                val hardware = available.filterNot { info -> isSoftwareCodecInfo(info.name, info.softwareOnly) }
                if (hardware.isNotEmpty()) hardware + available.filter { info -> hardware.none { h -> h.name == info.name } } else available
            }
        }
        val (maxW, maxH) = computeEffectiveVideoCap(isProbablyEmulator(), maxVideoHeightOverride)
        val trackSelector = DefaultTrackSelector(appContext).apply {
            setParameters(
                buildUponParameters()
                    .setMaxVideoSize(maxW, maxH)
                    .setMaxVideoFrameRate(if (isProbablyEmulator()) 30 else 60)
                    // Prefer universally hardware-accelerated H.264 first to avoid OEM VP9/AV1 花屏 glitches
                    .setPreferredVideoMimeTypes(
                        MimeTypes.VIDEO_H264,
                        MimeTypes.VIDEO_H265,
                        MimeTypes.VIDEO_VP9
                    )
                    // Never dynamically swap video codec MIME types mid-stream (prevents green/corrupted frames)
                    .setAllowVideoMixedMimeTypeAdaptiveness(false)
                    .setAllowAudioMixedMimeTypeAdaptiveness(true)
                    .setAllowAudioMixedSampleRateAdaptiveness(true)
                    .setAllowMultipleAdaptiveSelections(true)
                    .setExceedRendererCapabilitiesIfNecessary(true)
                    .setTunnelingEnabled(false)
            )
        }
        trackSelectorRef = trackSelector
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ LIVE_MIN_BUFFER_MS,
                /* maxBufferMs = */ LIVE_MAX_BUFFER_MS,
                /* bufferForPlaybackMs = */ LIVE_PLAYBACK_BUFFER_MS,
                /* bufferForPlaybackAfterRebufferMs = */ LIVE_REBUFFER_MS
            )
            .setBackBuffer(LIVE_BACK_BUFFER_MS, /* retainBackBufferFromKeyframe = */ true)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val renderersFactory = DefaultRenderersFactory(appContext)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(codecSelector)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        return ExoPlayer.Builder(appContext, renderersFactory)
            .setTrackSelector(trackSelector)
            .setBandwidthMeter(sharedBandwidthMeter)
            .setLoadControl(loadControl)
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                false
            )
            .setHandleAudioBecomingNoisy(true)
            .build().apply {
                videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
            }
    }

    fun cycleResizeMode(): String {
        resizeModeIndex = (resizeModeIndex + 1) % RESIZE_MODES.size
        val (mode, label) = RESIZE_MODES[resizeModeIndex]
        mainHandler.post {
            playerView.resizeMode = mode
        }
        return label
    }

    fun setResizeModeIndex(index: Int): String {
        resizeModeIndex = index.coerceIn(0, RESIZE_MODES.lastIndex)
        val (mode, label) = RESIZE_MODES[resizeModeIndex]
        mainHandler.post {
            playerView.resizeMode = mode
        }
        return label
    }

    fun getResizeModeIndex(): Int = resizeModeIndex

    fun getCurrentObjectFitCss(): String = when (RESIZE_MODES[resizeModeIndex].first) {
        AspectRatioFrameLayout.RESIZE_MODE_FILL -> "fill"
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "cover"
        else -> "contain"
    }

    /** Applies or clears a maximum video height override (used for YouTube quality selection). */
    fun setMaxVideoHeightOverride(maxHeight: Int?) {
        maxVideoHeightOverride = maxHeight
        mainHandler.post {
            val ts = trackSelectorRef ?: return@post
            val (maxW, maxH) = computeEffectiveVideoCap(isProbablyEmulator(), maxHeight)
            ts.setParameters(
                ts.buildUponParameters()
                    .setMaxVideoSize(maxW, maxH)
            )
        }
    }

    fun toggleDecoderMode(): String {
        useSoftwareDecoder = !useSoftwareDecoder
        hasAutoFallenBackToSoftware = false
        val preferSw = useSoftwareDecoder
        prefs.edit().putBoolean(KEY_PREFER_SOFTWARE_DECODER, preferSw).apply()
        val label = getDecoderModeLabel()
        mainHandler.post {
            rebuildPlayerAndReload(preferSw)
        }
        return label
    }

    fun isUsingSoftwareDecoder(): Boolean = useSoftwareDecoder

    fun getDecoderModeLabel(): String {
        val base = if (useSoftwareDecoder) DECODER_LABEL_SOFTWARE else DECODER_LABEL_HARDWARE
        return if (isFfmpegAudioExtensionAvailable()) "$base · FFmpeg音频" else base
    }

    fun getShortDecoderLabel(): String = if (useSoftwareDecoder) "软解" else "硬解"

    fun isFfmpegAudioAvailable(): Boolean = isFfmpegAudioExtensionAvailable()

    fun getAudioExtensionLabel(): String = if (isFfmpegAudioExtensionAvailable()) "FFmpeg音频" else ""

    private fun rebuildPlayerAndReload(preferSoftware: Boolean) {
        val savedSessionId = activeSessionId
        val savedUrl = activeResolvedUrl
        val savedAudioUrl = activeCompanionAudioUrl
        val savedMimeType = activeMimeType
        val wasVisible = playerView.visibility == View.VISIBLE
        val savedVolume = runCatching { exoPlayer.volume }.getOrDefault(1f)

        cancelBufferingTimeout()
        cancelStallWatchdog()
        cancelAudioOnlyWatchdog()
        runCatching { exoPlayer.removeListener(playerListener) }
        runCatching { playerView.player = null }
        runCatching { exoPlayer.release() }

        val newPlayer = createExoPlayer(preferSoftware)
        exoPlayer = newPlayer
        runCatching {
            newPlayer.volume = savedVolume
            newPlayer.addListener(playerListener)
            playerView.player = newPlayer
            playerView.resizeMode = RESIZE_MODES[resizeModeIndex].first
        }

        if (savedSessionId != 0L && savedUrl.isNotBlank()) {
            if (wasVisible) playerView.visibility = View.VISIBLE
            callbacks.onLoadingStateChanged(savedSessionId, true)
            prepareAndPlay(savedSessionId, savedUrl, savedMimeType, savedAudioUrl)
        }
    }

    fun play(
        sessionId: Long,
        source: StreamSource,
        extraHeaders: Map<String, String> = emptyMap(),
        companionAudioUrl: String? = null
    ) {
        if (isReleased) return
        runOnMainImmediate {
            activeSessionId = sessionId
            cancelBufferingTimeout()
            cancelStallWatchdog()
            cancelAudioOnlyWatchdog()

            val headerUa = extraHeaders.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value?.trim().orEmpty()
            val headerRef = extraHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value?.trim().orEmpty()
            val headerOrigin = extraHeaders.entries.firstOrNull { it.key.equals("Origin", true) }?.value?.trim().orEmpty()

            activeUserAgent = source.userAgent.trim().ifBlank { headerUa.ifBlank { DEFAULT_BROWSER_UA } }
            activeReferer = source.referer.trim().ifBlank { headerRef }
            activeOrigin = headerOrigin.ifBlank {
                if (activeReferer.isNotBlank()) deriveOriginFromUrl(activeReferer).orEmpty() else ""
            }
            activeExtraHeaders = extraHeaders.filterKeys { key ->
                !key.equals("User-Agent", true) &&
                    !key.equals("Referer", true) &&
                    !key.equals("Origin", true) &&
                    !key.equals("Host", true) &&
                    !key.equals("Content-Length", true)
            }.filterValues { it.isNotBlank() }

            val resolvedUrl = resolveDynamicMacros(source.url, persistentDeviceId, activeUserAgent)
            if (isMulticastScheme(resolvedUrl)) {
                activeResolvedUrl = ""
                activeCompanionAudioUrl = null
                activeMimeType = null
                playerView.visibility = View.VISIBLE
                callbacks.onLoadingStateChanged(sessionId, false)
                callbacks.onStreamError(sessionId, "组播源需运营商内网或 udpxy 代理")
                return@runOnMainImmediate
            }
            val preferredMimeType = resolvePreferredMimeType(resolvedUrl)

            activeResolvedUrl = resolvedUrl
            activeCompanionAudioUrl = companionAudioUrl?.trim()?.takeIf { it.isNotBlank() }
            activeMimeType = preferredMimeType
            hasRetriedWithoutMimeType = false
            usedCronetForSession = false
            bypassCronetForSession = false
            hasRenderedFirstFrame = false
            lastObservedVideoWidth = 0
            sessionStartTimeMs = System.currentTimeMillis()
            rebufferCountInSession = 0
            hasAutoFallenBackToSoftware = false
            behindLiveRecoveries = 0
            lastObservedPositionMs = C.TIME_UNSET
            frozenTickCount = 0
            hasPerformedStallReseek = false
            forbiddenRetryCandidates = buildForbiddenRetryCandidates(
                streamUrl = resolvedUrl,
                initialHeaders = RequestHeaders(
                    userAgent = activeUserAgent,
                    referer = activeReferer,
                    origin = activeOrigin
                )
            )
            forbiddenRetryIndex = 0

            playerView.alpha = 1f
            playerView.visibility = View.VISIBLE
            callbacks.onLoadingStateChanged(sessionId, true)

            prepareAndPlay(sessionId, resolvedUrl, preferredMimeType, activeCompanionAudioUrl)
        }
    }

    private fun prepareAndPlay(
        sessionId: Long,
        resolvedUrl: String,
        mimeType: String?,
        companionAudioUrl: String? = activeCompanionAudioUrl
    ) {
        val dataSourceFactory = buildDataSourceFactory(
            resolvedUrl = resolvedUrl,
            userAgent = activeUserAgent,
            referer = activeReferer,
            origin = activeOrigin,
            extraHeaders = activeExtraHeaders
        )
        val mediaItemBuilder = MediaItem.Builder().setUri(resolvedUrl)
        if (!mimeType.isNullOrBlank()) {
            mediaItemBuilder.setMimeType(mimeType)
        }
        val isGoogleVideo = resolvedUrl.contains("googlevideo.com", ignoreCase = true)
        if (mimeType == MimeTypes.APPLICATION_M3U8) {
            // YouTube HLS uses longer segments; keep playback speed steady (1.0x) and offset generous to prevent micro-stutter
            val liveConfig = if (isGoogleVideo) {
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(YOUTUBE_LIVE_TARGET_OFFSET_MS)
                    .setMinOffsetMs(YOUTUBE_LIVE_MIN_OFFSET_MS)
                    .setMaxOffsetMs(YOUTUBE_LIVE_MAX_OFFSET_MS)
                    .setMinPlaybackSpeed(1.0f)
                    .setMaxPlaybackSpeed(1.0f)
                    .build()
            } else {
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(LIVE_TARGET_OFFSET_MS)
                    .setMinOffsetMs(LIVE_MIN_OFFSET_MS)
                    .setMaxOffsetMs(LIVE_MAX_OFFSET_MS)
                    .setMinPlaybackSpeed(LIVE_MIN_SPEED)
                    .setMaxPlaybackSpeed(LIVE_MAX_SPEED)
                    .build()
            }
            mediaItemBuilder.setLiveConfiguration(liveConfig)
        }

        val mediaItem = mediaItemBuilder.build()
        val errorPolicy = FastFailLiveLoadErrorHandlingPolicy(MIN_LOADABLE_RETRY_COUNT)
        val primarySource = when (mimeType) {
            MimeTypes.APPLICATION_M3U8 -> HlsMediaSource.Factory(dataSourceFactory)
                .setAllowChunklessPreparation(true)
                .setTimestampAdjusterInitializationTimeoutMs(HLS_TIMESTAMP_ADJUSTER_TIMEOUT_MS)
                .setLoadErrorHandlingPolicy(errorPolicy)
                .createMediaSource(mediaItem)
            MimeTypes.APPLICATION_MPD -> DashMediaSource.Factory(dataSourceFactory)
                .setLoadErrorHandlingPolicy(errorPolicy)
                .createMediaSource(mediaItem)
            else -> DefaultMediaSourceFactory(appContext)
                .setDataSourceFactory(dataSourceFactory)
                .setLoadErrorHandlingPolicy(errorPolicy)
                .createMediaSource(mediaItem)
        }

        val finalMediaSource = if (!companionAudioUrl.isNullOrBlank()) {
            val audioSource = DefaultMediaSourceFactory(appContext)
                .setDataSourceFactory(dataSourceFactory)
                .setLoadErrorHandlingPolicy(errorPolicy)
                .createMediaSource(MediaItem.fromUri(companionAudioUrl))
            MergingMediaSource(primarySource, audioSource)
        } else {
            primarySource
        }

        // Reuse the existing surface cleanly without blanking when switching between live streams
        runCatching {
            exoPlayer.setMediaSource(finalMediaSource, /* resetPosition = */ true)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
            scheduleBufferingTimeout(sessionId)
        }.onFailure { err ->
            Log.e("ExoPlayerController", "prepareAndPlay failed", err)
            callbacks.onLoadingStateChanged(sessionId, false)
            callbacks.onStreamError(sessionId, "播放器启动失败：${err.message?.take(48) ?: "未知异常"}")
        }
    }

    fun getSharedOkHttpClient(): OkHttpClient = okHttpClient

    fun playLocalUris(
        sessionId: Long,
        uris: List<android.net.Uri>,
        mimeType: String? = MimeTypes.VIDEO_MP2T
    ) {
        if (isReleased) return
        if (uris.isEmpty()) {
            callbacks.onStreamError(sessionId, "录像文件为空或已被删除")
            return
        }
        runOnMainImmediate {
            activeSessionId = sessionId
            cancelBufferingTimeout()
            cancelStallWatchdog()
            cancelAudioOnlyWatchdog()
            activeResolvedUrl = uris.first().toString()
            activeCompanionAudioUrl = null
            activeMimeType = mimeType
            hasRetriedWithoutMimeType = false
            usedCronetForSession = false
            bypassCronetForSession = false
            hasRenderedFirstFrame = false
            lastObservedVideoWidth = 0
            lastObservedPositionMs = C.TIME_UNSET
            frozenTickCount = 0
            hasPerformedStallReseek = false
            behindLiveRecoveries = 0
            forbiddenRetryCandidates = emptyList()
            forbiddenRetryIndex = 0
            hasAutoFallenBackToSoftware = false
            sessionStartTimeMs = System.currentTimeMillis()
            rebufferCountInSession = 0
            playerView.alpha = 1f
            playerView.visibility = View.VISIBLE
            val mediaItems = uris.map { uri ->
                MediaItem.Builder()
                    .setUri(uri)
                    .apply { if (!mimeType.isNullOrBlank()) setMimeType(mimeType) }
                    .build()
            }
            runCatching {
                exoPlayer.setMediaItems(mediaItems, /* resetPosition = */ true)
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
                callbacks.onLoadingStateChanged(sessionId, true)
            }.onFailure { err ->
                Log.e("ExoPlayerController", "playLocalUris failed", err)
                callbacks.onLoadingStateChanged(sessionId, false)
                callbacks.onStreamError(sessionId, "录像播放失败：${err.message?.take(48) ?: "未知异常"}")
            }
        }
    }

    /**
     * Lightweight asynchronous TCP/TLS/HTTP-2 prewarm using the shared OkHttpClient pool
     * so switching to adjacent channels hits an already-warm connection.
     */
    fun prewarmSource(rawUrl: String, userAgent: String = "", referer: String = "") {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank() || isMulticastScheme(trimmed)) return
        if (!trimmed.startsWith("http://", true) && !trimmed.startsWith("https://", true)) return
        val now = System.currentTimeMillis()
        if (prewarmTimestampsMs.size > 100) {
            prewarmTimestampsMs.entries.removeIf { now - it.value >= PREWARM_SOURCE_TTL_MS }
        }
        val prev = prewarmTimestampsMs[trimmed] ?: 0L
        if (now - prev < PREWARM_SOURCE_TTL_MS) return
        prewarmTimestampsMs[trimmed] = now

        val resolved = resolveDynamicMacros(trimmed, persistentDeviceId, userAgent.ifBlank { DEFAULT_BROWSER_UA })
        val reqBuilder = Request.Builder()
            .url(resolved)
            .header("User-Agent", userAgent.ifBlank { DEFAULT_BROWSER_UA })
            .header("Accept", DEFAULT_ACCEPT_HEADER)
            .header("Range", "bytes=0-1023")
            .get()
        if (referer.isNotBlank()) {
            reqBuilder.header("Referer", referer)
            deriveOriginFromUrl(referer)?.let { reqBuilder.header("Origin", it) }
        }
        runCatching {
            okHttpClient.newCall(reqBuilder.build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit
                override fun onResponse(call: Call, response: Response) {
                    // Drain only header handshake and close immediately to return connection to pool
                    runCatching { response.close() }
                }
            })
        }
    }

    private fun buildDataSourceFactory(
        resolvedUrl: String,
        userAgent: String,
        referer: String,
        origin: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): DataSource.Factory {
        val headers = HashMap<String, String>()
        headers["Accept"] = DEFAULT_ACCEPT_HEADER
        extraHeaders.forEach { (k, v) -> if (v.isNotBlank()) headers[k] = v }
        if (referer.isNotBlank()) {
            headers["Referer"] = referer
        }
        if (origin.isNotBlank()) {
            headers["Origin"] = origin
        }
        val effectiveUa = userAgent.ifBlank { DEFAULT_BROWSER_UA }
        val isQuicCandidate = resolvedUrl.startsWith("https://", ignoreCase = true) && (
            resolvedUrl.contains("googlevideo.com", ignoreCase = true) ||
                resolvedUrl.contains("youtube.com", ignoreCase = true) ||
                resolvedUrl.contains("youtu.be", ignoreCase = true)
            )
        if (isQuicCandidate && !bypassCronetForSession && !CronetEngineProvider.disabled) {
            val cronetEngine = CronetEngineProvider.getIfReady()
            if (cronetEngine != null) {
                usedCronetForSession = true
                return CronetDataSource.Factory(cronetEngine, CronetEngineProvider.executor)
                    .setUserAgent(effectiveUa)
                    .setDefaultRequestProperties(headers)
                    .setConnectionTimeoutMs(5_000)
                    .setReadTimeoutMs(10_000)
                    .setResetTimeoutOnRedirects(true)
                    .setFallbackFactory(
                        OkHttpDataSource.Factory(okHttpClient)
                            .setUserAgent(effectiveUa)
                            .setDefaultRequestProperties(headers)
                    )
            } else {
                CronetEngineProvider.warmUpAsync(appContext)
            }
        }
        usedCronetForSession = false
        return OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent(effectiveUa)
            .setDefaultRequestProperties(headers)
    }

    fun getNetworkTransportLabel(): String = CronetEngineProvider.transportLabel()

    fun setVolume(volume: Float) {
        if (isReleased) return
        runOnMainImmediate {
            runCatching { exoPlayer.volume = volume.coerceIn(0f, 1f) }
        }
    }

    fun setMuted(muted: Boolean) {
        setVolume(if (muted) 0f else 1f)
    }

    fun pause() {
        if (isReleased) return
        runOnMainImmediate {
            cancelStallWatchdog()
            runCatching {
                exoPlayer.playWhenReady = false
                exoPlayer.pause()
            }
        }
    }

    fun resume() {
        if (isReleased) return
        runOnMainImmediate {
            runCatching {
                exoPlayer.playWhenReady = true
                exoPlayer.play()
                if (hasRenderedFirstFrame && exoPlayer.playbackState == Player.STATE_READY) {
                    scheduleStallWatchdog(activeSessionId)
                }
            }
        }
    }

    fun hardStop(preserveSurface: Boolean = false) {
        if (isReleased) return
        runOnMainImmediate {
            cancelBufferingTimeout()
            cancelStallWatchdog()
            cancelAudioOnlyWatchdog()
            activeSessionId = 0L
            activeResolvedUrl = ""
            activeCompanionAudioUrl = null
            activeMimeType = null
            activeOrigin = ""
            activeExtraHeaders = emptyMap()
            hasRetriedWithoutMimeType = false
            hasRenderedFirstFrame = false
            lastObservedVideoWidth = 0
            sessionStartTimeMs = 0L
            rebufferCountInSession = 0
            behindLiveRecoveries = 0
            lastObservedPositionMs = C.TIME_UNSET
            frozenTickCount = 0
            hasPerformedStallReseek = false
            forbiddenRetryCandidates = emptyList()
            forbiddenRetryIndex = 0
            runCatching {
                exoPlayer.playWhenReady = false
                exoPlayer.stop()
                if (!preserveSurface) {
                    exoPlayer.clearMediaItems()
                    playerView.visibility = View.GONE
                }
            }
        }
    }

    private fun runOnMainImmediate(action: () -> Unit) {
        if (isReleased) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!isReleased) action()
        } else {
            mainHandler.post { if (!isReleased) action() }
        }
    }

    fun release() {
        if (isReleased) return
        isReleased = true
        activeSessionId = 0L
        cancelBufferingTimeout()
        cancelStallWatchdog()
        cancelAudioOnlyWatchdog()
        mainHandler.removeCallbacksAndMessages(null)
        val cleanup = {
            runCatching { exoPlayer.removeListener(playerListener) }
            runCatching { playerView.player = null }
            runCatching { exoPlayer.release() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup() else mainHandler.post { cleanup() }
        runCatching { okHttpClient.connectionPool.evictAll() }
    }

    private fun scheduleBufferingTimeout(sessionId: Long) {
        cancelBufferingTimeout()
        if (isReleased) return
        val timeoutMs = if (hasRenderedFirstFrame) REBUFFER_TIMEOUT_MS else INITIAL_BUFFER_TIMEOUT_MS
        val timeoutSec = timeoutMs / 1000L
        val runnable = Runnable {
            val state = runCatching { exoPlayer.playbackState }.getOrDefault(Player.STATE_IDLE)
            if (!isReleased && sessionId == activeSessionId && state == Player.STATE_BUFFERING) {
                callbacks.onLoadingStateChanged(sessionId, false)
                callbacks.onStreamError(sessionId, "缓冲超时 (${timeoutSec}s)")
            }
        }
        bufferingTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, timeoutMs)
    }

    private fun cancelBufferingTimeout() {
        bufferingTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        bufferingTimeoutRunnable = null
    }

    private fun scheduleStallWatchdog(sessionId: Long) {
        cancelStallWatchdog()
        if (isReleased || sessionId == 0L) return
        val runnable = object : Runnable {
            override fun run() {
                if (isReleased || sessionId != activeSessionId) return
                val isPlaying = runCatching {
                    hasRenderedFirstFrame && exoPlayer.playWhenReady && exoPlayer.playbackState == Player.STATE_READY
                }.getOrDefault(false)
                if (!isPlaying) return
                val pos = runCatching { exoPlayer.currentPosition }.getOrDefault(C.TIME_UNSET)
                val prev = lastObservedPositionMs
                if (prev != C.TIME_UNSET && pos != C.TIME_UNSET && kotlin.math.abs(pos - prev) < STALL_MIN_PROGRESS_MS) {
                    frozenTickCount += 1
                    val isLive = runCatching { exoPlayer.isCurrentMediaItemLive }.getOrDefault(false)
                    if (isLive && !hasPerformedStallReseek && frozenTickCount >= STALL_RESEEK_TICKS) {
                        hasPerformedStallReseek = true
                        frozenTickCount = 0
                        lastObservedPositionMs = C.TIME_UNSET
                        runCatching {
                            exoPlayer.seekToDefaultPosition()
                            exoPlayer.prepare()
                            exoPlayer.playWhenReady = true
                        }
                        scheduleBufferingTimeout(sessionId)
                        return
                    }
                    if (frozenTickCount >= STALL_FAILOVER_TICKS) {
                        cancelStallWatchdog()
                        callbacks.onLoadingStateChanged(sessionId, false)
                        callbacks.onStreamError(sessionId, "画面停滞，正在切换线路")
                        return
                    }
                } else {
                    lastObservedPositionMs = pos
                    frozenTickCount = 0
                    hasPerformedStallReseek = false
                }
                mainHandler.postDelayed(this, STALL_CHECK_INTERVAL_MS)
            }
        }
        stallWatchdogRunnable = runnable
        mainHandler.postDelayed(runnable, STALL_CHECK_INTERVAL_MS)
    }

    private fun cancelStallWatchdog() {
        stallWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        stallWatchdogRunnable = null
    }

    /**
     * Detects audio-only playback (e.g. unsupported VP9/AV1 video codec or audio-only stream)
     * and automatically retries once with the software decoder before failing over cleanly.
     */
    private fun scheduleAudioOnlyWatchdog(sessionId: Long) {
        cancelAudioOnlyWatchdog()
        if (isReleased || sessionId == 0L) return
        val runnable = Runnable {
            if (isReleased || sessionId != activeSessionId) return@Runnable
            if (hasRenderedFirstFrame || lastObservedVideoWidth > 0) return@Runnable
            if (!exoPlayer.playWhenReady || exoPlayer.playbackState != Player.STATE_READY) return@Runnable
            if (!useSoftwareDecoder && !hasAutoFallenBackToSoftware && activeResolvedUrl.isNotBlank()) {
                hasAutoFallenBackToSoftware = true
                useSoftwareDecoder = true
                callbacks.onLoadingStateChanged(sessionId, true)
                rebuildPlayerAndReload(preferSoftware = true)
            } else {
                callbacks.onLoadingStateChanged(sessionId, false)
                callbacks.onStreamError(sessionId, "仅检测到音频无画面，正在切换线路")
            }
        }
        audioOnlyWatchdogRunnable = runnable
        val delayMs = if (!activeCompanionAudioUrl.isNullOrBlank()) {
            ADAPTIVE_AUDIO_ONLY_WATCHDOG_MS
        } else {
            AUDIO_ONLY_WATCHDOG_MS
        }
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelAudioOnlyWatchdog() {
        audioOnlyWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        audioOnlyWatchdogRunnable = null
    }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun buildCustomOkHttpClient(): OkHttpClient {
        val trustAllManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAllManager), SecureRandom())
        }
        val permissiveVerifier = HostnameVerifier { _, _ -> true }

        val macroAndHeaderInterceptor = Interceptor { chain ->
            val original = chain.request()
            val rawUrl = original.url.toString()
            val browserUa = activeUserAgent.ifBlank { DEFAULT_BROWSER_UA }
            val resolvedUrl = resolveDynamicMacros(rawUrl, persistentDeviceId, browserUa)

            val requestBuilder = original.newBuilder()
                .url(resolvedUrl)

            val existingUa = original.header("User-Agent").orEmpty()
            if (existingUa.isBlank() ||
                existingUa.contains("ExoPlayer", ignoreCase = true) ||
                existingUa.contains("AndroidXMedia3", ignoreCase = true)
            ) {
                requestBuilder.header("User-Agent", browserUa)
            }

            if (original.header("Accept").isNullOrBlank()) {
                requestBuilder.header("Accept", DEFAULT_ACCEPT_HEADER)
            }

            if (activeReferer.isNotBlank() && original.header("Referer").isNullOrBlank()) {
                requestBuilder.header("Referer", activeReferer)
            }

            if (activeOrigin.isNotBlank() && original.header("Origin").isNullOrBlank()) {
                requestBuilder.header("Origin", activeOrigin)
            }

            chain.proceed(requestBuilder.build())
        }

        val dispatcher = Dispatcher().apply {
            maxRequests = OKHTTP_MAX_REQUESTS
            maxRequestsPerHost = OKHTTP_MAX_REQUESTS_PER_HOST
        }

        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .retryOnConnectionFailure(true)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .sslSocketFactory(sslContext.socketFactory, trustAllManager)
            .hostnameVerifier(permissiveVerifier)
            .addInterceptor(macroAndHeaderInterceptor)
            .build()
    }

    /**
     * Live-TV tuned retry policy:
     * - Immediately fails over (C.TIME_UNSET) on fatal HTTP 403/404/410/451 so header fallback
     *   or backup source switch triggers in <50ms instead of stalling.
     * - Caps transient retry delay to 250ms / 600ms for rapid anti-jitter recovery.
     */
    private class FastFailLiveLoadErrorHandlingPolicy(
        minLoadableRetryCount: Int
    ) : DefaultLoadErrorHandlingPolicy(minLoadableRetryCount) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val exception = loadErrorInfo.exception
            if (exception is HttpDataSource.InvalidResponseCodeException &&
                isNonRetryableHttpStatus(exception.responseCode)
            ) {
                return C.TIME_UNSET
            }
            if (isNonRetryableParserError(exception)) {
                return C.TIME_UNSET
            }
            if (loadErrorInfo.errorCount > MAX_TRANSIENT_RETRIES) {
                return C.TIME_UNSET
            }
            return computeFastRetryDelayMs(loadErrorInfo.errorCount)
        }
    }

    companion object {
        private const val PREFS_NAME = "tiviauto_player_prefs"
        private const val KEY_DEVICE_UUID = "persistent_device_uuid"
        private const val KEY_PREFER_SOFTWARE_DECODER = "prefer_software_decoder"
        private const val INITIAL_BUFFER_TIMEOUT_MS = 10_000L
        private const val REBUFFER_TIMEOUT_MS = 12_000L
        private const val LIVE_MIN_BUFFER_MS = 10_000
        private const val LIVE_MAX_BUFFER_MS = 24_000
        private const val LIVE_PLAYBACK_BUFFER_MS = 1_500
        private const val LIVE_REBUFFER_MS = 2_500
        private const val LIVE_BACK_BUFFER_MS = 3_000
        private const val LIVE_TARGET_OFFSET_MS = 5_500L
        private const val LIVE_MIN_OFFSET_MS = 2_500L
        private const val LIVE_MAX_OFFSET_MS = 18_000L
        private const val YOUTUBE_LIVE_TARGET_OFFSET_MS = 12_000L
        private const val YOUTUBE_LIVE_MIN_OFFSET_MS = 6_000L
        private const val YOUTUBE_LIVE_MAX_OFFSET_MS = 30_000L
        private const val LIVE_MIN_SPEED = 0.96f
        private const val LIVE_MAX_SPEED = 1.04f
        private const val INITIAL_BITRATE_ESTIMATE_BPS = 3_200_000L
        private const val HLS_TIMESTAMP_ADJUSTER_TIMEOUT_MS = 4_500L
        private const val MAX_BEHIND_LIVE_RECOVERIES = 2
        private const val STALL_CHECK_INTERVAL_MS = 2_500L
        private const val STALL_MIN_PROGRESS_MS = 250L
        private const val STALL_RESEEK_TICKS = 2
        private const val STALL_FAILOVER_TICKS = 3
        private const val AUDIO_ONLY_WATCHDOG_MS = 5_500L
        private const val ADAPTIVE_AUDIO_ONLY_WATCHDOG_MS = 7_500L
        private const val OKHTTP_MAX_REQUESTS = 48
        private const val OKHTTP_MAX_REQUESTS_PER_HOST = 16
        private const val MIN_LOADABLE_RETRY_COUNT = 2
        private const val MAX_TRANSIENT_RETRIES = 2
        private const val PREWARM_SOURCE_TTL_MS = 45_000L
        private const val DEFAULT_ACCEPT_HEADER = "*/*"
        private const val MAX_ERROR_MESSAGE_LENGTH = 36

        fun isNonRetryableHttpStatus(statusCode: Int): Boolean = when (statusCode) {
            403, 404, 410, 451 -> true
            else -> false
        }

        fun isRetryableCronetFallbackError(error: PlaybackException): Boolean {
            val cause = error.cause
            if (cause is HttpDataSource.InvalidResponseCodeException && isNonRetryableHttpStatus(cause.responseCode)) {
                return false
            }
            return when (error.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> true
                else -> {
                    val msg = (cause?.message.orEmpty() + " " + error.message.orEmpty()).lowercase()
                    msg.contains("quic") || msg.contains("err_quic") || msg.contains("cronet") || msg.contains("err_connection")
                }
            }
        }

        fun isNonRetryableParserError(error: Throwable?): Boolean {
            if (error == null) return false
            if (error is UnrecognizedInputFormatException) return true
            if (error is ParserException) return true
            val msg = error.message.orEmpty()
            return msg.contains("does not start with the #EXTM3U header", ignoreCase = true) ||
                msg.contains("Input does not start", ignoreCase = true)
        }

        fun isMalformedExplicitHlsResponse(url: String, error: PlaybackException): Boolean {
            val lowerUrl = url.lowercase()
            val explicitHls = lowerUrl.contains(".m3u8") || lowerUrl.contains("manifest.googlevideo.com")
            if (!explicitHls) return false
            val cause = error.cause
            val msg = (cause?.message.orEmpty() + " " + error.message.orEmpty())
            return msg.contains("does not start with the #EXTM3U header", ignoreCase = true) ||
                error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
        }

        fun computeFastRetryDelayMs(errorCount: Int): Long = when {
            errorCount <= 1 -> 250L
            else -> 600L
        }

        fun resolveAdaptiveVideoCap(isEmulator: Boolean): Pair<Int, Int> {
            return if (isEmulator) 1280 to 720 else 1920 to 1080
        }

        fun computeEffectiveVideoCap(isEmulator: Boolean, overrideMaxHeight: Int?): Pair<Int, Int> {
            val (baseW, baseH) = resolveAdaptiveVideoCap(isEmulator)
            if (overrideMaxHeight == null || overrideMaxHeight <= 0) return baseW to baseH
            val targetH = overrideMaxHeight.coerceIn(240, baseH)
            val targetW = when {
                targetH <= 360 -> 640
                targetH <= 480 -> 854
                targetH <= 720 -> 1280
                else -> baseW
            }.coerceAtMost(baseW)
            return targetW to targetH
        }

        fun isBehindLiveWindowError(error: PlaybackException): Boolean {
            return error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
        }

        const val DEFAULT_BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val FALLBACK_PLAYER_UA = "VLC/3.0.20 LibVLC/3.0.20"

        const val DECODER_LABEL_HARDWARE = "解码模式：硬件加速"
        const val DECODER_LABEL_SOFTWARE = "解码模式：系统软解"

        fun resolveExtensionRendererMode(preferSoftware: Boolean): Int {
            return DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
        }

        fun isFfmpegAudioExtensionAvailable(): Boolean = false

        private val RESIZE_MODES = listOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT to "画面比例：原始比例",
            AspectRatioFrameLayout.RESIZE_MODE_FILL to "画面比例：全屏拉伸",
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "画面比例：满屏裁剪"
        )

        private fun loadInitialSoftwareDecoderPref(prefs: android.content.SharedPreferences): Boolean {
            return if (prefs.contains(KEY_PREFER_SOFTWARE_DECODER)) {
                prefs.getBoolean(KEY_PREFER_SOFTWARE_DECODER, false)
            } else {
                isProbablyEmulator()
            }
        }

        fun isProbablyEmulator(): Boolean = detectEmulator(
            fingerprint = Build.FINGERPRINT.orEmpty(),
            model = Build.MODEL.orEmpty(),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            hardware = Build.HARDWARE.orEmpty(),
            product = Build.PRODUCT.orEmpty()
        )

        fun detectEmulator(
            fingerprint: String,
            model: String,
            manufacturer: String,
            hardware: String,
            product: String
        ): Boolean {
            val fp = fingerprint.lowercase()
            val md = model.lowercase()
            val mf = manufacturer.lowercase()
            val hw = hardware.lowercase()
            val pr = product.lowercase()
            return fp.startsWith("generic") ||
                fp.startsWith("unknown") ||
                fp.contains("emulator") ||
                fp.contains("sdk_gphone") ||
                fp.contains("sdk_x86") ||
                md.contains("google_sdk") ||
                md.contains("emulator") ||
                md.contains("android sdk built for") ||
                md.contains("sdk_gphone") ||
                mf.contains("genymotion") ||
                hw.contains("goldfish") ||
                hw.contains("ranchu") ||
                hw.contains("vbox86") ||
                pr.contains("sdk_gphone") ||
                pr.contains("emulator") ||
                pr.contains("simulator") ||
                pr.contains("vbox86p")
        }

        fun isSoftwareCodecName(codecName: String): Boolean {
            val lower = codecName.trim().lowercase()
            return lower.startsWith("c2.android.") || lower.startsWith("omx.google.")
        }

        private fun isSoftwareCodecInfo(codecName: String, softwareOnly: Boolean): Boolean {
            return softwareOnly || isSoftwareCodecName(codecName)
        }

        fun isDecoderError(error: PlaybackException): Boolean = when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
            PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED,
            PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED -> true
            else -> false
        }

        data class RequestHeaders(
            val userAgent: String,
            val referer: String,
            val origin: String
        )

        fun isHttp403Error(error: PlaybackException): Boolean {
            val cause = error.cause
            return cause is HttpDataSource.InvalidResponseCodeException && cause.responseCode == 403
        }

        fun deriveOriginFromUrl(rawUrl: String): String? {
            return runCatching {
                val uri = URI(rawUrl.trim())
                val scheme = uri.scheme?.lowercase() ?: return@runCatching null
                val authority = uri.authority?.takeIf { it.isNotBlank() } ?: return@runCatching null
                if (scheme != "http" && scheme != "https") return@runCatching null
                "$scheme://$authority"
            }.getOrNull()
        }

        fun buildForbiddenRetryCandidates(
            streamUrl: String,
            initialHeaders: RequestHeaders
        ): List<RequestHeaders> {
            // Expired/blocked googlevideo URLs never succeed with spoofed VLC UA or googlevideo Referer.
            if (streamUrl.contains("googlevideo.com", ignoreCase = true)) {
                return emptyList()
            }
            val candidates = mutableListOf<RequestHeaders>()
            val origin = deriveOriginFromUrl(streamUrl).orEmpty()
            if (origin.isNotBlank()) {
                val sameOriginCandidate = RequestHeaders(
                    userAgent = DEFAULT_BROWSER_UA,
                    referer = "$origin/",
                    origin = origin
                )
                if (sameOriginCandidate != initialHeaders) {
                    candidates.add(sameOriginCandidate)
                }
            }
            val playerUaCandidate = RequestHeaders(
                userAgent = FALLBACK_PLAYER_UA,
                referer = "",
                origin = ""
            )
            if (playerUaCandidate != initialHeaders && candidates.none { it == playerUaCandidate }) {
                candidates.add(playerUaCandidate)
            }
            return candidates
        }

        fun loadOrCreateDeviceId(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = prefs.getString(KEY_DEVICE_UUID, null)
            if (!existing.isNullOrBlank()) return existing
            val generated = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_UUID, generated).apply()
            return generated
        }

        fun isMulticastScheme(rawUrl: String): Boolean {
            val lower = rawUrl.trim().lowercase()
            return lower.startsWith("rtp://") || lower.startsWith("udp://") || lower.startsWith("igmp://")
        }

        fun resolvePreferredMimeType(rawUrl: String): String? {
            val normalized = rawUrl.trim()
            if (normalized.isEmpty()) return null

            val withoutFragment = normalized.substringBefore('#')
            val withoutQuery = withoutFragment.substringBefore('?')
            val schemeIndex = withoutQuery.indexOf("://")
            val path = if (schemeIndex >= 0) {
                val afterScheme = withoutQuery.substring(schemeIndex + 3)
                val slashIndex = afterScheme.indexOf('/')
                if (slashIndex >= 0) afterScheme.substring(slashIndex) else ""
            } else {
                withoutQuery
            }.lowercase()

            val lowerFull = withoutFragment.lowercase()
            if (lowerFull.contains("m3u8")) {
                return MimeTypes.APPLICATION_M3U8
            }

            if (lowerFull.contains("googlevideo.com") &&
                (lowerFull.contains("/videoplayback") || lowerFull.contains("mime=video"))
            ) {
                return null
            }

            val isExplicitSingleFile = path.endsWith(".mp4") ||
                path.endsWith(".mkv") ||
                path.endsWith(".ts") ||
                path.endsWith(".flv") ||
                path.endsWith(".webm") ||
                path.endsWith(".mov") ||
                path.endsWith(".m4a") ||
                path.endsWith(".aac") ||
                path.endsWith(".mp3")
            if (isExplicitSingleFile) {
                return null
            }

            if (path.endsWith(".mpd") ||
                (lowerFull.contains("manifest.googlevideo.com") && path.contains("/dash/")) ||
                lowerFull.contains("mime=application%2fdash")
            ) {
                return MimeTypes.APPLICATION_MPD
            }

            return MimeTypes.APPLICATION_M3U8
        }

        fun shouldFallbackWithoutMimeType(error: PlaybackException): Boolean {
            val causeName = error.cause?.javaClass?.simpleName.orEmpty()
            return when (error.errorCode) {
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> true
                else -> causeName.contains("Parser", ignoreCase = true) ||
                    causeName.contains("UnrecognizedInputFormat", ignoreCase = true)
            }
        }

        fun formatConciseError(error: PlaybackException): String {
            val cause = error.cause
            if (cause is HttpDataSource.InvalidResponseCodeException) {
                return when (cause.responseCode) {
                    403 -> "源站拒绝访问 (403)"
                    404 -> "流地址失效 (404)"
                    else -> "HTTP ${cause.responseCode} 访问失败"
                }
            }
            val causeMsg = cause?.message.orEmpty()
            if (causeMsg.contains("does not start with the #EXTM3U header", ignoreCase = true)) {
                return "流格式异常（源站返回非视频内容）"
            }
            return when (error.errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "网络连接超时"
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "流地址不存在"
                PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "源站响应异常"
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> "HLS 列表解析失败"
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED -> "无法识别流格式"
                else -> {
                    val raw = (cause?.localizedMessage ?: error.message ?: error.errorCodeName)
                        .lineSequence()
                        .firstOrNull()
                        .orEmpty()
                        .trim()
                    if (raw.length > MAX_ERROR_MESSAGE_LENGTH) {
                        raw.take(MAX_ERROR_MESSAGE_LENGTH - 1) + "…"
                    } else {
                        raw.ifBlank { "播放异常" }
                    }
                }
            }
        }

        fun resolveDynamicMacros(
            rawUrl: String,
            deviceId: String,
            userAgent: String = DEFAULT_BROWSER_UA
        ): String {
            if (!rawUrl.contains("[", ignoreCase = false) &&
                !rawUrl.contains("%5B", ignoreCase = true)
            ) {
                return rawUrl
            }
            val encodedUa = runCatching { URLEncoder.encode(userAgent, "UTF-8") }
                .getOrDefault("Mozilla%2F5.0")
            val nonce = System.currentTimeMillis().toString()

            return rawUrl
                .replace("%5BDEVICE_ID%5D", deviceId, ignoreCase = true)
                .replace("[DEVICE_ID]", deviceId, ignoreCase = true)
                .replace("%5BUA%5D", encodedUa, ignoreCase = true)
                .replace("[UA]", encodedUa, ignoreCase = true)
                .replace("%5BGDPR%5D", "0", ignoreCase = true)
                .replace("[GDPR]", "0", ignoreCase = true)
                .replace("%5BLMT%5D", "0", ignoreCase = true)
                .replace("[LMT]", "0", ignoreCase = true)
                .replace("%5BDNS%5D", "0", ignoreCase = true)
                .replace("[DNS]", "0", ignoreCase = true)
                .replace("%5BUS_PRIVACY%5D", "1---", ignoreCase = true)
                .replace("[US_PRIVACY]", "1---", ignoreCase = true)
                .replace("%5BCOUNTRY%5D", "US", ignoreCase = true)
                .replace("[COUNTRY]", "US", ignoreCase = true)
                .replace("%5BCONTENT_LIVE%5D", "1", ignoreCase = true)
                .replace("[CONTENT_LIVE]", "1", ignoreCase = true)
                .replace("%5BIFA_TYPE%5D", "aaid", ignoreCase = true)
                .replace("[IFA_TYPE]", "aaid", ignoreCase = true)
                .replace("%5BAPP_NAME%5D", "TiviAuto", ignoreCase = true)
                .replace("[APP_NAME]", "TiviAuto", ignoreCase = true)
                .replace("%5BNONCE%5D", nonce, ignoreCase = true)
                .replace("[NONCE]", nonce, ignoreCase = true)
        }
    }
}
