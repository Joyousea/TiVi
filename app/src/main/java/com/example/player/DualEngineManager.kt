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
    private val listener: Listener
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile
    private var autoNativeTakeoverEnabled: Boolean = prefs.getBoolean(KEY_AUTO_NATIVE_TAKEOVER, false)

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
    private val youtubeResolver = YouTubeStreamResolver()
    private var youtubeResolveJob: Job? = null
    private var pendingYoutubeWatchFallback: Pair<Int, String>? = null
    private val sniffedStreamCache = ConcurrentHashMap<String, CachedSniffedStream>()
    private val blacklistedSniffUrlsByPage = ConcurrentHashMap<String, MutableSet<String>>()
    private val prewarmedHostsMs = ConcurrentHashMap<String, Long>()

    private var pausedByFocusLoss = false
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
                    if (currentEngineType == EngineType.EXO || currentEngineType == EngineType.AUTO) {
                        exoController.setVolume(0.2f)
                    }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (currentEngineType == EngineType.EXO || currentEngineType == EngineType.AUTO) {
                        exoController.setVolume(1.0f)
                    } else {
                        webController.setMuted(false)
                    }
                    if (pausedByFocusLoss) {
                        pausedByFocusLoss = false
                        resumeActiveEngine()
                    }
                }
            }
        }
    }

    val exoCallbacks = object : ExoPlayerController.Callbacks {
        override fun onFirstFrameRendered(sessionId: Long) {
            runOnMainImmediate { handleFirstFrameRendered(sessionId) }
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
            runOnMainImmediate { handleFirstFrameRendered(sessionId) }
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
    val webController: WebViewController = WebViewController(webView, repository, webCallbacks)

    fun playChannel(channel: Channel, preferredSourceIndex: Int = 0) {
        runOnMainImmediate {
            if (channel.sources.isEmpty()) {
                listener.onPlaybackError(channel, "当前频道没有可用播放线路")
                return@runOnMainImmediate
            }
            val safeIndex = preferredSourceIndex.coerceIn(0, channel.sources.lastIndex)
            currentChannel = channel.deepCopy()
            attemptedIndices.clear()
            pausedByFocusLoss = false

            requestAudioFocus()
            prewarmDnsForChannel(channel)
            startSourceInternal(safeIndex)
        }
    }

    fun switchSource(sourceIndex: Int) {
        runOnMainImmediate {
            val channel = currentChannel ?: return@runOnMainImmediate
            if (sourceIndex !in channel.sources.indices) return@runOnMainImmediate
            attemptedIndices.clear()
            pausedByFocusLoss = false

            requestAudioFocus()
            startSourceInternal(sourceIndex)
            listener.onOsdNotice("已切换至线路 ${sourceIndex + 1}")
        }
    }

    fun stopAll() {
        currentSessionId = sessionCounter.incrementAndGet()
        youtubeResolveJob?.cancel()
        youtubeResolveJob = null
        runOnMainImmediate {
            currentChannel = null
            attemptedIndices.clear()
            clearTakeoverState()
            pausedByFocusLoss = false
            silenceAndStopBothEngines(pauseWebEngine = true, clearWebBlank = true)
            abandonAudioFocus()
            listener.onLoadingChanged(false)
        }
    }

    fun release() {
        stopAll()
        scope.cancel()
        exoController.release()
        webController.destroy()
    }

    fun getCurrentChannel(): Channel? = currentChannel?.deepCopy()

    fun getCurrentSourceIndex(): Int = currentSourceIndex

    fun getCurrentEngineType(): EngineType = currentEngineType

    fun cycleResizeMode(): String {
        val label = exoController.cycleResizeMode()
        webController.setVideoObjectFit(exoController.getCurrentObjectFitCss())
        return label
    }

    fun refreshWebLayout() {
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

    private fun startSourceInternal(sourceIndex: Int, skipSniffCache: Boolean = false) {
        val channel = currentChannel ?: return
        val source = channel.sources.getOrNull(sourceIndex) ?: return

        clearTakeoverState()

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

            silenceAndStopBothEngines()
            listener.onEngineChanged(channel, sourceIndex, EngineType.EXO)
            listener.onLoadingChanged(true)
            exoController.setVolume(if (pausedByFocusLoss) 0f else 1.0f)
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
        currentEngineType = resolvedEngine
        silenceAndStopBothEngines(pauseWebEngine = pauseWebForNext, clearWebBlank = clearBlankForNext)

        listener.onEngineChanged(channel, sourceIndex, resolvedEngine)
        listener.onLoadingChanged(true)

        when (resolvedEngine) {
            EngineType.EXO, EngineType.AUTO -> {
                exoController.setVolume(if (pausedByFocusLoss) 0f else 1.0f)
                exoController.play(sessionId, source)
            }
            EngineType.WEB -> {
                if (isNewsOrKidsGroup(channel.group) &&
                    YouTubeStreamResolver.isYouTubeUrl(source.url) &&
                    !webController.isRawMode &&
                    !skipSniffCache
                ) {
                    listener.onOsdNotice("正在解析 YouTube 直播流…")
                    youtubeResolveJob = scope.launch {
                        val resolved = youtubeResolver.resolve(source.url)
                        runOnMainImmediate {
                            if (sessionId != currentSessionId) return@runOnMainImmediate
                            val activeCh = currentChannel ?: return@runOnMainImmediate
                            if (resolved == null) {
                                val ignored = blacklistedSniffUrlsByPage[source.url]?.toSet().orEmpty()
                                webController.load(
                                    sessionId = sessionId,
                                    source = source,
                                    enableStreamSniffing = false,
                                    ignoredUrls = ignored
                                )
                                return@runOnMainImmediate
                            }
                            if (!resolved.hlsManifestUrl.isNullOrBlank()) {
                                activeTakeoverWebSourceIndex = sourceIndex
                                activeTakeoverWebUrl = source.url
                                activeTakeoverSniffedUrl = resolved.hlsManifestUrl
                                activeTakeoverHeaders = mapOf(
                                    "User-Agent" to ExoPlayerController.DEFAULT_BROWSER_UA,
                                    "Referer" to "https://www.youtube.com/"
                                )
                                currentEngineType = EngineType.EXO
                                silenceAndStopBothEngines(pauseWebEngine = true, clearWebBlank = true)
                                listener.onEngineChanged(activeCh, sourceIndex, EngineType.EXO)
                                listener.onLoadingChanged(true)
                                listener.onOsdNotice("已转原生高清直连")
                                exoController.setVolume(if (pausedByFocusLoss) 0f else 1.0f)
                                exoController.play(
                                    sessionId = sessionId,
                                    source = StreamSource(
                                        url = resolved.hlsManifestUrl,
                                        engine = EngineType.EXO,
                                        userAgent = ExoPlayerController.DEFAULT_BROWSER_UA,
                                        referer = "https://www.youtube.com/",
                                        label = source.label
                                    ),
                                    extraHeaders = activeTakeoverHeaders
                                )
                            } else {
                                // Load first-party watch page directly to avoid Error 150/152/153 embed blocks in WebView
                                pendingYoutubeWatchFallback = null
                                webController.load(
                                    sessionId = sessionId,
                                    source = source.copy(
                                        url = resolved.watchUrl,
                                        referer = "https://www.youtube.com/"
                                    ),
                                    enableStreamSniffing = false,
                                    ignoredUrls = emptySet()
                                )
                            }
                        }
                    }
                    return
                }
                val ignored = blacklistedSniffUrlsByPage[source.url]?.toSet().orEmpty()
                webController.load(
                    sessionId = sessionId,
                    source = source,
                    enableStreamSniffing = autoNativeTakeoverEnabled && !webController.isRawMode,
                    ignoredUrls = ignored
                )
            }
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

        silenceAndStopBothEngines()
        listener.onEngineChanged(channel, currentSourceIndex, EngineType.EXO)
        listener.onLoadingChanged(true)
        listener.onOsdNotice(OSD_NATIVE_TAKEOVER_NOTICE)

        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value.orEmpty()
        val ref = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty()
        exoController.setVolume(if (pausedByFocusLoss) 0f else 1.0f)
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

    private fun handleFirstFrameRendered(sessionId: Long) {
        if (sessionId != currentSessionId) return
        val channel = currentChannel ?: return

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
        if (sessionId != currentSessionId) return
        val channel = currentChannel ?: return

        // If native takeover failed, blacklist that sniffed URL and fall back cleanly to the original WEB page
        val fallbackWebIndex = activeTakeoverWebSourceIndex
        val failedWebUrl = activeTakeoverWebUrl
        val failedSniffUrl = activeTakeoverSniffedUrl
        if (fallbackWebIndex != null && !failedWebUrl.isNullOrBlank() && !failedSniffUrl.isNullOrBlank()) {
            val set = blacklistedSniffUrlsByPage.getOrPut(failedWebUrl) {
                Collections.newSetFromMap(ConcurrentHashMap())
            }
            set.add(failedSniffUrl)
            sniffedStreamCache.remove(failedWebUrl)
            clearTakeoverState()
            startSourceInternal(fallbackWebIndex, skipSniffCache = true)
            listener.onOsdNotice(OSD_SNIFF_FALLBACK_NOTICE)
            return
        }

        val watchFallback = pendingYoutubeWatchFallback
        if (watchFallback != null && watchFallback.first == currentSourceIndex && currentEngineType == EngineType.WEB) {
            pendingYoutubeWatchFallback = null
            val watchUrl = watchFallback.second
            val source = channel.sources.getOrNull(watchFallback.first)
            if (source != null) {
                val nextSession = sessionCounter.incrementAndGet()
                currentSessionId = nextSession
                listener.onLoadingChanged(true)
                listener.onOsdNotice("切换 YouTube 标准播放模式")
                webController.load(
                    sessionId = nextSession,
                    source = source.copy(url = watchUrl, referer = "https://www.youtube.com/"),
                    enableStreamSniffing = false,
                    ignoredUrls = emptySet()
                )
                return
            }
        }

        val nextIndex = findNextBackupSourceIndex(channel.sources.size)
        if (nextIndex != null) {
            startSourceInternal(nextIndex)
            listener.onOsdNotice("已自动切换至线路 ${nextIndex + 1}")
        } else {
            silenceAndStopBothEngines()
            listener.onLoadingChanged(false)
            listener.onPlaybackError(channel, reason)
        }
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
        pendingYoutubeWatchFallback = null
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

    private fun silenceAndStopBothEngines(pauseWebEngine: Boolean = true, clearWebBlank: Boolean = true) {
        exoController.setMuted(true)
        exoController.pause()
        exoController.hardStop()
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

    private fun resolveEngine(source: StreamSource): EngineType = when (source.engine) {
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
                lower.contains("/hls/")
            if (looksLikeStream) EngineType.EXO else EngineType.WEB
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
                exoController.setMuted(false)
                exoController.resume()
            }
            EngineType.WEB -> {
                webController.setMuted(false)
                webController.setPaused(false)
            }
        }
    }

    private fun runOnMainImmediate(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    @Suppress("DEPRECATION")
    private fun requestAudioFocus() {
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
            audioManager.requestAudioFocus(req)
        } else {
            audioManager.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun abandonAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        } else {
            audioManager.abandonAudioFocus(audioFocusListener)
        }
    }

    companion object {
        private const val PREFS_NAME = "tiviauto_player_prefs"
        private const val KEY_AUTO_NATIVE_TAKEOVER = "auto_native_takeover_enabled"
        const val OSD_NATIVE_TAKEOVER_NOTICE = "已转原生高清硬解"
        const val OSD_SNIFF_FALLBACK_NOTICE = "原生接管失败，已回退网页播放"
        private const val SNIFF_CACHE_TTL_MS = 20L * 60L * 1000L
        private const val DNS_PREWARM_TTL_MS = 5L * 60L * 1000L

        fun isNewsOrKidsGroup(group: String): Boolean {
            return group == Repository.GROUP_NEWS || group == Repository.GROUP_KIDS
        }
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
