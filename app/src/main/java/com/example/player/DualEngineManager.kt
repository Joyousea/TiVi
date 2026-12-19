package com.example.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.media3.ui.PlayerView
import com.example.data.Repository
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.StreamSource
import java.util.concurrent.atomic.AtomicLong

class DualEngineManager(
    context: Context,
    playerView: PlayerView,
    webView: WebView,
    repository: Repository,
    private val listener: Listener
) {
    interface Listener {
        fun onEngineChanged(channel: Channel, sourceIndex: Int, engineType: EngineType)
        fun onLoadingChanged(isLoading: Boolean)
        fun onFirstFrameRendered(channel: Channel, sourceIndex: Int)
        fun onOsdNotice(message: String)
        fun onPlaybackError(channel: Channel, reason: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val sessionCounter = AtomicLong(0L)

    @Volatile
    var currentSessionId: Long = 0L
        private set

    private var currentChannel: Channel? = null
    private var currentSourceIndex: Int = 0
    private var currentEngineType: EngineType = EngineType.EXO
    private val attemptedIndices = LinkedHashSet<Int>()

    private var isPlayingSniffedStream: Boolean = false
    private var activeSniffedStreamUrl: String = ""
    private var suppressSniffForCurrentSource: Boolean = false
    private val failedSniffedUrls = LinkedHashSet<String>()

    private var pausedByFocusLoss = false
    private var audioFocusRequest: AudioFocusRequest? = null

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        runOnMainImmediate {
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    pausedByFocusLoss = true
                    muteOrPauseActiveEngine(pause = true, muted = true)
                }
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
            runOnMainImmediate {
                if (sessionId != currentSessionId) return@runOnMainImmediate
                val channel = currentChannel ?: return@runOnMainImmediate
                listener.onLoadingChanged(false)
                listener.onFirstFrameRendered(channel, currentSourceIndex)
            }
        }

        override fun onStreamError(sessionId: Long, reason: String) {
            runOnMainImmediate {
                handleSessionError(sessionId, reason)
            }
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
            runOnMainImmediate {
                if (sessionId != currentSessionId) return@runOnMainImmediate
                val channel = currentChannel ?: return@runOnMainImmediate
                listener.onLoadingChanged(false)
                listener.onFirstFrameRendered(channel, currentSourceIndex)
            }
        }

        override fun onStreamError(sessionId: Long, reason: String) {
            runOnMainImmediate {
                handleSessionError(sessionId, reason)
            }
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
                if (rawMode) {
                    listener.onOsdNotice("已进入原始网页模式")
                }
            }
        }

        override fun onStreamUrlSniffed(
            sessionId: Long,
            streamUrl: String,
            headers: Map<String, String>
        ) {
            runOnMainImmediate {
                handleSniffedStreamTakeover(sessionId, streamUrl, headers)
            }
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
            failedSniffedUrls.clear()
            suppressSniffForCurrentSource = false
            isPlayingSniffedStream = false
            activeSniffedStreamUrl = ""
            pausedByFocusLoss = false

            silenceAndStopBothEngines()
            requestAudioFocus()
            startSourceInternal(safeIndex)
        }
    }

    fun switchSource(sourceIndex: Int) {
        runOnMainImmediate {
            val channel = currentChannel ?: return@runOnMainImmediate
            if (sourceIndex !in channel.sources.indices) return@runOnMainImmediate
            attemptedIndices.clear()
            failedSniffedUrls.clear()
            suppressSniffForCurrentSource = false
            isPlayingSniffedStream = false
            activeSniffedStreamUrl = ""
            pausedByFocusLoss = false

            silenceAndStopBothEngines()
            requestAudioFocus()
            startSourceInternal(sourceIndex)
            listener.onOsdNotice("已切换至线路 ${sourceIndex + 1}")
        }
    }

    fun stopAll() {
        currentSessionId = sessionCounter.incrementAndGet()
        runOnMainImmediate {
            currentChannel = null
            attemptedIndices.clear()
            failedSniffedUrls.clear()
            suppressSniffForCurrentSource = false
            isPlayingSniffedStream = false
            activeSniffedStreamUrl = ""
            pausedByFocusLoss = false
            silenceAndStopBothEngines()
            abandonAudioFocus()
            listener.onLoadingChanged(false)
        }
    }

    fun release() {
        stopAll()
        exoController.release()
        webController.destroy()
    }

    fun getCurrentChannel(): Channel? = currentChannel?.deepCopy()

    fun getCurrentSourceIndex(): Int = currentSourceIndex

    fun getCurrentEngineType(): EngineType = currentEngineType

    private fun startSourceInternal(sourceIndex: Int, keepSniffDisabled: Boolean = false) {
        val channel = currentChannel ?: return
        val source = channel.sources.getOrNull(sourceIndex) ?: return

        val sessionId = sessionCounter.incrementAndGet()
        currentSessionId = sessionId
        currentSourceIndex = sourceIndex
        attemptedIndices.add(sourceIndex)
        isPlayingSniffedStream = false
        activeSniffedStreamUrl = ""
        suppressSniffForCurrentSource = keepSniffDisabled

        val resolvedEngine = resolveEngine(source)
        currentEngineType = resolvedEngine

        silenceAndStopBothEngines()

        listener.onEngineChanged(channel, sourceIndex, resolvedEngine)
        listener.onLoadingChanged(true)

        when (resolvedEngine) {
            EngineType.EXO, EngineType.AUTO -> {
                exoController.setVolume(if (pausedByFocusLoss) 0f else 1.0f)
                exoController.play(sessionId, source)
            }
            EngineType.WEB -> {
                webController.load(
                    sessionId = sessionId,
                    source = source,
                    enableStreamSniffing = !keepSniffDisabled,
                    ignoredUrls = failedSniffedUrls
                )
            }
        }
    }

    private fun handleSniffedStreamTakeover(
        sessionId: Long,
        streamUrl: String,
        headers: Map<String, String>
    ) {
        if (sessionId != currentSessionId) return
        if (currentEngineType != EngineType.WEB) return
        if (webController.isRawMode || suppressSniffForCurrentSource) return

        val cleanUrl = streamUrl.trim()
        if (cleanUrl.isEmpty() || failedSniffedUrls.contains(cleanUrl)) return
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            return
        }

        val channel = currentChannel ?: return
        val originalSource = channel.sources.getOrNull(currentSourceIndex) ?: return

        // Promote session immediately so any lingering WebView callbacks are discarded
        val nativeSessionId = sessionCounter.incrementAndGet()
        currentSessionId = nativeSessionId
        currentEngineType = EngineType.EXO
        isPlayingSniffedStream = true
        activeSniffedStreamUrl = cleanUrl

        // Immediately terminate WebView audio/video & clear Exo before handing off
        silenceAndStopBothEngines()

        val sniffedUa = headers.entries.firstOrNull {
            it.key.equals("User-Agent", ignoreCase = true)
        }?.value.orEmpty().ifBlank { originalSource.userAgent }

        val sniffedReferer = headers.entries.firstOrNull {
            it.key.equals("Referer", ignoreCase = true)
        }?.value.orEmpty().ifBlank {
            originalSource.referer.ifBlank { originalSource.url }
        }

        val nativeSource = originalSource.copy(
            url = cleanUrl,
            engine = EngineType.EXO,
            userAgent = sniffedUa,
            referer = sniffedReferer
        )

        listener.onEngineChanged(channel, currentSourceIndex, EngineType.EXO)
        listener.onLoadingChanged(true)
        listener.onOsdNotice(OSD_NATIVE_TAKEOVER_NOTICE)

        exoController.setVolume(if (pausedByFocusLoss) 0f else 1.0f)
        exoController.play(nativeSessionId, nativeSource)
    }

    private fun handleSessionError(sessionId: Long, reason: String) {
        if (sessionId != currentSessionId) return
        val channel = currentChannel ?: return

        // If native takeover of a sniffed WebView stream fails, fall back cleanly to the webpage
        if (isPlayingSniffedStream) {
            if (activeSniffedStreamUrl.isNotBlank()) {
                failedSniffedUrls.add(activeSniffedStreamUrl)
            }
            isPlayingSniffedStream = false
            activeSniffedStreamUrl = ""
            startSourceInternal(currentSourceIndex, keepSniffDisabled = true)
            listener.onOsdNotice(OSD_SNIFF_FALLBACK_NOTICE)
            return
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

    private fun silenceAndStopBothEngines() {
        exoController.setMuted(true)
        exoController.pause()
        exoController.hardStop()
        webController.hardStop()
    }

    private fun findNextBackupSourceIndex(totalSources: Int): Int? {
        if (totalSources <= 1) return null
        for (offset in 1 until totalSources) {
            val candidate = (currentSourceIndex + offset) % totalSources
            if (!attemptedIndices.contains(candidate)) {
                return candidate
            }
        }
        return null
    }

    private fun resolveEngine(source: StreamSource): EngineType {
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
                    lower.contains("/hls/")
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
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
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
        const val OSD_NATIVE_TAKEOVER_NOTICE = "已转原生高清硬解"
        const val OSD_SNIFF_FALLBACK_NOTICE = "原生接管失败，已回退网页播放"
    }
}
