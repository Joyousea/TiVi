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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Enhanced SmartTube-inspired YouTube resolver for Live TV, News, Kids & shared web links.
 * 1) Supports watch?v=, youtu.be/, /live/{id}, /shorts/{id}, /embed/{id}, /@handle/live,
 *    /@handle/streams, /channel/UC.../live, and bare /@handle URLs (with CJK handle encoding).
 * 2) Resolves channel URLs via /live -> /streams -> /videos fallback, prioritizing LIVE-badged
 *    streams before regular non-Short videoRenderer entries.
 * 3) Queries InnerTube /youtubei/v1/player across IOS, ANDROID_VR, and ANDROID clients to obtain
 *    a direct native ExoPlayer HLS manifest (or plain progressive MP4 for VOD when HLS is absent).
 * 4) Falls back cleanly to a lightweight youtube-nocookie.com/embed/{id} URL (and watch URL backup)
 *    whenever InnerTube declines or returns a bot-check response, never blocking WebView playback.
 * 5) Provides fast oEmbed / og:title lookup for auto-naming imported YouTube links.
 */
class YouTubeStreamResolver(
    private val httpClient: OkHttpClient = buildDefaultClient()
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
        val hlsUserAgent: String? = null
    )

    private data class CacheEntry(
        val resolved: ResolvedYouTube,
        val expiresAtMs: Long
    )

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    // Cooldown ONLY skips redundant InnerTube API probes — NEVER blocks real WebView playback.
    @Volatile private var innerTubeCooldownUntilMs: Long = 0L

    fun isInnerTubeCoolingDown(): Boolean = System.currentTimeMillis() < innerTubeCooldownUntilMs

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

        val (directStreamUrl, streamUa) = tryFetchInnerTubeStreamUrl(parsed.videoId, parsed.isLive)
        val result = ResolvedYouTube(
            videoId = parsed.videoId,
            hlsManifestUrl = directStreamUrl,
            embedUrl = buildEmbedUrl(parsed.videoId),
            watchUrl = buildWatchUrl(parsed.videoId),
            isLive = parsed.isLive,
            hlsUserAgent = streamUa
        )
        val ttl = if (directStreamUrl != null) CACHE_HLS_TTL_MS else CACHE_EMBED_TTL_MS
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
            extractTitleFromHtml(html)?.let { return@withContext it }
        }
        deriveFallbackTitle(normalized)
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
                extractVideoIdFromHtml(html)?.let { return it }
            }
        }
        return null
    }

    private fun fetchHtmlBounded(url: String): String? = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", ExoPlayerController.DEFAULT_BROWSER_UA)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body ?: return@use null
            val source = body.source()
            source.request(MAX_HTML_BYTES)
            val byteCount = minOf(source.buffer.size, MAX_HTML_BYTES)
            source.buffer.readUtf8(byteCount)
        }
    }.getOrNull()

    private fun tryFetchInnerTubeStreamUrl(videoId: String, preferLive: Boolean): Pair<String?, String?> {
        if (System.currentTimeMillis() < innerTubeCooldownUntilMs) return null to null
        var anyBlocked = false
        for (client in INNERTUBE_CLIENTS) {
            val (streamUrl, blocked) = requestInnerTubePlayer(videoId, client, preferLive)
            if (!streamUrl.isNullOrBlank()) {
                return streamUrl to client.userAgent
            }
            if (blocked) anyBlocked = true
        }
        if (anyBlocked) {
            innerTubeCooldownUntilMs = System.currentTimeMillis() + INNERTUBE_COOLDOWN_MS
        }
        return null to null
    }

    private fun requestInnerTubePlayer(
        videoId: String,
        spec: InnerTubeClientSpec,
        preferLive: Boolean
    ): Pair<String?, Boolean> = runCatching {
        val clientJson = JSONObject().apply {
            put("clientName", spec.clientName)
            put("clientVersion", spec.clientVersion)
            put("hl", "zh-TW")
            put("gl", "TW")
            spec.extraFields.forEach { (k, v) -> put(k, v) }
        }
        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("context", JSONObject().put("client", clientJson))
        }.toString()

        val request = Request.Builder()
            .url(INNERTUBE_PLAYER_ENDPOINT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", spec.userAgent)
            .header("Origin", "https://www.youtube.com")
            .header("Referer", "https://www.youtube.com/watch?v=$videoId")
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (response.code == 403 || response.code == 429) return@use (null to true)
            if (!response.isSuccessful) return@use (null to false)
            val text = response.body?.string().orEmpty()
            if (text.isBlank()) return@use (null to false)
            val stream = extractBestStreamUrlFromInnerTubeJson(text, preferLive)
            val blocked = runCatching {
                val status = JSONObject(text).optJSONObject("playabilityStatus")?.optString("status").orEmpty()
                status.equals("LOGIN_REQUIRED", ignoreCase = true)
            }.getOrDefault(false)
            stream to blocked
        }
    }.getOrDefault(null to false)

    private data class InnerTubeClientSpec(
        val clientName: String,
        val clientVersion: String,
        val userAgent: String,
        val extraFields: Map<String, Any> = emptyMap()
    )

    companion object {
        private const val INNERTUBE_PLAYER_ENDPOINT =
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
        private const val MAX_HTML_BYTES = 2L * 1024L * 1024L
        private const val CACHE_HLS_TTL_MS = 10L * 60L * 1000L
        private const val CACHE_EMBED_TTL_MS = 15L * 60L * 1000L
        private const val INNERTUBE_COOLDOWN_MS = 10L * 60L * 1000L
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
        private val LIVE_BADGE_VIDEO_REGEX = Regex(
            """"videoId"\s*:\s*"([a-zA-Z0-9_-]{11})"(?:(?!"videoId")[\s\S]){0,1600}?(?:"isLive"\s*:\s*true|"style"\s*:\s*"LIVE"|"BADGE_STYLE_TYPE_LIVE_NOW")"""
        )
        private val VIDEO_RENDERER_REGEX = Regex(
            """"(?:videoRenderer|gridVideoRenderer)"\s*:\s*\{"videoId"\s*:\s*"([a-zA-Z0-9_-]{11})""""
        )
        private val WEB_CMD_WATCH_REGEX = Regex(
            """"webCommandMetadata"\s*:\s*\{"url"\s*:\s*"/watch\?v=([a-zA-Z0-9_-]{11})"""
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
            InnerTubeClientSpec(
                clientName = "IOS",
                clientVersion = "20.10.4",
                userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                extraFields = mapOf(
                    "deviceMake" to "Apple",
                    "deviceModel" to "iPhone16,2",
                    "osName" to "iPhone",
                    "osVersion" to "18.3.2.22D82"
                )
            ),
            InnerTubeClientSpec(
                clientName = "ANDROID_VR",
                clientVersion = "1.62.27",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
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
                clientVersion = "20.10.38",
                userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip",
                extraFields = mapOf(
                    "androidSdkVersion" to 34,
                    "osName" to "Android",
                    "osVersion" to "14"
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
                .readTimeout(2500, TimeUnit.MILLISECONDS)
                .writeTimeout(1800, TimeUnit.MILLISECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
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
            var bestUrl: String? = null
            var bestHeight = -1
            for (i in 0 until formats.length()) {
                val item = formats.optJSONObject(i) ?: continue
                val url = item.optString("url").trim()
                if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) continue
                val mime = item.optString("mimeType").lowercase(Locale.ROOT)
                if (!mime.contains("video/mp4")) continue
                val height = item.optInt("height", 0)
                if (height in (bestHeight + 1)..1080) {
                    bestHeight = height
                    bestUrl = url
                } else if (bestUrl == null) {
                    bestUrl = url
                }
            }
            bestUrl
        }.getOrNull()

        fun buildEmbedUrl(videoId: String): String {
            return "https://www.youtube-nocookie.com/embed/$videoId?autoplay=1&playsinline=1&rel=0&modestbranding=1&iv_load_policy=3"
        }

        fun buildWatchUrl(videoId: String): String {
            return "https://www.youtube.com/watch?v=$videoId"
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
