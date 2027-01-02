package com.example

import android.content.Context
import android.webkit.WebView
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.Repository
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.StreamSource
import com.example.player.DualEngineManager
import com.example.player.ExoPlayerController
import com.example.player.WebViewController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DualEngineAndMacroTest {

    @Test
    fun `resolveDynamicMacros replaces device id, ua, and gdpr macros`() {
        val raw = "https://stream.ads.ottera.tv/playlist.m3u8?did=%5BDEVICE_ID%5D&alt=[DEVICE_ID]&ua=%5BUA%5D&gdpr=%5BGDPR%5D"
        val resolved = ExoPlayerController.resolveDynamicMacros(
            rawUrl = raw,
            deviceId = "uuid-1234",
            userAgent = "Mozilla/5.0 Test"
        )
        assertTrue(resolved.contains("did=uuid-1234"))
        assertTrue(resolved.contains("alt=uuid-1234"))
        assertTrue(resolved.contains("ua=Mozilla%2F5.0+Test"))
        assertTrue(resolved.contains("gdpr=0"))
        assertFalse(resolved.contains("DEVICE_ID"))
        assertFalse(resolved.contains("%5BUA%5D"))
        assertFalse(resolved.contains("%5BGDPR%5D"))
    }

    @Test
    fun `resolvePreferredMimeType forces HLS for extensionless and m3u8 urls`() {
        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_M3U8,
            ExoPlayerController.resolvePreferredMimeType("https://indevs.in")
        )
        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_M3U8,
            ExoPlayerController.resolvePreferredMimeType("https://indevs.in/tvbxh/")
        )
        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_M3U8,
            ExoPlayerController.resolvePreferredMimeType("https://example.com/play?type=m3u8&id=1")
        )
        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_M3U8,
            ExoPlayerController.resolvePreferredMimeType("https://example.com/live/index.m3u8?file=clip.mp4")
        )
        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_MPD,
            ExoPlayerController.resolvePreferredMimeType("https://example.com/live/manifest.mpd")
        )
        org.junit.Assert.assertNull(
            ExoPlayerController.resolvePreferredMimeType("https://example.com/vod/movie.mp4?token=abc")
        )
        org.junit.Assert.assertNull(
            ExoPlayerController.resolvePreferredMimeType("https://example.com/vod/movie.mkv")
        )
        org.junit.Assert.assertNull(
            ExoPlayerController.resolvePreferredMimeType("https://example.com/live/channel.ts")
        )
        org.junit.Assert.assertNull(
            ExoPlayerController.resolvePreferredMimeType("https://example.com/live/channel.flv")
        )
    }

    @Test
    fun `shouldFallbackWithoutMimeType and formatConciseError handle Media3 parse errors`() {
        val manifestError = androidx.media3.common.PlaybackException(
            "Input does not start with the #EXTM3U header.",
            null,
            androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
        )
        assertTrue(ExoPlayerController.shouldFallbackWithoutMimeType(manifestError))
        assertEquals("HLS 列表解析失败", ExoPlayerController.formatConciseError(manifestError))

        val httpError = androidx.media3.common.PlaybackException(
            "Bad HTTP status",
            null,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )
        assertFalse(ExoPlayerController.shouldFallbackWithoutMimeType(httpError))
        assertEquals("源站响应异常", ExoPlayerController.formatConciseError(httpError))
    }

    @Test
    fun `http 403 retry helpers derive origin, build distinct candidates, and format 403 404 clearly`() {
        val dataSpec = androidx.media3.datasource.DataSpec.Builder()
            .setUri(android.net.Uri.parse("https://cdn3.indevs.in/stream/live/tvbxh/"))
            .build()
        val cause403 = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            403, "Forbidden", null, emptyMap(), dataSpec, ByteArray(0)
        )
        val cause404 = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            404, "Not Found", null, emptyMap(), dataSpec, ByteArray(0)
        )
        val cause502 = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            502, "Bad Gateway", null, emptyMap(), dataSpec, ByteArray(0)
        )
        val err403 = androidx.media3.common.PlaybackException(
            "Source error", cause403, androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )
        val err404 = androidx.media3.common.PlaybackException(
            "Source error", cause404, androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )
        val err502 = androidx.media3.common.PlaybackException(
            "Source error", cause502, androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )

        assertTrue(ExoPlayerController.isHttp403Error(err403))
        assertFalse(ExoPlayerController.isHttp403Error(err404))
        assertEquals("源站拒绝访问 (403)", ExoPlayerController.formatConciseError(err403))
        assertEquals("流地址失效 (404)", ExoPlayerController.formatConciseError(err404))
        assertEquals("HTTP 502 访问失败", ExoPlayerController.formatConciseError(err502))

        assertEquals(
            "https://cdn3.indevs.in",
            ExoPlayerController.deriveOriginFromUrl("https://cdn3.indevs.in/stream/live/tvbxh/")
        )
        assertEquals(
            "http://example.com:8080",
            ExoPlayerController.deriveOriginFromUrl("http://example.com:8080/live.m3u8")
        )
        org.junit.Assert.assertNull(ExoPlayerController.deriveOriginFromUrl("not a url"))

        val initial = ExoPlayerController.Companion.RequestHeaders(
            userAgent = ExoPlayerController.DEFAULT_BROWSER_UA,
            referer = "",
            origin = ""
        )
        val candidates = ExoPlayerController.buildForbiddenRetryCandidates(
            "https://cdn3.indevs.in/stream/live/tvbxh/",
            initial
        )
        assertEquals(2, candidates.size)
        assertEquals("https://cdn3.indevs.in/", candidates[0].referer)
        assertEquals("https://cdn3.indevs.in", candidates[0].origin)
        assertEquals(ExoPlayerController.FALLBACK_PLAYER_UA, candidates[1].userAgent)
        assertEquals("", candidates[1].referer)
    }

    @Test
    fun `isSniffableStreamUrl accepts live streams and rejects ads segments and static files`() {
        assertTrue(WebViewController.isSniffableStreamUrl("https://live.cdn.cctv.com/cctv1/index.m3u8"))
        assertTrue(WebViewController.isSniffableStreamUrl("https://hls.jstv.com/live/jsws.m3u8?token=abc"))
        assertTrue(WebViewController.isSniffableStreamUrl("https://pull-flv.example.com/live/stream.flv?auth=xyz"))
        assertTrue(WebViewController.isSniffableStreamUrl("https://broadcast.cctv.com/live/cctv5.m3u8?download=0"))
        assertTrue(WebViewController.isSniffableStreamUrl("https://road.cdn.example.com/upload/index.m3u8"))
        assertTrue(WebViewController.isSniffableStreamUrl("https://example.com/live?id=1&format=m3u8"))

        assertFalse(WebViewController.isSniffableStreamUrl("https://doubleclick.net/stream.m3u8"))
        assertFalse(WebViewController.isSniffableStreamUrl("https://example.com/ads/live.m3u8"))
        assertFalse(WebViewController.isSniffableStreamUrl("https://example.com/guanggao/intro.m3u8"))
        assertFalse(WebViewController.isSniffableStreamUrl("https://example.com/live/preroll.m3u8"))
        assertFalse(WebViewController.isSniffableStreamUrl("https://example.com/live/ad_123.m3u8"))
        assertFalse(WebViewController.isSniffableStreamUrl("https://example.com/live/seg001.ts"))
        assertFalse(WebViewController.isSniffableStreamUrl("https://example.com/assets/player.js?ref=a.m3u8"))
        assertFalse(WebViewController.isSniffableStreamUrl("https://example.com/live/master.m3u8?ad_type=video"))
        assertFalse(WebViewController.isSniffableStreamUrl("blob:https://tv.cctv.com/1234-5678"))
        assertFalse(WebViewController.isSniffableStreamUrl("https://example.com/thumb.jpg"))
    }

    @Test
    fun `buildSniffedHeaders preserves request headers and applies desktop fallbacks`() {
        val headers = WebViewController.buildSniffedHeaders(
            requestHeaders = mapOf("Origin" to "https://tv.cctv.com"),
            pageUrl = "https://tv.cctv.com/live/cctv1/",
            fallbackUserAgent = "",
            fallbackReferer = ""
        )
        assertEquals(WebViewController.DESKTOP_CHROME_UA, headers["User-Agent"])
        assertEquals("https://tv.cctv.com/live/cctv1/", headers["Referer"])
        assertEquals("https://tv.cctv.com", headers["Origin"])
    }

    @Test
    fun `dualEngineManager ignores stale session errors and fails over on active session`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val playerView = PlayerView(context)
        val webView = WebView(context)
        val repo = Repository.getInstance(context)

        val notices = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val engines = mutableListOf<Pair<Int, EngineType>>()

        val manager = DualEngineManager(
            context = context,
            playerView = playerView,
            webView = webView,
            repository = repo,
            listener = object : DualEngineManager.Listener {
                override fun onEngineChanged(channel: Channel, sourceIndex: Int, engineType: EngineType) {
                    engines.add(sourceIndex to engineType)
                }

                override fun onLoadingChanged(isLoading: Boolean) = Unit
                override fun onFirstFrameRendered(channel: Channel, sourceIndex: Int) = Unit
                override fun onOsdNotice(message: String) {
                    notices.add(message)
                }

                override fun onPlaybackError(channel: Channel, reason: String) {
                    errors.add(reason)
                }
            }
        )

        val channel = Channel(
            id = "test_ch",
            name = "测试频道",
            group = "测试分组",
            sources = mutableListOf(
                StreamSource("https://example.com/1.m3u8", EngineType.EXO, label = "线路1"),
                StreamSource("https://example.com/2.m3u8", EngineType.EXO, label = "线路2")
            )
        )

        manager.playChannel(channel)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        val firstSession = manager.currentSessionId
        assertTrue(firstSession > 0L)
        assertEquals(0, manager.getCurrentSourceIndex())

        // Stale session callback should be ignored
        manager.exoCallbacks.onStreamError(firstSession - 1, "stale error")
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0, manager.getCurrentSourceIndex())
        assertTrue(notices.isEmpty())

        // Active session error triggers failover to source 1 (线路 2)
        manager.exoCallbacks.onStreamError(firstSession, "network error")
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNotEquals(firstSession, manager.currentSessionId)
        assertEquals(1, manager.getCurrentSourceIndex())
        assertEquals(listOf("已自动切换至线路 2"), notices)
        assertTrue(errors.isEmpty())

        manager.release()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @Test
    fun `dualEngineManager takes over sniffed stream with ExoPlayer and falls back cleanly on error`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val playerView = PlayerView(context)
        val webView = WebView(context)
        val repo = Repository.getInstance(context)

        val notices = mutableListOf<String>()
        val engines = mutableListOf<Pair<Int, EngineType>>()
        val errors = mutableListOf<String>()

        val manager = DualEngineManager(
            context = context,
            playerView = playerView,
            webView = webView,
            repository = repo,
            listener = object : DualEngineManager.Listener {
                override fun onEngineChanged(channel: Channel, sourceIndex: Int, engineType: EngineType) {
                    engines.add(sourceIndex to engineType)
                }

                override fun onLoadingChanged(isLoading: Boolean) = Unit
                override fun onFirstFrameRendered(channel: Channel, sourceIndex: Int) = Unit
                override fun onOsdNotice(message: String) {
                    notices.add(message)
                }

                override fun onPlaybackError(channel: Channel, reason: String) {
                    errors.add(reason)
                }
            }
        )

        assertEquals(WebViewController.UserAgentMode.DESKTOP, manager.webController.getUserAgentMode())

        val webChannel = Channel(
            id = "web_cctv1",
            name = "CCTV-1",
            group = "官方网页",
            sources = mutableListOf(
                StreamSource("https://tv.cctv.com/live/cctv1/", EngineType.WEB, label = "网页1")
            )
        )

        manager.playChannel(webChannel)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(EngineType.WEB, manager.getCurrentEngineType())
        val webSession = manager.currentSessionId

        val sniffedUrl = "https://live.cdn.cctv.com/cctv1/index.m3u8"
        manager.webCallbacks.onStreamUrlSniffed(
            sessionId = webSession,
            streamUrl = sniffedUrl,
            headers = mapOf("Referer" to "https://tv.cctv.com/live/cctv1/")
        )
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        val exoSession = manager.currentSessionId
        assertNotEquals(webSession, exoSession)
        assertEquals(EngineType.EXO, manager.getCurrentEngineType())
        assertTrue(notices.contains(DualEngineManager.OSD_NATIVE_TAKEOVER_NOTICE))

        // If native takeover fails, manager falls back to the original WEB source without looping
        manager.exoCallbacks.onStreamError(exoSession, "HLS 403")
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(EngineType.WEB, manager.getCurrentEngineType())
        assertTrue(notices.contains(DualEngineManager.OSD_SNIFF_FALLBACK_NOTICE))
        assertTrue(errors.isEmpty())

        // Blacklisted sniffed URL should not re-trigger takeover
        val fallbackWebSession = manager.currentSessionId
        manager.webCallbacks.onStreamUrlSniffed(
            sessionId = fallbackWebSession,
            streamUrl = sniffedUrl,
            headers = emptyMap()
        )
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(EngineType.WEB, manager.getCurrentEngineType())

        manager.release()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @Test
    fun `detectEmulator and isDecoderError classify virtual GPUs and codec failures accurately`() {
        assertTrue(
            ExoPlayerController.detectEmulator(
                fingerprint = "google/sdk_gphone64_x86_64/emu64xa:15/AE3A/123:userdebug/dev-keys",
                model = "sdk_gphone64_x86_64",
                manufacturer = "Google",
                hardware = "ranchu",
                product = "sdk_gphone64_x86_64"
            )
        )
        assertTrue(
            ExoPlayerController.detectEmulator(
                fingerprint = "generic/vbox86p/vbox86p:14/UP1A/1:userdebug/test-keys",
                model = "Android SDK built for x86",
                manufacturer = "unknown",
                hardware = "goldfish",
                product = "vbox86p"
            )
        )
        assertFalse(
            ExoPlayerController.detectEmulator(
                fingerprint = "Xiaomi/nuwa/nuwa:14/UKQ1/1:user/release-keys",
                model = "2210132C",
                manufacturer = "Xiaomi",
                hardware = "qcom",
                product = "nuwa"
            )
        )

        val decoderErr = androidx.media3.common.PlaybackException(
            "Decoder init failed",
            null,
            androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
        )
        val networkErr = androidx.media3.common.PlaybackException(
            "Timeout",
            null,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        )
        assertTrue(ExoPlayerController.isDecoderError(decoderErr))
        assertFalse(ExoPlayerController.isDecoderError(networkErr))
    }

    @Test
    fun `kernel helpers handle adaptive cap, live window error, and extended FAST macros`() {
        assertEquals(1280 to 720, ExoPlayerController.resolveAdaptiveVideoCap(isEmulator = true))
        assertEquals(1920 to 1080, ExoPlayerController.resolveAdaptiveVideoCap(isEmulator = false))

        val behindLiveErr = androidx.media3.common.PlaybackException(
            "Behind live window",
            null,
            androidx.media3.common.PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
        )
        val timeoutErr = androidx.media3.common.PlaybackException(
            "Timeout",
            null,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        )
        assertTrue(ExoPlayerController.isBehindLiveWindowError(behindLiveErr))
        assertFalse(ExoPlayerController.isBehindLiveWindowError(timeoutErr))

        val fastUrl = "https://stream.amagi.tv/playlist.m3u8?lmt=%5BLMT%5D&dns=[DNS]&us_privacy=%5BUS_PRIVACY%5D&country=[COUNTRY]&live=[CONTENT_LIVE]&ifa_type=[IFA_TYPE]&app=[APP_NAME]&cb=%5BNONCE%5D"
        val resolved = ExoPlayerController.resolveDynamicMacros(fastUrl, "dev-1")
        assertTrue(resolved.contains("lmt=0"))
        assertTrue(resolved.contains("dns=0"))
        assertTrue(resolved.contains("us_privacy=1---"))
        assertTrue(resolved.contains("country=US"))
        assertTrue(resolved.contains("live=1"))
        assertTrue(resolved.contains("ifa_type=aaid"))
        assertTrue(resolved.contains("app=TiviAuto"))
        assertFalse(resolved.contains("NONCE"))
        assertFalse(resolved.contains("LMT"))
    }

    @Test
    fun `WebViewController YouTube bloat path and SPA history helpers classify accurately`() {
        assertTrue(WebViewController.isYoutubeBloatPath("www.youtube.com", "/live_chat"))
        assertTrue(WebViewController.isYoutubeBloatPath("www.youtube.com", "/youtubei/v1/live_chat/get_live_chat"))
        // Player/telemetry/ad-break paths must NOT be blocked to avoid triggering anti-bot verification
        assertFalse(WebViewController.isYoutubeBloatPath("www.youtube.com", "/youtubei/v1/player/ad_break"))
        assertFalse(WebViewController.isYoutubeBloatPath("www.youtube-nocookie.com", "/pagead/viewthroughconversion"))
        assertFalse(WebViewController.isYoutubeBloatPath("www.youtube.com", "/get_midroll_info"))
        assertFalse(WebViewController.isYoutubeBloatPath("www.youtube.com", "/ptracking"))
        assertFalse(WebViewController.isYoutubeBloatPath("www.youtube-nocookie.com", "/api/stats/playback"))
        assertFalse(WebViewController.isYoutubeBloatPath("www.youtube.com", "/generate_204"))
        assertFalse(WebViewController.isYoutubeBloatPath("www.youtube.com", "/watch"))
        assertFalse(WebViewController.isYoutubeBloatPath("rr1---sn-abc.googlevideo.com", "/videoplayback"))
        // Anonymous browser cookies must not be forwarded to native InnerTube clients
        assertFalse(com.example.player.YouTubeStreamResolver.shouldSendCookiesToClient(sendCookies = true, isWebOrEmbedded = false, hasAuth = false))
        assertTrue(com.example.player.YouTubeStreamResolver.shouldSendCookiesToClient(sendCookies = true, isWebOrEmbedded = false, hasAuth = true))
        assertTrue(com.example.player.YouTubeStreamResolver.shouldSendCookiesToClient(sendCookies = true, isWebOrEmbedded = true, hasAuth = false))
        assertFalse(com.example.player.YouTubeStreamResolver.shouldSendCookiesToClient(sendCookies = false, isWebOrEmbedded = true, hasAuth = true))
        assertTrue(WebViewController.isAbortedNavigationError("net::ERR_ABORTED"))
        assertFalse(WebViewController.isAbortedNavigationError("net::ERR_NAME_NOT_RESOLVED"))

        assertEquals("dQw4w9WgXcQ", WebViewController.extractYouTubeVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=5s"))
        assertEquals("abc123", WebViewController.extractYouTubeVideoId("https://youtu.be/abc123?si=xyz"))
        assertEquals("xyz789", WebViewController.extractYouTubeVideoId("https://m.youtube.com/watch?app=m&v=xyz789"))

        assertTrue(
            WebViewController.shouldReinjectOnHistoryChange(
                "https://www.youtube.com/@DreamWorksTV/live",
                "https://www.youtube.com/watch?v=abc123"
            )
        )
        assertTrue(
            WebViewController.shouldReinjectOnHistoryChange(
                "https://www.youtube.com/@DreamWorksTV/live",
                "https://www.youtube.com/@DreamWorksTV/videos"
            )
        )
        assertTrue(
            WebViewController.shouldReinjectOnHistoryChange(
                "https://m.youtube.com/watch?v=oldId",
                "https://m.youtube.com/watch?v=newId"
            )
        )
        assertFalse(
            WebViewController.shouldReinjectOnHistoryChange(
                "https://www.youtube.com/watch?v=sameId",
                "https://www.youtube.com/watch?v=sameId&t=10"
            )
        )

        assertEquals(
            "https://www.youtube.com/@DreamworksTVWorld/videos",
            WebViewController.resolveYoutubeLiveFallbackUrl("https://www.youtube.com/@DreamworksTVWorld/live")
        )
        assertEquals(
            "https://www.youtube.com/@France24_en/videos",
            WebViewController.resolveYoutubeLiveFallbackUrl("https://www.youtube.com/@France24_en/live?feature=share")
        )
        org.junit.Assert.assertNull(
            WebViewController.resolveYoutubeLiveFallbackUrl("https://www.youtube.com/watch?v=abc123")
        )
        org.junit.Assert.assertNull(
            WebViewController.resolveYoutubeLiveFallbackUrl("https://example.com/channel/live")
        )
    }

    @Test
    fun `YouTubeStreamResolver parses live currentVideoEndpoint, CJK handles, InnerTube HLS, and scopes groups`() {
        assertTrue(DualEngineManager.isNewsOrKidsGroup(Repository.GROUP_NEWS))
        assertTrue(DualEngineManager.isNewsOrKidsGroup(Repository.GROUP_KIDS))
        assertFalse(DualEngineManager.isNewsOrKidsGroup(Repository.GROUP_HK_TW))
        assertFalse(DualEngineManager.isNewsOrKidsGroup(Repository.OFFICIAL_WEB_GROUP))
        assertFalse(DualEngineManager.isNewsOrKidsGroup(Repository.GROUP_LOCAL))
        assertFalse(DualEngineManager.isNewsOrKidsGroup(Repository.GROUP_INTERNATIONAL))
        assertEquals(
            "https://d2e1asnsl7br7b.cloudfront.net/7782e205e72f43aeb4a48ec97f66ebbe/index.m3u8",
            DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@channelnewsasia/live")?.url
        )
        assertEquals(
            "https://jmp2.uk/plu-5d14fb6c84dd37df3b4290c5.m3u8",
            DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@PeppaPigOfficial/live")?.url
        )
        assertEquals(
            "http://38.64.72.148/hls/modn/list/4027/playlist.m3u8",
            DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@TVBSNEWS01/live")?.url
        )
        assertEquals(
            "http://38.64.72.148/hls/modn/list/4013/chunklist1.m3u8",
            DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@TTV_NEWS/live")?.url
        )
        org.junit.Assert.assertNull(
            DualEngineManager.findDirectHlsFallback("https://example.com/@channelnewsasia/live")
        )

        val encoded = com.example.player.YouTubeStreamResolver.encodeYouTubeUrl("https://www.youtube.com/@年代新聞CH50/live")
        assertTrue(encoded.startsWith("https://www.youtube.com/@"))
        assertTrue(encoded.endsWith("/live"))
        assertFalse(encoded.contains("年代"))

        assertEquals(
            "gCNeDWCI0vo",
            com.example.player.YouTubeStreamResolver.extractDirectVideoId("https://www.youtube.com/watch?v=gCNeDWCI0vo&t=12")
        )
        assertEquals(
            "fbAJ-UHxow4",
            com.example.player.YouTubeStreamResolver.extractDirectVideoId("https://www.youtube-nocookie.com/embed/fbAJ-UHxow4?autoplay=1")
        )
        assertEquals(
            "LuKwFajn37U",
            com.example.player.YouTubeStreamResolver.extractDirectVideoId("https://youtu.be/LuKwFajn37U?si=abc")
        )

        val liveHtml = """
            <script>var ytInitialData = {"currentVideoEndpoint":{"clickTrackingParams":"X","commandMetadata":{"webCommandMetadata":{"url":"/watch?v=gCNeDWCI0vo","webPageType":"WEB_PAGE_TYPE_WATCH"}}}};</script>
        """.trimIndent()
        val parsedLive = com.example.player.YouTubeStreamResolver.extractVideoIdFromHtml(liveHtml)
        assertEquals("gCNeDWCI0vo", parsedLive?.videoId)
        assertEquals(true, parsedLive?.isLive)
        assertEquals("currentVideoEndpoint", parsedLive?.source)

        val vodHtml = """
            <script>var ytInitialData = {"gridVideoRenderer":{"videoId":"Y_6UP2Wuvbs","title":{}}};</script>
        """.trimIndent()
        val parsedVod = com.example.player.YouTubeStreamResolver.extractVideoIdFromHtml(vodHtml)
        assertEquals("Y_6UP2Wuvbs", parsedVod?.videoId)
        assertEquals(false, parsedVod?.isLive)

        val okInnerTube = """
            {"playabilityStatus":{"status":"OK"},"streamingData":{"hlsManifestUrl":"https://manifest.googlevideo.com/api/manifest/hls_variant/test.m3u8"}}
        """.trimIndent()
        assertEquals(
            "https://manifest.googlevideo.com/api/manifest/hls_variant/test.m3u8",
            com.example.player.YouTubeStreamResolver.extractHlsManifestFromInnerTubeJson(okInnerTube)
        )

        val botInnerTube = """
            {"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in to confirm you're not a bot"}}
        """.trimIndent()
        org.junit.Assert.assertNull(
            com.example.player.YouTubeStreamResolver.extractHlsManifestFromInnerTubeJson(botInnerTube)
        )

        assertEquals(
            "https://www.youtube-nocookie.com/embed/gCNeDWCI0vo?autoplay=1&playsinline=1&rel=0&modestbranding=1&iv_load_policy=3",
            com.example.player.YouTubeStreamResolver.buildEmbedUrl("gCNeDWCI0vo")
        )
    }

    @Test
    fun `YouTubeStreamResolver enhanced parsing supports live shorts v params normalization fallbacks and VOD progressive mp4`() {
        val yt = com.example.player.YouTubeStreamResolver
        assertEquals("gCNeDWCI0vo", yt.extractDirectVideoId("https://www.youtube.com/live/gCNeDWCI0vo?feature=share"))
        assertEquals("dQw4w9WgXcQ", yt.extractDirectVideoId("https://www.youtube.com/shorts/dQw4w9WgXcQ?si=xyz"))
        assertEquals("dQw4w9WgXcQ", yt.extractDirectVideoId("https://www.youtube.com/v/dQw4w9WgXcQ"))
        assertEquals("LuKwFajn37U", yt.extractDirectVideoId("https://m.youtube.com/watch?foo=1&v=LuKwFajn37U&si=strip"))
        assertEquals("LuKwFajn37U", yt.extractDirectVideoId("https://music.youtube.com/watch?v=LuKwFajn37U&si=strip"))
        org.junit.Assert.assertNull(yt.extractDirectVideoId("https://www.youtube.com/results?prev=LuKwFajn37U"))

        assertEquals(
            "https://www.youtube.com/watch?v=LuKwFajn37U",
            yt.normalizeYouTubeUrl("https://youtu.be/LuKwFajn37U?si=abc&utm_source=wechat")
        )
        assertEquals(
            "https://www.youtube.com/@TVBSNEWS01/live",
            yt.normalizeYouTubeUrl("https://m.youtube.com/@TVBSNEWS01/live?feature=share&pp=ygU")
        )

        val shareText = "推荐这个直播！https://youtu.be/gCNeDWCI0vo?si=abc，备用 https://www.youtube.com/@TVBSNEWS01/live)"
        assertEquals(
            listOf(
                "https://www.youtube.com/watch?v=gCNeDWCI0vo",
                "https://www.youtube.com/@TVBSNEWS01/live"
            ),
            yt.extractAllYouTubeUrls(shareText)
        )

        assertEquals(
            listOf("https://www.youtube.com/@Demo/streams", "https://www.youtube.com/@Demo/videos"),
            yt.buildChannelFallbackUrls("https://www.youtube.com/@Demo/live")
        )

        val mixedLiveHtml = """
            {"videoRenderer":{"videoId":"OLDVOD12345","title":{"runs":[{"text":"Old VOD"}]}}}
            {"videoRenderer":{"videoId":"LIVNOW98765","badges":[{"metadataBadgeRenderer":{"style":"BADGE_STYLE_TYPE_LIVE_NOW"}}]}}
        """.trimIndent()
        val livePicked = yt.extractVideoIdFromHtml(mixedLiveHtml)
        assertEquals("LIVNOW98765", livePicked?.videoId)
        assertEquals(true, livePicked?.isLive)

        val vodProgressiveJson = """
            {"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[
              {"mimeType":"video/mp4; codecs=\"avc1\"","height":360,"url":"https://rr1.googlevideo.com/360.mp4"},
              {"mimeType":"video/mp4; codecs=\"avc1\"","height":720,"url":"https://rr1.googlevideo.com/720.mp4"},
              {"mimeType":"video/mp4; codecs=\"avc1\"","height":1080,"signatureCipher":"s=encrypted"}
            ]}}
        """.trimIndent()
        assertEquals(
            "https://rr1.googlevideo.com/720.mp4",
            yt.extractBestStreamUrlFromInnerTubeJson(vodProgressiveJson, preferLive = false)
        )
        org.junit.Assert.assertNull(
            yt.extractBestStreamUrlFromInnerTubeJson(vodProgressiveJson, preferLive = true)
        )
    }

    @Test
    fun `YouTube anti-restriction helpers handle visitorData, SAPISIDHASH, embed HTML, and UA alignment`() {
        val yt = com.example.player.YouTubeStreamResolver

        val htmlWithVisitor = """<script>ytcfg.set({"VISITOR_DATA":"CgtZc2d4YWIxMjM0NTY3ODk%3D","LOGGED_IN":false});</script>"""
        assertEquals("CgtZc2d4YWIxMjM0NTY3ODk%3D", yt.extractVisitorDataFromHtml(htmlWithVisitor))

        val cookie = "VISITOR_INFO1_LIVE=abc; SAPISID=12345/abcdef; __Secure-3PAPISID=98765/zyxwv; PREF=tz=Asia.Taipei"
        assertEquals("98765/zyxwv", yt.extractSapisidFromCookie(cookie))
        val hash = yt.computeSapisidHash("98765/zyxwv", "https://www.youtube.com", 1700000000L)
        assertTrue(hash.startsWith("SAPISIDHASH 1700000000_"))
        assertEquals("SAPISIDHASH 1700000000_".length + 40, hash.length)

        assertEquals("https://m.youtube.com/watch?v=gCNeDWCI0vo", yt.buildMobileWatchUrl("gCNeDWCI0vo"))
        val embedHtml = yt.buildEmbedHtmlWrapper("gCNeDWCI0vo")
        assertTrue(embedHtml.contains("youtube-nocookie.com/embed/gCNeDWCI0vo"))
        assertTrue(embedHtml.contains("strict-origin-when-cross-origin"))
        assertTrue(embedHtml.contains("channel:'widget'"))
        assertFalse(embedHtml.contains("setTimeout(notify, 6500)"))
        val firstPartyEmbed = yt.buildEmbedHtmlWrapper("gCNeDWCI0vo", useNoCookie = false)
        assertTrue(firstPartyEmbed.contains("www.youtube.com/embed/gCNeDWCI0vo"))
        assertEquals("", yt.buildEmbedHtmlWrapper("invalid"))

        assertTrue(yt.isYouTubeSignInRedirect("https://accounts.google.com/ServiceLogin?continue=https://m.youtube.com/"))
        assertTrue(yt.isYouTubeSignInRedirect("https://accounts.google.com/v3/signin/identifier?service=youtube"))
        assertFalse(yt.isYouTubeSignInRedirect("https://m.youtube.com/watch?v=gCNeDWCI0vo"))

        assertTrue(yt.isExplicitLoginOrBotReason("YouTube 需验证登录（当前网络受限）"))
        assertTrue(yt.isExplicitLoginOrBotReason("Sign in to confirm you're not a bot"))
        assertFalse(yt.isExplicitLoginOrBotReason("YouTube 嵌入受限 (150)"))
        assertFalse(yt.isExplicitLoginOrBotReason("YouTube 嵌入受限 (2)"))
        assertFalse(yt.isExplicitLoginOrBotReason("YouTube 禁止嵌入播放 (153)"))

        assertFalse(WebViewController.shouldBlockAdHost("https://m.youtube.com/watch?v=gCNeDWCI0vo", "googleads.g.doubleclick.net"))
        assertTrue(WebViewController.shouldBlockAdHost("https://example.com/live", "googleads.g.doubleclick.net"))

        val lowVodJson = """{"streamingData":{"formats":[{"height":360,"url":"https://rr1.googlevideo.com/360.mp4"}]}}"""
        val hdVodJson = """{"streamingData":{"formats":[{"height":720,"url":"https://rr1.googlevideo.com/720.mp4"}]}}"""
        assertFalse(yt.shouldPreferStreamForExo("https://rr1.googlevideo.com/360.mp4", lowVodJson, preferLive = false))
        assertTrue(yt.shouldPreferStreamForExo("https://rr1.googlevideo.com/720.mp4", hdVodJson, preferLive = false))
        assertTrue(yt.shouldPreferStreamForExo("https://manifest.googlevideo.com/api/manifest/hls_variant/x.m3u8", lowVodJson, preferLive = true))

        val rawWvUa = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/UP1A.231005.007; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/134.0.6998.135 Mobile Safari/537.36"
        val mobileAligned = WebViewController.alignMobileUserAgent(rawWvUa)
        assertFalse(mobileAligned.contains("; wv"))
        assertFalse(mobileAligned.contains("Version/4.0"))
        assertTrue(mobileAligned.contains("Chrome/134.0.6998.135"))

        val desktopAligned = WebViewController.alignDesktopUserAgent(rawWvUa)
        assertTrue(desktopAligned.contains("Windows NT 10.0"))
        assertTrue(desktopAligned.contains("Chrome/134.0.0.0"))

        val codecChoiceJson = """
            {"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[
              {"mimeType":"video/webm; codecs=\"vp09.00.31.08\"","height":720,"url":"https://rr1.googlevideo.com/720_vp9.webm"},
              {"mimeType":"video/mp4; codecs=\"av01.0.05M.08\"","height":720,"url":"https://rr1.googlevideo.com/720_av1.mp4"},
              {"mimeType":"video/mp4; codecs=\"avc1.64001f\"","height":720,"url":"https://rr1.googlevideo.com/720_h264.mp4"}
            ]}}
        """.trimIndent()
        assertEquals(
            "https://rr1.googlevideo.com/720_h264.mp4",
            yt.extractBestStreamUrlFromInnerTubeJson(codecChoiceJson, preferLive = false)
        )

        assertEquals(WebViewController.WebRenderMode.NONE, WebViewController.WebRenderMode.values().first())
        assertEquals(WebViewController.WebRenderMode.HARDWARE, WebViewController.WebRenderMode.NONE.next())
        assertEquals(WebViewController.WebRenderMode.SOFTWARE, WebViewController.WebRenderMode.HARDWARE.next())
        assertEquals(WebViewController.WebRenderMode.NONE, WebViewController.WebRenderMode.SOFTWARE.next())
    }

    @Test
    fun `EXTM3U fast-fail, device-aware YouTube quality, playlist picker, and strict live news extraction work properly`() {
        val yt = com.example.player.YouTubeStreamResolver

        // 1) Non-M3U8 googlevideo playback and .webm return null MIME type; #EXTM3U ParserException is non-retryable
        org.junit.Assert.assertNull(
            ExoPlayerController.resolvePreferredMimeType("https://rr2---sn.googlevideo.com/videoplayback?expire=1&mime=video%2Fmp4")
        )
        org.junit.Assert.assertNull(
            ExoPlayerController.resolvePreferredMimeType("https://example.com/media/clip.webm")
        )
        val extm3uErr = androidx.media3.common.ParserException.createForMalformedManifest(
            "Input does not start with the #EXTM3U header.",
            null
        )
        assertTrue(ExoPlayerController.isNonRetryableParserError(extm3uErr))

        // 2) Device-aware YouTube quality defaults: phone/tablet -> 720p, TV/box -> 1080p
        val qAuto = com.example.player.YouTubeStreamResolver.YouTubeQualityPref.AUTO
        assertEquals(
            com.example.player.YouTubeStreamResolver.YouTubeQualityPref.Q_720P,
            com.example.player.YouTubeStreamResolver.YouTubeQualityPref.resolveEffective(qAuto, isTv = false)
        )
        assertEquals(
            com.example.player.YouTubeStreamResolver.YouTubeQualityPref.Q_1080P,
            com.example.player.YouTubeStreamResolver.YouTubeQualityPref.resolveEffective(qAuto, isTv = true)
        )
        assertEquals(1280 to 720, ExoPlayerController.computeEffectiveVideoCap(isEmulator = false, overrideMaxHeight = 720))
        assertEquals(640 to 360, ExoPlayerController.computeEffectiveVideoCap(isEmulator = false, overrideMaxHeight = 360))
        assertEquals(1920 to 1080, ExoPlayerController.computeEffectiveVideoCap(isEmulator = false, overrideMaxHeight = 1080))

        // 3) YouTube playlist & channel /videos detection + HTML JSON extraction
        assertTrue(yt.isYouTubePlaylistOrVideosUrl("https://www.youtube.com/@bbc/videos"))
        assertTrue(yt.isYouTubePlaylistOrVideosUrl("https://www.youtube.com/@bbc/streams"))
        assertTrue(yt.isYouTubePlaylistOrVideosUrl("https://www.youtube.com/playlist?list=PL1234567890"))
        assertTrue(yt.isYouTubePlaylistOrVideosUrl("https://www.youtube.com/watch?v=abcDEF12345&list=PL1234567890"))
        assertFalse(yt.isYouTubePlaylistOrVideosUrl("https://www.youtube.com/@CtsTw/live"))
        assertFalse(yt.isYouTubePlaylistOrVideosUrl("https://www.youtube.com/watch?v=wM0g8EoUZ_E"))

        val playlistHtml = """
            <html><head><title>BBC News - YouTube</title></head><body><script>
            var ytInitialData = {"contents":{"items":[
              {"richItemRenderer":{"content":{"videoRenderer":{"videoId":"VID_ONE_001","title":{"runs":[{"text":"BBC Headline Report"}]},"lengthText":{"simpleText":"12:34"},"publishedTimeText":{"simpleText":"2 hours ago"}}}}},
              {"richItemRenderer":{"content":{"videoRenderer":{"videoId":"VID_UP_0002","title":{"runs":[{"text":"Upcoming Premiere"}]},"upcomingEventData":{"startTime":"9999999999"},"thumbnailOverlays":[{"thumbnailOverlayTimeStatusRenderer":{"style":"UPCOMING"}}]}}}},
              {"playlistVideoRenderer":{"videoId":"VID_LIVE_03","title":{"simpleText":"BBC World Live 24H"},"thumbnailOverlays":[{"thumbnailOverlayTimeStatusRenderer":{"style":"LIVE"}}]}}
            ]}};
            </script></body></html>
        """.trimIndent()
        val parsedList = yt.extractPlaylistFromHtml(playlistHtml, "https://www.youtube.com/@bbc/videos")
        org.junit.Assert.assertNotNull(parsedList)
        assertEquals("BBC News", parsedList?.title)
        assertEquals(2, parsedList?.videos?.size)
        assertEquals("VID_ONE_001", parsedList?.videos?.get(0)?.videoId)
        assertEquals("12:34", parsedList?.videos?.get(0)?.durationText)
        assertEquals("VID_LIVE_03", parsedList?.videos?.get(1)?.videoId)
        assertEquals(true, parsedList?.videos?.get(1)?.isLive)

        // 4) Strict live extraction skips unrelated VODs and picks genuine LIVE news stream
        val mixedChannelHtml = """
            <script>var ytInitialData = {"contents":{"items":[
              {"videoRenderer":{"videoId":"AERO_VOD_01","title":{"simpleText":"航天发射特别报道"},"lengthText":{"simpleText":"05:10"}}},
              {"videoRenderer":{"videoId":"NEWS_LIVE_2","title":{"simpleText":"華視新聞 CH52 24小時直播 LIVE"},"badges":[{"metadataBadgeRenderer":{"style":"BADGE_STYLE_TYPE_LIVE_NOW","label":"LIVE"}}]}}
            ]}};</script>
        """.trimIndent()
        val pickedLive = yt.extractVideoIdFromHtml(mixedChannelHtml, preferLiveOnly = true)
        assertEquals("NEWS_LIVE_2", pickedLive?.videoId)
        assertEquals(true, pickedLive?.isLive)

        val vodOnlyChannelHtml = """
            <script>var ytInitialData = {"contents":{"items":[
              {"videoRenderer":{"videoId":"AERO_VOD_99","title":{"simpleText":"航天新闻片段"},"lengthText":{"simpleText":"03:00"}}}
            ]}};</script>
        """.trimIndent()
        org.junit.Assert.assertNull(yt.extractVideoIdFromHtml(vodOnlyChannelHtml, preferLiveOnly = true))

        // 5) Hijacked third-party TVB News fallback has been removed
        org.junit.Assert.assertNull(DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@tvbnewsofficial/live"))
    }

    @Test
    fun `SourceHealthTracker ranks faster healthy sources first, penalizes jitter, and cools down failures`() {
        var now = 1_000_000L
        val tracker = com.example.player.SourceHealthTracker { now }
        val sources = listOf(
            StreamSource("https://slow.example.com/1.m3u8", EngineType.EXO, label = "慢速"),
            StreamSource("https://fast.example.com/2.m3u8", EngineType.EXO, label = "极速"),
            StreamSource("https://dead.example.com/3.m3u8", EngineType.EXO, label = "失效")
        )

        // Neutral when unseen preserves original index 0
        assertEquals(0, tracker.selectBestInitialIndex(sources, 0))

        // Record telemetry: source 1 is fast & clean, source 0 is slow & jittery, source 2 failed
        tracker.recordSuccess(sources[0].url, ttffMs = 4200L, rebuffers = 4)
        tracker.recordSuccess(sources[1].url, ttffMs = 480L, rebuffers = 0)
        tracker.recordFailure(sources[2].url, severe = true)

        assertEquals(1, tracker.selectBestInitialIndex(sources, 0))
        assertEquals(0, tracker.selectBestNextIndex(sources, currentIndex = 1, attemptedIndices = setOf(1)))
        assertTrue(tracker.isInCooldown(sources[2].url))
        assertTrue(tracker.formatHealthLabel(sources[1].url).startsWith("极速"))
        assertTrue(tracker.formatHealthLabel(sources[0].url).startsWith("抖动"))
        assertEquals("暂避", tracker.formatHealthLabel(sources[2].url))

        // After cooldown expires (severe = 2 consecutive failures -> 60s), source 2 recovers from cooldown
        now += 61_000L
        assertFalse(tracker.isInCooldown(sources[2].url))
    }

    @Test
    fun `ExoPlayerController fast-fail HTTP policy skips retries on 403 404 410 451 and caps transient backoff`() {
        assertTrue(ExoPlayerController.isNonRetryableHttpStatus(403))
        assertTrue(ExoPlayerController.isNonRetryableHttpStatus(404))
        assertTrue(ExoPlayerController.isNonRetryableHttpStatus(410))
        assertTrue(ExoPlayerController.isNonRetryableHttpStatus(451))
        assertFalse(ExoPlayerController.isNonRetryableHttpStatus(500))
        assertFalse(ExoPlayerController.isNonRetryableHttpStatus(503))

        assertEquals(250L, ExoPlayerController.computeFastRetryDelayMs(1))
        assertEquals(600L, ExoPlayerController.computeFastRetryDelayMs(2))
    }

    @Test
    fun `dualEngineManager smart failover skips cooling down line and picks fastest backup`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val playerView = PlayerView(context)
        val webView = WebView(context)
        val repo = Repository.getInstance(context)
        val notices = mutableListOf<String>()

        val manager = DualEngineManager(
            context = context,
            playerView = playerView,
            webView = webView,
            repository = repo,
            listener = object : DualEngineManager.Listener {
                override fun onEngineChanged(channel: Channel, sourceIndex: Int, engineType: EngineType) = Unit
                override fun onLoadingChanged(isLoading: Boolean) = Unit
                override fun onFirstFrameRendered(channel: Channel, sourceIndex: Int) = Unit
                override fun onOsdNotice(message: String) { notices.add(message) }
                override fun onPlaybackError(channel: Channel, reason: String) = Unit
            }
        )

        val ch = Channel(
            id = "smart_ch",
            name = "智能调度频道",
            group = "测试分组",
            sources = mutableListOf(
                StreamSource("https://s1.example.com/1.m3u8", EngineType.EXO, label = "线路1"),
                StreamSource("https://s2.example.com/2.m3u8", EngineType.EXO, label = "线路2"),
                StreamSource("https://s3.example.com/3.m3u8", EngineType.EXO, label = "线路3")
            )
        )

        // Pre-seed: line 2 is cooling down, line 3 is ultra fast
        manager.sourceHealthTracker.recordFailure(ch.sources[1].url, severe = true)
        manager.sourceHealthTracker.recordSuccess(ch.sources[2].url, ttffMs = 380L, rebuffers = 0)

        manager.playChannel(ch)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        // Should start directly on line 3 (index 2)
        assertEquals(2, manager.getCurrentSourceIndex())

        // If line 3 fails, failover should pick healthy line 1 (index 0) and skip cooling-down line 2 (index 1)
        val s = manager.currentSessionId
        manager.exoCallbacks.onStreamError(s, "HTTP 503")
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals(0, manager.getCurrentSourceIndex())
        assertTrue(notices.contains("已自动切换至线路 1"))

        manager.release()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @Test
    fun `YouTube playlist fixes decode escaped mobile ytInitialData, headline renderers, RSS feeds, and guard playlist fallback URLs`() {
        val yt = com.example.player.YouTubeStreamResolver

        // 1) Guard: /playlist?list=... must NEVER produce bogus /playlist/live or /playlist/videos fallback URLs
        assertTrue(yt.buildChannelFallbackUrls("https://www.youtube.com/playlist?list=PL1234567890").isEmpty())
        assertEquals("PL1234567890", yt.extractPlaylistIdFromUrl("https://www.youtube.com/playlist?list=PL1234567890&si=abc"))
        assertEquals("PL1234567890", yt.extractPlaylistIdFromUrl("https://www.youtube.com/watch?v=abcDEF12345&list=PL1234567890"))
        assertEquals("UC16niRr50-MSBwiO3YDb3RA", yt.extractChannelIdFromUrl("https://www.youtube.com/channel/UC16niRr50-MSBwiO3YDb3RA/videos"))

        // 2) Hex-escaped mobile JS string literal for ytInitialData with videoWithContextRenderer.headline + compactVideoRenderer
        val plainJson = """{"contents":{"items":[{"videoWithContextRenderer":{"videoId":"BBC_VID_001","headline":{"runs":[{"text":"BBC Mobile Headline"}]},"lengthText":{"runs":[{"text":"08:15"}]}}},{"compactVideoRenderer":{"videoId":"BBC_VID_002","title":{"simpleText":"BBC Compact Report"},"lengthText":{"simpleText":"04:20"}}}]}}"""
        val escapedMobileJson = plainJson
            .replace("{", "\\x7b")
            .replace("}", "\\x7d")
            .replace("\"", "\\x22")
        val mobileHtml = """<html><head><title>BBC - YouTube</title><meta itemprop="channelId" content="UC16niRr50-MSBwiO3YDb3RA"></head><body><script>var ytInitialData = '$escapedMobileJson';</script></body></html>"""

        assertEquals("UC16niRr50-MSBwiO3YDb3RA", yt.extractChannelIdFromHtml(mobileHtml))
        val extractedJson = yt.extractYtInitialDataJson(mobileHtml)
        assertEquals(plainJson, extractedJson)

        val mobilePlaylist = yt.extractPlaylistFromHtml(mobileHtml, "https://www.youtube.com/@bbc/videos")
        org.junit.Assert.assertNotNull(mobilePlaylist)
        assertEquals("BBC", mobilePlaylist?.title)
        assertEquals(2, mobilePlaylist?.videos?.size)
        assertEquals("BBC_VID_001", mobilePlaylist?.videos?.get(0)?.videoId)
        assertEquals("BBC Mobile Headline", mobilePlaylist?.videos?.get(0)?.title)
        assertEquals("08:15", mobilePlaylist?.videos?.get(0)?.durationText)
        assertEquals("BBC_VID_002", mobilePlaylist?.videos?.get(1)?.videoId)
        assertEquals("BBC Compact Report", mobilePlaylist?.videos?.get(1)?.title)

        val resolvedMobileFirst = yt.extractVideoIdFromHtml(mobileHtml, preferLiveOnly = false)
        assertEquals("BBC_VID_001", resolvedMobileFirst?.videoId)
        assertEquals(false, resolvedMobileFirst?.isLive)

        // 3) Public Atom/RSS feed fallback parses entries and decodes XML entities cleanly
        val rssXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
              <title>BBC &amp; World</title>
              <entry>
                <yt:videoId>RSS_VID_001</yt:videoId>
                <title>UK News &amp; Live &#39;Update&#39;</title>
                <author><name>BBC</name></author>
                <published>2026-12-25T10:20:00+00:00</published>
              </entry>
              <entry>
                <yt:videoId>RSS_VID_002</yt:videoId>
                <title>Science Briefing</title>
                <author><name>BBC</name></author>
                <published>2026-12-24T08:00:00+00:00</published>
              </entry>
            </feed>
        """.trimIndent()
        val rssList = yt.extractPlaylistFromRssXml(rssXml, "https://www.youtube.com/@bbc/videos")
        org.junit.Assert.assertNotNull(rssList)
        assertEquals("BBC & World", rssList?.title)
        assertEquals(2, rssList?.videos?.size)
        assertEquals("RSS_VID_001", rssList?.videos?.get(0)?.videoId)
        assertEquals("UK News & Live 'Update'", rssList?.videos?.get(0)?.title)
        assertEquals("BBC · 2026-12-25", rssList?.videos?.get(0)?.metaText)
        assertEquals("RSS_VID_002", rssList?.videos?.get(1)?.videoId)
    }

    @Test
    fun `YouTube scripts aggressively skip finite ads, break ad loops, and defer ready signal until real video plays`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val raw = context.assets.open("default_scripts.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val arr = org.json.JSONArray(raw)
        var ytCount = 0
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val id = obj.optString("id")
            if (id in setOf("builtin_youtube_live_embed", "builtin_youtube_nocookie_live_embed", "builtin_youtu_be_live_embed")) {
                ytCount++
                val js = obj.getString("jsCode")
                assertTrue(id, js.contains("function isVideoAdActive()"))
                assertTrue(id, js.contains("isShortAdClip = isFinite(v.duration)"))
                assertTrue(id, js.contains("v.currentTime = v.duration - 0.05"))
                assertTrue(id, js.contains("v.playbackRate = 16"))
                assertTrue(id, js.contains("adPodsSeen >= 4"))
                assertTrue(id, js.contains("if (!adActive && !v.paused && hasFrame(v))"))
                assertFalse(id, js.contains("var isLiveNow = !!document.querySelector(\".ytp-live-badge\");"))
                assertFalse(id, js.contains("""aria-label*="Skip" i"""))
            }
        }
        assertEquals(3, ytCount)
    }

    @Test
    fun `YouTube fast-start fixes handle playlist navigation, quick embed handshake, and shared resolver cache`() {
        val yt = com.example.player.YouTubeStreamResolver
        val embedHtml = yt.buildEmbedHtmlWrapper("gCNeDWCI0vo", useNoCookie = false)
        assertTrue(embedHtml.contains("listenTries === 2"))
        assertTrue(embedHtml.contains("d.info.playerState === 5 || d.info.playerState === -1"))
        assertTrue(embedHtml.contains("}, 6500);"))
        assertFalse(embedHtml.contains("setTimeout(notify,"))

        assertEquals(14_000L, WebViewController.YOUTUBE_PAGE_LOAD_TIMEOUT_MS)

        val resolver = com.example.player.YouTubeStreamResolver()
        org.junit.Assert.assertNull(resolver.getCachedPlaylist("https://www.youtube.com/@bbc/videos"))
        resolver.invalidateCachesAndCooldown()
        org.junit.Assert.assertNull(resolver.getCachedPlaylist("https://www.youtube.com/playlist?list=PL1234567890"))

        val context = ApplicationProvider.getApplicationContext<Context>()
        val raw = context.assets.open("default_scripts.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val arr = org.json.JSONArray(raw)
        var checked = 0
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val id = obj.optString("id")
            if (id in setOf("builtin_youtube_live_embed", "builtin_youtube_nocookie_live_embed", "builtin_youtu_be_live_embed")) {
                checked++
                val js = obj.getString("jsCode")
                assertTrue(id, js.contains("""path.indexOf("/playlist") >= 0"""))
                assertTrue(id, js.contains("ytd-playlist-video-renderer"))
                assertTrue(id, js.contains("fastListPath ? 500 : 1800"))
                assertTrue(id, js.contains("isListOrChannelPath"))
            }
        }
        assertEquals(3, checked)
    }

    @Test
    fun `SmartTube adaptive stream pairing prefers H264 plus AAC, enforces height cap, and YouTube scripts block top-strip clipping`() {
        val yt = com.example.player.YouTubeStreamResolver
        val adaptiveJson = """
            {"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[
              {"mimeType":"video/mp4; codecs=\"av01.0.08M.08\"","height":720,"bitrate":900000,"url":"https://rr1.googlevideo.com/av1_720"},
              {"mimeType":"video/webm; codecs=\"vp09.00.31.08\"","height":720,"bitrate":1200000,"url":"https://rr1.googlevideo.com/vp9_720"},
              {"mimeType":"video/mp4; codecs=\"avc1.64001f\"","height":720,"bitrate":1500000,"url":"https://rr1.googlevideo.com/h264_720"},
              {"mimeType":"video/mp4; codecs=\"avc1.640028\"","height":1080,"bitrate":3200000,"url":"https://rr1.googlevideo.com/h264_1080"},
              {"mimeType":"video/mp4; codecs=\"avc1.640028\"","height":1080,"bitrate":4000000,"signatureCipher":"s=enc"},
              {"mimeType":"audio/webm; codecs=\"opus\"","bitrate":130000,"url":"https://rr1.googlevideo.com/opus_130"},
              {"mimeType":"audio/mp4; codecs=\"mp4a.40.2\"","bitrate":128000,"url":"https://rr1.googlevideo.com/aac_128"}
            ]}}
        """.trimIndent()

        val pair720 = yt.extractAdaptivePairFromInnerTubeJson(adaptiveJson, maxHeight = 720)
        org.junit.Assert.assertNotNull(pair720)
        assertEquals("https://rr1.googlevideo.com/h264_720", pair720?.videoUrl)
        assertEquals("https://rr1.googlevideo.com/aac_128", pair720?.audioUrl)
        assertEquals(720, pair720?.videoHeight)

        val pair1080 = yt.extractAdaptivePairFromInnerTubeJson(adaptiveJson, maxHeight = 1080)
        assertEquals("https://rr1.googlevideo.com/h264_1080", pair1080?.videoUrl)

        val videoOnlyJson = """
            {"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[
              {"mimeType":"video/mp4; codecs=\"avc1.64001f\"","height":720,"bitrate":1500000,"url":"https://rr1.googlevideo.com/h264_720"}
            ]}}
        """.trimIndent()
        org.junit.Assert.assertNull(yt.extractAdaptivePairFromInnerTubeJson(videoOnlyJson, maxHeight = 720))

        val incomplete = com.example.player.YouTubeStreamResolver.ResolvedYouTube(
            videoId = "gCNeDWCI0vo",
            hlsManifestUrl = null,
            embedUrl = "https://www.youtube.com/embed/gCNeDWCI0vo",
            watchUrl = "https://www.youtube.com/watch?v=gCNeDWCI0vo",
            isLive = false,
            adaptiveVideoUrl = "https://rr1.googlevideo.com/h264_720",
            adaptiveAudioUrl = null
        )
        assertFalse(incomplete.hasNativePlayableStream())
        assertTrue(incomplete.copy(adaptiveAudioUrl = "https://rr1.googlevideo.com/aac_128").hasNativePlayableStream())

        val context = ApplicationProvider.getApplicationContext<Context>()
        val raw = context.assets.open("default_scripts.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val arr = org.json.JSONArray(raw)
        var verified = 0
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val id = obj.optString("id")
            if (id in setOf("builtin_youtube_live_embed", "builtin_youtube_nocookie_live_embed", "builtin_youtu_be_live_embed")) {
                verified++
                val js = obj.getString("jsCode")
                assertTrue(id, js.contains("function enforceVideoRect("))
                assertTrue(id, js.contains("#player-container-outer"))
                assertTrue(id, js.contains("video.html5-main-video"))
                assertTrue(id, js.contains("cs.contain"))
                assertTrue(id, js.contains("cs.willChange"))
            }
        }
        assertEquals(3, verified)
    }

    @Test
    fun `YouTube deep playback fixes parse visitor_id, skip dead googlevideo retries, and guard hidden ad overlays`() {
        val yt = com.example.player.YouTubeStreamResolver
        val validVisitorJson = """{"responseContext":{"visitorData":"CgtfM2V0c3l4a19yZyi34K28BjIKCgJVUxIEGgAgFw%3D%3D"}}"""
        assertEquals(
            "CgtfM2V0c3l4a19yZyi34K28BjIKCgJVUxIEGgAgFw%3D%3D",
            yt.extractVisitorDataFromVisitorIdResponse(validVisitorJson)
        )
        org.junit.Assert.assertNull(yt.extractVisitorDataFromVisitorIdResponse("""{"responseContext":{"visitorData":"short"}}"""))
        org.junit.Assert.assertNull(yt.extractVisitorDataFromVisitorIdResponse("not-json"))

        val ytUrl = "https://rr3---sn-abc123.googlevideo.com/videoplayback?expire=12345"
        val initHeaders = ExoPlayerController.Companion.RequestHeaders(
            userAgent = ExoPlayerController.DEFAULT_BROWSER_UA,
            referer = "",
            origin = ""
        )
        assertTrue(ExoPlayerController.buildForbiddenRetryCandidates(ytUrl, initHeaders).isEmpty())
        assertTrue(
            ExoPlayerController.buildForbiddenRetryCandidates("https://live.example.com/stream.m3u8", initHeaders).isNotEmpty()
        )

        val resolver = com.example.player.YouTubeStreamResolver()
        resolver.invalidateUrl("")
        resolver.invalidateUrl("https://youtu.be/gCNeDWCI0vo")
        org.junit.Assert.assertNull(resolver.getCached("https://www.youtube.com/watch?v=gCNeDWCI0vo"))

        val context = ApplicationProvider.getApplicationContext<Context>()
        val raw = context.assets.open("default_scripts.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val arr = org.json.JSONArray(raw)
        var overlayChecked = 0
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val id = obj.optString("id")
            if (id in setOf("builtin_youtube_live_embed", "builtin_youtube_nocookie_live_embed", "builtin_youtu_be_live_embed")) {
                overlayChecked++
                val js = obj.getString("jsCode")
                assertTrue(id, js.contains("if (isMounted(ovs[oi])) return true;"))
            }
        }
        assertEquals(3, overlayChecked)
    }

    @Test
    fun `YouTube lockupViewModel parser extracts playlists and picks main 24H news live over monitor cams`() {
        val yt = com.example.player.YouTubeStreamResolver
        val ctsStreamsHtml = """
            <html><head><title>華視新聞 CH52 - YouTube</title></head><body><script>var ytInitialData = {"contents":{"items":[
              {"lockupViewModel":{"contentId":"KMMHw8rllic","contentImage":{"thumbnailViewModel":{"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"icon":{"sources":[{"clientResource":{"imageName":"LIVE"}}]},"text":"直播","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_LIVE"}}]}}]}},"metadata":{"lockupMetadataViewModel":{"title":{"content":"地震即時警報與監測直播｜降雨即時資訊｜華視公眾安全資訊觀測站"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"3 人正在觀看"}}]}]}}}}}},
              {"lockupViewModel":{"contentId":"wM0g8EoUZ_E","contentImage":{"thumbnailViewModel":{"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"icon":{"sources":[{"clientResource":{"imageName":"LIVE"}}]},"text":"直播","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_LIVE"}}]}}]}},"metadata":{"lockupMetadataViewModel":{"title":{"content":"#LIVE: 華視新聞直播 CH52 | Taiwan CTS News | 24小時 線上看 LIVE新聞【On Air】"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"541 人正在觀看"}}]}]}}}}}},
              {"lockupViewModel":{"contentId":"UPCOM123456","contentImage":{"thumbnailViewModel":{"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"即將開始","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}}]}}]}},"metadata":{"lockupMetadataViewModel":{"title":{"content":"即將開始直播"}}}}},
              {"lockupViewModel":{"contentId":"4blYl9eVNEY","contentImage":{"thumbnailViewModel":{"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"4:10","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}}]}}]}},"metadata":{"lockupMetadataViewModel":{"title":{"content":"BBC News Report"},"metadata":{"contentMetadataViewModel":{"metadataRows":[{"metadataParts":[{"text":{"content":"26萬"}}]}]}}}}}}
            ]}};</script></body></html>
        """.trimIndent()

        val picked = yt.extractVideoIdFromHtml(ctsStreamsHtml, preferLiveOnly = true)
        assertEquals("wM0g8EoUZ_E", picked?.videoId)
        assertEquals(true, picked?.isLive)

        val playlist = yt.extractPlaylistFromHtml(ctsStreamsHtml, "https://www.youtube.com/@CtsTw/streams")
        org.junit.Assert.assertNotNull(playlist)
        assertEquals(3, playlist?.videos?.size)
        assertEquals("KMMHw8rllic", playlist?.videos?.get(0)?.videoId)
        assertEquals(true, playlist?.videos?.get(0)?.isLive)
        assertEquals("4blYl9eVNEY", playlist?.videos?.get(2)?.videoId)
        assertEquals("4:10", playlist?.videos?.get(2)?.durationText)
        assertEquals(false, playlist?.videos?.get(2)?.isLive)

        assertEquals(541L, yt.parseViewerCount("541 人正在觀看"))
        assertEquals(2006L, yt.parseViewerCount("2,006 人正在觀看"))
        assertEquals(12000L, yt.parseViewerCount("1.2萬 人正在觀看"))
        assertEquals(3400L, yt.parseViewerCount("3.4K watching"))

        val context = ApplicationProvider.getApplicationContext<Context>()
        val raw = context.assets.open("default_scripts.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val arr = org.json.JSONArray(raw)
        var checked = 0
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val id = obj.optString("id")
            if (id in setOf("builtin_youtube_live_embed", "builtin_youtube_nocookie_live_embed", "builtin_youtu_be_live_embed")) {
                checked++
                val js = obj.getString("jsCode")
                assertTrue(id, js.contains("yt-lockup-view-model"))
                assertTrue(id, js.contains("getAvailableQualityLevels"))
                assertTrue(id, js.contains("v.seekable.length > 0"))
            }
        }
        assertEquals(3, checked)
    }

    @Test
    fun `YouTube VOD audio scoring prefers original track and mobile WebView keeps video layer unoccluded`() {
        val yt = com.example.player.YouTubeStreamResolver
        val adaptiveJson = """
            {
              "playabilityStatus": {"status": "OK"},
              "streamingData": {
                "adaptiveFormats": [
                  {"mimeType": "video/mp4; codecs=\"avc1.64001f\"", "height": 720, "bitrate": 1800000, "url": "https://rr1.googlevideo.com/videoplayback?itag=136"},
                  {"mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 160000, "url": "https://rr1.googlevideo.com/videoplayback?itag=140&acont=dubbed-auto", "audioTrack": {"displayName": "Spanish (dubbed)", "audioIsDefault": false}},
                  {"mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 128000, "url": "https://rr1.googlevideo.com/videoplayback?itag=140&acont=original", "audioTrack": {"displayName": "English original", "audioIsDefault": true}},
                  {"mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 140000, "isDrc": true, "url": "https://rr1.googlevideo.com/videoplayback?itag=140&drc=1"}
                ]
              }
            }
        """.trimIndent()
        val pair = yt.extractAdaptivePairFromInnerTubeJson(adaptiveJson, maxHeight = 720)
        org.junit.Assert.assertNotNull(pair)
        assertEquals(720, pair?.videoHeight)
        assertTrue(pair?.audioUrl?.contains("acont=original") == true)

        val fallbackResolved = com.example.player.YouTubeStreamResolver.ResolvedYouTube(
            videoId = "4blYl9eVNEY",
            hlsManifestUrl = null,
            embedUrl = yt.buildEmbedUrl("4blYl9eVNEY"),
            watchUrl = yt.buildWatchUrl("4blYl9eVNEY"),
            isLive = false,
            fallbackProgressiveUrl = "https://rr1.googlevideo.com/videoplayback?itag=18"
        )
        assertTrue(fallbackResolved.hasNativePlayableStream())

        val context = ApplicationProvider.getApplicationContext<Context>()
        val raw = context.assets.open("default_scripts.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val arr = org.json.JSONArray(raw)
        var checked = 0
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val id = obj.optString("id")
            if (id in setOf("builtin_youtube_live_embed", "builtin_youtube_nocookie_live_embed", "builtin_youtu_be_live_embed")) {
                checked++
                val js = obj.getString("jsCode")
                assertTrue(id, js.contains("background:transparent!important;"))
                assertTrue(id, js.contains("ytm-cinematics-container"))
                assertTrue(id, js.contains("ytm-playlist-panel-video-renderer"))
                assertFalse(id, js.contains("if (solidBg) v.style.setProperty(\"background\", \"#000\""))
                assertFalse(id, js.contains("v.style.setProperty(\"background\", \"#000\""))
                assertTrue(id, js.contains("transform:translateZ(0)!important;"))
                assertTrue(id, js.contains("v.style.setProperty(\"transform\", \"translateZ(0)\", \"important\")"))
            }
        }
        assertEquals(3, checked)
    }

    @Test
    fun verifiedLiveHandlesPromotedAndDeadUrlsRemovedFromAssets() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tvauto = context.assets.open("tvauto_default.txt").bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertFalse(tvauto.contains("https://news.ebc.net.tw/live"))
        assertFalse(tvauto.contains("C6gYqSHLRw4"))
        assertFalse(tvauto.contains("@ptslivestream/live"))
        assertFalse(tvauto.contains("@mlive-tw/live"))
        assertFalse(tvauto.contains("MZhMxKNtOnA"))
        assertTrue(tvauto.indexOf("https://www.youtube.com/@TVBSNEWS01/streams") < tvauto.indexOf("https://news.tvbs.com.tw/live/news4k"))
        assertTrue(tvauto.indexOf("https://www.youtube.com/@FTV_News/streams") < tvauto.indexOf("https://www.ftvnews.com.tw/live/live-video/1/live.html"))
        assertTrue(tvauto.contains("https://www.youtube.com/@atvhongkong/streams"))
        assertTrue(tvauto.contains("https://www.youtube.com/@setnews-ch54/streams"))
        assertFalse(tvauto.contains("https://www.youtube.com/@setn/streams"))
        assertTrue(tvauto.contains("https://www.youtube.com/@newsebc/streams"))
        assertTrue(tvauto.contains("https://www.youtube.com/@中天電視CtiTv/streams"))
        assertFalse(tvauto.contains("https://www.youtube.com/@中天新聞CtiNews/streams"))
        assertTrue(tvauto.contains("https://www.youtube.com/@PNNPTS/streams"))
        assertTrue(tvauto.contains("https://www.youtube.com/@mnews-tw/streams"))
        assertFalse(tvauto.contains("youtube.com/watch?v="))

        val extra = context.assets.open("extra_web_channels.txt").bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertFalse(extra.contains("@TTVLIVE/live"))
        assertFalse(extra.contains("QpAJGpK2OU0"))
        assertFalse(extra.contains("youtube.com/watch?v="))
        assertFalse(extra.contains("/live#"))
        assertFalse(extra.endsWith("/live"))
        assertTrue(extra.contains("https://news.tvb.com/tc/live"))
        assertTrue(extra.contains("https://www.nexttv.com.tw/"))
        assertTrue(extra.contains("https://www.youtube.com/@tvbnewsofficial/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@TTV_NEWS/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@chinatvnews/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@CtsTw/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@BBCNews/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@markets/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@CNN/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@UniversalKids/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@momokidsYT/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@PBSKIDS/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@BabyBusTC/streams"))
        assertFalse(extra.contains("https://www.youtube.com/@babybus/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@SuperSimpleSongs/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@PeppaPigOfficial/streams"))
        assertTrue(extra.contains("https://www.youtube.com/@BlueyOfficialChannel/streams"))
        assertTrue(extra.contains("@MoonbugKids_AfterSchoolClub/streams"))
        assertFalse(extra.contains("NgpfFUWr7Z0"))
        assertFalse(extra.contains("wRdG0h6Y6xo"))
        assertFalse(extra.contains("@MoonbugKids/"))
        org.junit.Assert.assertNotNull(DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@AlJazeeraEnglish/streams"))
        org.junit.Assert.assertNotNull(DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@SkyNews/streams"))
        org.junit.Assert.assertNotNull(DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@TTV_NEWS/streams"))
        org.junit.Assert.assertNotNull(DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@PBSKIDS/streams"))
        org.junit.Assert.assertNotNull(DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@SuperSimpleSongs/streams"))
        org.junit.Assert.assertNotNull(DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@PeppaPigOfficial/streams"))
        org.junit.Assert.assertNotNull(DualEngineManager.findDirectHlsFallback("https://www.youtube.com/@MoonbugKids_AfterSchoolClub/streams"))
        org.junit.Assert.assertNotNull(DualEngineManager.findDirectHlsFallback("https://www.youtube.com/watch?v=gCNeDWCI0vo"))

        val s247 = com.example.player.YouTubeStreamResolver.scoreLiveCandidate("ABC News Live - 24/7")
        val sGeneric = com.example.player.YouTubeStreamResolver.scoreLiveCandidate("Breaking News Clip LIVE")
        assertTrue("24/7 stream ($s247) should outrank generic live ($sGeneric)", s247 > sGeneric)

        val sMembers = com.example.player.YouTubeStreamResolver.scoreLiveCandidate("【會員專屬】24H 直播")
        assertTrue("Members-only live ($sMembers) should be heavily penalized", sMembers < sGeneric)

        val dashResolved = com.example.player.YouTubeStreamResolver.ResolvedYouTube(
            videoId = "dQw4w9WgXcQ",
            hlsManifestUrl = null,
            embedUrl = "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ",
            watchUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            isLive = false,
            dashManifestUrl = "https://manifest.googlevideo.com/api/manifest/dash/id/test"
        )
        assertTrue(dashResolved.hasNativePlayableStream())

        val npEmpty = com.example.player.NewPipeYouTubeExtractor.ExtractedStreams()
        assertFalse(npEmpty.hasPlayableStream())
        val npDash = com.example.player.NewPipeYouTubeExtractor.ExtractedStreams(
            dashManifestUrl = "https://manifest.googlevideo.com/api/manifest/dash/id/test"
        )
        assertTrue(npDash.hasPlayableStream())

        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_MPD,
            com.example.player.ExoPlayerController.resolvePreferredMimeType(
                "https://manifest.googlevideo.com/api/manifest/dash/expire/123"
            )
        )

        assertEquals("0.29.3", com.example.player.NewPipeYouTubeExtractor.BUNDLED_NEWPIPE_APP_VERSION)
        assertEquals("0.27.2", com.example.player.NewPipeYouTubeExtractor.BUNDLED_EXTRACTOR_VERSION)
        assertTrue(com.example.player.NewPipeYouTubeExtractor.compareSemVer("v0.27.3", "0.27.2") > 0)
        assertEquals(0, com.example.player.NewPipeYouTubeExtractor.compareSemVer("v0.27.2", "0.27.2"))
        assertTrue(com.example.player.NewPipeYouTubeExtractor.compareSemVer("0.27.1", "0.27.2") < 0)
        assertTrue(
            com.example.player.NewPipeYouTubeExtractor.UpdateCheckResult(
                latestExtractorVersion = "0.27.3",
                checkSucceeded = true
            ).hasExtractorUpdate
        )
        assertFalse(
            com.example.player.NewPipeYouTubeExtractor.UpdateCheckResult(
                latestExtractorVersion = "0.27.2",
                checkSucceeded = true
            ).hasExtractorUpdate
        )
        val persisted = com.example.player.NewPipeYouTubeExtractor.UpdateCheckResult(
            latestAppVersion = "0.29.3",
            latestExtractorVersion = "0.27.2",
            checkSucceeded = true
        )
        com.example.player.NewPipeYouTubeExtractor.savePersistedConfig(context, persisted, syncedAtMs = 123456L)
        com.example.player.NewPipeYouTubeExtractor.loadPersistedConfig(context)
        assertEquals(123456L, com.example.player.NewPipeYouTubeExtractor.lastConfigSyncAtMs)
        assertEquals("0.27.2", com.example.player.NewPipeYouTubeExtractor.lastUpdateCheckResult?.latestExtractorVersion)
    }

    @Test
    fun authorPlaylistAndMobileUrlsResolveNewestVideoFirst() {
        val yt = com.example.player.YouTubeStreamResolver

        // 1) Desktop & mobile /videos, /playlists, /shorts, and single /playlist?list= recognition
        assertTrue(yt.isYouTubePlaylistOrVideosUrl("https://www.youtube.com/@bbc/videos"))
        assertTrue(yt.isYouTubePlaylistOrVideosUrl("https://m.youtube.com/@bbc/videos"))
        assertTrue(yt.isYouTubePlaylistOrVideosUrl("https://www.youtube.com/@bbc/playlists"))
        assertTrue(yt.isYouTubePlaylistOrVideosUrl("https://m.youtube.com/@bbc/playlists"))
        assertTrue(yt.isYouTubePlaylistOrVideosUrl("https://www.youtube.com/@bbc/shorts"))
        assertTrue(yt.isYouTubePlaylistOrVideosUrl("https://www.youtube.com/playlist?list=PLIiDZied8sQY"))

        // 2) Mobile URL normalization preserves tab path
        assertEquals(
            "https://www.youtube.com/@bbc/playlists",
            yt.normalizeYouTubeUrl("https://m.youtube.com/@bbc/playlists")
        )
        assertEquals(
            "https://www.youtube.com/@bbc/videos",
            yt.normalizeYouTubeUrl("https://m.youtube.com/@bbc/videos")
        )

        // 3) /@bbc/playlists must NOT be misclassified as single /playlist?list=...
        assertFalse(yt.isSinglePlaylistUrl("https://www.youtube.com/@bbc/playlists"))
        assertFalse(yt.isSinglePlaylistUrl("https://m.youtube.com/@bbc/playlists"))
        assertTrue(yt.isSinglePlaylistUrl("https://www.youtube.com/playlist?list=PLIiDZied8sQY"))
        assertEquals(
            listOf("https://www.youtube.com/@bbc/videos"),
            yt.buildChannelFallbackUrls("https://www.youtube.com/@bbc/playlists")
        )
        assertEquals(
            listOf("https://m.youtube.com/@bbc/videos"),
            yt.buildChannelFallbackUrls("https://m.youtube.com/@bbc/playlists")
        )
        // For /videos, never silently jump to /live or /streams
        assertTrue(yt.buildChannelFallbackUrls("https://www.youtube.com/@bbc/videos").isEmpty())

        // 4) lockupViewModel /videos HTML picks the FIRST newest video even if a live item or currentVideoEndpoint exists
        val videosHtmlWithLiveAndTrailer = """
            <html><head><title>BBC - YouTube</title></head><body><script>
            var ytInitialData = {
              "currentVideoEndpoint": {"watchEndpoint": {"videoId": "oldTrail123"}},
              "contents": {"twoColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"content": {"richGridRenderer": {"contents": [
                {"richItemRenderer": {"content": {"lockupViewModel": {
                  "contentId": "AT89Kmdt3ys",
                  "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                  "metadata": {"lockupMetadataViewModel": {"title": {"content": "Latest BBC Video"}}},
                  "contentImage": {"thumbnailViewModel": {"overlays": [
                    {"thumbnailBottomOverlayViewModel": {"badges": [{"thumbnailBadgeViewModel": {"text": "5:13", "badgeStyle": "THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}}]}}
                  ]}}
                }}}},
                {"richItemRenderer": {"content": {"lockupViewModel": {
                  "contentId": "liveStrm999",
                  "contentType": "LOCKUP_CONTENT_TYPE_VIDEO",
                  "metadata": {"lockupMetadataViewModel": {"title": {"content": "BBC News 24/7 Live"}}},
                  "contentImage": {"thumbnailViewModel": {"overlays": [
                    {"thumbnailBottomOverlayViewModel": {"badges": [{"thumbnailBadgeViewModel": {"text": "LIVE", "badgeStyle": "THUMBNAIL_OVERLAY_BADGE_STYLE_LIVE"}}]}}
                  ]}}
                }}}}
              ]}}}}]}}
            };
            </script></body></html>
        """.trimIndent()
        val pickedNewest = yt.extractVideoIdFromHtml(
            videosHtmlWithLiveAndTrailer,
            preferLiveOnly = false,
            preferNewestFirst = true
        )
        org.junit.Assert.assertNotNull(pickedNewest)
        assertEquals("AT89Kmdt3ys", pickedNewest?.videoId)

        val parsedVideosList = yt.extractPlaylistFromHtml(
            videosHtmlWithLiveAndTrailer,
            "https://www.youtube.com/@bbc/videos"
        )
        org.junit.Assert.assertNotNull(parsedVideosList)
        assertEquals("AT89Kmdt3ys", parsedVideosList?.videos?.firstOrNull()?.videoId)

        // 5) Channel /playlists tab lockupViewModel cards extract PL... playlist IDs and are NOT treated as video IDs
        val playlistsTabHtml = """
            <html><head><title>BBC - YouTube</title></head><body><script>
            var ytInitialData = {
              "contents": {"twoColumnBrowseResultsRenderer": {"tabs": [{"tabRenderer": {"content": {"sectionListRenderer": {"contents": [
                {"itemSectionRenderer": {"contents": [{"gridRenderer": {"items": [
                  {"lockupViewModel": {
                    "contentId": "PLIiDZied8sQY",
                    "contentType": "LOCKUP_CONTENT_TYPE_PLAYLIST",
                    "metadata": {"lockupMetadataViewModel": {"title": {"content": "Blue Planet III - BBC"}}}
                  }},
                  {"lockupViewModel": {
                    "contentId": "PLKBC6U2sVtOc",
                    "contentType": "LOCKUP_CONTENT_TYPE_PLAYLIST",
                    "metadata": {"lockupMetadataViewModel": {"title": {"content": "Ellie & Natasia - BBC"}}}
                  }}
                ]}}]}}
              ]}}}}]}}
            };
            </script></body></html>
        """.trimIndent()
        assertEquals(listOf("PLIiDZied8sQY", "PLKBC6U2sVtOc"), yt.extractPlaylistIdsFromHtml(playlistsTabHtml))
        org.junit.Assert.assertNull(yt.extractPlaylistFromHtml(playlistsTabHtml, "https://www.youtube.com/@bbc/playlists"))

        // 6) Verify YouTube UserScripts redirect /playlists to /videos and handle list tab newest-first
        val context = ApplicationProvider.getApplicationContext<Context>()
        val raw = context.assets.open("default_scripts.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val arr = org.json.JSONArray(raw)
        var verifiedScripts = 0
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val id = obj.optString("id")
            if (id in setOf("builtin_youtube_live_embed", "builtin_youtu_be_live_embed")) {
                val js = obj.getString("jsCode")
                assertTrue(id, js.contains("isPlaylistsTab"))
                assertTrue(id, js.contains("isListVideosTab"))
                verifiedScripts++
            }
        }
        assertEquals(2, verifiedScripts)
    }

    @Test
    fun `regression fixes prevent global WebView timer freeze, handle HLS BOM, scan JSON by offset, and distinguish fallback titles`() {
        val yt = com.example.player.YouTubeStreamResolver

        // 1) extractBalancedJsonObject with searchFrom skips earlier occurrences without allocating substrings
        val sampleHtml = """var ytInitialData = {"skip":true}; var ytInitialData = {"nested":{"ok":1},"arr":[1,2]};"""
        val secondIdx = sampleHtml.lastIndexOf("var ytInitialData =")
        val extracted = yt.extractBalancedJsonObject(sampleHtml, "var ytInitialData =", secondIdx)
        assertEquals("""{"nested":{"ok":1},"arr":[1,2]}""", extracted)

        // 2) isValidHlsProbeHead tolerates UTF-8 BOM and leading whitespace
        assertTrue(yt.isValidHlsProbeHead("\uFEFF#EXTM3U\n#EXT-X-VERSION:3"))
        assertTrue(yt.isValidHlsProbeHead("  \n#EXTM3U"))
        assertFalse(yt.isValidHlsProbeHead("<!DOCTYPE html><html>"))

        // 3) deriveFallbackTitle produces distinct names for playlists and author tabs
        val pl1 = yt.deriveFallbackTitle("https://www.youtube.com/playlist?list=PL1234567890")
        val pl2 = yt.deriveFallbackTitle("https://www.youtube.com/playlist?list=PL9999999999")
        assertTrue(pl1 != pl2)
        val videosTitle = yt.deriveFallbackTitle("https://www.youtube.com/@bbc/videos")
        val playlistsTitle = yt.deriveFallbackTitle("https://www.youtube.com/@bbc/playlists")
        assertTrue(videosTitle != playlistsTitle)

        // 4) WebViewController must never invoke global pauseTimers()/resumeTimers() and must guard dead render processes
        val wvFile = listOf(
            java.io.File("src/main/java/com/example/player/WebViewController.kt"),
            java.io.File("app/src/main/java/com/example/player/WebViewController.kt")
        ).firstOrNull { it.exists() }
        if (wvFile != null) {
            val code = wvFile.readText()
            assertFalse("WebViewController must not call webView.pauseTimers()", code.contains("webView.pauseTimers()"))
            assertFalse("WebViewController must not call webView.resumeTimers()", code.contains("webView.resumeTimers()"))
            assertTrue("WebViewController must guard dead render process", code.contains("isRenderProcessDead"))
        }

        // 5) Third redundant YouTube pipeline (android-youtube-player / YouTubeCorePlayerController) must be completely removed
        val layoutFile = listOf(
            java.io.File("src/main/res/layout/activity_main.xml"),
            java.io.File("app/src/main/res/layout/activity_main.xml")
        ).firstOrNull { it.exists() }
        if (layoutFile != null) {
            val xml = layoutFile.readText()
            assertFalse("activity_main.xml must not inflate second WebView via YouTubePlayerView", xml.contains("YouTubePlayerView"))
            assertFalse("activity_main.xml must not keep dead tvCurtainLogo view", xml.contains("tvCurtainLogo"))
        }
        val gradleFile = listOf(
            java.io.File("build.gradle.kts"),
            java.io.File("app/build.gradle.kts")
        ).firstOrNull { it.exists() }
        if (gradleFile != null) {
            val gradle = gradleFile.readText()
            assertFalse("build.gradle.kts must not depend on androidyoutubeplayer", gradle.contains("androidyoutubeplayer"))
            assertTrue("build.gradle.kts must retain NewPipeExtractor", gradle.contains("NewPipeExtractor"))
        }
        val coreFile = listOf(
            java.io.File("src/main/java/com/example/player/YouTubeCorePlayerController.kt"),
            java.io.File("app/src/main/java/com/example/player/YouTubeCorePlayerController.kt")
        ).firstOrNull { it.exists() }
        assertTrue("YouTubeCorePlayerController.kt must be deleted", coreFile == null)
    }
}

