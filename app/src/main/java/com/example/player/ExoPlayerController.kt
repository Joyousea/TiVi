package com.example.player

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.example.model.StreamSource
import okhttp3.Interceptor
import okhttp3.OkHttpClient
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
    private val persistentDeviceId: String = loadOrCreateDeviceId(appContext)
    private val okHttpClient: OkHttpClient = buildCustomOkHttpClient()

    private val exoPlayer: ExoPlayer = ExoPlayer.Builder(appContext)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            false
        )
        .setHandleAudioBecomingNoisy(true)
        .build()

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var activeUserAgent: String = DEFAULT_BROWSER_UA

    @Volatile
    private var activeReferer: String = ""

    private var bufferingTimeoutRunnable: Runnable? = null

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            val session = activeSessionId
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
            cancelBufferingTimeout()
            callbacks.onLoadingStateChanged(session, false)
            val detail = error.cause?.localizedMessage ?: error.message ?: error.errorCodeName
            callbacks.onStreamError(session, "流媒体播放异常: $detail")
        }
    }

    init {
        playerView.player = exoPlayer
        playerView.useController = false
        playerView.keepScreenOn = true
        exoPlayer.addListener(playerListener)
    }

    fun play(sessionId: Long, source: StreamSource) {
        mainHandler.post {
            activeSessionId = sessionId
            cancelBufferingTimeout()

            activeUserAgent = source.userAgent.trim().ifBlank { DEFAULT_BROWSER_UA }
            activeReferer = source.referer.trim()

            playerView.visibility = View.VISIBLE
            callbacks.onLoadingStateChanged(sessionId, true)

            val resolvedUrl = resolveDynamicMacros(source.url, persistentDeviceId, activeUserAgent)
            val headers = HashMap<String, String>()
            if (activeReferer.isNotBlank()) {
                headers["Referer"] = activeReferer
            }

            val dataSourceFactory = OkHttpDataSource.Factory(okHttpClient)
                .setUserAgent(activeUserAgent)
                .apply {
                    if (headers.isNotEmpty()) {
                        setDefaultRequestProperties(headers)
                    }
                }

            val mediaSource = DefaultMediaSourceFactory(appContext)
                .setDataSourceFactory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(resolvedUrl))

            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            exoPlayer.setMediaSource(mediaSource)
            exoPlayer.prepare()
            exoPlayer.playWhenReady = true
            scheduleBufferingTimeout(sessionId)
        }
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
        mainHandler.post {
            cancelBufferingTimeout()
            exoPlayer.playWhenReady = false
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            playerView.visibility = View.GONE
        }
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
        val runnable = Runnable {
            if (sessionId == activeSessionId && exoPlayer.playbackState == Player.STATE_BUFFERING) {
                callbacks.onLoadingStateChanged(sessionId, false)
                callbacks.onStreamError(sessionId, "流媒体缓冲超时 (8s)")
            }
        }
        bufferingTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, BUFFERING_TIMEOUT_MS)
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
            if (existingUa.isBlank() || existingUa.contains("ExoPlayer", ignoreCase = true) ||
                existingUa.contains("AndroidXMedia3", ignoreCase = true)
            ) {
                requestBuilder.header("User-Agent", browserUa)
            }

            if (activeReferer.isNotBlank() && original.header("Referer").isNullOrBlank()) {
                requestBuilder.header("Referer", activeReferer)
            }

            chain.proceed(requestBuilder.build())
        }

        return OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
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
        private const val BUFFERING_TIMEOUT_MS = 8_000L

        const val DEFAULT_BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun loadOrCreateDeviceId(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = prefs.getString(KEY_DEVICE_UUID, null)
            if (!existing.isNullOrBlank()) return existing
            val generated = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_DEVICE_UUID, generated).apply()
            return generated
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
