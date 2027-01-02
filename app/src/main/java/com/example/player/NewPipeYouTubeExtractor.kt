package com.example.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.kiosk.KioskInfo
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import org.schabi.newpipe.extractor.stream.VideoStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SmartTube/NewPipe-backed YouTube stream & playlist extractor powered by NewPipeExtractor.
 * Performs full JS signatureCipher + n-parameter deobfuscation so VODs and author playlists
 * play natively in ExoPlayer without falling back to fragile CSS-injected WebViews.
 */
object NewPipeYouTubeExtractor {
    const val BUNDLED_NEWPIPE_APP_VERSION = "0.29.3"
    const val BUNDLED_EXTRACTOR_VERSION = "0.27.2"
    const val NEWPIPE_RELEASES_URL = "https://github.com/TeamNewPipe/NewPipe/releases/latest"
    const val EXTRACTOR_RELEASES_URL = "https://github.com/TeamNewPipe/NewPipeExtractor/releases/latest"

    private const val PREFS_NAME = "newpipe_engine_config"
    private const val KEY_LATEST_APP_VER = "latest_app_ver"
    private const val KEY_LATEST_APP_DATE = "latest_app_date"
    private const val KEY_LATEST_APP_URL = "latest_app_url"
    private const val KEY_LATEST_EXT_VER = "latest_ext_ver"
    private const val KEY_LATEST_EXT_DATE = "latest_ext_date"
    private const val KEY_LATEST_EXT_URL = "latest_ext_url"
    private const val KEY_LATEST_EXT_NOTES = "latest_ext_notes"
    private const val KEY_LAST_SYNC_AT_MS = "last_sync_at_ms"

    private const val NEWPIPE_RELEASE_API = "https://api.github.com/repos/TeamNewPipe/NewPipe/releases/latest"
    private const val EXTRACTOR_RELEASE_API = "https://api.github.com/repos/TeamNewPipe/NewPipeExtractor/releases/latest"
    private const val EXTRACT_TIMEOUT_MS = 10_000L
    private const val PLAYLIST_TIMEOUT_MS = 10_000L
    private const val UPDATE_CHECK_TIMEOUT_MS = 6_000L
    private const val MAX_RESPONSE_BYTES = 4L * 1024L * 1024L
    private const val MAX_API_BYTES = 512L * 1024L
    private const val LOG_TAG = "NewPipeYT"
    private val PLAYLISTS_TAIL_REGEX = Regex("""/playlists/?$""", RegexOption.IGNORE_CASE)
    private const val DEFAULT_DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val initialized = AtomicBoolean(false)
    private val extractSemaphore = Semaphore(1)
    private val browseSemaphore = Semaphore(2)
    private const val BROWSE_TIMEOUT_MS = 12_000L

    @Volatile
    var lastUpdateCheckResult: UpdateCheckResult? = null
        private set

    @Volatile
    var lastConfigSyncAtMs: Long = 0L
        private set

    data class UpdateCheckResult(
        val bundledAppVersion: String = BUNDLED_NEWPIPE_APP_VERSION,
        val bundledExtractorVersion: String = BUNDLED_EXTRACTOR_VERSION,
        val latestAppVersion: String? = null,
        val latestAppPublishedAt: String? = null,
        val latestAppUrl: String = NEWPIPE_RELEASES_URL,
        val latestAppNotes: String? = null,
        val latestExtractorVersion: String? = null,
        val latestExtractorPublishedAt: String? = null,
        val latestExtractorUrl: String = EXTRACTOR_RELEASES_URL,
        val latestExtractorNotes: String? = null,
        val checkSucceeded: Boolean = false
    ) {
        val hasAppUpdate: Boolean
            get() = !latestAppVersion.isNullOrBlank() && compareSemVer(latestAppVersion, bundledAppVersion) > 0

        val hasExtractorUpdate: Boolean
            get() = !latestExtractorVersion.isNullOrBlank() && compareSemVer(latestExtractorVersion, bundledExtractorVersion) > 0

        val hasAnyUpdate: Boolean
            get() = hasExtractorUpdate || hasAppUpdate
    }

    private data class ReleaseMeta(
        val version: String,
        val publishedAt: String?,
        val htmlUrl: String?,
        val notes: String?
    )

    data class ExtractedStreams(
        val hlsManifestUrl: String? = null,
        val dashManifestUrl: String? = null,
        val progressiveUrl: String? = null,
        val adaptiveVideoUrl: String? = null,
        val adaptiveAudioUrl: String? = null,
        val adaptiveVideoHeight: Int = 0,
        val fallbackProgressiveUrl: String? = null,
        val isLive: Boolean = false,
        val clientLabel: String = "NewPipe"
    ) {
        fun hasPlayableStream(): Boolean =
            !hlsManifestUrl.isNullOrBlank() ||
                !dashManifestUrl.isNullOrBlank() ||
                !progressiveUrl.isNullOrBlank() ||
                (!adaptiveVideoUrl.isNullOrBlank() && !adaptiveAudioUrl.isNullOrBlank()) ||
                !fallbackProgressiveUrl.isNullOrBlank()
    }

    private val sharedClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun safeWarn(msg: String, err: Throwable? = null) {
        runCatching {
            if (err != null) {
                android.util.Log.w(LOG_TAG, "$msg: ${err.javaClass.simpleName}: ${err.message}")
            } else {
                android.util.Log.w(LOG_TAG, msg)
            }
        }
    }

    fun ensureInitialized(httpClient: OkHttpClient? = null) {
        if (initialized.compareAndSet(false, true)) {
            runCatching {
                NewPipe.init(
                    OkHttpNewPipeDownloader(httpClient ?: sharedClient),
                    Localization("zh", "TW"),
                    ContentCountry("TW")
                )
            }.onFailure { err ->
                initialized.set(false)
                safeWarn("NewPipe.init failed", err)
            }
        }
    }

    /** Re-initializes the built-in NewPipeExtractor core cleanly after cache reset or network change. */
    fun resetAndReinitialize(httpClient: OkHttpClient? = null): Boolean = runCatching {
        initialized.set(false)
        NewPipe.init(
            OkHttpNewPipeDownloader(httpClient ?: sharedClient),
            Localization("zh", "TW"),
            ContentCountry("TW")
        )
        initialized.set(true)
        true
    }.getOrDefault(false)

    /** Lightweight self-check verifying the bundled NewPipeExtractor YouTube service responds properly. */
    suspend fun runQuickHealthCheck(httpClient: OkHttpClient? = null): Boolean = withContext(Dispatchers.IO) {
        withTimeoutOrNull(UPDATE_CHECK_TIMEOUT_MS) {
            runCatching {
                ensureInitialized(httpClient)
                val yt = ServiceList.YouTube
                yt.serviceInfo != null && yt.streamLHFactory != null
            }.getOrDefault(false)
        } ?: false
    }

    /** Loads persisted non-executable release metadata and sync timestamp on app startup. */
    fun loadPersistedConfig(context: android.content.Context) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            lastConfigSyncAtMs = prefs.getLong(KEY_LAST_SYNC_AT_MS, 0L)
            val extVer = prefs.getString(KEY_LATEST_EXT_VER, null)?.takeIf { it.isNotBlank() }
            val appVer = prefs.getString(KEY_LATEST_APP_VER, null)?.takeIf { it.isNotBlank() }
            if (extVer != null || appVer != null) {
                lastUpdateCheckResult = UpdateCheckResult(
                    bundledAppVersion = BUNDLED_NEWPIPE_APP_VERSION,
                    bundledExtractorVersion = BUNDLED_EXTRACTOR_VERSION,
                    latestAppVersion = appVer,
                    latestAppPublishedAt = prefs.getString(KEY_LATEST_APP_DATE, null)?.takeIf { it.isNotBlank() },
                    latestAppUrl = prefs.getString(KEY_LATEST_APP_URL, null)?.takeIf { it.startsWith("https://") }
                        ?: NEWPIPE_RELEASES_URL,
                    latestExtractorVersion = extVer,
                    latestExtractorPublishedAt = prefs.getString(KEY_LATEST_EXT_DATE, null)?.takeIf { it.isNotBlank() },
                    latestExtractorUrl = prefs.getString(KEY_LATEST_EXT_URL, null)?.takeIf { it.startsWith("https://") }
                        ?: EXTRACTOR_RELEASES_URL,
                    latestExtractorNotes = prefs.getString(KEY_LATEST_EXT_NOTES, null)?.takeIf { it.isNotBlank() },
                    checkSucceeded = true
                )
            }
        }
    }

    /** Persists plain release metadata (no executable code) across app restarts. */
    fun savePersistedConfig(
        context: android.content.Context,
        result: UpdateCheckResult,
        syncedAtMs: Long = System.currentTimeMillis()
    ) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            prefs.edit().apply {
                putLong(KEY_LAST_SYNC_AT_MS, syncedAtMs)
                if (result.checkSucceeded) {
                    putString(KEY_LATEST_APP_VER, result.latestAppVersion)
                    putString(KEY_LATEST_APP_DATE, result.latestAppPublishedAt)
                    putString(KEY_LATEST_APP_URL, result.latestAppUrl)
                    putString(KEY_LATEST_EXT_VER, result.latestExtractorVersion)
                    putString(KEY_LATEST_EXT_DATE, result.latestExtractorPublishedAt)
                    putString(KEY_LATEST_EXT_URL, result.latestExtractorUrl)
                    putString(KEY_LATEST_EXT_NOTES, result.latestExtractorNotes)
                }
            }.apply()
            lastConfigSyncAtMs = syncedAtMs
            if (result.checkSucceeded) {
                lastUpdateCheckResult = result
            }
        }
    }

    /**
     * Checks TeamNewPipe official GitHub Releases for newer NewPipe / NewPipeExtractor versions.
     * Note: Never downloads or dynamically loads external .jar/.dex/.apk executables (Play DCL compliant).
     */
    suspend fun checkForUpdates(
        httpClient: OkHttpClient? = null,
        context: android.content.Context? = null
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val client = httpClient ?: sharedClient
        val appMeta = withTimeoutOrNull(UPDATE_CHECK_TIMEOUT_MS) { fetchLatestReleaseMeta(client, NEWPIPE_RELEASE_API) }
        val extMeta = withTimeoutOrNull(UPDATE_CHECK_TIMEOUT_MS) { fetchLatestReleaseMeta(client, EXTRACTOR_RELEASE_API) }
        val result = UpdateCheckResult(
            bundledAppVersion = BUNDLED_NEWPIPE_APP_VERSION,
            bundledExtractorVersion = BUNDLED_EXTRACTOR_VERSION,
            latestAppVersion = appMeta?.version,
            latestAppPublishedAt = appMeta?.publishedAt,
            latestAppUrl = appMeta?.htmlUrl?.takeIf { it.startsWith("https://") } ?: NEWPIPE_RELEASES_URL,
            latestAppNotes = appMeta?.notes,
            latestExtractorVersion = extMeta?.version,
            latestExtractorPublishedAt = extMeta?.publishedAt,
            latestExtractorUrl = extMeta?.htmlUrl?.takeIf { it.startsWith("https://") } ?: EXTRACTOR_RELEASES_URL,
            latestExtractorNotes = extMeta?.notes,
            checkSucceeded = appMeta != null || extMeta != null
        )
        if (result.checkSucceeded) {
            lastUpdateCheckResult = result
            if (context != null) {
                savePersistedConfig(context, result)
            }
        }
        result
    }

    private fun fetchLatestReleaseMeta(client: OkHttpClient, apiUrl: String): ReleaseMeta? = runCatching {
        val req = okhttp3.Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "TiviAutoPro-NewPipeChecker/1.0")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = readBodyBounded(resp.body, MAX_API_BYTES)
            if (body.isBlank()) return@use null
            val json = org.json.JSONObject(body)
            val tag = json.optString("tag_name").trim()
            if (tag.isBlank()) return@use null
            val cleanVer = tag.removePrefix("v").removePrefix("V").trim()
            val pubDate = json.optString("published_at").takeIf { it.length >= 10 }?.take(10)
            val htmlUrl = json.optString("html_url").takeIf { it.startsWith("https://") }
            val notes = json.optString("body").trim().takeIf { it.isNotBlank() }?.take(360)
            ReleaseMeta(
                version = cleanVer,
                publishedAt = pubDate,
                htmlUrl = htmlUrl,
                notes = notes
            )
        }
    }.getOrNull()

    /** Compares two semantic version strings (e.g. "v0.27.2" vs "0.27.1"). Returns >0 if a > b. */
    fun compareSemVer(a: String, b: String): Int {
        fun parseParts(raw: String): List<Int> {
            val core = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-').substringBefore('+')
            return core.split('.').mapNotNull { it.trim().toIntOrNull() }
        }
        val pa = parseParts(a)
        val pb = parseParts(b)
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    suspend fun extractStreams(
        videoUrl: String,
        maxHeight: Int = 720,
        preferLive: Boolean = false,
        httpClient: OkHttpClient? = null
    ): ExtractedStreams? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(EXTRACT_TIMEOUT_MS) {
            extractSemaphore.withPermit {
                runCatching {
                    ensureInitialized(httpClient)
                    val info = StreamInfo.getInfo(ServiceList.YouTube, videoUrl)
                val isLive = preferLive ||
                    info.streamType == StreamType.LIVE_STREAM ||
                    info.streamType == StreamType.AUDIO_LIVE_STREAM
                val capHeight = maxHeight.coerceIn(360, 1080)

                val hls = info.hlsUrl?.trim()?.takeIf { isHttpUrl(it) }
                val dash = info.dashMpdUrl?.trim()?.takeIf { isHttpUrl(it) }

                if (isLive) {
                    if (hls != null || dash != null) {
                        return@runCatching ExtractedStreams(
                            hlsManifestUrl = hls,
                            dashManifestUrl = dash,
                            isLive = true
                        )
                    }
                    return@runCatching null
                }

                // VOD / author playlist: choose best progressive >=480p, else adaptive H.264/VP9 + AAC/Opus,
                // else DASH/HLS manifest, else 360p progressive fallback.
                val muxed = info.videoStreams.filter { it.isUrl && isHttpUrl(it.content) }
                val bestHighMuxed = pickBestVideoStream(
                    streams = muxed.filter { parseHeight(it) in 480..capHeight },
                    capHeight = capHeight
                )
                val bestAnyMuxed = bestHighMuxed ?: pickBestVideoStream(
                    streams = muxed,
                    capHeight = capHeight
                )

                val videoOnly = info.videoOnlyStreams.filter { it.isUrl && isHttpUrl(it.content) }
                val audioOnly = info.audioStreams.filter { it.isUrl && isHttpUrl(it.content) }
                val bestAdaptiveVideo = pickBestVideoStream(videoOnly, capHeight)
                val bestAdaptiveAudio = pickBestAudioStream(audioOnly)

                val bestAdaptiveHeight = bestAdaptiveVideo?.let { parseHeight(it) } ?: 0
                val useAdaptive = bestAdaptiveVideo != null &&
                    bestAdaptiveAudio != null &&
                    bestAdaptiveHeight >= (bestHighMuxed?.let { parseHeight(it) } ?: 0) &&
                    (bestAdaptiveHeight > 360 || bestAnyMuxed == null)

                when {
                    useAdaptive -> ExtractedStreams(
                        hlsManifestUrl = hls,
                        dashManifestUrl = dash,
                        adaptiveVideoUrl = bestAdaptiveVideo.content,
                        adaptiveAudioUrl = bestAdaptiveAudio.content,
                        adaptiveVideoHeight = bestAdaptiveHeight,
                        fallbackProgressiveUrl = bestAnyMuxed?.content,
                        isLive = false
                    )
                    bestHighMuxed != null -> ExtractedStreams(
                        hlsManifestUrl = hls,
                        progressiveUrl = bestHighMuxed.content,
                        dashManifestUrl = dash,
                        fallbackProgressiveUrl = bestAnyMuxed?.content,
                        isLive = false
                    )
                    dash != null -> ExtractedStreams(
                        hlsManifestUrl = hls,
                        dashManifestUrl = dash,
                        fallbackProgressiveUrl = bestAnyMuxed?.content,
                        isLive = false
                    )
                    hls != null -> ExtractedStreams(
                        hlsManifestUrl = hls,
                        fallbackProgressiveUrl = bestAnyMuxed?.content,
                        isLive = false
                    )
                    bestAnyMuxed != null -> ExtractedStreams(
                        fallbackProgressiveUrl = bestAnyMuxed.content,
                        isLive = false
                    )
                    else -> null
                }
            }.onFailure { err ->
                safeWarn("extractStreams failed for $videoUrl", err)
            }.getOrNull()
            }
        }
    }

    suspend fun extractVideoList(
        rawUrl: String,
        maxItems: Int = 40,
        httpClient: OkHttpClient? = null
    ): YouTubeStreamResolver.YouTubePlaylistInfo? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(PLAYLIST_TIMEOUT_MS) {
            extractSemaphore.withPermit {
                runCatching {
                    ensureInitialized(httpClient)
                    val normalized = YouTubeStreamResolver.normalizeYouTubeUrl(rawUrl)
                    val lower = normalized.lowercase(Locale.ROOT)
                    val withoutQuery = normalized.substringBefore('?').substringBefore('#').trimEnd('/')
                    val isPlaylistsTab = PLAYLISTS_TAIL_REGEX.containsMatchIn(withoutQuery)
                    val isPlaylist = YouTubeStreamResolver.isSinglePlaylistUrl(normalized) ||
                        (lower.contains("list=") && !isPlaylistsTab)
                if (isPlaylist) {
                    val info = PlaylistInfo.getInfo(ServiceList.YouTube, normalized)
                    val items = info.relatedItems
                        .filterIsInstance<StreamInfoItem>()
                        .take(maxItems)
                        .mapNotNull { mapStreamItem(it) }
                    if (items.isEmpty()) return@runCatching null
                    return@runCatching YouTubeStreamResolver.YouTubePlaylistInfo(
                        title = info.name.ifBlank { "YouTube 播放列表" },
                        sourceUrl = normalized,
                        videos = items
                    )
                }

                val channelUrl = YouTubeStreamResolver.stripChannelTabTail(withoutQuery)
                val channelInfo = ChannelInfo.getInfo(ServiceList.YouTube, channelUrl)
                val preferLive = lower.endsWith("/streams") || lower.endsWith("/live")
                val preferredTab = if (preferLive) ChannelTabs.LIVESTREAMS else ChannelTabs.VIDEOS
                val primaryHandler = channelInfo.tabs.firstOrNull { it.contentFilters.contains(preferredTab) }
                    ?: if (!preferLive) channelInfo.tabs.firstOrNull { it.contentFilters.contains(ChannelTabs.VIDEOS) } else null
                    ?: if (!preferLive) channelInfo.tabs.firstOrNull() else null
                if (primaryHandler != null) {
                    val tabInfo = ChannelTabInfo.getInfo(ServiceList.YouTube, primaryHandler)
                    val items = tabInfo.relatedItems
                        .filterIsInstance<StreamInfoItem>()
                        .take(maxItems)
                        .mapNotNull { mapStreamItem(it) }
                    if (items.isNotEmpty()) {
                        return@runCatching YouTubeStreamResolver.YouTubePlaylistInfo(
                            title = channelInfo.name.ifBlank { YouTubeStreamResolver.deriveFallbackTitle(normalized) },
                            sourceUrl = normalized,
                            videos = items
                        )
                    }
                }
                // If /videos is empty or unavailable on a /playlists tab, open the first PlaylistInfoItem
                val playlistsHandler = channelInfo.tabs.firstOrNull { it.contentFilters.contains(ChannelTabs.PLAYLISTS) }
                    ?: return@runCatching null
                val plTabInfo = ChannelTabInfo.getInfo(ServiceList.YouTube, playlistsHandler)
                val firstPlaylist = plTabInfo.relatedItems
                    .filterIsInstance<org.schabi.newpipe.extractor.playlist.PlaylistInfoItem>()
                    .firstOrNull { !it.url.isNullOrBlank() }
                    ?: return@runCatching null
                val plInfo = PlaylistInfo.getInfo(ServiceList.YouTube, firstPlaylist.url)
                val plItems = plInfo.relatedItems
                    .filterIsInstance<StreamInfoItem>()
                    .take(maxItems)
                    .mapNotNull { mapStreamItem(it) }
                if (plItems.isEmpty()) return@runCatching null
                YouTubeStreamResolver.YouTubePlaylistInfo(
                    title = plInfo.name.ifBlank {
                        channelInfo.name.ifBlank { YouTubeStreamResolver.deriveFallbackTitle(normalized) }
                    },
                    sourceUrl = normalized,
                    videos = plItems
                )
            }.onFailure { err ->
                safeWarn("extractVideoList failed for $rawUrl", err)
            }.getOrNull()
            }
        }
    }

    data class YouTubeBrowseItem(
        val videoId: String,
        val title: String,
        val uploaderName: String,
        val durationText: String,
        val metaText: String,
        val thumbnailUrl: String,
        val isLive: Boolean,
        val viewCountText: String = ""
    ) {
        fun toVideoItem(): YouTubeStreamResolver.YouTubeVideoItem =
            YouTubeStreamResolver.YouTubeVideoItem(
                videoId = videoId,
                title = title,
                durationText = durationText,
                metaText = metaText.ifBlank { viewCountText },
                isLive = isLive,
                thumbnailUrl = thumbnailUrl,
                uploaderName = uploaderName
            )
    }

    suspend fun searchVideos(
        query: String,
        maxItems: Int = 24,
        httpClient: OkHttpClient? = null
    ): List<YouTubeBrowseItem> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return@withContext emptyList()
        withTimeoutOrNull(BROWSE_TIMEOUT_MS) {
            browseSemaphore.withPermit {
                runCatching {
                    ensureInitialized(httpClient)
                    val handler = ServiceList.YouTube.searchQHFactory
                        .fromQuery(cleanQuery, listOf("videos"), "")
                    val info = SearchInfo.getInfo(ServiceList.YouTube, handler)
                    info.relatedItems
                        .filterIsInstance<StreamInfoItem>()
                        .mapNotNull { mapBrowseItem(it) }
                        .distinctBy { it.videoId }
                        .take(maxItems)
                }.onFailure { err ->
                    safeWarn("searchVideos failed for '$cleanQuery'", err)
                }.getOrDefault(emptyList())
            }
        } ?: emptyList()
    }

    suspend fun fetchTrendingVideos(
        maxItems: Int = 24,
        httpClient: OkHttpClient? = null
    ): List<YouTubeBrowseItem> = withContext(Dispatchers.IO) {
        withTimeoutOrNull(BROWSE_TIMEOUT_MS) {
            browseSemaphore.withPermit {
                runCatching {
                    ensureInitialized(httpClient)
                    val yt = ServiceList.YouTube
                    val kioskList = yt.kioskList
                    val kioskId = kioskList.defaultKioskId.ifBlank { "Trending" }
                    val extractor = kioskList.getExtractorById(kioskId, null)
                        ?: kioskList.defaultKioskExtractor
                    val info = KioskInfo.getInfo(extractor)
                    val items = info.relatedItems
                        .filterIsInstance<StreamInfoItem>()
                        .mapNotNull { mapBrowseItem(it) }
                        .distinctBy { it.videoId }
                        .take(maxItems)
                    if (items.isNotEmpty()) return@runCatching items
                    emptyList()
                }.onFailure { err ->
                    safeWarn("fetchTrendingVideos kiosk failed", err)
                }.getOrDefault(emptyList())
            }
        } ?: emptyList()
    }

    private fun mapBrowseItem(item: StreamInfoItem): YouTubeBrowseItem? {
        val url = item.url.ifBlank { return null }
        val id = YouTubeStreamResolver.extractDirectVideoId(url) ?: return null
        val isLive = item.streamType == StreamType.LIVE_STREAM ||
            item.streamType == StreamType.AUDIO_LIVE_STREAM
        val dur = if (!isLive && item.duration > 0) formatDuration(item.duration) else ""
        val thumb = item.thumbnails.lastOrNull()?.url?.takeIf { it.startsWith("http") }
            ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        val viewsText = if (item.viewCount >= 0) formatCompactCount(item.viewCount, isLive) else ""
        return YouTubeBrowseItem(
            videoId = id,
            title = item.name.trim().ifBlank { id },
            uploaderName = item.uploaderName.orEmpty().trim(),
            durationText = dur,
            metaText = item.textualUploadDate.orEmpty().trim(),
            thumbnailUrl = thumb,
            isLive = isLive,
            viewCountText = viewsText
        )
    }

    private fun formatCompactCount(count: Long, isLive: Boolean): String {
        val suffix = if (isLive) " 人在看" else " 次观看"
        return when {
            count >= 100_000_000L -> String.format(Locale.US, "%.1f亿%s", count / 100_000_000.0, suffix)
            count >= 10_000L -> String.format(Locale.US, "%.1f万%s", count / 10_000.0, suffix)
            count > 0L -> "$count$suffix"
            else -> ""
        }
    }

    private fun mapStreamItem(item: StreamInfoItem): YouTubeStreamResolver.YouTubeVideoItem? {
        val url = item.url.ifBlank { return null }
        val id = YouTubeStreamResolver.extractDirectVideoId(url) ?: return null
        val isLive = item.streamType == StreamType.LIVE_STREAM ||
            item.streamType == StreamType.AUDIO_LIVE_STREAM
        val dur = if (!isLive && item.duration > 0) formatDuration(item.duration) else ""
        val meta = item.textualUploadDate.orEmpty()
        val thumb = item.thumbnails.lastOrNull()?.url?.takeIf { it.startsWith("http") }
            ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        return YouTubeStreamResolver.YouTubeVideoItem(
            videoId = id,
            title = item.name.trim().ifBlank { id },
            durationText = dur,
            metaText = meta,
            isLive = isLive,
            thumbnailUrl = thumb,
            uploaderName = item.uploaderName.orEmpty().trim()
        )
    }

    private fun formatDuration(totalSec: Long): String {
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun pickBestVideoStream(streams: List<VideoStream>, capHeight: Int): VideoStream? {
        if (streams.isEmpty()) return null
        val withinCap = streams.filter { parseHeight(it) in 1..capHeight }
        val pool = if (withinCap.isNotEmpty()) withinCap else streams
        return pool.maxWithOrNull(
            compareBy<VideoStream> { parseHeight(it) }
                .thenBy { videoCodecRank(it) }
                .thenBy { it.bitrate }
        )
    }

    private fun pickBestAudioStream(streams: List<AudioStream>): AudioStream? {
        if (streams.isEmpty()) return null
        return streams.maxWithOrNull(
            compareBy<AudioStream> { audioCodecRank(it) }
                .thenBy { if (it.averageBitrate in 1..192) it.averageBitrate else 0 }
        )
    }

    private fun videoCodecRank(stream: VideoStream): Int {
        val mime = stream.format?.mimeType.orEmpty().lowercase(Locale.ROOT)
        val codec = stream.codec.orEmpty().lowercase(Locale.ROOT)
        return when {
            mime.contains("mp4") || codec.contains("avc1") || codec.contains("h264") -> 3
            mime.contains("webm") || codec.contains("vp9") || codec.contains("vp09") -> 2
            codec.contains("av01") -> 1
            else -> 0
        }
    }

    private fun audioCodecRank(stream: AudioStream): Int {
        val mime = stream.format?.mimeType.orEmpty().lowercase(Locale.ROOT)
        return when {
            mime.contains("mp4") || mime.contains("m4a") || mime.contains("mp4a") -> 2
            mime.contains("webm") || mime.contains("opus") -> 1
            else -> 0
        }
    }

    @Suppress("DEPRECATION")
    private fun parseHeight(stream: VideoStream): Int {
        if (stream.height > 0) return stream.height
        val res = stream.resolution.orEmpty()
        return Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE).find(res)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

    private class OkHttpNewPipeDownloader(
        private val client: OkHttpClient
    ) : Downloader() {
        override fun execute(request: Request): Response {
            val httpMethod = request.httpMethod()
            val url = request.url()
            val headers = request.headers()
            val dataToSend = request.dataToSend()

            val body = dataToSend?.toRequestBody(
                headers["Content-Type"]?.firstOrNull()?.toMediaTypeOrNull()
            )
            val reqBuilder = okhttp3.Request.Builder()
                .method(httpMethod, if (httpMethod == "POST" || httpMethod == "PUT") {
                    body ?: ByteArray(0).toRequestBody(null)
                } else {
                    null
                })
                .url(url)
                .header("User-Agent", DEFAULT_DESKTOP_UA)

            for ((headerName, headerValues) in headers) {
                if (headerName.equals("User-Agent", ignoreCase = true)) {
                    headerValues.firstOrNull()?.let { reqBuilder.header("User-Agent", it) }
                } else if (headerValues.size > 1) {
                    reqBuilder.removeHeader(headerName)
                    headerValues.forEach { reqBuilder.addHeader(headerName, it) }
                } else if (headerValues.size == 1) {
                    reqBuilder.header(headerName, headerValues[0])
                }
            }
            if (headers.keys.none { it.equals("Accept-Language", ignoreCase = true) }) {
                reqBuilder.header("Accept-Language", "en-US,en;q=0.9,zh-TW;q=0.8")
            }

            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 429) {
                    throw ReCaptchaException("reCaptcha Challenge requested", url)
                }
                val responseBody = readBodyBounded(resp.body, MAX_RESPONSE_BYTES)
                val latestUrl = resp.request.url.toString()
                return Response(
                    resp.code,
                    resp.message,
                    toMultimap(resp.headers),
                    responseBody,
                    latestUrl
                )
            }
        }

        private fun toMultimap(headers: Headers): Map<String, List<String>> = headers.toMultimap()
    }

    private fun readBodyBounded(body: okhttp3.ResponseBody, maxBytes: Long): String {
        val source = body.source()
        val buffer = okio.Buffer()
        var total = 0L
        while (total < maxBytes) {
            val remaining = maxBytes - total
            val chunk = source.read(buffer, minOf(32_768L, remaining))
            if (chunk <= 0L) break
            total += chunk
        }
        return buffer.readUtf8()
    }
}
