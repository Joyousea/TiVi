package com.example.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.example.model.StreamSource
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.net.URI
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.UUID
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
        fun onStreamError(sessionId: Long, reason: String)
        fun onLoadingStateChanged(sessionId: Long, isLoading: Boolean)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val persistentDeviceId: String = loadOrCreateDeviceId(appContext)
    private val okHttpClient: OkHttpClient = buildCustomOkHttpClient()

    @Volatile
    private var useSoftwareDecoder: Boolean = loadInitialSoftwareDecoderPref(prefs)

    private var hasAutoFallenBackToSoftware: Boolean = false
    private var resizeModeIndex: Int = 0

    private var exoPlayer: ExoPlayer = createExoPlayer(useSoftwareDecoder)

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var activeUserAgent: String = DEFAULT_BROWSER_UA

    @Volatile
    private var activeReferer: String = ""

    @Volatile
    private var activeOrigin: String = ""

    @Volatile
    private var activeExtraHeaders: Map<String, String> = emptyMap()

    private var activeResolvedUrl: String = ""
    private var activeMimeType: String? = null
    private var hasRetriedWithoutMimeType: Boolean = false
    private var hasRenderedFirstFrame: Boolean = false
    private var forbiddenRetryCandidates: List<RequestHeaders> = emptyList()
    private var forbiddenRetryIndex: Int = 0
    private var bufferingTimeoutRunnable: Runnable? = null

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            val session = activeSessionId
            hasRenderedFirstFrame = true
            cancelBufferingTimeout()
            callbacks.onLoadingStateChanged(session, false)
            callbacks.onFirstFrameRendered(session)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val session = activeSessionId
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    callbacks.onLoadingStateChanged(session, true)
                    scheduleBufferingTimeout(session)
                }
                Player.STATE_READY -> {
                    cancelBufferingTimeout()
                    callbacks.onLoadingStateChanged(session, false)
                }
                Player.STATE_ENDED, Player.STATE_IDLE -> {
                    cancelBufferingTimeout()
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val session = activeSessionId
            if (session == 0L) return
            cancelBufferingTimeout()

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

            // Fallback retry once without explicit MIME type so DefaultExtractorsFactory can probe raw streams (e.g. extensionless TS)
            if (!hasRetriedWithoutMimeType &&
                activeMimeType != null &&
                activeResolvedUrl.isNotBlank() &&
                shouldFallbackWithoutMimeType(error)
            ) {
                hasRetriedWithoutMimeType = true
                activeMimeType = null
                callbacks.onLoadingStateChanged(session, true)
                prepareAndPlay(session, activeResolvedUrl, mimeType = null)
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
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(codecSelector)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ LIVE_MIN_BUFFER_MS,
                /* maxBufferMs = */ LIVE_MAX_BUFFER_MS,
                /* bufferForPlaybackMs = */ LIVE_PLAYBACK_BUFFER_MS,
                /* bufferForPlaybackAfterRebufferMs = */ LIVE_REBUFFER_MS
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        return ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(loadControl)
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

    fun getCurrentObjectFitCss(): String = when (RESIZE_MODES[resizeModeIndex].first) {
        AspectRatioFrameLayout.RESIZE_MODE_FILL -> "fill"
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "cover"
        else -> "contain"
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

    fun getDecoderModeLabel(): String = if (useSoftwareDecoder) DECODER_LABEL_SOFTWARE else DECODER_LABEL_HARDWARE

    fun getShortDecoderLabel(): String = if (useSoftwareDecoder) "软解" else "硬解"

    private fun rebuildPlayerAndReload(preferSoftware: Boolean) {
        val savedSessionId = activeSessionId
        val savedUrl = activeResolvedUrl
        val savedMimeType = activeMimeType
        val wasVisible = playerView.visibility == View.VISIBLE
        val savedVolume = exoPlayer.volume

        cancelBufferingTimeout()
        exoPlayer.removeListener(playerListener)
        playerView.player = null
        exoPlayer.release()

        val newPlayer = createExoPlayer(preferSoftware)
        exoPlayer = newPlayer
        newPlayer.volume = savedVolume
        newPlayer.addListener(playerListener)
        playerView.player = newPlayer
        playerView.resizeMode = RESIZE_MODES[resizeModeIndex].first

        if (savedSessionId != 0L && savedUrl.isNotBlank()) {
            if (wasVisible) playerView.visibility = View.VISIBLE
            callbacks.onLoadingStateChanged(savedSessionId, true)
            prepareAndPlay(savedSessionId, savedUrl, savedMimeType)
        }
    }

    fun play(sessionId: Long, source: StreamSource, extraHeaders: Map<String, String> = emptyMap()) {
        mainHandler.post {
            activeSessionId = sessionId
            cancelBufferingTimeout()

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
                activeMimeType = null
                playerView.visibility = View.VISIBLE
                callbacks.onLoadingStateChanged(sessionId, false)
                callbacks.onStreamError(sessionId, "组播源需运营商内网或 udpxy 代理")
                return@post
            }
            val preferredMimeType = resolvePreferredMimeType(resolvedUrl)

            activeResolvedUrl = resolvedUrl
            activeMimeType = preferredMimeType
            hasRetriedWithoutMimeType = false
            hasRenderedFirstFrame = false
            hasAutoFallenBackToSoftware = false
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

            prepareAndPlay(sessionId, resolvedUrl, preferredMimeType)
        }
    }

    private fun prepareAndPlay(sessionId: Long, resolvedUrl: String, mimeType: String?) {
        val dataSourceFactory = buildDataSourceFactory(activeUserAgent, activeReferer, activeOrigin, activeExtraHeaders)
        val mediaItemBuilder = MediaItem.Builder().setUri(resolvedUrl)
        if (!mimeType.isNullOrBlank()) {
            mediaItemBuilder.setMimeType(mimeType)
        }
        if (mimeType == MimeTypes.APPLICATION_M3U8) {
            mediaItemBuilder.setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(LIVE_TARGET_OFFSET_MS)
                    .setMinOffsetMs(LIVE_MIN_OFFSET_MS)
                    .setMaxOffsetMs(LIVE_MAX_OFFSET_MS)
                    .setMinPlaybackSpeed(LIVE_MIN_SPEED)
                    .setMaxPlaybackSpeed(LIVE_MAX_SPEED)
                    .build()
            )
        }

        val mediaItem = mediaItemBuilder.build()
        val errorPolicy = DefaultLoadErrorHandlingPolicy(MIN_LOADABLE_RETRY_COUNT)
        val mediaSource = if (mimeType == MimeTypes.APPLICATION_M3U8) {
            HlsMediaSource.Factory(dataSourceFactory)
                .setAllowChunklessPreparation(true)
                .setLoadErrorHandlingPolicy(errorPolicy)
                .createMediaSource(mediaItem)
        } else {
            DefaultMediaSourceFactory(appContext)
                .setDataSourceFactory(dataSourceFactory)
                .setLoadErrorHandlingPolicy(errorPolicy)
                .createMediaSource(mediaItem)
        }

        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
        scheduleBufferingTimeout(sessionId)
    }

    private fun buildDataSourceFactory(
        userAgent: String,
        referer: String,
        origin: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): OkHttpDataSource.Factory {
        val headers = HashMap<String, String>()
        headers["Accept"] = DEFAULT_ACCEPT_HEADER
        extraHeaders.forEach { (k, v) -> if (v.isNotBlank()) headers[k] = v }
        if (referer.isNotBlank()) {
            headers["Referer"] = referer
        }
        if (origin.isNotBlank()) {
            headers["Origin"] = origin
        }
        return OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent(userAgent.ifBlank { DEFAULT_BROWSER_UA })
            .setDefaultRequestProperties(headers)
    }

    fun setVolume(volume: Float) {
        mainHandler.post {
            exoPlayer.volume = volume.coerceIn(0f, 1f)
        }
    }

    fun setMuted(muted: Boolean) {
        setVolume(if (muted) 0f else 1f)
    }

    fun pause() {
        mainHandler.post {
            exoPlayer.playWhenReady = false
            exoPlayer.pause()
        }
    }

    fun resume() {
        mainHandler.post {
            exoPlayer.playWhenReady = true
            exoPlayer.play()
        }
    }

    fun hardStop() {
        runOnMainImmediate {
            cancelBufferingTimeout()
            activeSessionId = 0L
            activeResolvedUrl = ""
            activeMimeType = null
            activeOrigin = ""
            activeExtraHeaders = emptyMap()
            hasRetriedWithoutMimeType = false
            hasRenderedFirstFrame = false
            forbiddenRetryCandidates = emptyList()
            forbiddenRetryIndex = 0
            exoPlayer.playWhenReady = false
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            playerView.visibility = View.GONE
        }
    }

    private fun runOnMainImmediate(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
    }

    fun release() {
        cancelBufferingTimeout()
        mainHandler.post {
            exoPlayer.removeListener(playerListener)
            playerView.player = null
            exoPlayer.release()
        }
    }

    private fun scheduleBufferingTimeout(sessionId: Long) {
        cancelBufferingTimeout()
        val timeoutMs = if (hasRenderedFirstFrame) REBUFFER_TIMEOUT_MS else INITIAL_BUFFER_TIMEOUT_MS
        val timeoutSec = timeoutMs / 1000L
        val runnable = Runnable {
            if (sessionId == activeSessionId && exoPlayer.playbackState == Player.STATE_BUFFERING) {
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

        return OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .retryOnConnectionFailure(true)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .sslSocketFactory(sslContext.socketFactory, trustAllManager)
            .hostnameVerifier(permissiveVerifier)
            .addInterceptor(macroAndHeaderInterceptor)
            .build()
    }

    companion object {
        private const val PREFS_NAME = "tiviauto_player_prefs"
        private const val KEY_DEVICE_UUID = "persistent_device_uuid"
        private const val KEY_PREFER_SOFTWARE_DECODER = "prefer_software_decoder"
        private const val INITIAL_BUFFER_TIMEOUT_MS = 10_000L
        private const val REBUFFER_TIMEOUT_MS = 15_000L
        private const val LIVE_MIN_BUFFER_MS = 15_000
        private const val LIVE_MAX_BUFFER_MS = 45_000
        private const val LIVE_PLAYBACK_BUFFER_MS = 1_500
        private const val LIVE_REBUFFER_MS = 3_500
        private const val LIVE_TARGET_OFFSET_MS = 6_000L
        private const val LIVE_MIN_OFFSET_MS = 3_000L
        private const val LIVE_MAX_OFFSET_MS = 15_000L
        private const val LIVE_MIN_SPEED = 0.97f
        private const val LIVE_MAX_SPEED = 1.03f
        private const val MIN_LOADABLE_RETRY_COUNT = 3
        private const val DEFAULT_ACCEPT_HEADER = "*/*"
        private const val MAX_ERROR_MESSAGE_LENGTH = 36

        const val DEFAULT_BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val FALLBACK_PLAYER_UA = "VLC/3.0.20 LibVLC/3.0.20"

        const val DECODER_LABEL_HARDWARE = "解码模式：硬件加速"
        const val DECODER_LABEL_SOFTWARE = "解码模式：系统软解"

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

            if (withoutFragment.lowercase().contains("m3u8")) {
                return MimeTypes.APPLICATION_M3U8
            }

            val isExplicitSingleFile = path.endsWith(".mp4") ||
                path.endsWith(".mkv") ||
                path.endsWith(".ts") ||
                path.endsWith(".flv")
            if (isExplicitSingleFile) {
                return null
            }

            if (path.endsWith(".mpd")) {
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

            return rawUrl
                .replace("%5BDEVICE_ID%5D", deviceId, ignoreCase = true)
                .replace("[DEVICE_ID]", deviceId, ignoreCase = true)
                .replace("%5BUA%5D", encodedUa, ignoreCase = true)
                .replace("[UA]", encodedUa, ignoreCase = true)
                .replace("%5BGDPR%5D", "0", ignoreCase = true)
                .replace("[GDPR]", "0", ignoreCase = true)
        }
    }
}
