package com.example.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Deep multi-client YouTube resolver optimized for real Android devices facing
 * LOGIN_REQUIRED / bot-check / Error 150-153 restrictions.
 *
 * Key capabilities:
 * 1) Supports watch?v=, youtu.be/, /live/{id}, /shorts/{id}, /embed/{id}, /v/{id},
 *    /@handle/live, /@handle/streams, /channel/UC.../live, and bare /@handle URLs (CJK-safe).
 * 2) Extracts live session VISITOR_DATA from YouTube HTML and forwards WebView cookies
 *    (plus Google SAPISIDHASH Authorization header when signed in) so authenticated
 *    sessions bypass bot walls directly inside ExoPlayer HD HLS.
 * 3) Rotates across 6 InnerTube clients (ANDROID_VR, IOS, VISIONOS,
 *    TVHTML5_SIMPLY_EMBEDDED_PLAYER, WEB_EMBEDDED_PLAYER, ANDROID) with accurate
 *    per-client X-YouTube-Client-Name/Version headers and per-client cooldowns.
 * 4) Provides first-party embed HTML wrapper (with strict-origin-when-cross-origin
 *    to eliminate Error 153), mobile watch URL (m.youtube.com), and desktop watch URL
 *    for multi-stage WebView fallback when InnerTube is blocked.
 */
class YouTubeStreamResolver(
    private val httpClient: OkHttpClient = buildDefaultClient(),
    private val cookieProvider: (String) -> String? = { null },
    private val htmlHttpClient: OkHttpClient = buildHtmlClient()
) {
    enum class YouTubeQualityPref(
        val key: String,
        val ytQuality: String,
        val maxHeight: Int,
        val shortLabel: String,
        val displayLabel: String
    ) {
        AUTO("auto", "auto", 0, "自动", "自动（手机/平板默认 720p，TV 端默认 1080p）"),
        Q_1080P("hd1080", "hd1080", 1080, "1080p", "1080p 高清"),
        Q_720P("hd720", "hd720", 720, "720p", "720p 流畅"),
        Q_480P("large", "large", 480, "480p", "480p 标清"),
        Q_360P("medium", "medium", 360, "360p", "360p 省流");

        companion object {
            fun fromKey(key: String?): YouTubeQualityPref {
                return values().firstOrNull { it.key.equals(key, ignoreCase = true) } ?: AUTO
            }

            fun resolveEffective(pref: YouTubeQualityPref, isTv: Boolean): YouTubeQualityPref {
                return if (pref == AUTO) {
                    if (isTv) Q_1080P else Q_720P
                } else {
                    pref
                }
            }
        }
    }

    data class YouTubeVideoItem(
        val videoId: String,
        val title: String,
        val durationText: String = "",
        val metaText: String = "",
        val isLive: Boolean = false,
        val thumbnailUrl: String = "",
        val uploaderName: String = ""
    ) {
        fun watchUrl(): String = buildWatchUrl(videoId)
    }

    data class YouTubePlaylistInfo(
        val title: String,
        val sourceUrl: String,
        val videos: List<YouTubeVideoItem>
    )

    data class ParsedVideo(
        val videoId: String,
        val isLive: Boolean,
        val source: String
    )

    data class AdaptiveStreamPair(
        val videoUrl: String,
        val audioUrl: String,
        val videoHeight: Int,
        val videoMime: String = "",
        val audioMime: String = ""
    )

    data class ResolvedYouTube(
        val videoId: String,
        val hlsManifestUrl: String?,
        val embedUrl: String,
        val watchUrl: String,
        val isLive: Boolean,
        val hlsUserAgent: String? = null,
        val mobileWatchUrl: String = buildMobileWatchUrl(videoId),
        val hlsExtraHeaders: Map<String, String> = emptyMap(),
        val requiresLogin: Boolean = false,
        val resolvedClientName: String = "",
        val adaptiveVideoUrl: String? = null,
        val adaptiveAudioUrl: String? = null,
        val adaptiveVideoHeight: Int = 0,
        val fallbackProgressiveUrl: String? = null,
        val dashManifestUrl: String? = null
    ) {
        fun hasNativePlayableStream(): Boolean =
            !hlsManifestUrl.isNullOrBlank() ||
                !dashManifestUrl.isNullOrBlank() ||
                (!adaptiveVideoUrl.isNullOrBlank() && !adaptiveAudioUrl.isNullOrBlank()) ||
                !fallbackProgressiveUrl.isNullOrBlank()
    }

    private data class CacheEntry(
        val resolved: ResolvedYouTube,
        val expiresAtMs: Long,
        val maxHeight: Int = 1080
    )

    private data class PlaylistCacheEntry(
        val info: YouTubePlaylistInfo,
        val expiresAtMs: Long
    )

    private data class ParsedVideoCacheEntry(
        val parsed: ParsedVideo,
        val expiresAtMs: Long
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val playlistCache = ConcurrentHashMap<String, PlaylistCacheEntry>()
    private val parsedVideoHintCache = ConcurrentHashMap<String, ParsedVideoCacheEntry>()
    // Per-client cooldown so one blocked client never kills the other 5 clients.
    private val clientCooldownUntilMs = ConcurrentHashMap<String, Long>()
    @Volatile private var cachedVisitorData: String = ""
    @Volatile private var visitorDataExpiresAtMs: Long = 0L

    fun isInnerTubeCoolingDown(): Boolean {
        val now = System.currentTimeMillis()
        if (hasSignedInCookie()) return false
        return INNERTUBE_CLIENTS.all { spec ->
            (clientCooldownUntilMs[spec.clientName] ?: 0L) > now
        }
    }

    /** Evicts a single cached resolution (e.g. after a dead/403 googlevideo URL fails playback). */
    fun invalidateUrl(rawUrl: String) {
        val original = rawUrl.trim()
        if (original.isBlank()) return
        val normalized = normalizeYouTubeUrl(original)
        cache.remove(original)
        cache.remove(normalized)
    }

    /** Clears all cached resolutions and cooldowns (e.g. immediately after YouTube login). */
    fun invalidateCachesAndCooldown() {
        cache.clear()
        playlistCache.clear()
        parsedVideoHintCache.clear()
        clientCooldownUntilMs.clear()
        cachedVisitorData = ""
        visitorDataExpiresAtMs = 0L
    }

    /** Zero-hop cache read for already-parsed YouTube playlist / channel videos metadata. */
    fun getCachedPlaylist(rawUrl: String): YouTubePlaylistInfo? {
        val normalized = normalizeYouTubeUrl(rawUrl)
        val entry = playlistCache[normalized] ?: playlistCache[rawUrl.trim()] ?: return null
        return if (System.currentTimeMillis() <= entry.expiresAtMs) {
            entry.info
        } else {
            playlistCache.remove(normalized)
            playlistCache.remove(rawUrl.trim())
            null
        }
    }

    private fun storePlaylistCache(rawUrl: String, normalized: String, info: YouTubePlaylistInfo) {
        val exp = System.currentTimeMillis() + CACHE_PLAYLIST_TTL_MS
        playlistCache[normalized] = PlaylistCacheEntry(info, exp)
        if (rawUrl.trim() != normalized) {
            playlistCache[rawUrl.trim()] = PlaylistCacheEntry(info, exp)
        }
    }

    private fun getCachedParsedVideoHint(rawUrl: String): ParsedVideo? {
        val normalized = normalizeYouTubeUrl(rawUrl)
        val entry = parsedVideoHintCache[normalized] ?: parsedVideoHintCache[rawUrl.trim()] ?: return null
        return if (System.currentTimeMillis() <= entry.expiresAtMs) {
            entry.parsed
        } else {
            parsedVideoHintCache.remove(normalized)
            parsedVideoHintCache.remove(rawUrl.trim())
            null
        }
    }

    private fun storeParsedVideoHint(rawUrl: String, normalized: String, parsed: ParsedVideo) {
        val exp = System.currentTimeMillis() + CACHE_EMBED_TTL_MS
        parsedVideoHintCache[normalized] = ParsedVideoCacheEntry(parsed, exp)
        if (rawUrl.trim() != normalized) {
            parsedVideoHintCache[rawUrl.trim()] = ParsedVideoCacheEntry(parsed, exp)
        }
    }

    /** Synchronous zero-hop cache read for instant zapping onto already-resolved YouTube channels. */
    fun getCached(rawUrl: String): ResolvedYouTube? {
        val trimmed = normalizeYouTubeUrl(rawUrl)
        if (!isYouTubeUrl(trimmed)) return null
        val entry = cache[trimmed] ?: cache[rawUrl.trim()] ?: return null
        return if (System.currentTimeMillis() <= entry.expiresAtMs) {
            entry.resolved
        } else {
            cache.remove(trimmed)
            cache.remove(rawUrl.trim())
            null
        }
    }

    /** Background pre-resolution for adjacent YouTube channels without blocking active playback. */
    suspend fun prewarm(rawUrl: String) {
        val trimmed = normalizeYouTubeUrl(rawUrl)
        if (!isYouTubeUrl(trimmed)) return
        // Only prewarm direct videoId URLs in the background; skip multi-MB /streams, /videos, /playlists, /live HTML pages
        // so background zapping hints never starve active playback bandwidth, trigger 429 limits, or cause OOM spikes.
        if (extractDirectVideoId(trimmed) == null) return
        if (getCached(trimmed) != null) return
        if (isInnerTubeCoolingDown()) return
        runCatching { resolve(trimmed) }
    }

    suspend fun resolve(
        rawUrl: String,
        maxHeight: Int = 1080,
        skipInnerTube: Boolean = false,
        knownIsLive: Boolean? = null
    ): ResolvedYouTube? = withContext(Dispatchers.IO) {
        val original = rawUrl.trim()
        val normalized = normalizeYouTubeUrl(original)
        if (!isYouTubeUrl(normalized)) return@withContext null

        val now = System.currentTimeMillis()
        val effectiveMaxHeight = maxHeight.coerceIn(360, 1080)
        (cache[normalized] ?: cache[original])?.let { entry ->
            val heightMatches = entry.maxHeight == effectiveMaxHeight || !entry.resolved.hasNativePlayableStream()
            if (now <= entry.expiresAtMs && heightMatches && (!skipInnerTube || !entry.resolved.hasNativePlayableStream())) {
                return@withContext entry.resolved
            }
            if (now > entry.expiresAtMs || !heightMatches) {
                cache.remove(normalized)
                cache.remove(original)
            }
        }

        val parsed: ParsedVideo = extractDirectVideoId(normalized)?.let { directId ->
            val looksLive = knownIsLive ?: normalized.contains("/live/", ignoreCase = true)
            ParsedVideo(directId, isLive = looksLive, source = "direct")
        } ?: resolveChannelVideo(normalized)?.let { p ->
            if (knownIsLive != null) p.copy(isLive = knownIsLive) else p
        } ?: return@withContext null

        val inner = if (skipInnerTube) {
            InnerTubeAttemptResult()
        } else {
            tryFetchInnerTubeStream(parsed.videoId, parsed.isLive, effectiveMaxHeight)
        }
        val innerHasNative = !inner.streamUrl.isNullOrBlank() ||
            (!inner.adaptiveVideoUrl.isNullOrBlank() && !inner.adaptiveAudioUrl.isNullOrBlank()) ||
            !inner.fallbackProgressiveUrl.isNullOrBlank()
        val newPipe = if (!skipInnerTube && !innerHasNative) {
            NewPipeYouTubeExtractor.extractStreams(
                videoUrl = buildWatchUrl(parsed.videoId),
                maxHeight = effectiveMaxHeight,
                preferLive = parsed.isLive
            )?.takeIf { it.hasPlayableStream() }
        } else {
            null
        }
        val result = if (newPipe != null) {
            ResolvedYouTube(
                videoId = parsed.videoId,
                hlsManifestUrl = newPipe.hlsManifestUrl,
                embedUrl = buildEmbedUrl(parsed.videoId),
                watchUrl = buildWatchUrl(parsed.videoId),
                isLive = parsed.isLive || newPipe.isLive,
                hlsUserAgent = null,
                mobileWatchUrl = buildMobileWatchUrl(parsed.videoId),
                hlsExtraHeaders = emptyMap(),
                requiresLogin = false,
                resolvedClientName = newPipe.clientLabel,
                adaptiveVideoUrl = newPipe.adaptiveVideoUrl,
                adaptiveAudioUrl = newPipe.adaptiveAudioUrl,
                adaptiveVideoHeight = newPipe.adaptiveVideoHeight,
                fallbackProgressiveUrl = newPipe.progressiveUrl ?: newPipe.fallbackProgressiveUrl,
                dashManifestUrl = newPipe.dashManifestUrl
            )
        } else {
            ResolvedYouTube(
                videoId = parsed.videoId,
                hlsManifestUrl = inner.streamUrl,
                embedUrl = buildEmbedUrl(parsed.videoId),
                watchUrl = buildWatchUrl(parsed.videoId),
                isLive = parsed.isLive,
                hlsUserAgent = inner.userAgent,
                mobileWatchUrl = buildMobileWatchUrl(parsed.videoId),
                hlsExtraHeaders = inner.streamHeaders,
                requiresLogin = inner.requiresLogin,
                resolvedClientName = inner.clientName,
                adaptiveVideoUrl = inner.adaptiveVideoUrl,
                adaptiveAudioUrl = inner.adaptiveAudioUrl,
                adaptiveVideoHeight = inner.adaptiveVideoHeight,
                fallbackProgressiveUrl = inner.fallbackProgressiveUrl
            )
        }
        val hasNative = result.hasNativePlayableStream()
        val ttl = when {
            hasNative -> CACHE_HLS_TTL_MS
            result.requiresLogin -> CACHE_LOGIN_REQUIRED_TTL_MS
            else -> CACHE_EMPTY_STREAM_TTL_MS
        }
        cache[normalized] = CacheEntry(result, now + ttl, effectiveMaxHeight)
        if (original != normalized) {
            cache[original] = CacheEntry(result, now + ttl, effectiveMaxHeight)
        }
        result
    }

    /**
     * Fetches a human-friendly title for a YouTube channel or video URL (used during import).
     * Never throws; falls back cleanly to handle / hostname text.
     */
    suspend fun fetchFriendlyTitle(rawUrl: String): String = withContext(Dispatchers.IO) {
        val normalized = normalizeYouTubeUrl(rawUrl)
        if (!isYouTubeUrl(normalized)) return@withContext deriveFallbackTitle(rawUrl)

        val directId = extractDirectVideoId(normalized)
        if (directId != null) {
            fetchOEmbedTitle(buildWatchUrl(directId))?.let { return@withContext it }
        }
        fetchOEmbedTitle(encodeYouTubeUrl(normalized))?.let { return@withContext it }

        val withoutQuery = normalized.substringBefore('?').substringBefore('#').trimEnd('/')
        val isPlaylistsTab = PLAYLISTS_TAIL_REGEX.containsMatchIn(withoutQuery)
        val isVideosTab = VIDEOS_TAIL_REGEX.containsMatchIn(withoutQuery)
        val isListUrl = isYouTubePlaylistOrVideosUrl(normalized)
        val wantsLive = LIVE_TAIL_REGEX.containsMatchIn(withoutQuery) ||
            STREAMS_TAIL_REGEX.containsMatchIn(withoutQuery)
        // For /@handle/playlists, fetch /@handle/videos directly so we immediately cache the author's newest video
        val fetchTarget = if (isPlaylistsTab) {
            withoutQuery.replace(PLAYLISTS_TAIL_REGEX, "/videos")
        } else {
            normalized
        }

        val html = fetchHtmlBounded(encodeYouTubeUrl(fetchTarget))
        if (!html.isNullOrBlank()) {
            harvestVisitorData(html)
            // Seed playlist & videoId caches from the exact same HTML fetch to avoid duplicate 3MB downloads on import
            val fallbackTitle = deriveFallbackTitle(normalized)
            if (isListUrl) {
                extractPlaylistFromHtml(html, normalized, fallbackTitle, maxItems = 40)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { info ->
                        storePlaylistCache(rawUrl, normalized, info)
                        if (!wantsLive && directId == null) {
                            info.videos.firstOrNull()?.let { first ->
                                storeParsedVideoHint(rawUrl, normalized, ParsedVideo(first.videoId, isLive = first.isLive, source = "importPlaylistHtml"))
                            }
                        }
                    }
            }
            if (directId == null && getCachedParsedVideoHint(normalized) == null) {
                val preferNewest = isVideosTab || isPlaylistsTab || isSinglePlaylistUrl(normalized)
                extractVideoIdFromHtml(html, preferLiveOnly = wantsLive, preferNewestFirst = preferNewest)?.let { parsed ->
                    storeParsedVideoHint(rawUrl, normalized, parsed)
                }
            }
            extractTitleFromHtml(html)?.let { return@withContext it }
        }
        deriveFallbackTitle(normalized)
    }

    /**
     * Fetches selectable videos from a YouTube playlist or channel /videos /streams URL
     * (e.g. https://www.youtube.com/@bbc/videos or https://www.youtube.com/playlist?list=...).
     */
    suspend fun fetchVideoList(
        rawUrl: String,
        maxItems: Int = 40,
        forceRefresh: Boolean = false
    ): YouTubePlaylistInfo? = withContext(Dispatchers.IO) {
        val normalized = normalizeYouTubeUrl(rawUrl)
        if (!isYouTubeUrl(normalized)) return@withContext null
        if (!forceRefresh) {
            getCachedPlaylist(normalized)?.let { return@withContext it }
        }
        val fallbackTitle = deriveFallbackTitle(normalized)
        val listId = extractPlaylistIdFromUrl(normalized)
        if (listId != null && !listId.startsWith("RD", ignoreCase = true)) {
            val playlistUrl = "https://www.youtube.com/playlist?list=$listId"
            val html = fetchHtmlBounded(playlistUrl, useDesktopUa = true)
            if (!html.isNullOrBlank()) {
                harvestVisitorData(html)
                extractPlaylistFromHtml(html, playlistUrl, fallbackTitle, maxItems)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { info ->
                        storePlaylistCache(rawUrl, normalized, info)
                        if (extractDirectVideoId(normalized) == null) {
                            info.videos.firstOrNull()?.let { first ->
                                storeParsedVideoHint(rawUrl, normalized, ParsedVideo(first.videoId, isLive = first.isLive, source = "playlistHtml"))
                            }
                        }
                        return@withContext info
                    }
            }
            val rssXml = fetchRssBounded("https://www.youtube.com/feeds/videos.xml?playlist_id=$listId")
            if (!rssXml.isNullOrBlank()) {
                extractPlaylistFromRssXml(rssXml, playlistUrl, fallbackTitle, maxItems)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { info ->
                        storePlaylistCache(rawUrl, normalized, info)
                        if (extractDirectVideoId(normalized) == null) {
                            info.videos.firstOrNull()?.let { first ->
                                storeParsedVideoHint(rawUrl, normalized, ParsedVideo(first.videoId, isLive = first.isLive, source = "playlistRss"))
                            }
                        }
                        return@withContext info
                    }
            }
            NewPipeYouTubeExtractor.extractVideoList(playlistUrl, maxItems)
                ?.takeIf { it.videos.isNotEmpty() }
                ?.let { info ->
                    storePlaylistCache(rawUrl, normalized, info)
                    if (extractDirectVideoId(normalized) == null) {
                        info.videos.firstOrNull()?.let { first ->
                            storeParsedVideoHint(rawUrl, normalized, ParsedVideo(first.videoId, isLive = first.isLive, source = "newPipePlaylist"))
                        }
                    }
                    return@withContext info
                }
            return@withContext null
        }

        val withoutQuery = normalized.substringBefore('?').substringBefore('#').trimEnd('/')
        val isPlaylistsTab = PLAYLISTS_TAIL_REGEX.containsMatchIn(withoutQuery)
        val wantsLive = LIVE_TAIL_REGEX.containsMatchIn(withoutQuery) ||
            STREAMS_TAIL_REGEX.containsMatchIn(withoutQuery)
        val channelBase = stripChannelTabTail(withoutQuery)
        val candidateUrls = buildList {
            if (isPlaylistsTab) {
                // Prioritize the author's latest uploads tab for immediate newest-first playback
                add(encodeYouTubeUrl("$channelBase/videos"))
                add(encodeYouTubeUrl(normalized))
            } else {
                if (!VIDEOS_TAIL_REGEX.containsMatchIn(withoutQuery) &&
                    !STREAMS_TAIL_REGEX.containsMatchIn(withoutQuery) &&
                    !LIVE_TAIL_REGEX.containsMatchIn(withoutQuery) &&
                    isYouTubeChannelUrl(withoutQuery)
                ) {
                    add(encodeYouTubeUrl("$channelBase/videos"))
                }
                add(encodeYouTubeUrl(normalized))
            }
        }.distinct()

        var discoveredChannelId: String? = extractChannelIdFromUrl(normalized)
        val discoveredPlaylistIds = LinkedHashSet<String>()
        for (targetUrl in candidateUrls) {
            val html = fetchHtmlBounded(targetUrl, useDesktopUa = true)
            if (!html.isNullOrBlank()) {
                harvestVisitorData(html)
                if (discoveredChannelId == null) {
                    discoveredChannelId = extractChannelIdFromHtml(html)
                }
                extractPlaylistFromHtml(html, normalized, fallbackTitle, maxItems)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { info ->
                        storePlaylistCache(rawUrl, normalized, info)
                        if (!wantsLive) {
                            info.videos.firstOrNull()?.let { first ->
                                storeParsedVideoHint(rawUrl, normalized, ParsedVideo(first.videoId, isLive = first.isLive, source = "channelVideosHtml"))
                            }
                        }
                        return@withContext info
                    }
                if (isPlaylistsTab || PLAYLISTS_TAIL_REGEX.containsMatchIn(targetUrl.substringBefore('?').trimEnd('/'))) {
                    discoveredPlaylistIds.addAll(extractPlaylistIdsFromHtml(html))
                }
            }
        }

        if (!discoveredChannelId.isNullOrBlank()) {
            val rssXml = fetchRssBounded("https://www.youtube.com/feeds/videos.xml?channel_id=$discoveredChannelId")
            if (!rssXml.isNullOrBlank()) {
                extractPlaylistFromRssXml(rssXml, normalized, fallbackTitle, maxItems)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { info ->
                        storePlaylistCache(rawUrl, normalized, info)
                        if (!wantsLive) {
                            info.videos.firstOrNull()?.let { first ->
                                storeParsedVideoHint(rawUrl, normalized, ParsedVideo(first.videoId, isLive = false, source = "channelRss"))
                            }
                        }
                        return@withContext info
                    }
            }
        }
        // Fallback for /@handle/playlists when /videos and channel RSS yield nothing: open the first discovered playlist
        for (plId in discoveredPlaylistIds.take(2)) {
            val plUrl = "https://www.youtube.com/playlist?list=$plId"
            val plHtml = fetchHtmlBounded(plUrl, useDesktopUa = true)
            if (!plHtml.isNullOrBlank()) {
                extractPlaylistFromHtml(plHtml, plUrl, fallbackTitle, maxItems)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { info ->
                        storePlaylistCache(rawUrl, normalized, info)
                        if (!wantsLive) {
                            info.videos.firstOrNull()?.let { first ->
                                storeParsedVideoHint(rawUrl, normalized, ParsedVideo(first.videoId, isLive = first.isLive, source = "channelPlaylistItemHtml"))
                            }
                        }
                        return@withContext info
                    }
            }
            val plRss = fetchRssBounded("https://www.youtube.com/feeds/videos.xml?playlist_id=$plId")
            if (!plRss.isNullOrBlank()) {
                extractPlaylistFromRssXml(plRss, plUrl, fallbackTitle, maxItems)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { info ->
                        storePlaylistCache(rawUrl, normalized, info)
                        if (!wantsLive) {
                            info.videos.firstOrNull()?.let { first ->
                                storeParsedVideoHint(rawUrl, normalized, ParsedVideo(first.videoId, isLive = false, source = "channelPlaylistItemRss"))
                            }
                        }
                        return@withContext info
                    }
            }
        }
        NewPipeYouTubeExtractor.extractVideoList(normalized, maxItems)
            ?.takeIf { it.videos.isNotEmpty() }
            ?.let { info ->
                storePlaylistCache(rawUrl, normalized, info)
                if (!wantsLive) {
                    info.videos.firstOrNull()?.let { first ->
                        storeParsedVideoHint(rawUrl, normalized, ParsedVideo(first.videoId, isLive = first.isLive, source = "newPipeChannel"))
                    }
                }
                return@withContext info
            }
        null
    }

    private fun readYouTubeCookie(): String = runCatching {
        cookieProvider("https://www.youtube.com").orEmpty().trim()
    }.getOrDefault("")

    private fun hasSignedInCookie(): Boolean {
        val cookie = readYouTubeCookie()
        return !extractSapisidFromCookie(cookie).isNullOrBlank()
    }

    private fun harvestVisitorData(html: String) {
        val vd = extractVisitorDataFromHtml(html)
        if (!vd.isNullOrBlank()) {
            cachedVisitorData = vd
            visitorDataExpiresAtMs = System.currentTimeMillis() + VISITOR_DATA_TTL_MS
        }
    }

    private fun getActiveVisitorData(videoId: String): String {
        val now = System.currentTimeMillis()
        if (cachedVisitorData.isNotBlank() && now < visitorDataExpiresAtMs) {
            return cachedVisitorData
        }
        fetchFreshVisitorData()?.let { return it }
        val watchHtml = fetchHtmlBounded(buildWatchUrl(videoId))
        if (!watchHtml.isNullOrBlank()) {
            harvestVisitorData(watchHtml)
        }
        return cachedVisitorData
    }

    /**
     * Fetches a fresh anonymous visitorData token from YouTube's lightweight ~200B visitor_id
     * endpoint so cold-start InnerTube requests don't hit unnecessary LOGIN_REQUIRED walls.
     */
    private fun fetchFreshVisitorData(): String? = runCatching {
        val payload = JSONObject().apply {
            put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject().apply {
                        put("clientName", "WEB")
                        put("clientVersion", "2.20250312.01.00")
                        put("hl", "zh-TW")
                        put("gl", "TW")
                    }
                )
            )
        }.toString()
        val request = Request.Builder()
            .url(INNERTUBE_VISITOR_ID_ENDPOINT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", ExoPlayerController.DEFAULT_BROWSER_UA)
            .header("Accept", "application/json")
            .header("X-YouTube-Client-Name", "1")
            .header("X-YouTube-Client-Version", "2.20250312.01.00")
            .build()
        probeClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val text = readBodyBounded(response.body, MAX_SMALL_JSON_BYTES)
            extractVisitorDataFromVisitorIdResponse(text)?.also { vd ->
                cachedVisitorData = vd
                visitorDataExpiresAtMs = System.currentTimeMillis() + VISITOR_DATA_TTL_MS
            }
        }
    }.getOrNull()

    private fun fetchOEmbedTitle(targetUrl: String): String? = runCatching {
        val encodedTarget = URLEncoder.encode(targetUrl, "UTF-8")
        val endpoint = "https://www.youtube.com/oembed?url=$encodedTarget&format=json"
        val request = Request.Builder()
            .url(endpoint)
            .header("User-Agent", ExoPlayerController.DEFAULT_BROWSER_UA)
            .header("Accept", "application/json")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val text = readBodyBounded(response.body, MAX_SMALL_JSON_BYTES)
            if (text.isBlank()) return@use null
            val json = JSONObject(text)
            val title = cleanTitle(json.optString("title"))
            val author = cleanTitle(json.optString("author_name"))
            when {
                title.isNotBlank() -> title
                author.isNotBlank() -> author
                else -> null
            }
        }
    }.getOrNull()

    private suspend fun resolveChannelVideo(rawUrl: String): ParsedVideo? {
        getCachedParsedVideoHint(rawUrl)?.let { return it }
        val normalized = normalizeYouTubeUrl(rawUrl)
        val withoutQuery = normalized.substringBefore('?').substringBefore('#').trimEnd('/')
        if (isSinglePlaylistUrl(normalized)) {
            getCachedPlaylist(rawUrl)?.videos?.firstOrNull()?.let {
                return ParsedVideo(it.videoId, isLive = it.isLive, source = "playlistCache")
            }
            val listId = extractPlaylistIdFromUrl(normalized)
            val playlistUrl = if (listId != null) "https://www.youtube.com/playlist?list=$listId" else encodeYouTubeUrl(normalized)
            val html = fetchHtmlBounded(playlistUrl, useDesktopUa = true)
            if (!html.isNullOrBlank()) {
                harvestVisitorData(html)
                extractPlaylistFromHtml(html, playlistUrl, maxItems = 40)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { info ->
                        storePlaylistCache(rawUrl, normalized, info)
                        val first = info.videos.first()
                        val parsed = ParsedVideo(first.videoId, isLive = first.isLive, source = "playlistHtml")
                        storeParsedVideoHint(rawUrl, normalized, parsed)
                        return parsed
                    }
            }
            if (listId != null && !listId.startsWith("RD", ignoreCase = true)) {
                val rssXml = fetchRssBounded("https://www.youtube.com/feeds/videos.xml?playlist_id=$listId")
                if (!rssXml.isNullOrBlank()) {
                    extractPlaylistFromRssXml(rssXml, playlistUrl, maxItems = 40)
                        ?.takeIf { it.videos.isNotEmpty() }
                        ?.let { info ->
                            storePlaylistCache(rawUrl, normalized, info)
                            val first = info.videos.first()
                            val parsed = ParsedVideo(first.videoId, isLive = first.isLive, source = "playlistRss")
                            storeParsedVideoHint(rawUrl, normalized, parsed)
                            return parsed
                        }
                }
            }
            val npPlaylist = runCatching {
                NewPipeYouTubeExtractor.extractVideoList(playlistUrl, maxItems = 40)
            }.getOrNull()
            if (npPlaylist != null && npPlaylist.videos.isNotEmpty()) {
                storePlaylistCache(rawUrl, normalized, npPlaylist)
                val first = npPlaylist.videos.first()
                val parsed = ParsedVideo(first.videoId, isLive = first.isLive, source = "playlistNewPipe")
                storeParsedVideoHint(rawUrl, normalized, parsed)
                return parsed
            }
            return null
        }

        val isPlaylistsTab = PLAYLISTS_TAIL_REGEX.containsMatchIn(withoutQuery)
        val isVideosTab = VIDEOS_TAIL_REGEX.containsMatchIn(withoutQuery)
        val wantsLive = LIVE_TAIL_REGEX.containsMatchIn(withoutQuery) ||
            STREAMS_TAIL_REGEX.containsMatchIn(withoutQuery)

        // First pass: for /live or /streams URLs, strictly pick ONLY genuinely live broadcasts
        // so news channels like CTS/TVB never accidentally fall onto a random clip or promo.
        if (wantsLive) {
            getCachedPlaylist(rawUrl)?.videos?.firstOrNull { it.isLive }?.let { cachedLive ->
                val parsed = ParsedVideo(cachedLive.videoId, isLive = true, source = "livePlaylistCache")
                storeParsedVideoHint(rawUrl, normalized, parsed)
                return parsed
            }
            val candidates = buildList {
                add(normalized)
                addAll(buildChannelFallbackUrls(normalized))
            }.distinct()
            // Check /streams FIRST because it contains ONLY this channel's own streams (no sidebar pollution
            // from other channels, and lets us score all active lives so 24H main news beats secondary cams!).
            val liveCandidates = candidates
                .filterNot { VIDEOS_TAIL_REGEX.containsMatchIn(it.substringBefore('?').trimEnd('/')) }
                .sortedBy { if (STREAMS_TAIL_REGEX.containsMatchIn(it.substringBefore('?').trimEnd('/'))) 0 else 1 }
            val fallbackTitle = deriveFallbackTitle(normalized)
            for (candidate in liveCandidates) {
                val html = fetchHtmlBounded(encodeYouTubeUrl(candidate), useDesktopUa = true)
                if (!html.isNullOrBlank()) {
                    harvestVisitorData(html)
                    // Cache any parsed stream/video list right away so callers never re-download the same 3-4MB HTML.
                    extractPlaylistFromHtml(html, normalized, fallbackTitle, maxItems = 40)
                        ?.takeIf { it.videos.isNotEmpty() }
                        ?.let { storePlaylistCache(rawUrl, normalized, it) }
                    extractVideoIdFromHtml(html, preferLiveOnly = true)?.let { parsed ->
                        storeParsedVideoHint(rawUrl, normalized, parsed)
                        return parsed
                    }
                }
            }
            // Fallback: if desktop HTML hit consent/bot-check or changed badge structure, query NewPipeExtractor directly
            // and pick the first genuinely live stream (still caching the list for the drawer).
            val npList = runCatching {
                NewPipeYouTubeExtractor.extractVideoList(normalized, maxItems = 20)
            }.getOrNull()
            if (npList != null && npList.videos.isNotEmpty()) {
                storePlaylistCache(rawUrl, normalized, npList)
                npList.videos.firstOrNull { it.isLive }?.let { liveItem ->
                    val parsed = ParsedVideo(liveItem.videoId, isLive = true, source = "newpipeLive")
                    storeParsedVideoHint(rawUrl, normalized, parsed)
                    return parsed
                }
            }
            // Do not silently substitute a random VOD upload from /videos when the user asked for /live.
            return null
        }

        getCachedPlaylist(rawUrl)?.videos?.firstOrNull()?.let {
            return ParsedVideo(it.videoId, isLive = it.isLive, source = "playlistCache")
        }

        val channelBase = stripChannelTabTail(withoutQuery)
        val candidates = buildList {
            if (isPlaylistsTab) {
                // Prioritize the author's latest uploads tab (/videos) so playback starts with the newest video
                add("$channelBase/videos")
                add(normalized)
            } else {
                add(normalized)
                addAll(buildChannelFallbackUrls(normalized))
            }
        }.distinct()

        var discoveredChannelId: String? = extractChannelIdFromUrl(normalized)
        val discoveredPlaylistIds = LinkedHashSet<String>()
        val preferNewest = isVideosTab || isPlaylistsTab
        for (candidate in candidates) {
            val html = fetchHtmlBounded(encodeYouTubeUrl(candidate), useDesktopUa = true)
            if (!html.isNullOrBlank()) {
                harvestVisitorData(html)
                if (discoveredChannelId == null) {
                    discoveredChannelId = extractChannelIdFromHtml(html)
                }
                val candidatePath = candidate.substringBefore('?').substringBefore('#').trimEnd('/')
                if (VIDEOS_TAIL_REGEX.containsMatchIn(candidatePath)) {
                    extractPlaylistFromHtml(html, normalized, deriveFallbackTitle(normalized), maxItems = 40)
                        ?.takeIf { it.videos.isNotEmpty() }
                        ?.let { info ->
                            storePlaylistCache(rawUrl, normalized, info)
                            if (preferNewest) {
                                val first = info.videos.first()
                                val parsed = ParsedVideo(first.videoId, isLive = first.isLive, source = "channelVideosLatest")
                                storeParsedVideoHint(rawUrl, normalized, parsed)
                                return parsed
                            }
                        }
                }
                if (PLAYLISTS_TAIL_REGEX.containsMatchIn(candidatePath)) {
                    discoveredPlaylistIds.addAll(extractPlaylistIdsFromHtml(html))
                }
                extractVideoIdFromHtml(html, preferLiveOnly = false, preferNewestFirst = preferNewest)?.let { parsed ->
                    storeParsedVideoHint(rawUrl, normalized, parsed)
                    return parsed
                }
            }
        }
        if (!discoveredChannelId.isNullOrBlank()) {
            val rssXml = fetchRssBounded("https://www.youtube.com/feeds/videos.xml?channel_id=$discoveredChannelId")
            if (!rssXml.isNullOrBlank()) {
                extractPlaylistFromRssXml(rssXml, normalized, deriveFallbackTitle(normalized), maxItems = 40)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { info ->
                        storePlaylistCache(rawUrl, normalized, info)
                        val first = info.videos.first()
                        val parsed = ParsedVideo(first.videoId, isLive = false, source = "channelRss")
                        storeParsedVideoHint(rawUrl, normalized, parsed)
                        return parsed
                    }
            }
        }
        // Final fallback for /@handle/playlists when /videos and channel RSS yield nothing: open the first playlist
        for (plId in discoveredPlaylistIds.take(2)) {
            val plUrl = "https://www.youtube.com/playlist?list=$plId"
            val plHtml = fetchHtmlBounded(plUrl, useDesktopUa = true)
            if (!plHtml.isNullOrBlank()) {
                extractPlaylistFromHtml(plHtml, plUrl, deriveFallbackTitle(normalized), maxItems = 40)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { info ->
                        storePlaylistCache(rawUrl, normalized, info)
                        val first = info.videos.first()
                        val parsed = ParsedVideo(first.videoId, isLive = first.isLive, source = "channelPlaylistItemHtml")
                        storeParsedVideoHint(rawUrl, normalized, parsed)
                        return parsed
                    }
            }
            val plRss = fetchRssBounded("https://www.youtube.com/feeds/videos.xml?playlist_id=$plId")
            if (!plRss.isNullOrBlank()) {
                extractPlaylistFromRssXml(plRss, plUrl, deriveFallbackTitle(normalized), maxItems = 40)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { info ->
                        storePlaylistCache(rawUrl, normalized, info)
                        val first = info.videos.first()
                        val parsed = ParsedVideo(first.videoId, isLive = false, source = "channelPlaylistItemRss")
                        storeParsedVideoHint(rawUrl, normalized, parsed)
                        return parsed
                    }
            }
        }
        return null
    }

    private fun fetchHtmlBounded(
        url: String,
        forceConsentCookie: Boolean = false,
        useDesktopUa: Boolean = true
    ): String? = runCatching {
        val cookie = readYouTubeCookie()
        val reqBuilder = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                if (useDesktopUa) ExoPlayerController.DEFAULT_BROWSER_UA else WebViewController.MOBILE_CHROME_UA
            )
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")
        val cookieToSend = when {
            forceConsentCookie && cookie.isNotBlank() && !cookie.contains("CONSENT=", true) -> "$cookie; CONSENT=YES+cb"
            forceConsentCookie && cookie.isBlank() -> "CONSENT=YES+cb"
            else -> cookie
        }
        if (cookieToSend.isNotBlank()) {
            reqBuilder.header("Cookie", cookieToSend)
        }
        htmlHttpClient.newCall(reqBuilder.build()).execute().use { response ->
            val finalUrl = response.request.url.toString()
            if (!forceConsentCookie && finalUrl.contains("consent.youtube.com", ignoreCase = true)) {
                return@use fetchHtmlBounded(url, forceConsentCookie = true, useDesktopUa = useDesktopUa)
            }
            if (!response.isSuccessful) return@use null
            val body = response.body
            val source = body.source()
            // Salvage already-buffered HTML chunks if a large 2-3MB YouTube response hits readTimeout mid-stream
            val out = okio.Buffer()
            try {
                while (out.size < MAX_HTML_BYTES) {
                    val toRead = minOf(32L * 1024L, MAX_HTML_BYTES - out.size)
                    val read = source.read(out, toRead)
                    if (read == -1L) break
                }
            } catch (_: Exception) {
                if (out.size < MIN_PARTIAL_HTML_BYTES) return@use null
            }
            if (out.size == 0L) null else out.readUtf8()
        }
    }.getOrNull()

    private fun fetchRssBounded(url: String): String? = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ExoPlayerController.DEFAULT_BROWSER_UA)
            .header("Accept", "application/atom+xml,application/xml,text/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body
            val source = body.source()
            source.request(MAX_RSS_BYTES)
            val byteCount = minOf(source.buffer.size, MAX_RSS_BYTES)
            source.buffer.readUtf8(byteCount)
        }
    }.getOrNull()

    private data class InnerTubeAttemptResult(
        val streamUrl: String? = null,
        val userAgent: String? = null,
        val streamHeaders: Map<String, String> = emptyMap(),
        val requiresLogin: Boolean = false,
        val clientName: String = "",
        val adaptiveVideoUrl: String? = null,
        val adaptiveAudioUrl: String? = null,
        val adaptiveVideoHeight: Int = 0,
        val fallbackProgressiveUrl: String? = null,
        val isLowResFallback: Boolean = false,
        val isTransientFallback: Boolean = false
    )

    private data class SingleClientResponse(
        val streamUrl: String? = null,
        val fallbackMuxedUrl: String? = null,
        val adaptivePair: AdaptiveStreamPair? = null,
        val blocked: Boolean = false,
        val loginRequired: Boolean = false
    )

    private suspend fun tryFetchInnerTubeStream(
        videoId: String,
        preferLive: Boolean,
        maxHeight: Int = 1080
    ): InnerTubeAttemptResult {
        val now = System.currentTimeMillis()
        val cookie = readYouTubeCookie()
        val sapisid = extractSapisidFromCookie(cookie)
        val hasAuth = !sapisid.isNullOrBlank()
        // Reuse cached visitorData or fetch a lightweight (~200B, <1.6s) fresh token on cold start.
        val visitorData = when {
            cachedVisitorData.isNotBlank() && now < visitorDataExpiresAtMs -> cachedVisitorData
            !hasAuth -> withTimeoutOrNull(VISITOR_ID_FETCH_TIMEOUT_MS) { fetchFreshVisitorData() }.orEmpty()
            else -> ""
        }

        val activeClients = INNERTUBE_CLIENTS.filter { client ->
            hasAuth || now >= (clientCooldownUntilMs[client.clientName] ?: 0L)
        }
        if (activeClients.isEmpty()) {
            return InnerTubeAttemptResult(requiresLogin = false)
        }

        // SmartTube-style hedged parallel race: launch all active clients simultaneously and
        // immediately cancel siblings as soon as a verified HD/HLS playable stream arrives.
        // If only a 360p fallback muxed MP4 arrives first on a VOD, wait briefly for an HD upgrade.
        return withTimeoutOrNull(INNERTUBE_TOTAL_BUDGET_MS) {
            coroutineScope {
                val resultsChannel = Channel<Pair<SingleClientResponse, InnerTubeAttemptResult?>>(Channel.UNLIMITED)
                val jobs = activeClients.map { client ->
                    launch(Dispatchers.IO) {
                        val allowCookies = shouldSendCookiesToClient(
                            sendCookies = client.sendCookies,
                            isWebOrEmbedded = client.isWebOrEmbedded,
                            hasAuth = hasAuth
                        )
                        val resp = requestInnerTubePlayer(
                            videoId = videoId,
                            spec = client,
                            preferLive = preferLive,
                            maxHeight = maxHeight,
                            visitorData = visitorData,
                            cookieHeader = if (allowCookies) cookie else "",
                            sapisid = if (allowCookies) sapisid else null
                        )
                        var winner: InnerTubeAttemptResult? = null
                        var transientCandidate: InnerTubeAttemptResult? = null
                        // Native googlevideo URLs carry their own cryptographic auth params;
                        // attaching WebView cookies to mobile client media URLs can trigger HTTP 403.
                        val streamHeaders = buildMap {
                            put("User-Agent", client.userAgent)
                            if (client.isWebOrEmbedded) {
                                put("Referer", "https://www.youtube.com/")
                                put("Origin", "https://www.youtube.com")
                                if (allowCookies && cookie.isNotBlank()) {
                                    put("Cookie", cookie)
                                }
                            }
                        }

                        // Priority 1: HLS manifest or muxed >=480p progressive MP4
                        if (!resp.streamUrl.isNullOrBlank()) {
                            val isDash = resp.streamUrl.contains("/api/manifest/dash", true) ||
                                resp.streamUrl.contains(".mpd", true)
                            val isHls = !isDash && (
                                resp.streamUrl.contains("manifest.googlevideo.com", true) ||
                                    resp.streamUrl.contains(".m3u8", true)
                                )
                            when (probeStream(resp.streamUrl, streamHeaders, isHls)) {
                                ProbeOutcome.VALID -> {
                                    clientCooldownUntilMs.remove(client.clientName)
                                    winner = InnerTubeAttemptResult(
                                        streamUrl = resp.streamUrl,
                                        userAgent = client.userAgent,
                                        streamHeaders = streamHeaders,
                                        requiresLogin = false,
                                        clientName = client.clientName
                                    )
                                }
                                ProbeOutcome.TRANSIENT_ERROR -> {
                                    if (transientCandidate == null) {
                                        transientCandidate = InnerTubeAttemptResult(
                                            streamUrl = resp.streamUrl,
                                            userAgent = client.userAgent,
                                            streamHeaders = streamHeaders,
                                            requiresLogin = false,
                                            clientName = client.clientName,
                                            isTransientFallback = true
                                        )
                                    }
                                }
                                ProbeOutcome.INVALID -> Unit
                            }
                        }

                        // Priority 2 (SmartTube breakthrough): adaptive H.264/VP9 video + AAC/Opus audio via MergingMediaSource
                        // If adaptive height is <=360p and a muxed MP4 exists, prefer the single muxed MP4 directly.
                        val pair = resp.adaptivePair
                        val preferAdaptive = pair != null && !preferLive &&
                            (pair.videoHeight > 360 || resp.fallbackMuxedUrl.isNullOrBlank())
                        if (winner == null && preferAdaptive) {
                            val (videoOutcome, audioOutcome) = coroutineScope {
                                val vJob = async(Dispatchers.IO) { probeStream(pair.videoUrl, streamHeaders, isHls = false) }
                                val aJob = async(Dispatchers.IO) { probeStream(pair.audioUrl, streamHeaders, isHls = false) }
                                vJob.await() to aJob.await()
                            }
                            if (videoOutcome == ProbeOutcome.VALID && audioOutcome == ProbeOutcome.VALID) {
                                clientCooldownUntilMs.remove(client.clientName)
                                winner = InnerTubeAttemptResult(
                                    userAgent = client.userAgent,
                                    streamHeaders = streamHeaders,
                                    requiresLogin = false,
                                    clientName = client.clientName,
                                    adaptiveVideoUrl = pair.videoUrl,
                                    adaptiveAudioUrl = pair.audioUrl,
                                    adaptiveVideoHeight = pair.videoHeight,
                                    fallbackProgressiveUrl = resp.fallbackMuxedUrl
                                )
                            } else if (transientCandidate == null &&
                                videoOutcome != ProbeOutcome.INVALID &&
                                audioOutcome != ProbeOutcome.INVALID
                            ) {
                                transientCandidate = InnerTubeAttemptResult(
                                    userAgent = client.userAgent,
                                    streamHeaders = streamHeaders,
                                    requiresLogin = false,
                                    clientName = client.clientName,
                                    adaptiveVideoUrl = pair.videoUrl,
                                    adaptiveAudioUrl = pair.audioUrl,
                                    adaptiveVideoHeight = pair.videoHeight,
                                    fallbackProgressiveUrl = resp.fallbackMuxedUrl,
                                    isTransientFallback = true
                                )
                            }
                        }

                        // Priority 3: retain working progressive MP4 (e.g. 360p itag=18) instead of discarding it
                        // when neither HLS nor adaptive HD pair is playable.
                        if (winner == null && !resp.fallbackMuxedUrl.isNullOrBlank()) {
                            when (probeStream(resp.fallbackMuxedUrl, streamHeaders, isHls = false)) {
                                ProbeOutcome.VALID -> {
                                    clientCooldownUntilMs.remove(client.clientName)
                                    winner = InnerTubeAttemptResult(
                                        streamUrl = resp.fallbackMuxedUrl,
                                        userAgent = client.userAgent,
                                        streamHeaders = streamHeaders,
                                        requiresLogin = false,
                                        clientName = client.clientName,
                                        isLowResFallback = !preferLive
                                    )
                                }
                                ProbeOutcome.TRANSIENT_ERROR -> {
                                    if (transientCandidate == null) {
                                        transientCandidate = InnerTubeAttemptResult(
                                            streamUrl = resp.fallbackMuxedUrl,
                                            userAgent = client.userAgent,
                                            streamHeaders = streamHeaders,
                                            requiresLogin = false,
                                            clientName = client.clientName,
                                            isLowResFallback = !preferLive,
                                            isTransientFallback = true
                                        )
                                    }
                                }
                                ProbeOutcome.INVALID -> Unit
                            }
                        }

                        val effectiveWinner = winner ?: transientCandidate
                        // Only cool down a client when the player API itself blocked/failed with NO stream URLs,
                        // never when a single video's media probe returned 403 or timed out.
                        if (effectiveWinner == null && resp.streamUrl.isNullOrBlank() && resp.adaptivePair == null &&
                            resp.fallbackMuxedUrl.isNullOrBlank() && resp.blocked && !hasAuth
                        ) {
                            clientCooldownUntilMs[client.clientName] =
                                System.currentTimeMillis() + CLIENT_COOLDOWN_MS
                        }
                        resultsChannel.trySend(resp to effectiveWinner)
                    }
                }

                var loginRequiredHits = 0
                var triedCount = 0
                var bestFallbackWinner: InnerTubeAttemptResult? = null
                var bestTransientWinner: InnerTubeAttemptResult? = null
                var fallbackDeadlineMs = Long.MAX_VALUE
                try {
                    while (triedCount < jobs.size) {
                        val remainingWait = if (bestFallbackWinner != null) {
                            (fallbackDeadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
                        } else if (bestTransientWinner != null) {
                            (fallbackDeadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
                        } else {
                            Long.MAX_VALUE
                        }
                        val received = if (remainingWait == Long.MAX_VALUE) {
                            resultsChannel.receive()
                        } else {
                            withTimeoutOrNull(remainingWait) { resultsChannel.receive() }
                        } ?: break
                        val (resp, winner) = received
                        triedCount += 1
                        if (winner != null) {
                            if (!winner.isLowResFallback && !winner.isTransientFallback) {
                                jobs.forEach { it.cancel() }
                                return@coroutineScope winner
                            }
                            if (winner.isTransientFallback) {
                                if (bestTransientWinner == null ||
                                    (bestTransientWinner.isLowResFallback && !winner.isLowResFallback)
                                ) {
                                    bestTransientWinner = winner
                                    if (bestFallbackWinner == null) {
                                        fallbackDeadlineMs = System.currentTimeMillis() + LOW_RES_UPGRADE_GRACE_MS
                                    }
                                }
                            } else if (bestFallbackWinner == null) {
                                bestFallbackWinner = winner
                                fallbackDeadlineMs = System.currentTimeMillis() + LOW_RES_UPGRADE_GRACE_MS
                            }
                        }
                        if (resp.loginRequired) loginRequiredHits += 1
                    }
                    jobs.forEach { it.cancel() }
                    bestFallbackWinner ?: bestTransientWinner ?: InnerTubeAttemptResult(
                        requiresLogin = triedCount > 0 && loginRequiredHits >= (triedCount + 1) / 2
                    )
                } finally {
                    resultsChannel.close()
                }
            }
        } ?: InnerTubeAttemptResult(requiresLogin = false)
    }

    private enum class ProbeOutcome { VALID, INVALID, TRANSIENT_ERROR }

    /**
     * Lightweight reachability & format probe so ExoPlayer never receives a dead 403/HTML
     * googlevideo URL generated without a valid PO token.
     */
    private fun probeStream(
        streamUrl: String,
        headers: Map<String, String>,
        isHls: Boolean
    ): ProbeOutcome = try {
        val reqBuilder = Request.Builder().url(streamUrl).get()
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        if (!isHls) {
            reqBuilder.header("Range", "bytes=0-63")
        }
        probeClient.newCall(reqBuilder.build()).execute().use { response ->
            val code = response.code
            if (code == 403 || code == 404 || code == 410 || code == 451) return ProbeOutcome.INVALID
            if (code !in 200..299) return ProbeOutcome.TRANSIENT_ERROR
            val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
            val body = response.body
            val source = body.source()
            source.request(64)
            val headBytes = minOf(source.buffer.size, 64L)
            if (headBytes <= 0L) return ProbeOutcome.INVALID
            val head = source.buffer.readUtf8(headBytes).removePrefix("\uFEFF").trimStart()
            val valid = if (isHls) {
                isValidHlsProbeHead(head)
            } else {
                val isHtml = contentType.contains("text/html") || head.startsWith("<")
                !isHtml && (
                    contentType.startsWith("video/") ||
                        contentType.startsWith("audio/") ||
                        contentType.contains("octet-stream") ||
                        code == 206
                    )
            }
            if (valid) ProbeOutcome.VALID else ProbeOutcome.INVALID
        }
    } catch (_: Exception) {
        ProbeOutcome.TRANSIENT_ERROR
    }

    private fun requestInnerTubePlayer(
        videoId: String,
        spec: InnerTubeClientSpec,
        preferLive: Boolean,
        maxHeight: Int,
        visitorData: String,
        cookieHeader: String,
        sapisid: String?
    ): SingleClientResponse = runCatching {
        val clientJson = JSONObject().apply {
            put("clientName", spec.clientName)
            put("clientVersion", spec.clientVersion)
            put("hl", "zh-TW")
            put("gl", "TW")
            put("userAgent", spec.userAgent)
            if (visitorData.isNotBlank()) {
                put("visitorData", visitorData)
            }
            spec.extraFields.forEach { (k, v) -> put(k, v) }
        }
        val contextJson = JSONObject().apply {
            put("client", clientJson)
            if (spec.requiresEmbedContext) {
                put(
                    "thirdParty",
                    JSONObject().put("embedUrl", "https://www.youtube.com/")
                )
            }
        }
        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("context", contextJson)
            if (spec.isWebOrEmbedded) {
                put(
                    "playbackContext",
                    JSONObject().put(
                        "contentPlaybackContext",
                        JSONObject().put("html5Preference", "HTML5_PREF_WANTS")
                    )
                )
            }
        }.toString()

        val reqBuilder = Request.Builder()
            .url(INNERTUBE_PLAYER_ENDPOINT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", spec.userAgent)
            .header("Accept", "application/json")
            .header("X-YouTube-Client-Name", spec.clientId)
            .header("X-YouTube-Client-Version", spec.clientVersion)
            .header("X-Goog-Api-Format-Version", "2")

        if (visitorData.isNotBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", visitorData)
        }
        if (spec.isWebOrEmbedded) {
            reqBuilder.header("Origin", "https://www.youtube.com")
            reqBuilder.header("Referer", "https://www.youtube.com/watch?v=$videoId")
        }
        if (cookieHeader.isNotBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
            if (!sapisid.isNullOrBlank()) {
                val ts = System.currentTimeMillis() / 1000L
                val authOrigin = "https://www.youtube.com"
                reqBuilder.header("Authorization", computeSapisidHash(sapisid, authOrigin, ts))
                reqBuilder.header("X-Origin", authOrigin)
                reqBuilder.header("X-Goog-AuthUser", "0")
            }
        }

        httpClient.newCall(reqBuilder.build()).execute().use { response ->
            if (response.code == 403 || response.code == 429) {
                return@use SingleClientResponse(blocked = true, loginRequired = false)
            }
            if (!response.isSuccessful) {
                return@use SingleClientResponse()
            }
            val text = readBodyBounded(response.body, MAX_INNERTUBE_JSON_BYTES)
            if (text.isBlank()) return@use SingleClientResponse()

            val root = runCatching { JSONObject(text) }.getOrNull()
            val videoDetails = root?.optJSONObject("videoDetails")
            val liveDetails = root?.optJSONObject("microformat")
                ?.optJSONObject("playerMicroformatRenderer")
                ?.optJSONObject("liveBroadcastDetails")
            val hasAuthoritativeLiveFlag = videoDetails?.has("isLive") == true || liveDetails?.has("isLiveNow") == true
            val isActuallyLive = videoDetails?.optBoolean("isLive", false) == true ||
                liveDetails?.optBoolean("isLiveNow", false) == true
            val effectivePreferLive = if (hasAuthoritativeLiveFlag) isActuallyLive else preferLive

            val candidateStream = extractBestStreamUrlFromInnerTubeJson(text, effectivePreferLive, maxHeight)
            val stream = if (!candidateStream.isNullOrBlank() &&
                shouldPreferStreamForExo(candidateStream, text, effectivePreferLive)
            ) {
                candidateStream
            } else {
                null
            }
            val fallbackMuxedUrl = if (stream.isNullOrBlank()) candidateStream else null
            val adaptivePair = if (!effectivePreferLive && stream.isNullOrBlank()) {
                extractAdaptivePairFromInnerTubeJson(text, maxHeight)
            } else {
                null
            }
            val status = root?.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
            val reason = root?.optJSONObject("playabilityStatus")?.optString("reason").orEmpty()
            val loginRequired = status.equals("LOGIN_REQUIRED", ignoreCase = true) ||
                reason.contains("not a bot", ignoreCase = true) ||
                reason.contains("sign in to confirm", ignoreCase = true)
            val blocked = loginRequired || status.equals("ERROR", ignoreCase = true)
            SingleClientResponse(
                streamUrl = stream,
                fallbackMuxedUrl = fallbackMuxedUrl,
                adaptivePair = adaptivePair,
                blocked = stream.isNullOrBlank() && adaptivePair == null && fallbackMuxedUrl.isNullOrBlank() && blocked,
                loginRequired = loginRequired
            )
        }
    }.getOrDefault(SingleClientResponse())

    private data class InnerTubeClientSpec(
        val clientName: String,
        val clientId: String,
        val clientVersion: String,
        val userAgent: String,
        val isWebOrEmbedded: Boolean = false,
        val requiresEmbedContext: Boolean = false,
        val sendCookies: Boolean = true,
        val extraFields: Map<String, Any> = emptyMap()
    )

    companion object {
        private const val INNERTUBE_PLAYER_ENDPOINT =
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
        private const val INNERTUBE_VISITOR_ID_ENDPOINT =
            "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false"
        private const val MAX_HTML_BYTES = 3L * 1024L * 1024L
        private const val MAX_INNERTUBE_JSON_BYTES = 2L * 1024L * 1024L
        private const val MAX_SMALL_JSON_BYTES = 256L * 1024L
        private const val MIN_PARTIAL_HTML_BYTES = 8L * 1024L
        private const val MAX_RSS_BYTES = 512L * 1024L
        private const val CACHE_HLS_TTL_MS = 10L * 60L * 1000L
        private const val CACHE_EMBED_TTL_MS = 6L * 60L * 1000L
        private const val CACHE_EMPTY_STREAM_TTL_MS = 45L * 1000L
        private const val CACHE_PLAYLIST_TTL_MS = 10L * 60L * 1000L
        private const val CACHE_LOGIN_REQUIRED_TTL_MS = 90L * 1000L
        private const val CLIENT_COOLDOWN_MS = 2L * 60L * 1000L
        private const val INNERTUBE_TOTAL_BUDGET_MS = 8_000L
        private const val LOW_RES_UPGRADE_GRACE_MS = 900L
        private const val VISITOR_ID_FETCH_TIMEOUT_MS = 2_000L
        private const val VISITOR_DATA_TTL_MS = 20L * 60L * 1000L
        private const val MAX_TITLE_LEN = 60
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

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

        private val probeClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
                .connectTimeout(2200, TimeUnit.MILLISECONDS)
                .readTimeout(2800, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        /**
         * Avoid sending anonymous WebView cookies (YSC/VISITOR_INFO1_LIVE/PREF) to native
         * InnerTube clients (iOS/Android/VR/VisionOS), which triggers LOGIN_REQUIRED bot walls.
         */
        fun shouldSendCookiesToClient(
            sendCookies: Boolean,
            isWebOrEmbedded: Boolean,
            hasAuth: Boolean
        ): Boolean = sendCookies && (isWebOrEmbedded || hasAuth)

        /** Identifies genuine YouTube login/bot-check messages (excludes generic embed error codes). */
        fun isExplicitLoginOrBotReason(reason: String): Boolean {
            return reason.contains("需验证登录") ||
                reason.contains("人机验证") ||
                reason.contains("not a bot", ignoreCase = true) ||
                reason.contains("sign in to confirm", ignoreCase = true)
        }

        /** Detects redirects to Google/YouTube sign-in pages so fallback advances immediately. */
        fun isYouTubeSignInRedirect(url: String): Boolean {
            val lower = url.trim().lowercase(Locale.ROOT)
            return lower.contains("accounts.google.com/") &&
                (lower.contains("/servicelogin") || lower.contains("/signin") || lower.contains("/v3/signin") || lower.contains("youtube"))
        }

        /**
         * For VODs, avoid hijacking WebView HD playback with a blurry 360p-only progressive MP4.
         * Live HLS manifests and >= 480p progressive streams are always preferred for ExoPlayer.
         */
        fun shouldPreferStreamForExo(streamUrl: String, jsonText: String, preferLive: Boolean): Boolean {
            if (preferLive || streamUrl.contains("manifest.googlevideo.com", true) || streamUrl.contains(".m3u8", true)) {
                return true
            }
            return runCatching {
                val root = JSONObject(jsonText)
                val formats = root.optJSONObject("streamingData")?.optJSONArray("formats") ?: return@runCatching true
                var maxMatchedHeight = 0
                for (i in 0 until formats.length()) {
                    val f = formats.optJSONObject(i) ?: continue
                    if (f.optString("url").trim() == streamUrl.trim()) {
                        maxMatchedHeight = f.optInt("height", 0)
                        break
                    }
                }
                maxMatchedHeight == 0 || maxMatchedHeight >= 480
            }.getOrDefault(true)
        }

        private val VIDEO_ID_REGEX = Regex("""^[a-zA-Z0-9_-]{11}$""")
        private val WATCH_PARAM_V_REGEX = Regex("""[?&]v=([a-zA-Z0-9_-]{11})""")
        private val DIRECT_PATH_ID_REGEX = Regex(
            """/(?:embed|live|shorts|v|e)/([a-zA-Z0-9_-]{11})(?:[/?#&]|$)""",
            RegexOption.IGNORE_CASE
        )
        private val YOUTU_BE_ID_REGEX = Regex(
            """youtu\.be/([a-zA-Z0-9_-]{11})(?:[/?#&]|$)""",
            RegexOption.IGNORE_CASE
        )
        private val YOUTUBE_URL_EXTRACT_REGEX = Regex(
            """https?://(?:(?:www|m|music)\.)?(?:youtube\.com|youtube-nocookie\.com|youtu\.be)/[^\s<>"'，。；！？）】》]+""",
            RegexOption.IGNORE_CASE
        )
        private val CURRENT_VIDEO_ENDPOINT_REGEX = Regex(
            """"currentVideoEndpoint"\s*:\s*\{[^}]*"url"\s*:\s*"/watch\?v=([a-zA-Z0-9_-]{11})"""
        )
        private val CANONICAL_WATCH_REGEX = Regex(
            """(?:rel="canonical"\s+href|property="og:url"\s+content)="https://(?:www\.|m\.)?youtube\.com/watch\?v=([a-zA-Z0-9_-]{11})"""
        )
        private val ITEMPROP_VIDEO_ID_REGEX = Regex(
            """<meta[^>]+itemprop="videoId"[^>]+content="([a-zA-Z0-9_-]{11})"""",
            RegexOption.IGNORE_CASE
        )
        private val LIVE_BADGE_VIDEO_REGEX = Regex(
            """"videoId"\s*:\s*"([a-zA-Z0-9_-]{11})"(?:(?!"videoId")[\s\S]){0,1600}?(?:"isLive"\s*:\s*true|"style"\s*:\s*"LIVE"|"BADGE_STYLE_TYPE_LIVE_NOW")"""
        )
        private val VIDEO_RENDERER_REGEX = Regex(
            """"(?:videoRenderer|gridVideoRenderer|playlistVideoRenderer|playlistPanelVideoRenderer|compactVideoRenderer|richVideoRenderer|videoWithContextRenderer)"\s*:\s*\{"videoId"\s*:\s*"([a-zA-Z0-9_-]{11})""""
        )
        private val WEB_CMD_WATCH_REGEX = Regex(
            """"webCommandMetadata"\s*:\s*\{"url"\s*:\s*"/watch\?v=([a-zA-Z0-9_-]{11})"""
        )
        private val PLAYLIST_PARAM_REGEX = Regex("""[?&]list=([a-zA-Z0-9_-]{2,})""")
        private val CHANNEL_ID_PATH_REGEX = Regex("""/channel/(UC[a-zA-Z0-9_-]{22})(?:[/?#&]|$)""")
        private val CHANNEL_ID_META_REGEX = Regex(
            """<meta[^>]+itemprop="(?:channelId|identifier)"[^>]+content="(UC[a-zA-Z0-9_-]{22})"""",
            RegexOption.IGNORE_CASE
        )
        private val CHANNEL_ID_JSON_REGEX = Regex(
            """"(?:externalId|channelId|browseId)"\s*:\s*"(UC[a-zA-Z0-9_-]{22})""""
        )
        private val RSS_ENTRY_REGEX = Regex("""<entry\b[^>]*>([\s\S]*?)</entry>""", RegexOption.IGNORE_CASE)
        private val RSS_VIDEO_ID_REGEX = Regex("""<yt:videoId>\s*([a-zA-Z0-9_-]{11})\s*</yt:videoId>""", RegexOption.IGNORE_CASE)
        private val RSS_TITLE_REGEX = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
        private val RSS_AUTHOR_NAME_REGEX = Regex("""<author[^>]*>[\s\S]*?<name[^>]*>([\s\S]*?)</name>[\s\S]*?</author>""", RegexOption.IGNORE_CASE)
        private val RSS_PUBLISHED_REGEX = Regex("""<published>\s*(\d{4}-\d{2}-\d{2})""", RegexOption.IGNORE_CASE)
        private val LIVE_TITLE_BONUS_REGEX = Regex(
            """(?:24\s*小時|24\s*小时|24\s*/\s*7|24\s*h|live|直播|新聞台|新闻台|news\s*live|on\s*air|即時新聞|即时新闻)""",
            RegexOption.IGNORE_CASE
        )
        private val LIVE_24H_REGEX = Regex(
            """(?:24\s*小時|24\s*小时|24\s*/\s*7|24\s*h(?:r|ours?)?|24\s*時間|24\s*시간)""",
            RegexOption.IGNORE_CASE
        )
        private val LIVE_MONITOR_PENALTY_REGEX = Regex(
            """(?:地震|警報|警报|監測|监测|觀測|观测|降雨|氣象|气象|天氣|天气|earthquake|weather\s*cam|radar|慢直播|slow\s*tv|live\s*cam|路況|路况)""",
            RegexOption.IGNORE_CASE
        )
        private val VIEWER_COUNT_REGEX = Regex(
            """([\d.,]+)\s*(億|亿|萬|万|[KMBkmb])?\s*(?:人正在觀看|人正在观看|watching|viewers?)""",
            RegexOption.IGNORE_CASE
        )
        private val VISITOR_DATA_REGEX = Regex(
            """"(?:VISITOR_DATA|visitorData)"\s*:\s*"([^"]{16,256})""""
        )
        private val OG_TITLE_REGEX = Regex(
            """<meta[^>]+property="og:title"[^>]+content="([^"]{1,160})"""",
            RegexOption.IGNORE_CASE
        )
        private val HTML_TITLE_REGEX = Regex(
            """<title>([^<]{1,160})</title>""",
            RegexOption.IGNORE_CASE
        )
        private val LIVE_TAIL_REGEX = Regex("""/live/?$""", RegexOption.IGNORE_CASE)
        private val STREAMS_TAIL_REGEX = Regex("""/streams/?$""", RegexOption.IGNORE_CASE)
        private val VIDEOS_TAIL_REGEX = Regex("""/videos/?$""", RegexOption.IGNORE_CASE)
        private val PLAYLISTS_TAIL_REGEX = Regex("""/playlists/?$""", RegexOption.IGNORE_CASE)
        private val SHORTS_TAIL_REGEX = Regex("""/shorts/?$""", RegexOption.IGNORE_CASE)
        private val CHANNEL_TAB_TAIL_REGEX = Regex("""/(?:videos|streams|live|shorts|playlists|featured|releases|podcasts)/?$""", RegexOption.IGNORE_CASE)
        private val PLAYLIST_ID_VALUE_REGEX = Regex("""^(?:PL|UU|FL|OLAK5uy_)[a-zA-Z0-9_-]{8,}$""")
        private val HANDLE_REGEX = Regex("""/@([^/?#]+)""")
        private val TRACKING_QUERY_KEYS = setOf("si", "feature", "pp", "fbclid", "utm_source", "utm_medium", "utm_campaign")

        private val INNERTUBE_CLIENTS = listOf(
            // ANDROID_VR first: most reliable PO-token-free client for both live HLS and HD streams
            InnerTubeClientSpec(
                clientName = "ANDROID_VR",
                clientId = "28",
                clientVersion = "1.62.27",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                isWebOrEmbedded = false,
                sendCookies = true,
                extraFields = mapOf(
                    "deviceMake" to "Oculus",
                    "deviceModel" to "Quest 3",
                    "osName" to "Android",
                    "osVersion" to "12L",
                    "androidSdkVersion" to 32
                )
            ),
            // IOS second: returns clean HLS manifests with reliable H.264 variants for live broadcasts
            InnerTubeClientSpec(
                clientName = "IOS",
                clientId = "5",
                clientVersion = "20.10.4",
                userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                isWebOrEmbedded = false,
                sendCookies = true,
                extraFields = mapOf(
                    "deviceMake" to "Apple",
                    "deviceModel" to "iPhone16,2",
                    "osName" to "iPhone",
                    "osVersion" to "18.3.2.22D82"
                )
            ),
            InnerTubeClientSpec(
                clientName = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                clientId = "85",
                clientVersion = "2.0",
                userAgent = "Mozilla/5.0 (SMART-TV; Linux; Tizen 6.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/6.0 TV Safari/538.1",
                isWebOrEmbedded = true,
                requiresEmbedContext = true,
                sendCookies = true,
                extraFields = mapOf("clientScreen" to "EMBED")
            ),
            InnerTubeClientSpec(
                clientName = "VISIONOS",
                clientId = "101",
                clientVersion = "1.0.0",
                userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15",
                isWebOrEmbedded = false,
                sendCookies = true,
                extraFields = mapOf(
                    "deviceMake" to "Apple",
                    "deviceModel" to "RealityDevice14,1",
                    "osName" to "visionOS",
                    "osVersion" to "2.0",
                    "clientScreen" to "WATCH"
                )
            ),
            InnerTubeClientSpec(
                clientName = "ANDROID",
                clientId = "3",
                clientVersion = "20.10.38",
                userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip",
                isWebOrEmbedded = false,
                sendCookies = true,
                extraFields = mapOf(
                    "androidSdkVersion" to 34,
                    "osName" to "Android",
                    "osVersion" to "14"
                )
            ),
            InnerTubeClientSpec(
                clientName = "WEB_EMBEDDED_PLAYER",
                clientId = "56",
                clientVersion = "1.20250312.01.00",
                userAgent = ExoPlayerController.DEFAULT_BROWSER_UA,
                isWebOrEmbedded = true,
                requiresEmbedContext = true,
                sendCookies = true,
                extraFields = mapOf("clientScreen" to "EMBED")
            )
        )

        private fun buildDefaultClient(): OkHttpClient {
            val dispatcher = Dispatcher().apply {
                maxRequests = 10
                maxRequestsPerHost = 4
            }
            return OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(6, 5, TimeUnit.MINUTES))
                .connectTimeout(2500, TimeUnit.MILLISECONDS)
                .readTimeout(3500, TimeUnit.MILLISECONDS)
                .writeTimeout(2500, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        private fun buildHtmlClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
                .connectTimeout(4500, TimeUnit.MILLISECONDS)
                .readTimeout(8500, TimeUnit.MILLISECONDS)
                .writeTimeout(4000, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        fun extractVisitorDataFromHtml(html: String): String? {
            if (html.isBlank()) return null
            return VISITOR_DATA_REGEX.find(html)?.groupValues?.getOrNull(1)
                ?.trim()
                ?.takeIf { it.length >= 16 }
        }

        fun extractVisitorDataFromVisitorIdResponse(jsonText: String): String? {
            if (jsonText.isBlank()) return null
            return runCatching {
                JSONObject(jsonText)
                    .optJSONObject("responseContext")
                    ?.optString("visitorData")
                    ?.trim()
                    ?.takeIf { it.length >= 16 }
            }.getOrNull()
        }

        fun extractSapisidFromCookie(cookieHeader: String): String? {
            if (cookieHeader.isBlank()) return null
            var secure3p: String? = null
            var plain: String? = null
            var secure1p: String? = null
            for (part in cookieHeader.split(';')) {
                val idx = part.indexOf('=')
                if (idx <= 0) continue
                val name = part.substring(0, idx).trim()
                val value = part.substring(idx + 1).trim()
                if (value.isBlank()) continue
                when (name) {
                    "__Secure-3PAPISID" -> secure3p = value
                    "SAPISID" -> plain = value
                    "__Secure-1PAPISID" -> secure1p = value
                }
            }
            return secure3p ?: plain ?: secure1p
        }

        fun computeSapisidHash(sapisid: String, origin: String, timestampSec: Long): String {
            val raw = "$timestampSec $sapisid $origin"
            val digest = MessageDigest.getInstance("SHA-1").digest(raw.toByteArray(Charsets.UTF_8))
            val hex = buildString(digest.size * 2) {
                for (b in digest) {
                    append(String.format(Locale.US, "%02x", b))
                }
            }
            return "SAPISIDHASH ${timestampSec}_$hex"
        }

        fun isYouTubeUrl(rawUrl: String): Boolean {
            val lower = rawUrl.trim().lowercase(Locale.ROOT)
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
            return lower.contains("youtube.com/") ||
                lower.contains("youtube-nocookie.com/") ||
                lower.contains("youtu.be/")
        }

        /** Returns true ONLY for single playlist pages (/playlist?list=...), NOT channel /@handle/playlists tabs. */
        fun isSinglePlaylistUrl(rawUrl: String): Boolean {
            if (!isYouTubeUrl(rawUrl)) return false
            val trimmed = rawUrl.trim()
            val withoutQuery = trimmed.substringBefore('?').substringBefore('#').trimEnd('/')
            if (PLAYLISTS_TAIL_REGEX.containsMatchIn(withoutQuery)) return false
            return withoutQuery.endsWith("/playlist", ignoreCase = true) ||
                (PLAYLIST_PARAM_REGEX.containsMatchIn(trimmed) &&
                    !extractPlaylistIdFromUrl(trimmed).orEmpty().startsWith("RD", ignoreCase = true))
        }

        /** Strips a trailing channel tab (/videos, /playlists, /streams, /live, /shorts, etc.) cleanly. */
        fun stripChannelTabTail(rawUrlWithoutQuery: String): String {
            return rawUrlWithoutQuery.trimEnd('/').replace(CHANNEL_TAB_TAIL_REGEX, "").trimEnd('/')
        }

        fun isYouTubeChannelUrl(rawUrl: String): Boolean {
            if (!isYouTubeUrl(rawUrl)) return false
            if (extractDirectVideoId(rawUrl) != null) return false
            val lower = rawUrl.lowercase(Locale.ROOT)
            val withoutQuery = lower.substringBefore('?').substringBefore('#').trimEnd('/')
            return lower.contains("/@") ||
                lower.contains("/channel/") ||
                lower.contains("/c/") ||
                lower.contains("/user/") ||
                lower.contains("/live") ||
                VIDEOS_TAIL_REGEX.containsMatchIn(withoutQuery) ||
                STREAMS_TAIL_REGEX.containsMatchIn(withoutQuery) ||
                PLAYLISTS_TAIL_REGEX.containsMatchIn(withoutQuery) ||
                SHORTS_TAIL_REGEX.containsMatchIn(withoutQuery) ||
                withoutQuery.endsWith("/playlist")
        }

        /**
         * Returns true when the URL represents a browsable YouTube list/collection of videos
         * (e.g. youtube.com/@bbc/videos, m.youtube.com/@bbc/playlists, youtube.com/@bbc/streams,
         * /playlist?list=..., watch?v=...&list=...).
         */
        fun isYouTubePlaylistOrVideosUrl(rawUrl: String): Boolean {
            if (!isYouTubeUrl(rawUrl)) return false
            val trimmed = rawUrl.trim()
            val withoutQuery = trimmed.substringBefore('?').substringBefore('#').trimEnd('/')
            if (PLAYLISTS_TAIL_REGEX.containsMatchIn(withoutQuery)) return true
            if (withoutQuery.endsWith("/playlist", ignoreCase = true) && PLAYLIST_PARAM_REGEX.containsMatchIn(trimmed)) {
                return true
            }
            if (PLAYLIST_PARAM_REGEX.containsMatchIn(trimmed)) {
                val listId = PLAYLIST_PARAM_REGEX.find(trimmed)?.groupValues?.getOrNull(1).orEmpty()
                if (listId.isNotBlank() && !listId.startsWith("RD", ignoreCase = true)) return true
            }
            return VIDEOS_TAIL_REGEX.containsMatchIn(withoutQuery) ||
                STREAMS_TAIL_REGEX.containsMatchIn(withoutQuery) ||
                SHORTS_TAIL_REGEX.containsMatchIn(withoutQuery)
        }

        /** Extracts all unique YouTube URLs found in arbitrary share text or multi-line paste. */
        fun extractAllYouTubeUrls(rawText: String): List<String> {
            if (rawText.isBlank()) return emptyList()
            return YOUTUBE_URL_EXTRACT_REGEX.findAll(rawText)
                .map { it.value.trimEnd(')', '）', ']', '】', '>', '》', '"', '\'', '，', '。', ',', ';', '；') }
                .filter { isYouTubeUrl(it) }
                .map { normalizeYouTubeUrl(it) }
                .distinct()
                .toList()
        }

        /** Canonicalizes youtu.be / m.youtube.com / music.youtube.com and strips tracking params. */
        fun normalizeYouTubeUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (!isYouTubeUrl(trimmed)) return trimmed
            val withoutFragment = trimmed.substringBefore('#')
            val queryIdx = withoutFragment.indexOf('?')
            val rawBase = if (queryIdx >= 0) withoutFragment.substring(0, queryIdx) else withoutFragment
            val query = if (queryIdx >= 0) withoutFragment.substring(queryIdx + 1) else ""
            val keptParams = if (query.isBlank()) emptyList() else {
                query.split('&')
                    .filter { it.isNotBlank() }
                    .filter { param ->
                        val key = param.substringBefore('=').lowercase(Locale.ROOT)
                        key !in TRACKING_QUERY_KEYS
                    }
            }
            val youtuBeId = YOUTU_BE_ID_REGEX.find(rawBase)?.groupValues?.getOrNull(1)
            if (youtuBeId != null && VIDEO_ID_REGEX.matches(youtuBeId)) {
                val extra = keptParams.filterNot { it.substringBefore('=').equals("v", ignoreCase = true) }
                return if (extra.isEmpty()) {
                    "https://www.youtube.com/watch?v=$youtuBeId"
                } else {
                    "https://www.youtube.com/watch?v=$youtuBeId&${extra.joinToString("&")}"
                }
            }
            val canonicalBase = rawBase.replace(
                Regex("""^https?://(?:m|music)\.youtube\.com/""", RegexOption.IGNORE_CASE),
                "https://www.youtube.com/"
            )
            return if (keptParams.isEmpty()) canonicalBase else "$canonicalBase?${keptParams.joinToString("&")}"
        }

        fun extractDirectVideoId(rawUrl: String): String? {
            val trimmed = rawUrl.trim()
            YOUTU_BE_ID_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let {
                if (VIDEO_ID_REGEX.matches(it)) return it
            }
            DIRECT_PATH_ID_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let {
                if (VIDEO_ID_REGEX.matches(it)) return it
            }
            if (trimmed.contains("/watch", ignoreCase = true)) {
                WATCH_PARAM_V_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let {
                    if (VIDEO_ID_REGEX.matches(it)) return it
                }
            }
            return null
        }

        fun deriveFallbackTitle(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            val listId = extractPlaylistIdFromUrl(trimmed)
            if (isSinglePlaylistUrl(trimmed) && !listId.isNullOrBlank()) {
                return "YouTube 播放列表 (${listId.take(8)})"
            }
            HANDLE_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { rawHandle ->
                val decoded = runCatching { URLDecoder.decode(rawHandle, "UTF-8") }.getOrDefault(rawHandle)
                val clean = cleanTitle(decoded)
                if (clean.isNotBlank()) {
                    val pathOnly = trimmed.substringBefore('?').substringBefore('#').trimEnd('/')
                    return when {
                        VIDEOS_TAIL_REGEX.containsMatchIn(pathOnly) -> "$clean (视频)"
                        PLAYLISTS_TAIL_REGEX.containsMatchIn(pathOnly) -> "$clean (列表)"
                        else -> clean
                    }
                }
            }
            val directId = extractDirectVideoId(trimmed)
            if (directId != null) {
                return if (trimmed.contains("/live/", ignoreCase = true)) {
                    "YouTube 直播 ($directId)"
                } else {
                    "YouTube 视频 ($directId)"
                }
            }
            return "YouTube 直播"
        }

        internal fun isValidHlsProbeHead(head: String): Boolean =
            head.removePrefix("\uFEFF").trimStart().startsWith("#EXTM3U")

        fun extractTitleFromHtml(html: String): String? {
            val og = OG_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)
            val raw = og ?: HTML_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return null
            val unescaped = decodeXmlEntities(raw)
                .replace(Regex("""\s*-\s*YouTube\s*$""", RegexOption.IGNORE_CASE), "")
            return cleanTitle(unescaped).takeIf { it.isNotBlank() && !it.equals("YouTube", true) }
        }

        private fun cleanTitle(raw: String): String {
            val sb = StringBuilder()
            for (ch in raw.trim()) {
                if (ch == '\r' || ch == '\n' || ch.code < 0x20 || ch.code == 0x7F) continue
                sb.append(ch)
                if (sb.length >= MAX_TITLE_LEN) break
            }
            return sb.toString().trim()
        }

        fun encodeYouTubeUrl(rawUrl: String): String = runCatching {
            val trimmed = rawUrl.trim()
            val schemeEnd = trimmed.indexOf("://")
            if (schemeEnd < 0) return@runCatching trimmed
            val scheme = trimmed.substring(0, schemeEnd)
            val rest = trimmed.substring(schemeEnd + 3)
            val pathStart = rest.indexOf('/')
            if (pathStart < 0) return@runCatching trimmed
            val authority = rest.substring(0, pathStart)
            val pathAndQuery = rest.substring(pathStart)
            val queryStart = pathAndQuery.indexOf('?')
            val rawPath = if (queryStart >= 0) pathAndQuery.substring(0, queryStart) else pathAndQuery
            val rawQuery = if (queryStart >= 0) pathAndQuery.substring(queryStart) else ""
            val encodedPath = rawPath.split('/').joinToString("/") { segment ->
                if (segment.isEmpty()) "" else {
                    val hasPrefixAt = segment.startsWith("@")
                    val body = if (hasPrefixAt) segment.substring(1) else segment
                    val encoded = if (body.contains('%')) {
                        body
                    } else {
                        URLEncoder.encode(body, "UTF-8").replace("+", "%20")
                    }
                    if (hasPrefixAt) "@$encoded" else encoded
                }
            }
            val rebuilt = "$scheme://$authority$encodedPath$rawQuery"
            URI(rebuilt).toString()
        }.getOrElse { rawUrl.trim() }

        fun buildVideosFallbackUrl(rawUrl: String): String? {
            return buildChannelFallbackUrls(rawUrl).firstOrNull { it.endsWith("/videos", ignoreCase = true) }
        }

        fun buildChannelFallbackUrls(rawUrl: String): List<String> {
            val trimmed = rawUrl.trim()
            if (!isYouTubeUrl(trimmed) || extractDirectVideoId(trimmed) != null) return emptyList()
            val withoutQuery = trimmed.substringBefore('?').substringBefore('#').trimEnd('/')
            if (PLAYLISTS_TAIL_REGEX.containsMatchIn(withoutQuery)) {
                val base = stripChannelTabTail(withoutQuery)
                return listOf("$base/videos")
            }
            if (isSinglePlaylistUrl(trimmed)) return emptyList()
            return when {
                LIVE_TAIL_REGEX.containsMatchIn(withoutQuery) -> listOf(
                    withoutQuery.replace(LIVE_TAIL_REGEX, "/streams"),
                    withoutQuery.replace(LIVE_TAIL_REGEX, "/videos")
                )
                STREAMS_TAIL_REGEX.containsMatchIn(withoutQuery) -> listOf(
                    withoutQuery.replace(STREAMS_TAIL_REGEX, "/live"),
                    withoutQuery.replace(STREAMS_TAIL_REGEX, "/videos")
                )
                // For /videos, prioritize the author's newest uploaded videos — never jump to /live or /streams
                VIDEOS_TAIL_REGEX.containsMatchIn(withoutQuery) -> emptyList()
                SHORTS_TAIL_REGEX.containsMatchIn(withoutQuery) -> listOf(
                    withoutQuery.replace(SHORTS_TAIL_REGEX, "/videos")
                )
                isYouTubeChannelUrl(withoutQuery) -> listOf(
                    "$withoutQuery/videos",
                    "$withoutQuery/live",
                    "$withoutQuery/streams"
                )
                else -> emptyList()
            }
        }

        /** Extracts a balanced top-level JSON object starting right after the given marker substring. */
        fun extractBalancedJsonObject(html: String, marker: String, searchFrom: Int = 0): String? {
            if (html.isBlank() || searchFrom >= html.length) return null
            val markerIdx = html.indexOf(marker, searchFrom.coerceAtLeast(0))
            if (markerIdx < 0) return null
            val openIdx = html.indexOf('{', markerIdx + marker.length)
            if (openIdx < 0) return null
            var depth = 0
            var inString = false
            var escaped = false
            for (i in openIdx until html.length) {
                val ch = html[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{' -> depth += 1
                        '}' -> {
                            depth -= 1
                            if (depth == 0) {
                                return html.substring(openIdx, i + 1)
                            }
                        }
                    }
                }
            }
            return null
        }

        /** Extracts ytInitialData JSON from either plain desktop {...} or hex-escaped mobile JS string literals. */
        fun extractYtInitialDataJson(html: String): String? {
            if (html.isBlank()) return null
            val markers = listOf(
                "var ytInitialData =",
                "window[\"ytInitialData\"] =",
                "window['ytInitialData'] =",
                "ytInitialData ="
            )
            for (marker in markers) {
                extractJsonObjectOrJsString(html, marker)?.let { return it }
            }
            return null
        }

        /** Extracts ytInitialPlayerResponse JSON from either plain desktop {...} or hex-escaped mobile JS string literals. */
        fun extractYtInitialPlayerResponseJson(html: String): String? {
            if (html.isBlank()) return null
            val markers = listOf(
                "var ytInitialPlayerResponse =",
                "window[\"ytInitialPlayerResponse\"] =",
                "window['ytInitialPlayerResponse'] =",
                "ytInitialPlayerResponse ="
            )
            for (marker in markers) {
                extractJsonObjectOrJsString(html, marker)?.let { return it }
            }
            return null
        }

        private fun extractJsonObjectOrJsString(html: String, marker: String): String? {
            var searchFrom = 0
            while (searchFrom < html.length) {
                val markerIdx = html.indexOf(marker, searchFrom)
                if (markerIdx < 0) return null
                var idx = markerIdx + marker.length
                while (idx < html.length && html[idx].isWhitespace()) idx++
                if (html.startsWith("JSON.parse(", idx)) {
                    idx += "JSON.parse(".length
                    while (idx < html.length && html[idx].isWhitespace()) idx++
                }
                if (idx >= html.length) return null
                val first = html[idx]
                if (first == '{') {
                    extractBalancedJsonObject(html, marker, markerIdx)?.let { return it }
                } else if (first == '\'' || first == '"') {
                    decodeJsStringLiteral(html, idx, first)
                        ?.trim()
                        ?.takeIf { it.startsWith('{') && it.endsWith('}') }
                        ?.let { return it }
                }
                searchFrom = markerIdx + marker.length
            }
            return null
        }

        private fun decodeJsStringLiteral(src: String, openQuoteIdx: Int, quote: Char): String? {
            val maxLen = MAX_HTML_BYTES.toInt()
            val sb = StringBuilder()
            var i = openQuoteIdx + 1
            while (i < src.length) {
                if (sb.length >= maxLen) return null
                val ch = src[i]
                if (ch == quote) {
                    return sb.toString()
                }
                if (ch == '\\' && i + 1 < src.length) {
                    val next = src[i + 1]
                    when (next) {
                        '\\' -> { sb.append('\\'); i += 2 }
                        '\'' -> { sb.append('\''); i += 2 }
                        '"' -> { sb.append('"'); i += 2 }
                        '/' -> { sb.append('/'); i += 2 }
                        'n' -> { sb.append('\n'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        'b' -> { sb.append('\b'); i += 2 }
                        'f' -> { sb.append('\u000C'); i += 2 }
                        'x' -> {
                            if (i + 3 < src.length) {
                                val code = src.substring(i + 2, i + 4).toIntOrNull(16)
                                if (code != null) {
                                    sb.append(code.toChar())
                                    i += 4
                                    continue
                                }
                            }
                            sb.append(next)
                            i += 2
                        }
                        'u' -> {
                            if (i + 5 < src.length) {
                                val code = src.substring(i + 2, i + 6).toIntOrNull(16)
                                if (code != null) {
                                    sb.append(code.toChar())
                                    i += 6
                                    continue
                                }
                            }
                            sb.append(next)
                            i += 2
                        }
                        else -> { sb.append(next); i += 2 }
                    }
                } else {
                    sb.append(ch)
                    i += 1
                }
            }
            return null
        }

        fun extractPlaylistIdFromUrl(rawUrl: String): String? {
            if (!isYouTubeUrl(rawUrl)) return null
            return PLAYLIST_PARAM_REGEX.find(rawUrl.trim())?.groupValues?.getOrNull(1)
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        }

        fun extractChannelIdFromUrl(rawUrl: String): String? {
            if (!isYouTubeUrl(rawUrl)) return null
            return CHANNEL_ID_PATH_REGEX.find(rawUrl.trim())?.groupValues?.getOrNull(1)
        }

        fun extractChannelIdFromHtml(html: String): String? {
            if (html.isBlank()) return null
            CHANNEL_ID_META_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { return it }
            CHANNEL_ID_JSON_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { return it }
            return null
        }

        fun decodeXmlEntities(raw: String): String {
            if (!raw.contains('&')) return raw
            val basic = raw
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&#39;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
            return Regex("""&#(x[0-9a-fA-F]+|\d+);""").replace(basic) { match ->
                val token = match.groupValues[1]
                val code = if (token.startsWith("x", ignoreCase = true)) {
                    token.substring(1).toIntOrNull(16)
                } else {
                    token.toIntOrNull(10)
                }
                if (code != null && code in 1..0xFFFF) code.toChar().toString() else match.value
            }
        }

        /** Parses YouTube's public Atom/RSS feed XML into selectable video items. */
        fun extractPlaylistFromRssXml(
            xml: String,
            sourceUrl: String,
            fallbackTitle: String = "YouTube 视频列表",
            maxItems: Int = 40
        ): YouTubePlaylistInfo? {
            if (xml.isBlank()) return null
            val limit = maxItems.coerceIn(1, 100)
            val headerXml = xml.substringBefore("<entry", missingDelimiterValue = xml)
            val feedTitle = RSS_TITLE_REGEX.find(headerXml)?.groupValues?.getOrNull(1)
                ?.let { cleanTitle(decodeXmlEntities(it)) }
                ?.takeIf { it.isNotBlank() && !it.equals("YouTube", true) }
                ?: fallbackTitle
            val videos = mutableListOf<YouTubeVideoItem>()
            val seenIds = LinkedHashSet<String>()
            for (entryMatch in RSS_ENTRY_REGEX.findAll(xml)) {
                if (videos.size >= limit) break
                val entry = entryMatch.groupValues[1]
                val vid = RSS_VIDEO_ID_REGEX.find(entry)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (!VIDEO_ID_REGEX.matches(vid) || !seenIds.add(vid)) continue
                val title = RSS_TITLE_REGEX.find(entry)?.groupValues?.getOrNull(1)
                    ?.let { cleanTitle(decodeXmlEntities(it)) }
                    ?.ifBlank { "YouTube 视频 ($vid)" }
                    ?: "YouTube 视频 ($vid)"
                val author = RSS_AUTHOR_NAME_REGEX.find(entry)?.groupValues?.getOrNull(1)
                    ?.let { cleanTitle(decodeXmlEntities(it)) }
                    .orEmpty()
                val published = RSS_PUBLISHED_REGEX.find(entry)?.groupValues?.getOrNull(1).orEmpty()
                val meta = listOf(author, published).filter { it.isNotBlank() }.joinToString(" · ")
                videos.add(
                    YouTubeVideoItem(
                        videoId = vid,
                        title = title,
                        durationText = "",
                        metaText = cleanTitle(meta),
                        isLive = false
                    )
                )
            }
            if (videos.isEmpty()) return null
            return YouTubePlaylistInfo(title = cleanTitle(feedTitle).ifBlank { fallbackTitle }, sourceUrl = sourceUrl, videos = videos)
        }

        private fun readYtText(obj: JSONObject?, key: String): String {
            if (obj == null) return ""
            val node = obj.opt(key) ?: return ""
            return when (node) {
                is String -> node.trim()
                is JSONObject -> {
                    val simple = node.optString("simpleText").trim()
                    if (simple.isNotBlank()) return simple
                    val runs = node.optJSONArray("runs")
                    if (runs != null) {
                        buildString {
                            for (i in 0 until runs.length()) {
                                val part = runs.optJSONObject(i)?.optString("text").orEmpty()
                                append(part)
                            }
                        }.trim()
                    } else ""
                }
                else -> ""
            }
        }

        private fun isRendererLive(renderer: JSONObject): Boolean {
            if (renderer.has("upcomingEventData")) return false
            val overlays = renderer.optJSONArray("thumbnailOverlays")
            if (overlays != null) {
                for (i in 0 until overlays.length()) {
                    val status = overlays.optJSONObject(i)?.optJSONObject("thumbnailOverlayTimeStatusRenderer") ?: continue
                    val style = status.optString("style")
                    if (style.equals("UPCOMING", ignoreCase = true)) return false
                    if (style.equals("LIVE", ignoreCase = true)) return true
                }
            }
            val badges = renderer.optJSONArray("badges")
            if (badges != null) {
                for (i in 0 until badges.length()) {
                    val br = badges.optJSONObject(i)?.optJSONObject("metadataBadgeRenderer") ?: continue
                    val style = br.optString("style")
                    if (style.equals("BADGE_STYLE_TYPE_LIVE_NOW", ignoreCase = true)) return true
                    val label = br.optString("label").trim().uppercase(Locale.ROOT)
                    if (label == "LIVE" || label == "LIVE NOW" || label == "STREAMING" ||
                        label == "EN VIVO" || label == "EN DIRECT" ||
                        label == "直播中" || label == "直播" || label == "正在直播" || label == "ライブ配信中"
                    ) return true
                }
            }
            if (renderer.optBoolean("isLive", false)) return true
            return false
        }

        private fun isRendererUpcoming(renderer: JSONObject): Boolean {
            if (renderer.has("upcomingEventData")) return true
            val overlays = renderer.optJSONArray("thumbnailOverlays") ?: return false
            for (i in 0 until overlays.length()) {
                val style = overlays.optJSONObject(i)
                    ?.optJSONObject("thumbnailOverlayTimeStatusRenderer")
                    ?.optString("style")
                    .orEmpty()
                if (style.equals("UPCOMING", ignoreCase = true)) return true
            }
            return false
        }

        private fun collectVideoRenderers(node: Any?, out: MutableList<JSONObject>, maxDepth: Int = 32) {
            if (node == null || maxDepth <= 0) return
            when (node) {
                is JSONObject -> {
                    val keys = listOf(
                        "videoRenderer",
                        "gridVideoRenderer",
                        "playlistVideoRenderer",
                        "playlistPanelVideoRenderer",
                        "compactVideoRenderer",
                        "richVideoRenderer",
                        "videoWithContextRenderer"
                    )
                    for (k in keys) {
                        val r = node.optJSONObject(k)
                        if (r != null) {
                            val vid = r.optString("videoId").trim()
                            if (VIDEO_ID_REGEX.matches(vid)) {
                                out.add(r)
                            }
                        }
                    }
                    val richContent = node.optJSONObject("richItemRenderer")?.optJSONObject("content")
                    if (richContent != null) {
                        collectVideoRenderers(richContent, out, maxDepth - 1)
                        return
                    }
                    val it = node.keys()
                    while (it.hasNext()) {
                        val key = it.next()
                        if (key in keys) continue
                        val child = node.opt(key)
                        if (child is JSONObject || child is JSONArray) {
                            collectVideoRenderers(child, out, maxDepth - 1)
                        }
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        val child = node.opt(i)
                        if (child is JSONObject || child is JSONArray) {
                            collectVideoRenderers(child, out, maxDepth - 1)
                        }
                    }
                }
            }
        }

        private data class ParsedLockup(
            val videoId: String,
            val title: String,
            val durationText: String,
            val metaText: String,
            val isLive: Boolean,
            val isUpcoming: Boolean
        )

        private fun collectLockupViewModels(node: Any?, out: MutableList<JSONObject>, maxDepth: Int = 32) {
            if (node == null || maxDepth <= 0) return
            when (node) {
                is JSONObject -> {
                    val lockup = node.optJSONObject("lockupViewModel")
                    if (lockup != null) {
                        val cid = lockup.optString("contentId").trim()
                        val cType = lockup.optString("contentType").trim().uppercase(Locale.ROOT)
                        val isPlaylistCard = cType == "LOCKUP_CONTENT_TYPE_PLAYLIST" || cType == "LOCKUP_CONTENT_TYPE_SHOW"
                        if (!isPlaylistCard && VIDEO_ID_REGEX.matches(cid)) {
                            out.add(lockup)
                            return
                        }
                    }
                    val it = node.keys()
                    while (it.hasNext()) {
                        val key = it.next()
                        val child = node.opt(key)
                        if (child is JSONObject || child is JSONArray) {
                            collectLockupViewModels(child, out, maxDepth - 1)
                        }
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        val child = node.opt(i)
                        if (child is JSONObject || child is JSONArray) {
                            collectLockupViewModels(child, out, maxDepth - 1)
                        }
                    }
                }
            }
        }

        /** Extracts ordered playlist IDs (PL...) from a channel /playlists tab HTML page. */
        fun extractPlaylistIdsFromHtml(html: String, maxCount: Int = 10): List<String> {
            if (html.isBlank()) return emptyList()
            val out = LinkedHashSet<String>()
            val initDataStr = extractYtInitialDataJson(html)
            if (!initDataStr.isNullOrBlank()) {
                val root = runCatching { JSONObject(initDataStr) }.getOrNull()
                if (root != null) {
                    fun walk(node: Any?, depth: Int) {
                        if (node == null || depth <= 0 || out.size >= maxCount) return
                        when (node) {
                            is JSONObject -> {
                                val lockup = node.optJSONObject("lockupViewModel")
                                if (lockup != null) {
                                    val cid = lockup.optString("contentId").trim()
                                    if (PLAYLIST_ID_VALUE_REGEX.matches(cid)) {
                                        out.add(cid)
                                    }
                                }
                                for (k in listOf("gridPlaylistRenderer", "playlistRenderer", "compactPlaylistRenderer")) {
                                    val pl = node.optJSONObject(k)
                                    val pid = pl?.optString("playlistId")?.trim().orEmpty()
                                    if (PLAYLIST_ID_VALUE_REGEX.matches(pid)) {
                                        out.add(pid)
                                    }
                                }
                                val it = node.keys()
                                while (it.hasNext() && out.size < maxCount) {
                                    val key = it.next()
                                    val child = node.opt(key)
                                    if (child is JSONObject || child is JSONArray) {
                                        walk(child, depth - 1)
                                    }
                                }
                            }
                            is JSONArray -> {
                                for (i in 0 until node.length()) {
                                    if (out.size >= maxCount) break
                                    val child = node.opt(i)
                                    if (child is JSONObject || child is JSONArray) {
                                        walk(child, depth - 1)
                                    }
                                }
                            }
                        }
                    }
                    walk(root, 32)
                }
            }
            if (out.isEmpty()) {
                Regex(""""playlistId"\s*:\s*"((?:PL|UU|FL|OLAK5uy_)[a-zA-Z0-9_-]{8,})"""")
                    .findAll(html)
                    .forEach { m ->
                        if (out.size < maxCount) {
                            m.groupValues.getOrNull(1)?.let { out.add(it) }
                        }
                    }
            }
            return out.toList()
        }

        private fun parseLockupViewModel(lockup: JSONObject): ParsedLockup? {
            val vid = lockup.optString("contentId").trim()
            if (!VIDEO_ID_REGEX.matches(vid)) return null
            val metaVm = lockup.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel")
            val title = metaVm?.optJSONObject("title")?.optString("content").orEmpty().trim()
            val rows = metaVm?.optJSONObject("metadata")
                ?.optJSONObject("contentMetadataViewModel")
                ?.optJSONArray("metadataRows")
            val metaParts = mutableListOf<String>()
            if (rows != null) {
                for (r in 0 until rows.length()) {
                    val parts = rows.optJSONObject(r)?.optJSONArray("metadataParts") ?: continue
                    val rowText = buildString {
                        for (p in 0 until parts.length()) {
                            val txt = parts.optJSONObject(p)?.optJSONObject("text")?.optString("content")?.trim().orEmpty()
                            if (txt.isNotBlank()) {
                                if (isNotEmpty()) append(" ")
                                append(txt)
                            }
                        }
                    }
                    if (rowText.isNotBlank()) metaParts.add(rowText)
                }
            }
            val metaText = metaParts.joinToString(" · ")

            var isLive = false
            var isUpcoming = metaText.contains("預定直播") || metaText.contains("预定直播") ||
                metaText.contains("Premieres", ignoreCase = true) || metaText.contains("Scheduled", ignoreCase = true)
            var durationText = ""
            val overlays = lockup.optJSONObject("contentImage")
                ?.optJSONObject("thumbnailViewModel")
                ?.optJSONArray("overlays")
            if (overlays != null) {
                for (i in 0 until overlays.length()) {
                    val badges = overlays.optJSONObject(i)
                        ?.optJSONObject("thumbnailBottomOverlayViewModel")
                        ?.optJSONArray("badges") ?: continue
                    for (j in 0 until badges.length()) {
                        val b = badges.optJSONObject(j)?.optJSONObject("thumbnailBadgeViewModel") ?: continue
                        val style = b.optString("badgeStyle").uppercase(Locale.ROOT)
                        val text = b.optString("text").trim()
                        val upperText = text.uppercase(Locale.ROOT)
                        val iconName = b.optJSONObject("icon")
                            ?.optJSONArray("sources")
                            ?.optJSONObject(0)
                            ?.optJSONObject("clientResource")
                            ?.optString("imageName")
                            .orEmpty()
                            .uppercase(Locale.ROOT)
                        when {
                            style.contains("UPCOMING") || upperText == "UPCOMING" || text == "即將開始" || text == "即将开始" || text == "首播" -> {
                                isUpcoming = true
                            }
                            style.contains("LIVE") || iconName == "LIVE" || upperText == "LIVE" ||
                                upperText == "LIVE NOW" || upperText == "STREAMING" ||
                                upperText == "EN VIVO" || upperText == "EN DIRECT" ||
                                text == "直播" || text == "直播中" || text == "正在直播" || text == "ライブ配信中" -> {
                                isLive = true
                            }
                            durationText.isBlank() && text.isNotBlank() && text.contains(':') -> {
                                durationText = text
                            }
                        }
                    }
                }
            }
            if (isUpcoming) isLive = false
            return ParsedLockup(
                videoId = vid,
                title = title,
                durationText = if (isLive) "直播中" else durationText,
                metaText = metaText,
                isLive = isLive,
                isUpcoming = isUpcoming
            )
        }

        internal fun parseViewerCount(metaText: String): Long {
            val match = VIEWER_COUNT_REGEX.find(metaText) ?: return 0L
            val numStr = match.groupValues[1].replace(",", "")
            val value = numStr.toDoubleOrNull() ?: return 0L
            val unit = match.groupValues[2].uppercase(Locale.ROOT)
            val mult = when (unit) {
                "K" -> 1_000.0
                "M" -> 1_000_000.0
                "B" -> 1_000_000_000.0
                "萬", "万" -> 10_000.0
                "億", "亿" -> 100_000_000.0
                else -> 1.0
            }
            return (value * mult).toLong().coerceAtLeast(0L)
        }

        internal fun scoreLiveCandidate(title: String, metaText: String = ""): Int {
            var score = 0
            if (LIVE_24H_REGEX.containsMatchIn(title)) score += 16
            if (LIVE_TITLE_BONUS_REGEX.containsMatchIn(title)) score += 10
            if (Regex("""(?:CH\s*\d+|新聞台|新闻台|新聞直播|新闻直播|LIVE\s*直播|HD\s*直播|On\s*Air)""", RegexOption.IGNORE_CASE).containsMatchIn(title)) {
                score += 8
            }
            if (title.contains("新聞") || title.contains("新闻") || title.contains("News", ignoreCase = true)) {
                score += 5
            }
            if (LIVE_MONITOR_PENALTY_REGEX.containsMatchIn(title)) {
                score -= 40
            }
            if (Regex("""(?:會員專屬|会员专属|會員限定|会员限定|members?\s*only)""", RegexOption.IGNORE_CASE).containsMatchIn(title)) {
                score -= 100
            }
            val viewers = parseViewerCount(metaText)
            if (viewers > 0L) {
                score += (kotlin.math.ln(viewers.toDouble() + 1.0) * 3.0).toInt().coerceIn(0, 20)
            }
            return score
        }

        /**
         * Parses a YouTube playlist or channel videos/streams HTML page into selectable video items.
         * Supports both legacy videoRenderer/gridVideoRenderer and YouTube's newer lockupViewModel format.
         */
        fun extractPlaylistFromHtml(
            html: String,
            sourceUrl: String,
            fallbackTitle: String = "YouTube 视频列表",
            maxItems: Int = 40
        ): YouTubePlaylistInfo? {
            if (html.isBlank()) return null
            val limit = maxItems.coerceIn(1, 100)
            val videos = mutableListOf<YouTubeVideoItem>()
            val seenIds = LinkedHashSet<String>()

            val title = extractTitleFromHtml(html) ?: fallbackTitle
            val initDataStr = extractYtInitialDataJson(html)

            if (!initDataStr.isNullOrBlank()) {
                val root = runCatching { JSONObject(initDataStr) }.getOrNull()
                if (root != null) {
                    val renderers = mutableListOf<JSONObject>()
                    collectVideoRenderers(root, renderers)
                    for (r in renderers) {
                        if (videos.size >= limit) break
                        val vid = r.optString("videoId").trim()
                        if (!VIDEO_ID_REGEX.matches(vid) || !seenIds.add(vid)) continue
                        if (isRendererUpcoming(r)) continue
                        val itemTitle = readYtText(r, "title")
                            .ifBlank { readYtText(r, "headline") }
                            .ifBlank { "YouTube 视频 ($vid)" }
                        val isLive = isRendererLive(r)
                        val duration = if (isLive) "直播中" else readYtText(r, "lengthText")
                        val published = readYtText(r, "publishedTimeText")
                        val owner = readYtText(r, "ownerText")
                            .ifBlank { readYtText(r, "shortBylineText") }
                            .ifBlank { readYtText(r, "longBylineText") }
                        val meta = listOf(owner, published).filter { it.isNotBlank() }.joinToString(" · ")
                        videos.add(
                            YouTubeVideoItem(
                                videoId = vid,
                                title = cleanTitle(itemTitle),
                                durationText = cleanTitle(duration),
                                metaText = cleanTitle(meta),
                                isLive = isLive
                            )
                        )
                    }
                    if (videos.size < limit) {
                        val lockups = mutableListOf<JSONObject>()
                        collectLockupViewModels(root, lockups)
                        for (rawLockup in lockups) {
                            if (videos.size >= limit) break
                            val parsed = parseLockupViewModel(rawLockup) ?: continue
                            if (parsed.isUpcoming || !seenIds.add(parsed.videoId)) continue
                            videos.add(
                                YouTubeVideoItem(
                                    videoId = parsed.videoId,
                                    title = cleanTitle(parsed.title).ifBlank { "YouTube 视频 (${parsed.videoId})" },
                                    durationText = cleanTitle(parsed.durationText),
                                    metaText = cleanTitle(parsed.metaText),
                                    isLive = parsed.isLive
                                )
                            )
                        }
                    }
                }
            }

            // Fallback regex scan if ytInitialData wasn't present in expected format
            if (videos.isEmpty()) {
                val fallbackMatches = VIDEO_RENDERER_REGEX.findAll(html)
                for (m in fallbackMatches) {
                    if (videos.size >= limit) break
                    val vid = m.groupValues.getOrNull(1).orEmpty()
                    if (!VIDEO_ID_REGEX.matches(vid) || !seenIds.add(vid)) continue
                    videos.add(YouTubeVideoItem(videoId = vid, title = "YouTube 视频 ($vid)"))
                }
            }

            if (videos.isEmpty()) return null
            return YouTubePlaylistInfo(title = cleanTitle(title).ifBlank { fallbackTitle }, sourceUrl = sourceUrl, videos = videos)
        }

        fun extractVideoIdFromHtml(
            html: String,
            preferLiveOnly: Boolean = false,
            preferNewestFirst: Boolean = false
        ): ParsedVideo? {
            if (html.isBlank()) return null

            // 1) Inspect ytInitialPlayerResponse directly when YouTube returns a watch/live page
            val playerJsonStr = extractYtInitialPlayerResponseJson(html)
            if (!playerJsonStr.isNullOrBlank()) {
                runCatching { JSONObject(playerJsonStr) }.getOrNull()?.let { pr ->
                    val status = pr.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
                    val vd = pr.optJSONObject("videoDetails")
                    val vid = vd?.optString("videoId")?.trim().orEmpty()
                    val isLive = vd?.optBoolean("isLive", false) == true ||
                        pr.optJSONObject("microformat")
                            ?.optJSONObject("playerMicroformatRenderer")
                            ?.optJSONObject("liveBroadcastDetails")
                            ?.optBoolean("isLiveNow", false) == true
                    if (VIDEO_ID_REGEX.matches(vid) && (status.isBlank() || status.equals("OK", true))) {
                        if (!preferLiveOnly || isLive) {
                            return ParsedVideo(vid, isLive = isLive, source = "playerResponse")
                        }
                    }
                }
            }

            // 2) Inspect ytInitialData JSON tree accurately (prevents cross-object regex matching wrong clips!)
            val initDataStr = extractYtInitialDataJson(html)
            if (!initDataStr.isNullOrBlank()) {
                runCatching { JSONObject(initDataStr) }.getOrNull()?.let { root ->
                    val renderers = mutableListOf<JSONObject>()
                    collectVideoRenderers(root, renderers)
                    val lockups = mutableListOf<ParsedLockup>()
                    val rawLockups = mutableListOf<JSONObject>()
                    collectLockupViewModels(root, rawLockups)
                    for (rl in rawLockups) {
                        parseLockupViewModel(rl)?.let { lockups.add(it) }
                    }

                    // For author /videos, /playlists, and /playlist pages, strictly pick the first/latest
                    // non-upcoming item in feed order instead of jumping to a live badge or channel trailer.
                    if (preferNewestFirst && !preferLiveOnly) {
                        val firstVod = renderers.firstOrNull { !isRendererUpcoming(it) }
                        val vid = firstVod?.optString("videoId")?.trim().orEmpty()
                        if (VIDEO_ID_REGEX.matches(vid)) {
                            return ParsedVideo(vid, isLive = firstVod != null && isRendererLive(firstVod), source = "ytInitialDataNewestVod")
                        }
                        val firstLockupVod = lockups.firstOrNull { !it.isUpcoming }
                        if (firstLockupVod != null) {
                            return ParsedVideo(firstLockupVod.videoId, isLive = firstLockupVod.isLive, source = "ytInitialDataNewestLockup")
                        }
                    }

                    val cveId = root.optJSONObject("currentVideoEndpoint")
                        ?.optJSONObject("watchEndpoint")
                        ?.optString("videoId")
                        ?.trim()
                        .orEmpty()
                    if (VIDEO_ID_REGEX.matches(cveId)) {
                        return ParsedVideo(cveId, isLive = true, source = "currentVideoEndpoint")
                    }

                    val liveScored = mutableListOf<Pair<String, Int>>()
                    for (r in renderers) {
                        if (!isRendererLive(r)) continue
                        val vid = r.optString("videoId").trim()
                        if (!VIDEO_ID_REGEX.matches(vid)) continue
                        val t = readYtText(r, "title").ifBlank { readYtText(r, "headline") }
                        val m = readYtText(r, "viewCountText").ifBlank { readYtText(r, "shortViewCountText") }
                        liveScored.add(vid to scoreLiveCandidate(t, m))
                    }
                    for (l in lockups) {
                        if (!l.isLive) continue
                        liveScored.add(l.videoId to scoreLiveCandidate(l.title, l.metaText))
                    }
                    if (liveScored.isNotEmpty()) {
                        // Prefer 24H/main live news broadcasts over secondary earthquake/monitor cams
                        val best = liveScored.maxByOrNull { it.second }
                        if (best != null) {
                            return ParsedVideo(best.first, isLive = true, source = "ytInitialDataLive")
                        }
                    }
                    if (!preferLiveOnly) {
                        val firstVod = renderers.firstOrNull { !isRendererUpcoming(it) }
                        val vid = firstVod?.optString("videoId")?.trim().orEmpty()
                        if (VIDEO_ID_REGEX.matches(vid)) {
                            return ParsedVideo(vid, isLive = false, source = "ytInitialDataVod")
                        }
                        val firstLockupVod = lockups.firstOrNull { !it.isUpcoming }
                        if (firstLockupVod != null) {
                            return ParsedVideo(firstLockupVod.videoId, isLive = firstLockupVod.isLive, source = "ytInitialDataLockupVod")
                        }
                    }
                }
            }

            // 3) Lightweight regex fallbacks for partial HTML snippets (and existing unit tests)
            if (preferNewestFirst && !preferLiveOnly) {
                VIDEO_RENDERER_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                    return ParsedVideo(id, isLive = false, source = "videoRenderer")
                }
                WEB_CMD_WATCH_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                    return ParsedVideo(id, isLive = false, source = "webCommandMetadata")
                }
            }
            CURRENT_VIDEO_ENDPOINT_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                return ParsedVideo(id, isLive = true, source = "currentVideoEndpoint")
            }
            CANONICAL_WATCH_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                return ParsedVideo(id, isLive = true, source = "canonical")
            }
            ITEMPROP_VIDEO_ID_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                val isLive = html.contains("\"isLive\":true") || html.contains("\"isLiveNow\":true")
                if (!preferLiveOnly || isLive) {
                    return ParsedVideo(id, isLive = isLive, source = "itemprop")
                }
            }
            LIVE_BADGE_VIDEO_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                return ParsedVideo(id, isLive = true, source = "liveBadge")
            }
            if (preferLiveOnly) return null
            VIDEO_RENDERER_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                return ParsedVideo(id, isLive = false, source = "videoRenderer")
            }
            WEB_CMD_WATCH_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                return ParsedVideo(id, isLive = false, source = "webCommandMetadata")
            }
            return null
        }

        fun extractHlsManifestFromInnerTubeJson(jsonText: String): String? =
            extractBestStreamUrlFromInnerTubeJson(jsonText, preferLive = true)

        fun extractBestStreamUrlFromInnerTubeJson(
            jsonText: String,
            preferLive: Boolean = false,
            maxHeight: Int = 1080
        ): String? = runCatching {
            val capHeight = maxHeight.coerceIn(360, 1080)
            val root = JSONObject(jsonText)
            val status = root.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
            if (!status.equals("OK", ignoreCase = true)) return@runCatching null
            val streamingData = root.optJSONObject("streamingData") ?: return@runCatching null
            val hls = streamingData.optString("hlsManifestUrl").trim()
            if (hls.startsWith("https://", true) || hls.startsWith("http://", true)) {
                return@runCatching hls
            }
            if (preferLive) return@runCatching null
            val formats = streamingData.optJSONArray("formats") ?: return@runCatching null
            var bestAvcUrl: String? = null
            var bestAvcHeight = -1
            var fallbackUrl: String? = null
            var fallbackHeight = -1
            for (i in 0 until formats.length()) {
                val item = formats.optJSONObject(i) ?: continue
                val url = item.optString("url").trim()
                if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) continue
                val mime = item.optString("mimeType").lowercase(Locale.ROOT)
                if (!mime.contains("video/mp4")) continue
                val height = item.optInt("height", 0)
                val isAvc = mime.contains("avc1") || mime.contains("h264") || !mime.contains("codecs=")
                if (isAvc) {
                    if (height in (bestAvcHeight + 1)..capHeight) {
                        bestAvcHeight = height
                        bestAvcUrl = url
                    } else if (bestAvcUrl == null) {
                        bestAvcUrl = url
                    }
                } else {
                    if (height in (fallbackHeight + 1)..capHeight) {
                        fallbackHeight = height
                        fallbackUrl = url
                    } else if (fallbackUrl == null) {
                        fallbackUrl = url
                    }
                }
            }
            bestAvcUrl ?: fallbackUrl
        }.getOrNull()

        /**
         * SmartTube-style adaptive stream pairing: selects the best direct H.264/VP9 video-only stream
         * (capped at [maxHeight], avoiding AV1 unless no other codec exists) paired with the best direct
         * AAC/Opus audio-only stream so ExoPlayer can play HD VOD/playlist videos natively via MergingMediaSource.
         */
        fun extractAdaptivePairFromInnerTubeJson(
            jsonText: String,
            maxHeight: Int = 1080
        ): AdaptiveStreamPair? = runCatching {
            val capHeight = maxHeight.coerceIn(360, 1080)
            val root = JSONObject(jsonText)
            val status = root.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
            if (!status.equals("OK", ignoreCase = true)) return@runCatching null
            val adaptive = root.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats")
                ?: return@runCatching null

            var bestAvcUrl: String? = null
            var bestAvcHeight = -1
            var bestAvcBitrate = -1
            var bestAvcMime = ""

            var bestVp9Url: String? = null
            var bestVp9Height = -1
            var bestVp9Bitrate = -1
            var bestVp9Mime = ""

            var bestAv1Url: String? = null
            var bestAv1Height = -1
            var bestAv1Bitrate = -1
            var bestAv1Mime = ""

            var bestAacUrl: String? = null
            var bestAacScore = Int.MIN_VALUE
            var bestAacBitrate = -1
            var bestAacMime = ""

            var bestOpusUrl: String? = null
            var bestOpusScore = Int.MIN_VALUE
            var bestOpusBitrate = -1
            var bestOpusMime = ""

            for (i in 0 until adaptive.length()) {
                val item = adaptive.optJSONObject(i) ?: continue
                val url = item.optString("url").trim()
                if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) continue
                val mime = item.optString("mimeType").lowercase(Locale.ROOT)
                val bitrate = item.optInt("averageBitrate", item.optInt("bitrate", 0))

                if (mime.startsWith("video/")) {
                    val height = item.optInt("height", 0)
                    if (height <= 0 || height > capHeight) continue
                    val isAvc = mime.contains("avc1") || mime.contains("h264")
                    val isVp9 = mime.contains("vp9") || mime.contains("vp09")
                    val isAv1 = mime.contains("av01")
                    when {
                        isAvc -> {
                            val better = height > bestAvcHeight ||
                                (height == bestAvcHeight && bitrate in (bestAvcBitrate + 1)..10_000_000)
                            if (better || bestAvcUrl == null) {
                                bestAvcUrl = url
                                bestAvcHeight = height
                                bestAvcBitrate = bitrate
                                bestAvcMime = mime
                            }
                        }
                        isVp9 -> {
                            val better = height > bestVp9Height ||
                                (height == bestVp9Height && bitrate in (bestVp9Bitrate + 1)..10_000_000)
                            if (better || bestVp9Url == null) {
                                bestVp9Url = url
                                bestVp9Height = height
                                bestVp9Bitrate = bitrate
                                bestVp9Mime = mime
                            }
                        }
                        isAv1 -> {
                            val better = height > bestAv1Height ||
                                (height == bestAv1Height && bitrate in (bestAv1Bitrate + 1)..8_000_000)
                            if (better || bestAv1Url == null) {
                                bestAv1Url = url
                                bestAv1Height = height
                                bestAv1Bitrate = bitrate
                                bestAv1Mime = mime
                            }
                        }
                    }
                } else if (mime.startsWith("audio/")) {
                    val isAac = mime.contains("audio/mp4") || mime.contains("mp4a")
                    val isOpus = mime.contains("audio/webm") || mime.contains("opus")
                    val trackScore = scoreAudioTrack(item, url)
                    when {
                        isAac -> {
                            val acceptable = bitrate <= 192_000 || bestAacUrl == null
                            val better = trackScore > bestAacScore ||
                                (trackScore == bestAacScore && bitrate > bestAacBitrate && bitrate <= 192_000)
                            if (acceptable && (bestAacUrl == null || better)) {
                                bestAacUrl = url
                                bestAacScore = trackScore
                                bestAacBitrate = bitrate
                                bestAacMime = mime
                            }
                        }
                        isOpus -> {
                            val acceptable = bitrate <= 192_000 || bestOpusUrl == null
                            val better = trackScore > bestOpusScore ||
                                (trackScore == bestOpusScore && bitrate > bestOpusBitrate && bitrate <= 192_000)
                            if (acceptable && (bestOpusUrl == null || better)) {
                                bestOpusUrl = url
                                bestOpusScore = trackScore
                                bestOpusBitrate = bitrate
                                bestOpusMime = mime
                            }
                        }
                    }
                }
            }

            // Prefer universally smooth H.264 + AAC; fall back to VP9 + Opus; avoid AV1 unless sole option
            val chosenVideoUrl: String
            val chosenVideoHeight: Int
            val chosenVideoMime: String
            when {
                bestAvcUrl != null -> {
                    chosenVideoUrl = bestAvcUrl
                    chosenVideoHeight = bestAvcHeight
                    chosenVideoMime = bestAvcMime
                }
                bestVp9Url != null -> {
                    chosenVideoUrl = bestVp9Url
                    chosenVideoHeight = bestVp9Height
                    chosenVideoMime = bestVp9Mime
                }
                bestAv1Url != null -> {
                    chosenVideoUrl = bestAv1Url
                    chosenVideoHeight = bestAv1Height
                    chosenVideoMime = bestAv1Mime
                }
                else -> return@runCatching null
            }

            val chosenAudioUrl: String
            val chosenAudioMime: String
            when {
                bestAacUrl != null -> {
                    chosenAudioUrl = bestAacUrl
                    chosenAudioMime = bestAacMime
                }
                bestOpusUrl != null -> {
                    chosenAudioUrl = bestOpusUrl
                    chosenAudioMime = bestOpusMime
                }
                else -> return@runCatching null
            }

            AdaptiveStreamPair(
                videoUrl = chosenVideoUrl,
                audioUrl = chosenAudioUrl,
                videoHeight = chosenVideoHeight,
                videoMime = chosenVideoMime,
                audioMime = chosenAudioMime
            )
        }.getOrNull()

        internal fun scoreAudioTrack(item: JSONObject, url: String): Int {
            var score = 0
            val audioTrack = item.optJSONObject("audioTrack")
            if (audioTrack?.optBoolean("audioIsDefault", false) == true) score += 20
            val displayName = audioTrack?.optString("displayName").orEmpty().lowercase(Locale.ROOT)
            if (displayName.contains("original")) score += 10
            if (displayName.contains("descriptive")) score -= 20
            val lowerUrl = url.lowercase(Locale.ROOT)
            if (lowerUrl.contains("acont=original")) score += 10
            if (lowerUrl.contains("acont=dubbed")) score -= 15
            if (lowerUrl.contains("acont=descriptive")) score -= 20
            if (item.optBoolean("isDrc", false) || lowerUrl.contains("drc=1")) score -= 5
            return score
        }

        fun buildEmbedUrl(videoId: String): String {
            return "https://www.youtube-nocookie.com/embed/$videoId?autoplay=1&playsinline=1&rel=0&modestbranding=1&iv_load_policy=3"
        }

        fun buildWatchUrl(videoId: String): String {
            return "https://www.youtube.com/watch?v=$videoId"
        }

        fun buildMobileWatchUrl(videoId: String): String {
            return "https://m.youtube.com/watch?v=$videoId"
        }

        /**
         * Wraps youtube.com/embed or youtube-nocookie.com/embed inside a proper HTTPS document
         * with referrerpolicy="strict-origin-when-cross-origin" for WebView.loadDataWithBaseURL(),
         * preventing YouTube Error 153 and ensuring real IFrame API play/error events are detected
         * instead of blindly dismissing the loader over a "Sign in" screen.
         */
        fun buildEmbedHtmlWrapper(
            videoId: String,
            refererOrigin: String = "https://www.youtube.com",
            useNoCookie: Boolean = true
        ): String {
            val safeId = videoId.trim().takeIf { VIDEO_ID_REGEX.matches(it) } ?: return ""
            val safeOrigin = URLEncoder.encode(refererOrigin.trimEnd('/'), "UTF-8")
            val host = if (useNoCookie) "www.youtube-nocookie.com" else "www.youtube.com"
            val src = "https://$host/embed/$safeId?autoplay=1&playsinline=1&enablejsapi=1&rel=0&modestbranding=1&iv_load_policy=3&origin=$safeOrigin"
            return """
                <!DOCTYPE html>
                <html>
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
                  <meta name="referrer" content="strict-origin-when-cross-origin">
                  <style>
                    html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden;}
                    iframe{position:fixed;inset:0;width:100%;height:100%;border:0;background:#000;}
                  </style>
                </head>
                <body>
                  <iframe id="yt_embed"
                    src="$src"
                    referrerpolicy="strict-origin-when-cross-origin"
                    allow="autoplay; encrypted-media; picture-in-picture; fullscreen"
                    allowfullscreen></iframe>
                  <script>
                    (function(){
                      var notified = false;
                      var errored = false;
                      var listenTimer = null;
                      var listenTries = 0;
                      function stopListen(){
                        if(listenTimer){ clearInterval(listenTimer); listenTimer = null; }
                      }
                      function notify(){
                        if(notified || errored) return;
                        notified = true;
                        stopListen();
                        if(window.TiviAutoBridge && typeof window.TiviAutoBridge.onVideoDetected === 'function'){
                          window.TiviAutoBridge.onVideoDetected();
                        }
                      }
                      function reportError(msg){
                        if(notified || errored) return;
                        errored = true;
                        stopListen();
                        if(window.TiviAutoBridge && typeof window.TiviAutoBridge.onStreamError === 'function'){
                          window.TiviAutoBridge.onStreamError(msg);
                        }
                      }
                      function sendHandshake(f, forceMute){
                        try {
                          f.contentWindow.postMessage(JSON.stringify({event:'listening',id:1,channel:'widget'}), '*');
                          if (forceMute) {
                            f.contentWindow.postMessage(JSON.stringify({event:'command',func:'mute',args:[]}), '*');
                          }
                          f.contentWindow.postMessage(JSON.stringify({event:'command',func:'playVideo',args:[]}), '*');
                        } catch(e){}
                      }
                      var stalledStateTicks = 0;
                      window.addEventListener('message', function(ev){
                        try {
                          var d = typeof ev.data === 'string' ? JSON.parse(ev.data) : ev.data;
                          if(!d) return;
                          if(d.event === 'onError'){
                            var code = d.info;
                            if(code === 101 || code === 150 || code === 152 || code === 153){
                              reportError('YouTube 禁止嵌入播放 (' + code + ')');
                            } else {
                              reportError('YouTube 嵌入受限 (' + code + ')');
                            }
                          } else if(d.event === 'onStateChange' && (d.info === 1 || d.info === 3)){
                            stalledStateTicks = 0;
                            notify();
                          } else if(d.event === 'infoDelivery' && d.info){
                            if(d.info.playerState === 1 || d.info.playerState === 3){
                              stalledStateTicks = 0;
                              notify();
                            } else if(d.info.playerState === 5 || d.info.playerState === -1){
                              stalledStateTicks++;
                            }
                          }
                        } catch(e){}
                      });
                      var f = document.getElementById('yt_embed');
                      if(f){
                        f.addEventListener('load', function(){
                          sendHandshake(f, false);
                          listenTimer = setInterval(function(){
                            listenTries++;
                            if(notified || errored || listenTries > 10){ stopListen(); return; }
                            if(listenTries === 2){ stalledStateTicks = 0; sendHandshake(f, true); }
                            else { sendHandshake(f, false); }
                            if (listenTries >= 6 && stalledStateTicks >= 4) {
                              reportError('YouTube 嵌入播放未启动，正在切换线路');
                            }
                          }, 500);
                        });
                      }
                      setTimeout(function(){
                        if(!notified && !errored){
                          reportError('YouTube 嵌入页未响应，正在切换线路');
                        }
                      }, 6500);
                    })();
                  </script>
                </body>
                </html>
            """.trimIndent()
        }

        /** Utility check used by tests to inspect nested JSON arrays safely. */
        internal fun parseAllowedVideoIds(raw: JSONArray?): List<String> {
            if (raw == null) return emptyList()
            return buildList {
                for (i in 0 until raw.length()) {
                    val v = raw.optString(i).trim()
                    if (VIDEO_ID_REGEX.matches(v)) add(v)
                }
            }
        }
    }
}
