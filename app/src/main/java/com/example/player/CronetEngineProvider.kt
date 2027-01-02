package com.example.player

import android.content.Context
import android.util.Log
import com.google.android.gms.net.CronetProviderInstaller
import org.chromium.net.CronetEngine
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Provides a shared Chromium CronetEngine configured for HTTP/3 (QUIC) streaming
 * against YouTube / Google Video CDN endpoints. Gracefully returns null when Play Services
 * Cronet is unavailable (e.g., AOSP boxes without GMS or JVM Robolectric tests), allowing
 * ExoPlayerController to seamlessly fall back to OkHttp 5.5.1.
 */
object CronetEngineProvider {
    private const val TAG = "CronetEngineProvider"

    private val QUIC_HINT_HOSTS = listOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "googlevideo.com",
        "youtubei.googleapis.com",
        "ytimg.com",
        "i.ytimg.com"
    )

    @Volatile
    var disabled: Boolean = false

    @Volatile
    private var cachedEngine: CronetEngine? = null

    @Volatile
    private var initAttempted: Boolean = false

    private val installStarted = AtomicBoolean(false)

    val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "tivi-cronet-io").apply { isDaemon = true }
    }

    fun warmUpAsync(context: Context) {
        if (disabled) return
        val appContext = context.applicationContext ?: context
        if (!installStarted.compareAndSet(false, true)) return
        executor.execute {
            if (disabled) return@execute
            runCatching {
                CronetProviderInstaller.installProvider(appContext)
            }.onFailure {
                Log.i(TAG, "Play Services Cronet provider unavailable; OkHttp 5 fallback active: ${it.message}")
            }
            getOrNull(appContext)
        }
    }

    fun getOrNull(context: Context): CronetEngine? {
        if (disabled) return null
        cachedEngine?.let { return it }
        if (initAttempted) return null
        synchronized(this) {
            if (disabled) return null
            cachedEngine?.let { return it }
            if (initAttempted) return null
            initAttempted = true
            val appContext = context.applicationContext ?: context
            val engine = runCatching {
                val builder = CronetEngine.Builder(appContext)
                    .enableQuic(true)
                    .enableHttp2(true)
                    .enableBrotli(true)
                    .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISABLED, 0)
                QUIC_HINT_HOSTS.forEach { host ->
                    builder.addQuicHint(host, 443, 443)
                }
                builder.build()
            }.onFailure {
                Log.i(TAG, "CronetEngine init skipped; using OkHttp 5.5.1 stack: ${it.message}")
            }.getOrNull()
            cachedEngine = engine
            if (engine != null) {
                Log.i(TAG, "Cronet HTTP/3 (QUIC) initialized: ${engine.versionString}")
            }
            return engine
        }
    }

    /** Non-blocking read of an already-warmed CronetEngine; safe to call on the main thread. */
    fun getIfReady(): CronetEngine? = if (disabled) null else cachedEngine

    fun isQuicReady(): Boolean = !disabled && cachedEngine != null

    fun transportLabel(): String =
        if (!disabled && cachedEngine != null) "HTTP/3 · QUIC" else "OkHttp 5 · H2"
}
