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

    suspend fun resolve(rawUrl: String): ResolvedYouTube? = withContext(Dispatchers.IO) {
        val original = rawUrl.trim()
        val normalized = normalizeYouTubeUrl(original)
        if (!isYouTubeUrl(normalized)) return@withContext null

        val now = System.currentTimeMillis()
        (cache[normalized] ?: cache[original])?.let { entry ->
            if (now <= entry.expiresAtMs) return@withContext entry.resolved
            cache.remove(normalized)
            cache.remove(original)
        }

        val parsed: ParsedVideo = extractDirectVideoId(normalized)?.let { directId ->
            val looksLive = normalized.contains("/live/", ignoreCase = true)
            ParsedVideo(directId, isLive = looksLive, source = "direct")
        } ?: resolveChannelVideo(normalized) ?: return@withContext null

        val inner = tryFetchInnerTubeStream(parsed.videoId, parsed.isLive)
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
        val candidates = buildList {
            add(rawUrl)
            addAll(buildChannelFallbackUrls(rawUrl))
        }.distinct()

        for (candidate in candidates) {
            val html = fetchHtmlBounded(encodeYouTubeUrl(candidate))
            if (!html.isNullOrBlank()) {
                harvestVisitorData(html)
                extractVideoIdFromHtml(html)?.let { return it }
            }
        }
        return null
    }

    private fun fetchHtmlBounded(url: String): String? = runCatching {
        val cookie = readYouTubeCookie()
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", ExoPlayerController.DEFAULT_BROWSER_UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")
        if (cookie.isNotBlank()) {
            reqBuilder.header("Cookie", cookie)
        }
        httpClient.newCall(reqBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body ?: return@use null
            val source = body.source()
            source.request(MAX_HTML_BYTES)
            val byteCount = minOf(source.buffer.size, MAX_HTML_BYTES)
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

    private fun tryFetchInnerTubeStream(videoId: String, preferLive: Boolean): InnerTubeAttemptResult {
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
            val resp = requestInnerTubePlayer(
                videoId = videoId,
                spec = client,
                preferLive = preferLive,
                visitorData = visitorData,
                cookieHeader = if (client.sendCookies) cookie else "",
                sapisid = if (client.sendCookies) sapisid else null
            )
            if (!resp.streamUrl.isNullOrBlank()) {
                clientCooldownUntilMs.remove(client.clientName)
                val streamHeaders = buildMap {
                    put("User-Agent", client.userAgent)
                    // Native mobile/VR/VisionOS clients do NOT send youtube.com Referer to googlevideo CDN.
                    if (client.isWebOrEmbedded) {
                        put("Referer", "https://www.youtube.com/")
                        put("Origin", "https://www.youtube.com")
                    }
                    if (client.sendCookies && cookie.isNotBlank()) {
                        put("Cookie", cookie)
                    }
                }
                return InnerTubeAttemptResult(
                    streamUrl = resp.streamUrl,
                    userAgent = client.userAgent,
                    streamHeaders = streamHeaders,
                    requiresLogin = false,
                    clientName = client.clientName
                )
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

    private fun requestInnerTubePlayer(
        videoId: String,
        spec: InnerTubeClientSpec,
        preferLive: Boolean,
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

            val stream = extractBestStreamUrlFromInnerTubeJson(text, preferLive)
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
        private const val MAX_HTML_BYTES = 2L * 1024L * 1024L
        private const val CACHE_HLS_TTL_MS = 10L * 60L * 1000L
        private const val CACHE_EMBED_TTL_MS = 6L * 60L * 1000L
        private const val CACHE_LOGIN_REQUIRED_TTL_MS = 3L * 60L * 1000L
        private const val CLIENT_COOLDOWN_MS = 5L * 60L * 1000L
        private const val INNERTUBE_TOTAL_BUDGET_MS = 4_200L
        private const val VISITOR_DATA_TTL_MS = 20L * 60L * 1000L
        private const val MAX_TITLE_LEN = 60
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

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
            """"(?:videoRenderer|gridVideoRenderer|videoWithContextRenderer)"\s*:\s*\{"videoId"\s*:\s*"([a-zA-Z0-9_-]{11})""""
        )
        private val WEB_CMD_WATCH_REGEX = Regex(
            """"webCommandMetadata"\s*:\s*\{"url"\s*:\s*"/watch\?v=([a-zA-Z0-9_-]{11})"""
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
            // IOS first: returns clean HLS manifests with reliable H.264 variants for smooth ExoPlayer decoding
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
                clientName = "WEB_EMBEDDED_PLAYER",
                clientId = "56",
                clientVersion = "1.20250312.01.00",
                userAgent = ExoPlayerController.DEFAULT_BROWSER_UA,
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
                .connectTimeout(1800, TimeUnit.MILLISECONDS)
                .readTimeout(2600, TimeUnit.MILLISECONDS)
                .writeTimeout(1800, TimeUnit.MILLISECONDS)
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
                lower.contains("/streams")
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
            val unescaped = raw
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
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

        fun extractVideoIdFromHtml(html: String): ParsedVideo? {
            if (html.isBlank()) return null

            CURRENT_VIDEO_ENDPOINT_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                return ParsedVideo(id, isLive = true, source = "currentVideoEndpoint")
            }
            CANONICAL_WATCH_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                return ParsedVideo(id, isLive = true, source = "canonical")
            }
            ITEMPROP_VIDEO_ID_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                return ParsedVideo(id, isLive = html.contains("\"isLive\":true"), source = "itemprop")
            }
            LIVE_BADGE_VIDEO_REGEX.find(html)?.groupValues?.getOrNull(1)?.let { id ->
                return ParsedVideo(id, isLive = true, source = "liveBadge")
            }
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

        fun extractBestStreamUrlFromInnerTubeJson(jsonText: String, preferLive: Boolean = false): String? = runCatching {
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
                    if (height in (bestAvcHeight + 1)..1080) {
                        bestAvcHeight = height
                        bestAvcUrl = url
                    } else if (bestAvcUrl == null) {
                        bestAvcUrl = url
                    }
                } else {
                    if (height in (fallbackHeight + 1)..1080) {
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
         * Wraps youtube-nocookie.com/embed/{videoId} inside a proper HTTPS document with
         * referrerpolicy="strict-origin-when-cross-origin" for WebView.loadDataWithBaseURL(),
         * preventing YouTube Error 153 ("Video player configuration error") on real devices.
         */
        fun buildEmbedHtmlWrapper(videoId: String, refererOrigin: String = "https://www.youtube.com"): String {
            val safeId = videoId.trim().takeIf { VIDEO_ID_REGEX.matches(it) } ?: return ""
            val safeOrigin = URLEncoder.encode(refererOrigin.trimEnd('/'), "UTF-8")
            val src = "https://www.youtube-nocookie.com/embed/$safeId?autoplay=1&playsinline=1&enablejsapi=1&rel=0&modestbranding=1&iv_load_policy=3&origin=$safeOrigin"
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
                      function notify(){
                        if(notified) return;
                        notified = true;
                        if(window.TiviAutoBridge && typeof window.TiviAutoBridge.onVideoDetected === 'function'){
                          window.TiviAutoBridge.onVideoDetected();
                        }
                      }
                      window.addEventListener('message', function(ev){
                        try {
                          var d = typeof ev.data === 'string' ? JSON.parse(ev.data) : ev.data;
                          if(!d) return;
                          if(d.event === 'onError' && window.TiviAutoBridge && typeof window.TiviAutoBridge.onStreamError === 'function'){
                            var code = d.info;
                            if(code === 101 || code === 150 || code === 152 || code === 153){
                              window.TiviAutoBridge.onStreamError('YouTube 禁止嵌入播放 (' + code + ')');
                            } else {
                              window.TiviAutoBridge.onStreamError('YouTube 嵌入受限 (' + code + ')');
                            }
                          } else if(d.event === 'onStateChange' && (d.info === 1 || d.info === 3)){
                            notify();
                          } else if(d.event === 'infoDelivery' && d.info && d.info.playerState === 1){
                            notify();
                          }
                        } catch(e){}
                      });
                      var f = document.getElementById('yt_embed');
                      if(f){
                        f.addEventListener('load', function(){
                          try {
                            f.contentWindow.postMessage(JSON.stringify({event:'listening',id:1}), '*');
                            f.contentWindow.postMessage(JSON.stringify({event:'command',func:'playVideo',args:[]}), '*');
                          } catch(e){}
                          setTimeout(notify, 6500);
                        });
                      }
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
