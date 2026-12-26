package com.example.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    private val cookieProvider: (String) -> String? = { null }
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
        val isLive: Boolean = false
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
        val resolvedClientName: String = ""
    )

    private data class CacheEntry(
        val resolved: ResolvedYouTube,
        val expiresAtMs: Long
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()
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

    /** Clears all cached resolutions and cooldowns (e.g. immediately after YouTube login). */
    fun invalidateCachesAndCooldown() {
        cache.clear()
        clientCooldownUntilMs.clear()
        cachedVisitorData = ""
        visitorDataExpiresAtMs = 0L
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
        if (getCached(trimmed) != null) return
        if (isInnerTubeCoolingDown()) return
        runCatching { resolve(trimmed) }
    }

    suspend fun resolve(
        rawUrl: String,
        maxHeight: Int = 1080,
        skipInnerTube: Boolean = false
    ): ResolvedYouTube? = withContext(Dispatchers.IO) {
        val original = rawUrl.trim()
        val normalized = normalizeYouTubeUrl(original)
        if (!isYouTubeUrl(normalized)) return@withContext null

        val now = System.currentTimeMillis()
        (cache[normalized] ?: cache[original])?.let { entry ->
            if (now <= entry.expiresAtMs && (!skipInnerTube || entry.resolved.hlsManifestUrl == null)) {
                return@withContext entry.resolved
            }
            if (now > entry.expiresAtMs) {
                cache.remove(normalized)
                cache.remove(original)
            }
        }

        val parsed: ParsedVideo = extractDirectVideoId(normalized)?.let { directId ->
            val looksLive = normalized.contains("/live/", ignoreCase = true)
            ParsedVideo(directId, isLive = looksLive, source = "direct")
        } ?: resolveChannelVideo(normalized) ?: return@withContext null

        val inner = if (skipInnerTube) {
            InnerTubeAttemptResult()
        } else {
            tryFetchInnerTubeStream(parsed.videoId, parsed.isLive, maxHeight)
        }
        val result = ResolvedYouTube(
            videoId = parsed.videoId,
            hlsManifestUrl = inner.streamUrl,
            embedUrl = buildEmbedUrl(parsed.videoId),
            watchUrl = buildWatchUrl(parsed.videoId),
            isLive = parsed.isLive,
            hlsUserAgent = inner.userAgent,
            mobileWatchUrl = buildMobileWatchUrl(parsed.videoId),
            hlsExtraHeaders = inner.streamHeaders,
            requiresLogin = inner.requiresLogin,
            resolvedClientName = inner.clientName
        )
        val ttl = when {
            inner.streamUrl != null -> CACHE_HLS_TTL_MS
            inner.requiresLogin -> CACHE_LOGIN_REQUIRED_TTL_MS
            else -> CACHE_EMBED_TTL_MS
        }
        cache[normalized] = CacheEntry(result, now + ttl)
        if (original != normalized) {
            cache[original] = CacheEntry(result, now + ttl)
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

        val html = fetchHtmlBounded(encodeYouTubeUrl(normalized))
        if (!html.isNullOrBlank()) {
            harvestVisitorData(html)
            extractTitleFromHtml(html)?.let { return@withContext it }
        }
        deriveFallbackTitle(normalized)
    }

    /**
     * Fetches selectable videos from a YouTube playlist or channel /videos /streams URL
     * (e.g. https://www.youtube.com/@bbc/videos or https://www.youtube.com/playlist?list=...).
     */
    suspend fun fetchVideoList(rawUrl: String, maxItems: Int = 40): YouTubePlaylistInfo? = withContext(Dispatchers.IO) {
        val normalized = normalizeYouTubeUrl(rawUrl)
        if (!isYouTubeUrl(normalized)) return@withContext null
        val fallbackTitle = deriveFallbackTitle(normalized)
        val listId = extractPlaylistIdFromUrl(normalized)
        if (listId != null && !listId.startsWith("RD", ignoreCase = true)) {
            val playlistUrl = "https://www.youtube.com/playlist?list=$listId"
            val html = fetchHtmlBounded(playlistUrl, useDesktopUa = true)
            if (!html.isNullOrBlank()) {
                harvestVisitorData(html)
                extractPlaylistFromHtml(html, playlistUrl, fallbackTitle, maxItems)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { return@withContext it }
            }
            val rssXml = fetchRssBounded("https://www.youtube.com/feeds/videos.xml?playlist_id=$listId")
            if (!rssXml.isNullOrBlank()) {
                extractPlaylistFromRssXml(rssXml, playlistUrl, fallbackTitle, maxItems)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { return@withContext it }
            }
            return@withContext null
        }

        val withoutQuery = normalized.substringBefore('?').substringBefore('#').trimEnd('/')
        val candidateUrls = buildList {
            if (!VIDEOS_TAIL_REGEX.containsMatchIn(withoutQuery) &&
                !STREAMS_TAIL_REGEX.containsMatchIn(withoutQuery) &&
                !LIVE_TAIL_REGEX.containsMatchIn(withoutQuery) &&
                isYouTubeChannelUrl(withoutQuery)
            ) {
                add(encodeYouTubeUrl("$withoutQuery/videos"))
            }
            add(encodeYouTubeUrl(normalized))
        }.distinct()

        var discoveredChannelId: String? = extractChannelIdFromUrl(normalized)
        for (targetUrl in candidateUrls) {
            val html = fetchHtmlBounded(targetUrl, useDesktopUa = true)
            if (!html.isNullOrBlank()) {
                harvestVisitorData(html)
                if (discoveredChannelId == null) {
                    discoveredChannelId = extractChannelIdFromHtml(html)
                }
                extractPlaylistFromHtml(html, normalized, fallbackTitle, maxItems)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { return@withContext it }
            }
        }

        if (!discoveredChannelId.isNullOrBlank()) {
            val rssXml = fetchRssBounded("https://www.youtube.com/feeds/videos.xml?channel_id=$discoveredChannelId")
            if (!rssXml.isNullOrBlank()) {
                extractPlaylistFromRssXml(rssXml, normalized, fallbackTitle, maxItems)
                    ?.takeIf { it.videos.isNotEmpty() }
                    ?.let { return@withContext it }
            }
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
        val watchHtml = fetchHtmlBounded(buildWatchUrl(videoId))
        if (!watchHtml.isNullOrBlank()) {
            harvestVisitorData(watchHtml)
        }
        return cachedVisitorData
    }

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
            val text = response.body?.string().orEmpty()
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

    private fun resolveChannelVideo(rawUrl: String): ParsedVideo? {
        val withoutQuery = rawUrl.trim().substringBefore('?').substringBefore('#').trimEnd('/')
        if (withoutQuery.contains("/playlist", ignoreCase = true)) {
            val listId = extractPlaylistIdFromUrl(rawUrl)
            val playlistUrl = if (listId != null) "https://www.youtube.com/playlist?list=$listId" else encodeYouTubeUrl(rawUrl)
            val html = fetchHtmlBounded(playlistUrl, useDesktopUa = true)
            if (!html.isNullOrBlank()) {
                harvestVisitorData(html)
                extractPlaylistFromHtml(html, playlistUrl, maxItems = 10)
                    ?.videos?.firstOrNull()
                    ?.let { return ParsedVideo(it.videoId, isLive = it.isLive, source = "playlistHtml") }
            }
            if (listId != null && !listId.startsWith("RD", ignoreCase = true)) {
                val rssXml = fetchRssBounded("https://www.youtube.com/feeds/videos.xml?playlist_id=$listId")
                if (!rssXml.isNullOrBlank()) {
                    extractPlaylistFromRssXml(rssXml, playlistUrl, maxItems = 10)
                        ?.videos?.firstOrNull()
                        ?.let { return ParsedVideo(it.videoId, isLive = it.isLive, source = "playlistRss") }
                }
            }
            return null
        }

        val wantsLive = LIVE_TAIL_REGEX.containsMatchIn(withoutQuery) ||
            STREAMS_TAIL_REGEX.containsMatchIn(withoutQuery)
        val candidates = buildList {
            add(rawUrl)
            addAll(buildChannelFallbackUrls(rawUrl))
        }.distinct()

        // First pass: for /live or /streams URLs, strictly pick ONLY genuinely live broadcasts
        // so news channels like CTS/TVB never accidentally fall onto a random clip or promo.
        if (wantsLive) {
            val liveCandidates = candidates.filterNot { VIDEOS_TAIL_REGEX.containsMatchIn(it.substringBefore('?').trimEnd('/')) }
            for (candidate in liveCandidates) {
                val html = fetchHtmlBounded(encodeYouTubeUrl(candidate), useDesktopUa = true)
                if (!html.isNullOrBlank()) {
                    harvestVisitorData(html)
                    extractVideoIdFromHtml(html, preferLiveOnly = true)?.let { return it }
                }
            }
            // Do not silently substitute a random VOD upload from /videos when the user asked for /live.
            return null
        }

        var discoveredChannelId: String? = extractChannelIdFromUrl(rawUrl)
        for (candidate in candidates) {
            val html = fetchHtmlBounded(encodeYouTubeUrl(candidate), useDesktopUa = true)
            if (!html.isNullOrBlank()) {
                harvestVisitorData(html)
                if (discoveredChannelId == null) {
                    discoveredChannelId = extractChannelIdFromHtml(html)
                }
                extractVideoIdFromHtml(html, preferLiveOnly = false)?.let { return it }
            }
        }
        if (!discoveredChannelId.isNullOrBlank()) {
            val rssXml = fetchRssBounded("https://www.youtube.com/feeds/videos.xml?channel_id=$discoveredChannelId")
            if (!rssXml.isNullOrBlank()) {
                extractPlaylistFromRssXml(rssXml, rawUrl, maxItems = 5)
                    ?.videos?.firstOrNull()
                    ?.let { return ParsedVideo(it.videoId, isLive = false, source = "channelRss") }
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
        httpClient.newCall(reqBuilder.build()).execute().use { response ->
            val finalUrl = response.request.url.toString()
            if (!forceConsentCookie && finalUrl.contains("consent.youtube.com", ignoreCase = true)) {
                return@use fetchHtmlBounded(url, forceConsentCookie = true, useDesktopUa = useDesktopUa)
            }
            if (!response.isSuccessful) return@use null
            val body = response.body ?: return@use null
            val source = body.source()
            source.request(MAX_HTML_BYTES)
            val byteCount = minOf(source.buffer.size, MAX_HTML_BYTES)
            source.buffer.readUtf8(byteCount)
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
            val body = response.body ?: return@use null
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
        val clientName: String = ""
    )

    private data class SingleClientResponse(
        val streamUrl: String? = null,
        val blocked: Boolean = false,
        val loginRequired: Boolean = false
    )

    private fun tryFetchInnerTubeStream(
        videoId: String,
        preferLive: Boolean,
        maxHeight: Int = 1080
    ): InnerTubeAttemptResult {
        val now = System.currentTimeMillis()
        val cookie = readYouTubeCookie()
        val sapisid = extractSapisidFromCookie(cookie)
        val hasAuth = !sapisid.isNullOrBlank()
        // Never block playback with a synchronous 2MB HTML fetch just for visitorData; reuse cached value only.
        val visitorData = if (cachedVisitorData.isNotBlank() && now < visitorDataExpiresAtMs) {
            cachedVisitorData
        } else {
            ""
        }

        var loginRequiredHits = 0
        var triedCount = 0
        val deadlineMs = now + INNERTUBE_TOTAL_BUDGET_MS

        for (client in INNERTUBE_CLIENTS) {
            if (System.currentTimeMillis() >= deadlineMs) break
            if (!hasAuth) {
                val until = clientCooldownUntilMs[client.clientName] ?: 0L
                if (now < until) continue
            }
            triedCount += 1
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
            if (!resp.streamUrl.isNullOrBlank()) {
                val streamHeaders = buildMap {
                    put("User-Agent", client.userAgent)
                    // Native mobile/VR/VisionOS clients do NOT send youtube.com Referer to googlevideo CDN.
                    if (client.isWebOrEmbedded) {
                        put("Referer", "https://www.youtube.com/")
                        put("Origin", "https://www.youtube.com")
                    }
                    if (allowCookies && cookie.isNotBlank()) {
                        put("Cookie", cookie)
                    }
                }
                val isHls = resp.streamUrl.contains("manifest.googlevideo.com", true) ||
                    resp.streamUrl.contains(".m3u8", true)
                when (probeStream(resp.streamUrl, streamHeaders, isHls)) {
                    ProbeOutcome.VALID -> {
                        clientCooldownUntilMs.remove(client.clientName)
                        return InnerTubeAttemptResult(
                            streamUrl = resp.streamUrl,
                            userAgent = client.userAgent,
                            streamHeaders = streamHeaders,
                            requiresLogin = false,
                            clientName = client.clientName
                        )
                    }
                    ProbeOutcome.INVALID -> {
                        if (!hasAuth) {
                            clientCooldownUntilMs[client.clientName] = now + CLIENT_COOLDOWN_MS
                        }
                        continue
                    }
                    ProbeOutcome.TRANSIENT_ERROR -> {
                        // Do not falsely cool down a healthy InnerTube client on a transient CDN timeout.
                        continue
                    }
                }
            }
            if (resp.loginRequired) {
                loginRequiredHits += 1
            }
            if (resp.blocked && !hasAuth) {
                clientCooldownUntilMs[client.clientName] = now + CLIENT_COOLDOWN_MS
            }
        }
        return InnerTubeAttemptResult(
            requiresLogin = triedCount > 0 && loginRequiredHits >= (triedCount + 1) / 2
        )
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
            val body = response.body ?: return ProbeOutcome.INVALID
            val source = body.source()
            source.request(64)
            val headBytes = minOf(source.buffer.size, 64L)
            if (headBytes <= 0L) return ProbeOutcome.INVALID
            val head = source.buffer.readUtf8(headBytes).trimStart()
            val valid = if (isHls) {
                head.startsWith("#EXTM3U")
            } else {
                val isHtml = contentType.contains("text/html") || head.startsWith("<")
                !isHtml && (contentType.startsWith("video/") || contentType.contains("octet-stream") || code == 206)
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
                    JSONObject().put("embedUrl", "https://www.youtube.com/watch?v=$videoId")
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
            val text = response.body?.string().orEmpty()
            if (text.isBlank()) return@use SingleClientResponse()

            val candidateStream = extractBestStreamUrlFromInnerTubeJson(text, preferLive, maxHeight)
            val stream = if (!candidateStream.isNullOrBlank() &&
                shouldPreferStreamForExo(candidateStream, text, preferLive)
            ) {
                candidateStream
            } else {
                null
            }
            val root = runCatching { JSONObject(text) }.getOrNull()
            val status = root?.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
            val reason = root?.optJSONObject("playabilityStatus")?.optString("reason").orEmpty()
            val loginRequired = status.equals("LOGIN_REQUIRED", ignoreCase = true) ||
                reason.contains("not a bot", ignoreCase = true) ||
                reason.contains("sign in to confirm", ignoreCase = true)
            val blocked = loginRequired || status.equals("ERROR", ignoreCase = true)
            SingleClientResponse(
                streamUrl = stream,
                blocked = stream.isNullOrBlank() && blocked,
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
        private const val MAX_HTML_BYTES = 3L * 1024L * 1024L
        private const val MAX_RSS_BYTES = 512L * 1024L
        private const val CACHE_HLS_TTL_MS = 10L * 60L * 1000L
        private const val CACHE_EMBED_TTL_MS = 6L * 60L * 1000L
        private const val CACHE_LOGIN_REQUIRED_TTL_MS = 3L * 60L * 1000L
        private const val CLIENT_COOLDOWN_MS = 5L * 60L * 1000L
        private const val INNERTUBE_TOTAL_BUDGET_MS = 8_500L
        private const val VISITOR_DATA_TTL_MS = 20L * 60L * 1000L
        private const val MAX_TITLE_LEN = 60
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val probeClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(3000, TimeUnit.MILLISECONDS)
                .readTimeout(3500, TimeUnit.MILLISECONDS)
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
            """(?:24\s*小時|24\s*小时|24\s*h|live|直播|新聞台|新闻台|news\s*live|on\s*air|即時新聞|即时新闻)""",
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
                maxRequests = 16
                maxRequestsPerHost = 6
            }
            return OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
                .connectTimeout(2500, TimeUnit.MILLISECONDS)
                .readTimeout(3500, TimeUnit.MILLISECONDS)
                .writeTimeout(2500, TimeUnit.MILLISECONDS)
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

        fun isYouTubeChannelUrl(rawUrl: String): Boolean {
            if (!isYouTubeUrl(rawUrl)) return false
            if (extractDirectVideoId(rawUrl) != null) return false
            val lower = rawUrl.lowercase(Locale.ROOT)
            return lower.contains("/@") ||
                lower.contains("/channel/") ||
                lower.contains("/c/") ||
                lower.contains("/user/") ||
                lower.contains("/live") ||
                lower.contains("/videos") ||
                lower.contains("/streams") ||
                lower.contains("/playlist")
        }

        /**
         * Returns true when the URL represents a browsable YouTube list/collection of videos
         * (e.g. youtube.com/@bbc/videos, youtube.com/@bbc/streams, /playlist?list=..., watch?v=...&list=...).
         */
        fun isYouTubePlaylistOrVideosUrl(rawUrl: String): Boolean {
            if (!isYouTubeUrl(rawUrl)) return false
            val trimmed = rawUrl.trim()
            val withoutQuery = trimmed.substringBefore('?').substringBefore('#').trimEnd('/')
            if (trimmed.contains("/playlist", ignoreCase = true) && PLAYLIST_PARAM_REGEX.containsMatchIn(trimmed)) {
                return true
            }
            if (PLAYLIST_PARAM_REGEX.containsMatchIn(trimmed)) {
                val listId = PLAYLIST_PARAM_REGEX.find(trimmed)?.groupValues?.getOrNull(1).orEmpty()
                if (listId.isNotBlank() && !listId.startsWith("RD")) return true
            }
            return VIDEOS_TAIL_REGEX.containsMatchIn(withoutQuery) ||
                STREAMS_TAIL_REGEX.containsMatchIn(withoutQuery)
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
            HANDLE_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.let { rawHandle ->
                val decoded = runCatching { URLDecoder.decode(rawHandle, "UTF-8") }.getOrDefault(rawHandle)
                val clean = cleanTitle(decoded)
                if (clean.isNotBlank()) return clean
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
            if (withoutQuery.contains("/playlist", ignoreCase = true)) return emptyList()
            return when {
                LIVE_TAIL_REGEX.containsMatchIn(withoutQuery) -> listOf(
                    withoutQuery.replace(LIVE_TAIL_REGEX, "/streams"),
                    withoutQuery.replace(LIVE_TAIL_REGEX, "/videos")
                )
                STREAMS_TAIL_REGEX.containsMatchIn(withoutQuery) -> listOf(
                    withoutQuery.replace(STREAMS_TAIL_REGEX, "/live"),
                    withoutQuery.replace(STREAMS_TAIL_REGEX, "/videos")
                )
                VIDEOS_TAIL_REGEX.containsMatchIn(withoutQuery) -> listOf(
                    withoutQuery.replace(VIDEOS_TAIL_REGEX, "/live"),
                    withoutQuery.replace(VIDEOS_TAIL_REGEX, "/streams")
                )
                isYouTubeChannelUrl(withoutQuery) -> listOf(
                    "$withoutQuery/live",
                    "$withoutQuery/streams",
                    "$withoutQuery/videos"
                )
                else -> emptyList()
            }
        }

        /** Extracts a balanced top-level JSON object starting right after the given marker substring. */
        fun extractBalancedJsonObject(html: String, marker: String): String? {
            if (html.isBlank()) return null
            val markerIdx = html.indexOf(marker)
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
                    extractBalancedJsonObject(html.substring(markerIdx), marker)?.let { return it }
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
            val sb = StringBuilder()
            var i = openQuoteIdx + 1
            while (i < src.length) {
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
                    val label = br.optString("label").uppercase(Locale.ROOT)
                    if (label == "LIVE" || label == "直播中" || label == "直播") return true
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

        /**
         * Parses a YouTube playlist or channel videos/streams HTML page into selectable video items.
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

        fun extractVideoIdFromHtml(html: String, preferLiveOnly: Boolean = false): ParsedVideo? {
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
                    val cveId = root.optJSONObject("currentVideoEndpoint")
                        ?.optJSONObject("watchEndpoint")
                        ?.optString("videoId")
                        ?.trim()
                        .orEmpty()
                    if (VIDEO_ID_REGEX.matches(cveId)) {
                        return ParsedVideo(cveId, isLive = true, source = "currentVideoEndpoint")
                    }
                    val renderers = mutableListOf<JSONObject>()
                    collectVideoRenderers(root, renderers)
                    val liveCandidates = renderers.filter { isRendererLive(it) }
                    if (liveCandidates.isNotEmpty()) {
                        // Prefer 24H/main live news broadcasts over secondary special-event streams
                        val best = liveCandidates.maxByOrNull { r ->
                            val t = readYtText(r, "title").ifBlank { readYtText(r, "headline") }
                            var score = 0
                            if (LIVE_TITLE_BONUS_REGEX.containsMatchIn(t)) score += 10
                            if (t.contains("24")) score += 8
                            if (t.contains("直播") || t.contains("LIVE", true)) score += 5
                            if (t.contains("新聞") || t.contains("新闻") || t.contains("News", true)) score += 4
                            score
                        }
                        val bestId = best?.optString("videoId")?.trim().orEmpty()
                        if (VIDEO_ID_REGEX.matches(bestId)) {
                            return ParsedVideo(bestId, isLive = true, source = "ytInitialDataLive")
                        }
                    }
                    if (!preferLiveOnly) {
                        val firstVod = renderers.firstOrNull { !isRendererUpcoming(it) }
                        val vid = firstVod?.optString("videoId")?.trim().orEmpty()
                        if (VIDEO_ID_REGEX.matches(vid)) {
                            return ParsedVideo(vid, isLive = false, source = "ytInitialDataVod")
                        }
                    }
                }
            }

            // 3) Lightweight regex fallbacks for partial HTML snippets (and existing unit tests)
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
                            notify();
                          } else if(d.event === 'infoDelivery' && d.info && (d.info.playerState === 1 || d.info.playerState === 3)){
                            notify();
                          }
                        } catch(e){}
                      });
                      var f = document.getElementById('yt_embed');
                      if(f){
                        f.addEventListener('load', function(){
                          sendHandshake(f, false);
                          listenTimer = setInterval(function(){
                            listenTries++;
                            if(notified || errored || listenTries > 12){ stopListen(); return; }
                            sendHandshake(f, listenTries === 5);
                          }, 700);
                        });
                      }
                      setTimeout(function(){
                        if(!notified && !errored){
                          reportError('YouTube 嵌入页未响应，正在切换线路');
                        }
                      }, 10500);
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
