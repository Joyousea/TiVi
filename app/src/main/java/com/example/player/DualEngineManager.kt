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

    private var pausedByFocusLoss = false
    private var audioFocusRequest: AudioFocusRequest? = null

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        mainHandler.post {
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
                    exoController.setVolume(0.2f)
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    exoController.setVolume(1.0f)
                    webController.setMuted(false)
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
            mainHandler.post {
                if (sessionId != currentSessionId) return@post
                val channel = currentChannel ?: return@post
                listener.onLoadingChanged(false)
                listener.onFirstFrameRendered(channel, currentSourceIndex)
            }
        }

        override fun onStreamError(sessionId: Long, reason: String) {
            mainHandler.post {
                handleSessionError(sessionId, reason)
            }
        }

        override fun onLoadingStateChanged(sessionId: Long, isLoading: Boolean) {
            mainHandler.post {
                if (sessionId != currentSessionId) return@post
                listener.onLoadingChanged(isLoading)
            }
        }
    }

    val webCallbacks = object : WebViewController.Callbacks {
        override fun onFirstFrameRendered(sessionId: Long) {
            mainHandler.post {
                if (sessionId != currentSessionId) return@post
                val channel = currentChannel ?: return@post
                listener.onLoadingChanged(false)
                listener.onFirstFrameRendered(channel, currentSourceIndex)
            }
        }

        override fun onStreamError(sessionId: Long, reason: String) {
            mainHandler.post {
                handleSessionError(sessionId, reason)
            }
        }

        override fun onLoadingStateChanged(sessionId: Long, isLoading: Boolean) {
            mainHandler.post {
                if (sessionId != currentSessionId) return@post
                listener.onLoadingChanged(isLoading)
            }
        }

        override fun onScriptEvaluated(sessionId: Long, scriptName: String?, rawMode: Boolean) {
            mainHandler.post {
                if (sessionId != currentSessionId) return@post
                if (rawMode) {
                    listener.onOsdNotice("已进入原始网页模式")
                }
            }
        }
    }

    val exoController: ExoPlayerController = ExoPlayerController(context, playerView, exoCallbacks)
    val webController: WebViewController = WebViewController(webView, repository, webCallbacks)

    fun playChannel(channel: Channel, preferredSourceIndex: Int = 0) {
        mainHandler.post {
            if (channel.sources.isEmpty()) {
                listener.onPlaybackError(channel, "当前频道没有可用播放线路")
                return@post
            }
            val safeIndex = preferredSourceIndex.coerceIn(0, channel.sources.lastIndex)
            currentChannel = channel.deepCopy()
            attemptedIndices.clear()
            pausedByFocusLoss = false

            requestAudioFocus()
            startSourceInternal(safeIndex)
        }
    }

    fun switchSource(sourceIndex: Int) {
        mainHandler.post {
            val channel = currentChannel ?: return@post
            if (sourceIndex !in channel.sources.indices) return@post
            attemptedIndices.clear()
            pausedByFocusLoss = false
            requestAudioFocus()
            startSourceInternal(sourceIndex)
            listener.onOsdNotice("已切换至线路 ${sourceIndex + 1}")
        }
    }

    fun stopAll() {
        mainHandler.post {
            currentSessionId = sessionCounter.incrementAndGet()
            currentChannel = null
            attemptedIndices.clear()
            pausedByFocusLoss = false
            exoController.hardStop()
            webController.hardStop()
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

    private fun startSourceInternal(sourceIndex: Int) {
        val channel = currentChannel ?: return
        val source = channel.sources.getOrNull(sourceIndex) ?: return

        val sessionId = sessionCounter.incrementAndGet()
        currentSessionId = sessionId
        currentSourceIndex = sourceIndex
        attemptedIndices.add(sourceIndex)

        val resolvedEngine = resolveEngine(source)
        currentEngineType = resolvedEngine

        exoController.hardStop()
        webController.hardStop()

        listener.onEngineChanged(channel, sourceIndex, resolvedEngine)
        listener.onLoadingChanged(true)

        when (resolvedEngine) {
            EngineType.EXO, EngineType.AUTO -> exoController.play(sessionId, source)
            EngineType.WEB -> webController.load(sessionId, source)
        }
    }

    private fun handleSessionError(sessionId: Long, reason: String) {
        if (sessionId != currentSessionId) return
        val channel = currentChannel ?: return

        val nextIndex = findNextBackupSourceIndex(channel.sources.size)
        if (nextIndex != null) {
            startSourceInternal(nextIndex)
            listener.onOsdNotice("已自动切换至线路 ${nextIndex + 1}")
        } else {
            listener.onLoadingChanged(false)
            listener.onPlaybackError(channel, reason)
        }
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
}
