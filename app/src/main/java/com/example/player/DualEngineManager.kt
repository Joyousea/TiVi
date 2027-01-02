package com.example.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.media3.ui.PlayerView
import com.example.data.Repository
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.StreamSource
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class DualEngineManager(
    context: Context,
    playerView: PlayerView,
    webView: WebView,
    private val repository: Repository,
    private val listener: Listener,
    val youtubeResolver: YouTubeStreamResolver = YouTubeStreamResolver(
        cookieProvider = { url ->
            runCatching { android.webkit.CookieManager.getInstance().getCookie(url) }.getOrNull()
        }
    )
) {
    interface Listener {
        fun onEngineChanged(channel: Channel, sourceIndex: Int, engineType: EngineType)
        fun onLoadingChanged(isLoading: Boolean)
        fun onFirstFrameRendered(channel: Channel, sourceIndex: Int)
        fun onOsdNotice(message: String)
        fun onPlaybackError(channel: Channel, reason: String)
    }

    private data class CachedSniffedStream(
        val streamUrl: String,
        val headers: Map<String, String>,
        val expiresAtMs: Long
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scopeErrorHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("DualEngineManager", "Uncaught coroutine error", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeErrorHandler)
    private val audioManager: AudioManager? =
        context.applicationContext.getSystemService(AudioManager::class.java)

    private val appContext = context.applicationContext
    private val isTvDeviceFlag: Boolean = detectTvDevice(appContext)

    @Volatile
    private var autoNativeTakeoverEnabled: Boolean = prefs.getBoolean(KEY_AUTO_NATIVE_TAKEOVER, false)

    @Volatile
    private var youtubeQualityPref: YouTubeStreamResolver.YouTubeQualityPref =
        YouTubeStreamResolver.YouTubeQualityPref.fromKey(prefs.getString(KEY_YOUTUBE_QUALITY_PREF, null))

    private val sessionCounter = AtomicLong(0L)

    @Volatile
    var currentSessionId: Long = 0L
        private set

    private var currentChannel: Channel? = null
    private var currentSourceIndex: Int = 0
    private var currentEngineType: EngineType = EngineType.EXO
    private val attemptedIndices = LinkedHashSet<Int>()

    // Native takeover & fast cache state
    private var activeTakeoverWebSourceIndex: Int? = null
    private var activeTakeoverWebUrl: String? = null
    private var activeTakeoverSniffedUrl: String? = null
    private var activeTakeoverHeaders: Map<String, String> = emptyMap()
    val sourceHealthTracker = SourceHealthTracker()
    private var youtubeResolveJob: Job? = null
    private var prewarmAdjacentJob: Job? = null
    private var pendingYoutubeFallbackQueue = ArrayDeque<YouTubeFallbackStage>()
    private var pendingYoutubeSourceIndex: Int? = null
    private var pendingYoutubeKnownIsLiveHint: Boolean? = null
    private var lastYoutubeRestrictedReason: Boolean = false
    @Volatile private var isReleased: Boolean = false
    private var lastSwitchRequestIndex: Int = -1
    private var lastSwitchRequestTimeMs: Long = 0L
    private val sniffedStreamCache = ConcurrentHashMap<String, CachedSniffedStream>()
    private val blacklistedSniffUrlsByPage = ConcurrentHashMap<String, MutableSet<String>>()
    private val prewarmedHostsMs = ConcurrentHashMap<String, Long>()

    private var pausedByFocusLoss = false
    @Volatile private var userPaused = false
    @Volatile private var userMuted = false
    private var audioFocusRequest: AudioFocusRequest? = null

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        runOnMainImmediate {
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    pausedByFocusLoss = true
                    muteOrPauseActiveEngine(pause = true, muted = true)
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    if (!userMuted && (currentEngineType == EngineType.EXO || currentEngineType == EngineType.AUTO)) {
                        exoController.setVolume(0.2f)
                    }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (!userMuted) {
                        when (currentEngineType) {
                            EngineType.EXO, EngineType.AUTO -> {
                                exoController.setVolume(1.0f)
                            }
                            EngineType.WEB -> {
                                webController.setMuted(false)
                            }
                        }
                    }
                    if (pausedByFocusLoss) {
                        pausedByFocusLoss = false
                        if (!userPaused) {
                            resumeActiveEngine()
                        }
                    }
                }
            }
        }
    }

    val exoCallbacks = object : ExoPlayerController.Callbacks {
        override fun onFirstFrameRendered(sessionId: Long) {
            runOnMainImmediate { handleFirstFrameRendered(sessionId, ttffMs = 0L, rebufferCount = 0) }
        }

        override fun onFirstFrameRenderedWithMetrics(sessionId: Long, ttffMs: Long, rebufferCount: Int) {
            runOnMainImmediate { handleFirstFrameRendered(sessionId, ttffMs, rebufferCount) }
        }

        override fun onRebufferEvent(sessionId: Long) {
            runOnMainImmediate {
                if (sessionId != currentSessionId) return@runOnMainImmediate
                val url = activeSourceKeyForHealth()
                if (!url.isNullOrBlank()) {
                    sourceHealthTracker.recordRebuffer(url)
                }
            }
        }

        override fun onStreamError(sessionId: Long, reason: String) {
            runOnMainImmediate { handleSessionError(sessionId, reason) }
        }

        override fun onLoadingStateChanged(sessionId: Long, isLoading: Boolean) {
            runOnMainImmediate {
                if (sessionId != currentSessionId) return@runOnMainImmediate
                listener.onLoadingChanged(isLoading)
            }
        }
    }

    val webCallbacks = object : WebViewController.Callbacks {
        override fun onFirstFrameRendered(sessionId: Long) {
            runOnMainImmediate { handleFirstFrameRendered(sessionId, ttffMs = 0L, rebufferCount = 0) }
        }

        override fun onFirstFrameRenderedWithMetrics(sessionId: Long, ttffMs: Long) {
            runOnMainImmediate { handleFirstFrameRendered(sessionId, ttffMs, rebufferCount = 0) }
        }

        override fun onStreamError(sessionId: Long, reason: String) {
            runOnMainImmediate { handleSessionError(sessionId, reason) }
        }

        override fun onLoadingStateChanged(sessionId: Long, isLoading: Boolean) {
            runOnMainImmediate {
                if (sessionId != currentSessionId) return@runOnMainImmediate
                listener.onLoadingChanged(isLoading)
            }
        }

        override fun onScriptEvaluated(sessionId: Long, scriptName: String?, rawMode: Boolean) {
            runOnMainImmediate {
                if (sessionId != currentSessionId) return@runOnMainImmediate
                if (rawMode) listener.onOsdNotice("已进入原始网页模式")
            }
        }

        override fun onStreamUrlSniffed(sessionId: Long, streamUrl: String, headers: Map<String, String>) {
            runOnMainImmediate { handleStreamUrlSniffed(sessionId, streamUrl, headers) }
        }
    }

    val exoController: ExoPlayerController = ExoPlayerController(context, playerView, exoCallbacks)
    val webController: WebViewController = WebViewController(webView, repository, webCallbacks).apply {
        val eff = getEffectiveYouTubeQuality()
        setYouTubeQuality(eff.ytQuality, isExplicit = youtubeQualityPref != YouTubeStreamResolver.YouTubeQualityPref.AUTO)
    }

    fun playChannel(channel: Channel, preferredSourceIndex: Int = 0) {
        if (isReleased) return
        runOnMainImmediate {
            if (channel.sources.isEmpty()) {
                listener.onPlaybackError(channel, "当前频道没有可用播放线路")
                return@runOnMainImmediate
            }
            val safeIndex = preferredSourceIndex.coerceIn(0, channel.sources.lastIndex)
            val smartIndex = sourceHealthTracker.selectBestInitialIndex(channel.sources, safeIndex)
            currentChannel = channel.deepCopy()
            attemptedIndices.clear()
            pendingYoutubeKnownIsLiveHint = null
            pausedByFocusLoss = false
            userPaused = false
            lastSwitchRequestIndex = -1
            lastSwitchRequestTimeMs = 0L

            requestAudioFocus()
            prewarmDnsForChannel(channel)
            // Warm primary backup direct stream so failover happens with an open TLS socket
            val backupIdx = sourceHealthTracker.selectBestNextIndex(channel.sources, smartIndex, setOf(smartIndex))
            if (backupIdx != null) {
                val backupSrc = channel.sources[backupIdx]
                if (resolveEngine(backupSrc) == EngineType.EXO) {
                    exoController.prewarmSource(backupSrc.url, backupSrc.userAgent, backupSrc.referer)
                }
            }
            startSourceInternal(smartIndex)
        }
    }

    fun switchSource(sourceIndex: Int) {
        if (isReleased) return
        runOnMainImmediate {
            val channel = currentChannel ?: return@runOnMainImmediate
            if (sourceIndex !in channel.sources.indices) return@runOnMainImmediate
            val now = System.currentTimeMillis()
            // Ignore accidental duplicate taps on the exact same source within 250ms
            if (sourceIndex == lastSwitchRequestIndex &&
                sourceIndex == currentSourceIndex &&
                now - lastSwitchRequestTimeMs < SOURCE_SWITCH_DEDUP_MS
            ) {
                return@runOnMainImmediate
            }
            lastSwitchRequestIndex = sourceIndex
            lastSwitchRequestTimeMs = now

            attemptedIndices.clear()
            pausedByFocusLoss = false
            userPaused = false

            requestAudioFocus()
            startSourceInternal(sourceIndex)
            listener.onOsdNotice("已切换至线路 ${sourceIndex + 1}")
        }
    }

    /** Plays a chosen video from a YouTube playlist/channel videos list without replacing the saved channel. */
    fun playTemporaryYouTubeVideo(parentChannel: Channel, videoItem: YouTubeStreamResolver.YouTubeVideoItem) {
        if (isReleased) return
        runOnMainImmediate {
            val watchUrl = videoItem.watchUrl()
            val tempSource = StreamSource(
                url = watchUrl,
                engine = EngineType.WEB,
                label = videoItem.title.take(18).ifBlank { "YouTube 视频" }
            )
            currentChannel = parentChannel.copy(sources = mutableListOf(tempSource))
            attemptedIndices.clear()
            pausedByFocusLoss = false
            userPaused = false
            requestAudioFocus()
            startSourceInternal(0, knownIsLiveOverride = videoItem.isLive)
            listener.onOsdNotice("正在播放：${videoItem.title.take(20)}")
        }
    }

    fun getYouTubeQualityPref(): YouTubeStreamResolver.YouTubeQualityPref = youtubeQualityPref

    fun getEffectiveYouTubeQuality(): YouTubeStreamResolver.YouTubeQualityPref =
        YouTubeStreamResolver.YouTubeQualityPref.resolveEffective(youtubeQualityPref, isTvDeviceFlag)

    fun getShortYouTubeQualityLabel(): String {
        val eff = getEffectiveYouTubeQuality()
        return if (youtubeQualityPref == YouTubeStreamResolver.YouTubeQualityPref.AUTO) {
            "自动(${eff.shortLabel})"
        } else {
            eff.shortLabel
        }
    }

    fun setYouTubeQualityPref(pref: YouTubeStreamResolver.YouTubeQualityPref): String {
        if (isReleased) return ""
        youtubeQualityPref = pref
        prefs.edit().putString(KEY_YOUTUBE_QUALITY_PREF, pref.key).apply()
        val eff = getEffectiveYouTubeQuality()
        val explicit = pref != YouTubeStreamResolver.YouTubeQualityPref.AUTO
        webController.setYouTubeQuality(eff.ytQuality, explicit)
        val activeUrl = activeTakeoverWebUrl
            ?: currentChannel?.sources?.getOrNull(currentSourceIndex)?.url.orEmpty()
        if (YouTubeStreamResolver.isYouTubeUrl(activeUrl) || activeUrl.contains("googlevideo.com", true)) {
            youtubeResolver.invalidateCachesAndCooldown()
            exoController.setMaxVideoHeightOverride(eff.maxHeight)
        }
        return if (pref == YouTubeStreamResolver.YouTubeQualityPref.AUTO) {
            "YouTube 画质：自动 (${eff.shortLabel})"
        } else {
            "YouTube 画质：${eff.displayLabel}"
        }
    }

    fun isActiveChannelYouTube(): Boolean {
        val url = activeTakeoverWebUrl
            ?: currentChannel?.sources?.getOrNull(currentSourceIndex)?.url.orEmpty()
        return YouTubeStreamResolver.isYouTubeUrl(url) || url.contains("googlevideo.com", true)
    }

    fun getSourceHealthLabel(rawUrl: String): String = sourceHealthTracker.formatHealthLabel(rawUrl)

    fun resetSourceHealth() {
        sourceHealthTracker.clear()
        blacklistedSniffUrlsByPage.clear()
        sniffedStreamCache.clear()
    }

    /**
     * Predictive background prewarming for previous/next channels after the active frame settles.
     * Pre-resolves DNS, opens warm HTTP/2 connections for direct HLS streams, and warms YouTube cache.
     */
    fun prewarmAdjacentChannels(channels: List<Channel>, activeIndex: Int) {
        if (isReleased || channels.size <= 1) return
        val safeIdx = activeIndex.coerceIn(0, channels.lastIndex)
        val neighborIndices = listOf(
            (safeIdx + 1) % channels.size,
            (safeIdx - 1 + channels.size) % channels.size,
            (safeIdx + 2) % channels.size
        ).distinct().filter { it != safeIdx }
        val neighbors = neighborIndices.mapNotNull { channels.getOrNull(it)?.deepCopy() }
        if (neighbors.isEmpty()) return

        prewarmAdjacentJob?.cancel()
        prewarmAdjacentJob = scope.launch {
            var warmedYoutubeCount = 0
            for (ch in neighbors) {
                if (isReleased) return@launch
                prewarmDnsForChannel(ch)
                if (ch.sources.isEmpty()) continue
                val bestIdx = sourceHealthTracker.selectBestInitialIndex(ch.sources, 0)
                val bestSrc = ch.sources.getOrNull(bestIdx) ?: continue
                if (sourceHealthTracker.isInCooldown(bestSrc.url)) continue

                when (resolveEngine(bestSrc)) {
                    EngineType.EXO, EngineType.AUTO -> {
                        exoController.prewarmSource(bestSrc.url, bestSrc.userAgent, bestSrc.referer)
                    }
                    EngineType.WEB -> {
                        // Only prewarm up to 1 adjacent direct videoId YouTube channel so multi-MB
                        // /streams or /videos HTML fetches never compete with active playback or trigger OOM/429.
                        if (warmedYoutubeCount < 1 &&
                            YouTubeStreamResolver.isYouTubeUrl(bestSrc.url) &&
                            YouTubeStreamResolver.extractDirectVideoId(bestSrc.url) != null &&
                            youtubeResolver.getCached(bestSrc.url) == null &&
                            !youtubeResolver.isInnerTubeCoolingDown()
                        ) {
                            warmedYoutubeCount += 1
                            youtubeResolver.prewarm(bestSrc.url)
                        }
                    }
                }
            }
        }
    }

    fun stopAll() {
        currentSessionId = sessionCounter.incrementAndGet()
        youtubeResolveJob?.cancel()
        youtubeResolveJob = null
        prewarmAdjacentJob?.cancel()
        prewarmAdjacentJob = null
        if (isReleased) return
        runOnMainImmediate {
            currentChannel = null
            attemptedIndices.clear()
            clearTakeoverState()
            pausedByFocusLoss = false
            silenceAndStopBothEngines(pauseWebEngine = true, clearWebBlank = true, preserveExoSurface = false)
            abandonAudioFocus()
            listener.onLoadingChanged(false)
        }
    }

    fun release() {
        if (isReleased) return
        isReleased = true
        currentSessionId = sessionCounter.incrementAndGet()
        youtubeResolveJob?.cancel()
        youtubeResolveJob = null
        prewarmAdjacentJob?.cancel()
        prewarmAdjacentJob = null
        mainHandler.removeCallbacksAndMessages(null)
        abandonAudioFocus()
        scope.cancel()
        exoController.release()
        webController.destroy()
    }

    fun getCurrentChannel(): Channel? = currentChannel?.deepCopy()

    fun getCurrentSourceIndex(): Int = currentSourceIndex

    fun getCurrentEngineType(): EngineType = currentEngineType

    /**
     * Returns the currently active direct stream (including resolved YouTube HLS or sniffed web streams
     * with their exact User-Agent/Referer headers) so DVR recording starts immediately without re-sniffing.
     */
    fun getActivePlayableStreamForRecording(): StreamSource? {
        val sniffed = activeTakeoverSniffedUrl?.takeIf { it.isNotBlank() }
        if (sniffed != null) {
            val ua = activeTakeoverHeaders.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value.orEmpty()
            val ref = activeTakeoverHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty()
            return StreamSource(
                url = sniffed,
                engine = EngineType.EXO,
                userAgent = ua,
                referer = ref,
                label = "当前直连"
            )
        }
        return currentChannel?.sources?.getOrNull(currentSourceIndex)
    }

    /**
     * Plays a saved DVR recording (single file or stitched multi-part URIs) directly in ExoPlayer.
     * Does not disturb any ongoing background recording.
     */
    fun playLocalRecording(uris: List<Uri>, mimeType: String?) {
        if (isReleased) return
        runOnMainImmediate {
            if (isReleased || uris.isEmpty()) return@runOnMainImmediate
            val sessionId = sessionCounter.incrementAndGet()
            currentSessionId = sessionId
            currentChannel = null
            currentSourceIndex = 0
            attemptedIndices.clear()
            clearTakeoverState()
            pausedByFocusLoss = false
            userPaused = false
            currentEngineType = EngineType.EXO
            requestAudioFocus()
            silenceAndStopBothEngines(pauseWebEngine = true, clearWebBlank = true, preserveExoSurface = false)
            exoController.setVolume(if (userMuted) 0f else 1.0f)
            exoController.playLocalUris(sessionId, uris, mimeType)
            listener.onLoadingChanged(true)
        }
    }

    fun setMuted(muted: Boolean) {
        if (isReleased) return
        userMuted = muted
        runOnMainImmediate {
            if (isReleased) return@runOnMainImmediate
            exoController.setMuted(muted)
            webController.setMuted(muted)
        }
    }

    fun isMuted(): Boolean = userMuted

    fun cycleResizeMode(): String {
        if (isReleased) return ""
        val label = exoController.cycleResizeMode()
        webController.setVideoObjectFit(exoController.getCurrentObjectFitCss())
        return label
    }

    fun setResizeModeIndex(index: Int): String {
        if (isReleased) return ""
        val label = exoController.setResizeModeIndex(index)
        webController.setVideoObjectFit(exoController.getCurrentObjectFitCss())
        return label
    }

    fun getResizeModeIndex(): Int = exoController.getResizeModeIndex()

    fun isUserPaused(): Boolean = userPaused

    /**
     * Toggles user-initiated pause/resume cleanly across both ExoPlayer and WebView/YouTube.
     * Returns true if playback is now paused, false if resumed.
     */
    fun toggleUserPlayPause(): Boolean {
        if (isReleased) return userPaused
        val nextPaused = !userPaused
        userPaused = nextPaused
        runOnMainImmediate {
            if (isReleased) return@runOnMainImmediate
            when (currentEngineType) {
                EngineType.EXO, EngineType.AUTO -> {
                    if (nextPaused) exoController.pause() else exoController.resume()
                }
                EngineType.WEB -> {
                    webController.setPaused(nextPaused)
                }
            }
        }
        return nextPaused
    }

    fun onHostResume() {
        if (isReleased) return
        runOnMainImmediate {
            if (!isReleased && currentChannel != null && !userPaused) {
                resumeActiveEngine()
            }
        }
    }

    fun onHostStop() {
        if (isReleased) return
        runOnMainImmediate {
            if (!isReleased) {
                muteOrPauseActiveEngine(pause = true, muted = userMuted)
            }
        }
    }

    fun refreshWebLayout() {
        if (isReleased) return
        webController.refreshVideoLayout()
    }

    fun getDecoderModeLabel(): String = exoController.getDecoderModeLabel()

    fun getShortDecoderLabel(): String = exoController.getShortDecoderLabel()

    fun cycleWebRenderMode(): String = webController.cycleWebRenderMode()

    fun getWebRenderModeLabel(): String = webController.getWebRenderModeLabel()

    fun getShortWebRenderModeLabel(): String = webController.getShortWebRenderModeLabel()

    fun isAutoNativeTakeoverEnabled(): Boolean = autoNativeTakeoverEnabled

    fun getAutoNativeTakeoverLabel(): String = if (autoNativeTakeoverEnabled) "网页抓流硬解：开" else "网页抓流硬解：关"

    fun getShortAutoNativeTakeoverLabel(): String = if (autoNativeTakeoverEnabled) "抓流：开" else "抓流：关"

    fun toggleAutoNativeTakeover(): String {
        autoNativeTakeoverEnabled = !autoNativeTakeoverEnabled
        prefs.edit().putBoolean(KEY_AUTO_NATIVE_TAKEOVER, autoNativeTakeoverEnabled).apply()
        val label = getAutoNativeTakeoverLabel()
        runOnMainImmediate {
            if (!autoNativeTakeoverEnabled) {
                webController.setSniffingEnabled(false)
            } else if (currentEngineType == EngineType.WEB && !webController.isRawMode) {
                webController.setSniffingEnabled(true)
            }
        }
        return label
    }

    private fun startSourceInternal(
        sourceIndex: Int,
        skipSniffCache: Boolean = false,
        knownIsLiveOverride: Boolean? = null
    ) {
        val channel = currentChannel ?: return
        val source = channel.sources.getOrNull(sourceIndex) ?: return

        clearTakeoverState()
        pendingYoutubeKnownIsLiveHint = knownIsLiveOverride

        val sessionId = sessionCounter.incrementAndGet()
        currentSessionId = sessionId
        currentSourceIndex = sourceIndex
        attemptedIndices.add(sourceIndex)

        val resolvedEngine = resolveEngine(source)
        val cached = if (resolvedEngine == EngineType.WEB && autoNativeTakeoverEnabled && !skipSniffCache && !webController.isRawMode) {
            getValidCachedSniff(source.url)
        } else {
            null
        }

        if (cached != null) {
            activeTakeoverWebSourceIndex = sourceIndex
            activeTakeoverWebUrl = source.url
            activeTakeoverSniffedUrl = cached.streamUrl
            activeTakeoverHeaders = cached.headers
            currentEngineType = EngineType.EXO

            silenceAndStopBothEngines(pauseWebEngine = true, clearWebBlank = true, preserveExoSurface = true)
            listener.onEngineChanged(channel, sourceIndex, EngineType.EXO)
            listener.onLoadingChanged(true)
            exoController.setVolume(if (pausedByFocusLoss || userMuted) 0f else 1.0f)
            exoController.play(
                sessionId = sessionId,
                source = StreamSource(
                    url = cached.streamUrl,
                    engine = EngineType.EXO,
                    userAgent = cached.headers["User-Agent"].orEmpty(),
                    referer = cached.headers["Referer"].orEmpty(),
                    label = source.label
                ),
                extraHeaders = cached.headers
            )
            return
        }

        val pauseWebForNext = resolvedEngine != EngineType.WEB
        val clearBlankForNext = resolvedEngine != EngineType.WEB
        val preserveExoSurface = resolvedEngine == EngineType.EXO || resolvedEngine == EngineType.AUTO
        currentEngineType = resolvedEngine
        silenceAndStopBothEngines(
            pauseWebEngine = pauseWebForNext,
            clearWebBlank = clearBlankForNext,
            preserveExoSurface = preserveExoSurface
        )

        val isYtSource = YouTubeStreamResolver.isYouTubeUrl(source.url) ||
            source.url.contains("googlevideo.com", ignoreCase = true)
        if (isYtSource) {
            val eff = getEffectiveYouTubeQuality()
            val explicit = youtubeQualityPref != YouTubeStreamResolver.YouTubeQualityPref.AUTO
            exoController.setMaxVideoHeightOverride(eff.maxHeight)
            webController.setYouTubeQuality(eff.ytQuality, explicit)
        } else {
            exoController.setMaxVideoHeightOverride(null)
        }

        listener.onEngineChanged(channel, sourceIndex, resolvedEngine)
        listener.onLoadingChanged(true)

        when (resolvedEngine) {
            EngineType.EXO, EngineType.AUTO -> {
                exoController.setVolume(if (pausedByFocusLoss || userMuted) 0f else 1.0f)
                exoController.play(sessionId, source)
            }
            EngineType.WEB -> {
                if (YouTubeStreamResolver.isYouTubeUrl(source.url) &&
                    !webController.isRawMode &&
                    !skipSniffCache
                ) {
                    val hasYtAuth = webController.hasYouTubeLoginCookie()
                    // Synchronous zero-hop path when prewarmed or previously resolved
                    val cachedYt = youtubeResolver.getCached(source.url)
                    if (cachedYt != null) {
                        applyResolvedYouTube(sessionId, channel, sourceIndex, source, cachedYt)
                        return
                    }
                    listener.onOsdNotice(if (hasYtAuth) "正在解析 YouTube 高清直播流…" else "正在解析 YouTube 高清直连…")
                    val effHeight = getEffectiveYouTubeQuality().maxHeight
                    val liveHint = pendingYoutubeKnownIsLiveHint
                    youtubeResolveJob = scope.launch {
                        // Always try InnerTube native HLS/adaptive/MP4 resolution (ANDROID_VR / IOS / VISIONOS / etc.).
                        // Anonymous cookies are never sent to native clients (shouldSendCookiesToClient), and
                        // cooling-down clients are skipped in 0ms without blocking WebView fallback.
                        var resolved = try {
                            var candidate = youtubeResolver.resolve(
                                source.url,
                                maxHeight = effHeight,
                                skipInnerTube = false,
                                knownIsLive = liveHint
                            )
                            // If a non-live YouTube author list/playlist URL failed direct resolution, fetch its video list
                            // (HTML + RSS + NewPipeExtractor) and resolve the latest/most recent video directly.
                            // For /streams and /live URLs, resolveChannelVideo already searched /streams + /live HTML + NewPipe,
                            // so check only the cached playlist here instead of re-downloading multi-MB HTML twice.
                            val normSourcePath = YouTubeStreamResolver.normalizeYouTubeUrl(source.url)
                                .substringBefore('?').substringBefore('#').trimEnd('/')
                            val isStrictLiveUrl = normSourcePath.endsWith("/live", ignoreCase = true) ||
                                normSourcePath.endsWith("/streams", ignoreCase = true)
                            if (candidate == null && YouTubeStreamResolver.isYouTubePlaylistOrVideosUrl(source.url)) {
                                val listInfo = if (isStrictLiveUrl) {
                                    youtubeResolver.getCachedPlaylist(source.url)
                                } else {
                                    youtubeResolver.getCachedPlaylist(source.url) ?: runCatching {
                                        youtubeResolver.fetchVideoList(source.url, maxItems = 20)
                                    }.getOrNull()
                                }
                                val targetVideo = if (isStrictLiveUrl) {
                                    listInfo?.videos?.firstOrNull { it.isLive }
                                } else {
                                    listInfo?.videos?.firstOrNull()
                                }
                                if (targetVideo != null) {
                                    candidate = youtubeResolver.resolve(
                                        targetVideo.watchUrl(),
                                        maxHeight = effHeight,
                                        skipInnerTube = false,
                                        knownIsLive = targetVideo.isLive
                                    )
                                }
                            }
                            candidate
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                        runOnMainImmediate {
                            if (isReleased || sessionId != currentSessionId) return@runOnMainImmediate
                            val activeCh = currentChannel ?: return@runOnMainImmediate
                            if (resolved == null) {
                                // Channels whose YouTube /live is offline/empty (e.g. CBS News, Cartoon Network,
                                // Nickelodeon, Moonbug Kids) immediately use their verified direct HLS fallback.
                                if (tryStartDirectHlsFallback(activeCh, sourceIndex, source.url, sessionId)) {
                                    return@runOnMainImmediate
                                }
                                pendingYoutubeSourceIndex = sourceIndex
                                pendingYoutubeFallbackQueue.clear()
                                val normalized = YouTubeStreamResolver.normalizeYouTubeUrl(source.url)
                                val pathOnly = normalized.substringBefore('?').substringBefore('#').trimEnd('/')
                                val effectiveWebFallbackBase = if (pathOnly.endsWith("/playlists", ignoreCase = true)) {
                                    "${YouTubeStreamResolver.stripChannelTabTail(pathOnly)}/videos"
                                } else {
                                    normalized
                                }
                                val mobileCandidate = effectiveWebFallbackBase.replace(
                                    Regex("""^https?://(?:www\.)?youtube\.com/""", RegexOption.IGNORE_CASE),
                                    "https://m.youtube.com/"
                                )
                                val wantsStrictLive = pathOnly.endsWith("/live", ignoreCase = true) ||
                                    pathOnly.endsWith("/streams", ignoreCase = true)
                                val startOnMobile = !source.url.contains("://m.youtube.com/", ignoreCase = true) &&
                                    mobileCandidate != source.url
                                YouTubeStreamResolver.buildChannelFallbackUrls(source.url)
                                    .filterNot { wantsStrictLive && it.substringBefore('?').trimEnd('/').endsWith("/videos", ignoreCase = true) }
                                    .distinct()
                                    .forEach { fallbackUrl ->
                                        val fbMobile = fallbackUrl.replace(
                                            Regex("""^https?://(?:www\.)?youtube\.com/""", RegexOption.IGNORE_CASE),
                                            "https://m.youtube.com/"
                                        )
                                        pendingYoutubeFallbackQueue.addLast(
                                            YouTubeFallbackStage.MobileWatch(fbMobile, source)
                                        )
                                    }
                                if (startOnMobile) {
                                    pendingYoutubeFallbackQueue.addLast(
                                        YouTubeFallbackStage.DesktopWatch(effectiveWebFallbackBase, source)
                                    )
                                }
                                val ignored = blacklistedSniffUrlsByPage[source.url]?.toSet().orEmpty()
                                val initialSource = if (startOnMobile || effectiveWebFallbackBase != normalized) {
                                    source.copy(url = mobileCandidate, referer = "")
                                } else {
                                    source
                                }
                                val uaMode = if (initialSource.url.contains("://m.youtube.com/", ignoreCase = true)) {
                                    WebViewController.UserAgentMode.MOBILE
                                } else {
                                    WebViewController.UserAgentMode.DESKTOP
                                }
                                webController.load(
                                    sessionId = sessionId,
                                    source = initialSource,
                                    enableStreamSniffing = false,
                                    ignoredUrls = ignored,
                                    preferredUaMode = uaMode
                                )
                                return@runOnMainImmediate
                            }
                            applyResolvedYouTube(sessionId, activeCh, sourceIndex, source, resolved)
                        }
                    }
                    return
                }
                val ignored = blacklistedSniffUrlsByPage[source.url]?.toSet().orEmpty()
                webController.load(
                    sessionId = sessionId,
                    source = source,
                    enableStreamSniffing = autoNativeTakeoverEnabled && !webController.isRawMode,
                    ignoredUrls = ignored,
                    preferredUaMode = if (source.url.contains("://m.youtube.com/", ignoreCase = true)) {
                        WebViewController.UserAgentMode.MOBILE
                    } else {
                        WebViewController.UserAgentMode.DESKTOP
                    }
                )
            }
        }
    }

    private fun applyResolvedYouTube(
        sessionId: Long,
        activeCh: Channel,
        sourceIndex: Int,
        source: StreamSource,
        resolved: YouTubeStreamResolver.ResolvedYouTube
    ) {
        // Single-WebView fallback when native InnerTube/NewPipe stream isn't available:
        // 1) Privacy-enhanced youtube-nocookie.com/embed (ad-light, detects Error 150/101/153 fast)
        // 2) First-party www.youtube.com/embed (preserves signed-in cookies)
        // 3) Mobile m.youtube.com/watch with aligned real-device mobile UA
        // 4) Desktop www.youtube.com/watch?v=...&app=desktop (last resort)
        pendingYoutubeSourceIndex = sourceIndex
        pendingYoutubeFallbackQueue.clear()
        val noCookieEmbedHtml = YouTubeStreamResolver.buildEmbedHtmlWrapper(resolved.videoId, useNoCookie = true)
        if (noCookieEmbedHtml.isNotBlank()) {
            pendingYoutubeFallbackQueue.addLast(
                YouTubeFallbackStage.EmbedHtml(resolved.videoId, noCookieEmbedHtml, source, useNoCookie = true)
            )
        }
        val firstPartyEmbedHtml = YouTubeStreamResolver.buildEmbedHtmlWrapper(resolved.videoId, useNoCookie = false)
        if (firstPartyEmbedHtml.isNotBlank()) {
            pendingYoutubeFallbackQueue.addLast(
                YouTubeFallbackStage.EmbedHtml(resolved.videoId, firstPartyEmbedHtml, source, useNoCookie = false)
            )
        }
        pendingYoutubeFallbackQueue.addLast(
            YouTubeFallbackStage.MobileWatch(resolved.mobileWatchUrl, source)
        )
        pendingYoutubeFallbackQueue.addLast(
            YouTubeFallbackStage.DesktopWatch(resolved.watchUrl, source)
        )

        val primaryHeaders = LinkedHashMap<String, String>().apply {
            if (resolved.hlsExtraHeaders.isNotEmpty()) {
                putAll(resolved.hlsExtraHeaders)
            } else {
                put(
                    "User-Agent",
                    resolved.hlsUserAgent?.takeIf { it.isNotBlank() } ?: ExoPlayerController.DEFAULT_BROWSER_UA
                )
            }
        }

        if (!resolved.hlsManifestUrl.isNullOrBlank()) {
            activeTakeoverWebSourceIndex = sourceIndex
            activeTakeoverWebUrl = source.url
            activeTakeoverSniffedUrl = resolved.hlsManifestUrl
            activeTakeoverHeaders = primaryHeaders
            currentEngineType = EngineType.EXO
            silenceAndStopBothEngines(pauseWebEngine = true, clearWebBlank = true, preserveExoSurface = true)
            listener.onEngineChanged(activeCh, sourceIndex, EngineType.EXO)
            listener.onLoadingChanged(true)
            val clientTag = resolved.resolvedClientName.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            listener.onOsdNotice("已转原生高清直连$clientTag")
            exoController.setVolume(if (pausedByFocusLoss || userMuted) 0f else 1.0f)
            exoController.play(
                sessionId = sessionId,
                source = StreamSource(
                    url = resolved.hlsManifestUrl,
                    engine = EngineType.EXO,
                    userAgent = primaryHeaders["User-Agent"].orEmpty(),
                    referer = primaryHeaders["Referer"].orEmpty(),
                    label = source.label
                ),
                extraHeaders = primaryHeaders
            )
        } else if (!resolved.dashManifestUrl.isNullOrBlank()) {
            if (!resolved.fallbackProgressiveUrl.isNullOrBlank()) {
                pendingYoutubeFallbackQueue.addFirst(
                    YouTubeFallbackStage.NativeProgressive(
                        streamUrl = resolved.fallbackProgressiveUrl,
                        headers = primaryHeaders,
                        source = source,
                        clientName = resolved.resolvedClientName
                    )
                )
            }
            activeTakeoverWebSourceIndex = sourceIndex
            activeTakeoverWebUrl = source.url
            activeTakeoverSniffedUrl = resolved.dashManifestUrl
            activeTakeoverHeaders = primaryHeaders
            currentEngineType = EngineType.EXO
            silenceAndStopBothEngines(pauseWebEngine = true, clearWebBlank = true, preserveExoSurface = true)
            listener.onEngineChanged(activeCh, sourceIndex, EngineType.EXO)
            listener.onLoadingChanged(true)
            val clientTag = resolved.resolvedClientName.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            listener.onOsdNotice("已转原生 DASH 直连$clientTag")
            exoController.setVolume(if (pausedByFocusLoss || userMuted) 0f else 1.0f)
            exoController.play(
                sessionId = sessionId,
                source = StreamSource(
                    url = resolved.dashManifestUrl,
                    engine = EngineType.EXO,
                    userAgent = primaryHeaders["User-Agent"].orEmpty(),
                    referer = primaryHeaders["Referer"].orEmpty(),
                    label = source.label
                ),
                extraHeaders = primaryHeaders
            )
        } else if (!resolved.adaptiveVideoUrl.isNullOrBlank() && !resolved.adaptiveAudioUrl.isNullOrBlank()) {
            // SmartTube-style dual-stream native playback (MergingMediaSource: H.264/VP9 video + AAC/Opus audio)
            if (!resolved.fallbackProgressiveUrl.isNullOrBlank()) {
                pendingYoutubeFallbackQueue.addFirst(
                    YouTubeFallbackStage.NativeProgressive(
                        streamUrl = resolved.fallbackProgressiveUrl,
                        headers = primaryHeaders,
                        source = source,
                        clientName = resolved.resolvedClientName
                    )
                )
            }
            activeTakeoverWebSourceIndex = sourceIndex
            activeTakeoverWebUrl = source.url
            activeTakeoverSniffedUrl = resolved.adaptiveVideoUrl
            activeTakeoverHeaders = primaryHeaders
            currentEngineType = EngineType.EXO
            silenceAndStopBothEngines(pauseWebEngine = true, clearWebBlank = true, preserveExoSurface = true)
            listener.onEngineChanged(activeCh, sourceIndex, EngineType.EXO)
            listener.onLoadingChanged(true)
            val qTag = if (resolved.adaptiveVideoHeight > 0) " ${resolved.adaptiveVideoHeight}p" else ""
            val clientTag = resolved.resolvedClientName.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            listener.onOsdNotice("已转原生直连$qTag$clientTag")
            exoController.setVolume(if (pausedByFocusLoss || userMuted) 0f else 1.0f)
            exoController.play(
                sessionId = sessionId,
                source = StreamSource(
                    url = resolved.adaptiveVideoUrl,
                    engine = EngineType.EXO,
                    userAgent = primaryHeaders["User-Agent"].orEmpty(),
                    referer = primaryHeaders["Referer"].orEmpty(),
                    label = source.label
                ),
                extraHeaders = primaryHeaders,
                companionAudioUrl = resolved.adaptiveAudioUrl
            )
        } else if (!resolved.fallbackProgressiveUrl.isNullOrBlank()) {
            activeTakeoverWebSourceIndex = sourceIndex
            activeTakeoverWebUrl = source.url
            activeTakeoverSniffedUrl = resolved.fallbackProgressiveUrl
            activeTakeoverHeaders = primaryHeaders
            currentEngineType = EngineType.EXO
            silenceAndStopBothEngines(pauseWebEngine = true, clearWebBlank = true, preserveExoSurface = true)
            listener.onEngineChanged(activeCh, sourceIndex, EngineType.EXO)
            listener.onLoadingChanged(true)
            val clientTag = resolved.resolvedClientName.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            listener.onOsdNotice("已转原生兼容直连$clientTag")
            exoController.setVolume(if (pausedByFocusLoss || userMuted) 0f else 1.0f)
            exoController.play(
                sessionId = sessionId,
                source = StreamSource(
                    url = resolved.fallbackProgressiveUrl,
                    engine = EngineType.EXO,
                    userAgent = primaryHeaders["User-Agent"].orEmpty(),
                    referer = primaryHeaders["Referer"].orEmpty(),
                    label = source.label
                ),
                extraHeaders = primaryHeaders
            )
        } else {
            // If InnerTube/NewPipe produced no playable stream AND we have a verified official direct HLS fallback, use it immediately!
            if (tryStartDirectHlsFallback(activeCh, sourceIndex, source.url, sessionId)) {
                return
            }
            // Do NOT flag lastYoutubeRestrictedReason from anonymous InnerTube alone; only set it if WebView hits a login/bot wall.
            lastYoutubeRestrictedReason = false
            startNextYouTubeFallbackStage(sessionId, showNotice = false)
        }
    }

    private fun startNextYouTubeFallbackStage(targetSessionId: Long, showNotice: Boolean): Boolean {
        val next = pendingYoutubeFallbackQueue.removeFirstOrNull() ?: return false
        currentSessionId = targetSessionId
        listener.onLoadingChanged(true)
        when (next) {
            is YouTubeFallbackStage.NativeProgressive -> {
                val activeCh = currentChannel
                val sourceIdx = pendingYoutubeSourceIndex ?: currentSourceIndex
                currentEngineType = EngineType.EXO
                activeTakeoverWebSourceIndex = sourceIdx
                activeTakeoverWebUrl = next.source.url
                activeTakeoverSniffedUrl = next.streamUrl
                activeTakeoverHeaders = next.headers
                if (activeCh != null) {
                    listener.onEngineChanged(activeCh, sourceIdx, EngineType.EXO)
                }
                if (showNotice) {
                    val clientTag = next.clientName.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                    listener.onOsdNotice("切换原生兼容流$clientTag")
                }
                exoController.setVolume(if (pausedByFocusLoss || userMuted) 0f else 1.0f)
                exoController.play(
                    sessionId = targetSessionId,
                    source = StreamSource(
                        url = next.streamUrl,
                        engine = EngineType.EXO,
                        userAgent = next.headers["User-Agent"].orEmpty(),
                        referer = next.headers["Referer"].orEmpty(),
                        label = next.source.label
                    ),
                    extraHeaders = next.headers
                )
            }
            is YouTubeFallbackStage.EmbedHtml -> {
                if (webController.isRenderProcessDead) {
                    return startNextYouTubeFallbackStage(targetSessionId, showNotice)
                }
                currentEngineType = EngineType.WEB
                val label = if (next.useNoCookie) "尝试无痕嵌入播放" else "尝试内嵌播放器播放"
                if (showNotice) listener.onOsdNotice(label)
                val embedUrl = if (next.useNoCookie) {
                    YouTubeStreamResolver.buildEmbedUrl(next.videoId)
                } else {
                    "https://www.youtube.com/embed/${next.videoId}?autoplay=1&playsinline=1&rel=0"
                }
                webController.loadHtmlWithBaseUrl(
                    sessionId = targetSessionId,
                    baseUrl = "https://www.youtube.com/",
                    html = next.html,
                    source = next.source.copy(url = embedUrl),
                    preferredUaMode = WebViewController.UserAgentMode.MOBILE
                )
            }
            is YouTubeFallbackStage.MobileWatch -> {
                if (webController.isRenderProcessDead) {
                    return startNextYouTubeFallbackStage(targetSessionId, showNotice)
                }
                currentEngineType = EngineType.WEB
                if (showNotice) listener.onOsdNotice("切换移动版 YouTube 播放")
                webController.load(
                    sessionId = targetSessionId,
                    source = next.source.copy(url = next.mobileWatchUrl, referer = ""),
                    enableStreamSniffing = false,
                    ignoredUrls = emptySet(),
                    preferredUaMode = WebViewController.UserAgentMode.MOBILE
                )
            }
            is YouTubeFallbackStage.DesktopWatch -> {
                if (webController.isRenderProcessDead) {
                    return false
                }
                currentEngineType = EngineType.WEB
                if (showNotice) listener.onOsdNotice("切换 YouTube 桌面标准播放模式")
                val desktopUrl = when {
                    next.watchUrl.contains("app=desktop", ignoreCase = true) -> next.watchUrl
                    next.watchUrl.contains('?') -> "${next.watchUrl}&app=desktop"
                    else -> "${next.watchUrl}?app=desktop"
                }
                webController.load(
                    sessionId = targetSessionId,
                    source = next.source.copy(url = desktopUrl, referer = ""),
                    enableStreamSniffing = false,
                    ignoredUrls = emptySet(),
                    preferredUaMode = WebViewController.UserAgentMode.DESKTOP
                )
            }
        }
        return true
    }

    /** Clears YouTube resolver cache/cooldowns after user signs in and reloads current channel. */
    fun notifyYouTubeAuthUpdated() {
        runOnMainImmediate {
            youtubeResolver.invalidateCachesAndCooldown()
            webController.flushCookies()
            val ch = currentChannel ?: return@runOnMainImmediate
            val src = ch.sources.getOrNull(currentSourceIndex) ?: return@runOnMainImmediate
            if (YouTubeStreamResolver.isYouTubeUrl(src.url)) {
                playChannel(ch, currentSourceIndex)
            }
        }
    }

    /** Opens Raw Web mode on m.youtube.com with aligned real-device Mobile Chrome UA for 1-tap login/unlock. */
    fun openYouTubeLoginMode() {
        runOnMainImmediate {
            youtubeResolver.invalidateCachesAndCooldown()
            webController.setRawMode(true, reloadCurrent = false)
            val sessionId = sessionCounter.incrementAndGet()
            currentSessionId = sessionId
            currentEngineType = EngineType.WEB
            silenceAndStopBothEngines(pauseWebEngine = false, clearWebBlank = false, preserveExoSurface = false)
            val targetUrl = currentChannel?.sources?.getOrNull(currentSourceIndex)?.url
                ?.takeIf { YouTubeStreamResolver.isYouTubeUrl(it) }
                ?.let { url ->
                    YouTubeStreamResolver.extractDirectVideoId(url)?.let { YouTubeStreamResolver.buildMobileWatchUrl(it) }
                        ?: "https://m.youtube.com/"
                } ?: "https://m.youtube.com/"
            webController.load(
                sessionId = sessionId,
                source = StreamSource(url = targetUrl, engine = EngineType.WEB, label = "YouTube 登录解锁"),
                enableStreamSniffing = false,
                ignoredUrls = emptySet(),
                preferredUaMode = WebViewController.UserAgentMode.MOBILE
            )
            listener.onOsdNotice("请在网页中完成登录或验证，完成后按返回键自动解锁")
        }
    }

    private fun handleStreamUrlSniffed(
        sessionId: Long,
        streamUrl: String,
        headers: Map<String, String>
    ) {
        if (sessionId != currentSessionId) return
        if (currentEngineType != EngineType.WEB || webController.isRawMode) return
        val channel = currentChannel ?: return
        val source = channel.sources.getOrNull(currentSourceIndex) ?: return

        val cleanUrl = streamUrl.trim()
        if (cleanUrl.isBlank()) return
        val blacklist = blacklistedSniffUrlsByPage[source.url]
        if (blacklist != null && blacklist.contains(cleanUrl)) return

        val nextSession = sessionCounter.incrementAndGet()
        currentSessionId = nextSession
        activeTakeoverWebSourceIndex = currentSourceIndex
        activeTakeoverWebUrl = source.url
        activeTakeoverSniffedUrl = cleanUrl
        activeTakeoverHeaders = LinkedHashMap(headers)
        currentEngineType = EngineType.EXO

        silenceAndStopBothEngines(pauseWebEngine = true, clearWebBlank = true, preserveExoSurface = true)
        listener.onEngineChanged(channel, currentSourceIndex, EngineType.EXO)
        listener.onLoadingChanged(true)
        listener.onOsdNotice(OSD_NATIVE_TAKEOVER_NOTICE)

        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value.orEmpty()
        val ref = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty()
        exoController.setVolume(if (pausedByFocusLoss || userMuted) 0f else 1.0f)
        exoController.play(
            sessionId = nextSession,
            source = StreamSource(
                url = cleanUrl,
                engine = EngineType.EXO,
                userAgent = ua,
                referer = ref,
                label = source.label
            ),
            extraHeaders = headers
        )
    }

    private fun handleFirstFrameRendered(sessionId: Long, ttffMs: Long, rebufferCount: Int) {
        if (isReleased || sessionId != currentSessionId) return
        val channel = currentChannel ?: return

        // Record live TTFF and jitter stats for smart scheduling on future zaps
        activeSourceKeyForHealth()?.let { key ->
            if (ttffMs > 0L) {
                sourceHealthTracker.recordSuccess(key, ttffMs, rebufferCount)
            }
        }

        // Persist working sniffed stream in fast cache for instant zapping back to this channel
        val takeoverWebUrl = activeTakeoverWebUrl
        val takeoverSniffUrl = activeTakeoverSniffedUrl
        if (!takeoverWebUrl.isNullOrBlank() && !takeoverSniffUrl.isNullOrBlank()) {
            sniffedStreamCache[takeoverWebUrl] = CachedSniffedStream(
                streamUrl = takeoverSniffUrl,
                headers = activeTakeoverHeaders,
                expiresAtMs = System.currentTimeMillis() + SNIFF_CACHE_TTL_MS
            )
        }

        val oldIndex = currentSourceIndex
        if (oldIndex > 0) {
            val workingSource = channel.sources.getOrNull(oldIndex)
            if (workingSource != null) {
                val reordered = channel.sources.map { it.copy() }.toMutableList()
                reordered.add(0, reordered.removeAt(oldIndex))
                val updatedChannel = channel.copy(sources = reordered)
                currentChannel = updatedChannel
                currentSourceIndex = 0
                attemptedIndices.clear()
                attemptedIndices.add(0)
                if (activeTakeoverWebSourceIndex == oldIndex) {
                    activeTakeoverWebSourceIndex = 0
                }
                scope.launch {
                    runCatching { repository.promoteWorkingSource(updatedChannel.id, workingSource.url) }
                }
            }
        }
        val activeChannel = currentChannel ?: channel
        listener.onLoadingChanged(false)
        listener.onFirstFrameRendered(activeChannel, currentSourceIndex)
    }

    private fun handleSessionError(sessionId: Long, reason: String) {
        if (isReleased || sessionId != currentSessionId) return
        val channel = currentChannel ?: return

        // If native takeover failed, blacklist that sniffed URL and fall back cleanly to YouTube cascade or WEB page
        val fallbackWebIndex = activeTakeoverWebSourceIndex
        val failedWebUrl = activeTakeoverWebUrl
        val failedSniffUrl = activeTakeoverSniffedUrl
        if (fallbackWebIndex != null && !failedWebUrl.isNullOrBlank() && !failedSniffUrl.isNullOrBlank()) {
            val set = blacklistedSniffUrlsByPage.getOrPut(failedWebUrl) {
                Collections.newSetFromMap(ConcurrentHashMap())
            }
            set.add(failedSniffUrl)
            sniffedStreamCache.remove(failedWebUrl)
            // Evict dead cached YouTube googlevideo URLs immediately so subsequent zaps re-resolve fresh streams
            if (YouTubeStreamResolver.isYouTubeUrl(failedWebUrl)) {
                youtubeResolver.invalidateUrl(failedWebUrl)
            }
            // Keep YouTube multi-stage fallback queue alive if native HLS/adaptive stream failed
            if (YouTubeStreamResolver.isYouTubeUrl(failedWebUrl) && pendingYoutubeFallbackQueue.isNotEmpty()) {
                val nextIsNative = pendingYoutubeFallbackQueue.firstOrNull() is YouTubeFallbackStage.NativeProgressive
                if (nextIsNative) {
                    activeTakeoverWebSourceIndex = null
                    activeTakeoverWebUrl = null
                    activeTakeoverSniffedUrl = null
                    activeTakeoverHeaders = emptyMap()
                    silenceAndStopBothEngines(
                        pauseWebEngine = true,
                        clearWebBlank = true,
                        preserveExoSurface = true
                    )
                    if (startNextYouTubeFallbackStage(sessionCounter.incrementAndGet(), showNotice = true)) {
                        return
                    }
                } else {
                    if (tryStartDirectHlsFallback(channel, fallbackWebIndex, failedWebUrl, sessionCounter.incrementAndGet())) {
                        return
                    }
                    activeTakeoverWebSourceIndex = null
                    activeTakeoverWebUrl = null
                    activeTakeoverSniffedUrl = null
                    activeTakeoverHeaders = emptyMap()
                    silenceAndStopBothEngines(
                        pauseWebEngine = false,
                        clearWebBlank = false,
                        preserveExoSurface = false
                    )
                    listener.onEngineChanged(channel, fallbackWebIndex, EngineType.WEB)
                    if (startNextYouTubeFallbackStage(sessionCounter.incrementAndGet(), showNotice = true)) {
                        return
                    }
                }
            }
            clearTakeoverState()
            startSourceInternal(fallbackWebIndex, skipSniffCache = true)
            listener.onOsdNotice(OSD_SNIFF_FALLBACK_NOTICE)
            return
        }

        val currentUrl = channel.sources.getOrNull(currentSourceIndex)?.url.orEmpty()
        val isYtLoginWall = YouTubeStreamResolver.isExplicitLoginOrBotReason(reason)
        val isYtRestricted = isYtLoginWall ||
            reason.contains("受限") ||
            reason.contains("禁止嵌入") ||
            reason.contains("Error 150", ignoreCase = true) ||
            reason.contains("Error 152", ignoreCase = true) ||
            reason.contains("Error 153", ignoreCase = true)
        if (isYtLoginWall) {
            lastYoutubeRestrictedReason = true
        }

        // Advance through queued YouTube bypass stages (m.youtube -> first-party Embed -> nocookie Embed -> www.youtube) before giving up
        if (pendingYoutubeSourceIndex == currentSourceIndex &&
            currentEngineType == EngineType.WEB &&
            pendingYoutubeFallbackQueue.isNotEmpty()
        ) {
            if (isYtRestricted && activeTakeoverSniffedUrl == null &&
                tryStartDirectHlsFallback(channel, currentSourceIndex, currentUrl, sessionCounter.incrementAndGet())
            ) {
                return
            }
            if (startNextYouTubeFallbackStage(sessionCounter.incrementAndGet(), showNotice = true)) {
                return
            }
        }

        if (currentUrl.isNotBlank()) {
            val isSevere = reason.contains("404") || reason.contains("403") || reason.contains("失效")
            sourceHealthTracker.recordFailure(currentUrl, severe = isSevere)
        }

        val isYtFastFallback = isYtRestricted || reason.contains("超时")
        if (isYtFastFallback && currentEngineType == EngineType.WEB &&
            activeTakeoverSniffedUrl == null &&
            tryStartDirectHlsFallback(channel, currentSourceIndex, currentUrl, sessionCounter.incrementAndGet())
        ) {
            return
        }

        val nextIndex = sourceHealthTracker.selectBestNextIndex(channel.sources, currentSourceIndex, attemptedIndices)
        if (nextIndex != null) {
            startSourceInternal(nextIndex)
            listener.onOsdNotice("已自动切换至线路 ${nextIndex + 1}")
        } else if (currentEngineType == EngineType.WEB &&
            activeTakeoverSniffedUrl == null &&
            tryStartDirectHlsFallback(channel, currentSourceIndex, currentUrl, sessionCounter.incrementAndGet())
        ) {
            return
        } else {
            silenceAndStopBothEngines(preserveExoSurface = false)
            listener.onLoadingChanged(false)
            val finalReason = if (lastYoutubeRestrictedReason && YouTubeStreamResolver.isYouTubeUrl(currentUrl)) {
                "YouTube 需验证登录（当前网络受限）"
            } else {
                reason
            }
            listener.onPlaybackError(channel, finalReason)
        }
    }

    private fun activeSourceKeyForHealth(): String? {
        return activeTakeoverWebUrl?.takeIf { it.isNotBlank() }
            ?: currentChannel?.sources?.getOrNull(currentSourceIndex)?.url?.takeIf { it.isNotBlank() }
    }

    private fun tryStartDirectHlsFallback(
        channel: Channel,
        sourceIndex: Int,
        youtubeUrl: String,
        targetSessionId: Long
    ): Boolean {
        val fallback = findDirectHlsFallback(youtubeUrl) ?: return false
        currentSessionId = targetSessionId
        activeTakeoverWebSourceIndex = sourceIndex
        activeTakeoverWebUrl = youtubeUrl
        activeTakeoverSniffedUrl = fallback.url
        activeTakeoverHeaders = fallback.headers
        currentEngineType = EngineType.EXO
        silenceAndStopBothEngines(pauseWebEngine = true, clearWebBlank = true, preserveExoSurface = true)
        listener.onEngineChanged(channel, sourceIndex, EngineType.EXO)
        listener.onLoadingChanged(true)
        listener.onOsdNotice(
            if (lastYoutubeRestrictedReason) "YouTube 受限，已自动切直连高清" else "已自动切换直连高清流"
        )
        exoController.setVolume(if (pausedByFocusLoss || userMuted) 0f else 1.0f)
        exoController.play(
            sessionId = targetSessionId,
            source = StreamSource(
                url = fallback.url,
                engine = EngineType.EXO,
                referer = fallback.headers["Referer"].orEmpty(),
                label = "直连高清"
            ),
            extraHeaders = fallback.headers
        )
        return true
    }

    private fun getValidCachedSniff(webUrl: String): CachedSniffedStream? {
        val entry = sniffedStreamCache[webUrl] ?: return null
        if (System.currentTimeMillis() > entry.expiresAtMs) {
            sniffedStreamCache.remove(webUrl)
            return null
        }
        val blacklist = blacklistedSniffUrlsByPage[webUrl]
        if (blacklist != null && blacklist.contains(entry.streamUrl)) {
            sniffedStreamCache.remove(webUrl)
            return null
        }
        return entry
    }

    private fun clearTakeoverState() {
        youtubeResolveJob?.cancel()
        youtubeResolveJob = null
        activeTakeoverWebSourceIndex = null
        activeTakeoverWebUrl = null
        activeTakeoverSniffedUrl = null
        activeTakeoverHeaders = emptyMap()
        pendingYoutubeFallbackQueue.clear()
        pendingYoutubeSourceIndex = null
        pendingYoutubeKnownIsLiveHint = null
        lastYoutubeRestrictedReason = false
    }

    private sealed class YouTubeFallbackStage {
        data class NativeProgressive(
            val streamUrl: String,
            val headers: Map<String, String>,
            val source: StreamSource,
            val clientName: String = ""
        ) : YouTubeFallbackStage()
        data class EmbedHtml(
            val videoId: String,
            val html: String,
            val source: StreamSource,
            val useNoCookie: Boolean = true
        ) : YouTubeFallbackStage()
        data class MobileWatch(val mobileWatchUrl: String, val source: StreamSource) : YouTubeFallbackStage()
        data class DesktopWatch(val watchUrl: String, val source: StreamSource) : YouTubeFallbackStage()
    }

    private fun prewarmDnsForChannel(channel: Channel) {
        val baseHosts = channel.sources.mapNotNull { src ->
            runCatching { Uri.parse(src.url).host?.lowercase()?.takeIf { it.isNotBlank() } }.getOrNull()
        }
        val extraHosts = buildList {
            for (h in baseHosts) {
                if (h.contains("rthk.hk")) {
                    add("rthktv31-live.akamaized.net")
                    add("rthktv32-live.akamaized.net")
                }
                if (h.contains("youtube.com") || h.contains("youtube-nocookie.com") || h.contains("youtu.be") ||
                    HK_TW_NEWS_DOMAINS.any { h.contains(it) }
                ) {
                    add("www.youtube.com")
                    add("www.youtube-nocookie.com")
                    add("manifest.googlevideo.com")
                    add("i.ytimg.com")
                }
                if (h.contains("jmp2.uk")) {
                    add("cfd-v4-service-channel-stitcher-use1-1.prd.pluto.tv")
                }
                if (h.contains("pbskids.org")) {
                    add("livestream.pbskids.org")
                }
                if (h.contains("bloomberg.com")) {
                    add("www.bloomberg.com")
                }
                if (h.contains("france24.com")) {
                    add("live.france24.com")
                }
            }
        }
        val hosts = (baseHosts + extraHosts).distinct()
        if (hosts.isEmpty()) return
        val now = System.currentTimeMillis()
        if (prewarmedHostsMs.size > 200) {
            prewarmedHostsMs.entries.removeIf { now - it.value > DNS_PREWARM_TTL_MS }
        }
        scope.launch {
            for (host in hosts) {
                val last = prewarmedHostsMs[host] ?: 0L
                if (now - last > DNS_PREWARM_TTL_MS) {
                    prewarmedHostsMs[host] = now
                    runCatching { InetAddress.getAllByName(host) }
                }
            }
        }
    }

    private fun silenceAndStopBothEngines(
        pauseWebEngine: Boolean = true,
        clearWebBlank: Boolean = true,
        preserveExoSurface: Boolean = false
    ) {
        exoController.setMuted(true)
        exoController.pause()
        exoController.hardStop(preserveSurface = preserveExoSurface)
        webController.hardStop(pauseEngine = pauseWebEngine, clearBlank = clearWebBlank)
    }

    private fun findNextBackupSourceIndex(totalSources: Int): Int? {
        if (totalSources <= 1) return null
        for (offset in 1 until totalSources) {
            val candidate = (currentSourceIndex + offset) % totalSources
            if (!attemptedIndices.contains(candidate)) return candidate
        }
        return null
    }

    private fun findNextNonYouTubeBackupSourceIndex(sources: List<StreamSource>): Int? {
        if (sources.size <= 1) return null
        for (offset in 1 until sources.size) {
            val candidate = (currentSourceIndex + offset) % sources.size
            if (!attemptedIndices.contains(candidate) && !YouTubeStreamResolver.isYouTubeUrl(sources[candidate].url)) {
                return candidate
            }
        }
        return null
    }

    private fun resolveEngine(source: StreamSource): EngineType {
        // Never send a YouTube page/playlist HTML URL directly into ExoPlayer (prevents "无法识别流格式")
        if (YouTubeStreamResolver.isYouTubeUrl(source.url)) return EngineType.WEB
        if (source.engine == EngineType.WEB && !webController.isRawMode && Repository.isExtensionlessDirectStreamUrl(source.url)) {
            return EngineType.EXO
        }
        return when (source.engine) {
            EngineType.EXO -> EngineType.EXO
            EngineType.WEB -> EngineType.WEB
            EngineType.AUTO -> {
                val lower = source.url.lowercase()
                val looksLikeStream = lower.contains(".m3u8") ||
                    lower.contains(".mpd") ||
                    lower.contains(".ts") ||
                    lower.contains(".flv") ||
                    lower.contains(".mp4") ||
                    lower.startsWith("rtmp://") ||
                    lower.startsWith("rtsp://") ||
                    lower.contains("/stream/") ||
                    lower.contains("/hls/") ||
                    Repository.isExtensionlessDirectStreamUrl(source.url)
                if (looksLikeStream) EngineType.EXO else EngineType.WEB
            }
        }
    }

    private fun muteOrPauseActiveEngine(pause: Boolean, muted: Boolean) {
        when (currentEngineType) {
            EngineType.EXO, EngineType.AUTO -> {
                exoController.setMuted(muted)
                if (pause) exoController.pause()
            }
            EngineType.WEB -> {
                webController.setMuted(muted)
                if (pause) webController.setPaused(true)
            }
        }
    }

    private fun resumeActiveEngine() {
        when (currentEngineType) {
            EngineType.EXO, EngineType.AUTO -> {
                exoController.setMuted(userMuted)
                exoController.resume()
            }
            EngineType.WEB -> {
                webController.setMuted(userMuted)
                webController.setPaused(false)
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

    @Suppress("DEPRECATION")
    private fun requestAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener(audioFocusListener, mainHandler)
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                am.requestAudioFocus(
                    audioFocusListener,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                )
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            } else {
                am.abandonAudioFocus(audioFocusListener)
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "tiviauto_player_prefs"
        private const val KEY_AUTO_NATIVE_TAKEOVER = "auto_native_takeover_enabled"
        private const val KEY_YOUTUBE_QUALITY_PREF = "youtube_quality_pref"
        const val OSD_NATIVE_TAKEOVER_NOTICE = "已转原生高清硬解"

        fun detectTvDevice(context: Context): Boolean = runCatching {
            val uiMode = context.getSystemService(android.app.UiModeManager::class.java)?.currentModeType
            uiMode == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
                context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
        }.getOrDefault(false)
        const val OSD_SNIFF_FALLBACK_NOTICE = "原生接管失败，已回退网页播放"
        private const val SNIFF_CACHE_TTL_MS = 20L * 60L * 1000L
        private const val DNS_PREWARM_TTL_MS = 5L * 60L * 1000L
        private const val SOURCE_SWITCH_DEDUP_MS = 250L

        fun isNewsOrKidsGroup(group: String): Boolean {
            return group == Repository.GROUP_NEWS || group == Repository.GROUP_KIDS
        }

        internal data class DirectHlsFallback(
            val url: String,
            val headers: Map<String, String> = emptyMap()
        )

        internal fun findDirectHlsFallback(youtubeUrl: String): DirectHlsFallback? {
            val lower = youtubeUrl.lowercase()
            if (!YouTubeStreamResolver.isYouTubeUrl(youtubeUrl)) return null
            YOUTUBE_DIRECT_HLS_FALLBACKS.entries.firstOrNull { (handle, _) ->
                lower.contains(handle)
            }?.value?.let { return it }
            val videoId = YouTubeStreamResolver.extractDirectVideoId(youtubeUrl) ?: return null
            val handleKey = PINNED_VIDEO_ID_TO_HLS_HANDLE[videoId] ?: return null
            return YOUTUBE_DIRECT_HLS_FALLBACKS[handleKey]
        }

        private val PINNED_VIDEO_ID_TO_HLS_HANDLE: Map<String, String> = mapOf(
            "gCNeDWCI0vo" to "@aljazeeraenglish",
            "LuKwFajn37U" to "@dwnews",
            "HvZt-nh9sGg" to "@france24_en",
            "53SxFKpbKDE" to "@skynews",
            "KQhNZQ_Uag8" to "@abcnews",
            "IimtbuqYIE8" to "@nhkworldjapan",
            "-PWMxjBgr0k" to "@channelnewsasia",
            "pykpO5kQJ98" to "@euronews",
            "2mCSYvcfhtc" to "@tvbsnews01",
            "m_dhMSvUCIc" to "@tvbsnews01",
            "9iRAqBMakXY" to "@ttv_news",
            "EUngFYh2qME" to "@nickjr",
            "fbAJ-UHxow4" to "@pbskids",
            "JVJR4MabEeI" to "@pbskids",
            "c7oV1a8R2MY" to "@pbskids",
            "EdgnO_927Sc" to "@supersimplesongs",
            "hXQl5XYv5yw" to "@peppapigofficial",
            "mNjkcao2Auw" to "@peppapigofficial"
        )

        private val YOUTUBE_DIRECT_HLS_FALLBACKS: Map<String, DirectHlsFallback> = mapOf(
            "@aljazeeraenglish" to DirectHlsFallback(
                url = "https://live-hls-apps-aje-fa.getaj.net/AJE/index.m3u8",
                headers = mapOf("Referer" to "https://www.aljazeera.com/")
            ),
            "@dwnews" to DirectHlsFallback("https://dwamdstream102.akamaized.net/hls/live/2015525/dwstream102/master.m3u8"),
            "@france24_en" to DirectHlsFallback("https://live.france24.com/hls/live/2037218/F24_EN_HI_HLS/master_5000.m3u8"),
            "@skynews" to DirectHlsFallback("https://dash4.antik.sk/live/test_skynews/playlist.m3u8"),
            "@abcnews" to DirectHlsFallback("https://abcnews-livestreams.akamaized.net/out/v1/42a9b78d0a1f4b6599bbdfb1ae512bc4/abcn-live-01-cmaf-manifest/abcn-live-01-index.m3u8"),
            "@cbsnews" to DirectHlsFallback("https://jmp2.uk/plu-6350fdd266e9ea0007bedec5.m3u8"),
            "@nbcnews" to DirectHlsFallback("https://d1si3n1st4nkgb.cloudfront.net/10502/88896001/hls/master.m3u8?ads.xumo_channelId=88896001"),
            "@nhkworldjapan" to DirectHlsFallback("https://cdn.pishow.tv/ott/live/455/master.m3u8"),
            "@channelnewsasia" to DirectHlsFallback("https://d2e1asnsl7br7b.cloudfront.net/7782e205e72f43aeb4a48ec97f66ebbe/index.m3u8"),
            "@euronews" to DirectHlsFallback("https://jmp2.uk/plu-61de96114757070008d33cae.m3u8"),
            "@tvbsnews01" to DirectHlsFallback("http://38.64.72.148/hls/modn/list/4027/playlist.m3u8"),
            "@ttv_news" to DirectHlsFallback("http://38.64.72.148/hls/modn/list/4013/chunklist1.m3u8"),
            "@ttvlive" to DirectHlsFallback("http://38.64.72.148/hls/modn/list/4013/chunklist1.m3u8"),
            "@nickjr" to DirectHlsFallback("https://jmp2.uk/plu-5ca6748a37b88b269472dad9.m3u8"),
            "@cartoonnetwork" to DirectHlsFallback("https://cdn4.skygo.mn/live/disk1/Cartoon_Network/HLSv3-FTA/Cartoon_Network.m3u8"),
            "@nickelodeon" to DirectHlsFallback("https://jmp2.uk/plu-5ca673e0d0bd6c2689c94ce3.m3u8"),
            "@pbskids" to DirectHlsFallback("https://livestream.pbskids.org/out/v1/14507d931bbe48a69287e4850e53443c/est.m3u8"),
            "@moonbugkids" to DirectHlsFallback("https://moonbug-rokuus.amagi.tv/playlist.m3u8"),
            "@supersimplesongs" to DirectHlsFallback("https://janson-supersimplesongs-1-us.roku.wurl.tv/playlist.m3u8"),
            "@peppapigofficial" to DirectHlsFallback("https://jmp2.uk/plu-5d14fb6c84dd37df3b4290c5.m3u8")
        )
        private val HK_TW_NEWS_DOMAINS = listOf(
            "tvbs.com.tw",
            "ebc.net.tw",
            "ftvnews.com.tw",
            "setn.com",
            "ctinews.com",
            "pts.org.tw",
            "mnews.tw",
            "hkatv.com"
        )
    }
}
