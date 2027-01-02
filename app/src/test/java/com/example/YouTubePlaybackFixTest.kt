package com.example

import android.content.Context
import android.os.Looper
import android.webkit.WebView
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.Repository
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.SourceType
import com.example.model.StreamSource
import com.example.player.DualEngineManager
import com.example.player.ExoPlayerController
import com.example.player.NewPipeYouTubeExtractor
import com.example.player.YouTubeStreamResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class YouTubePlaybackFixTest {

    @Test
    fun `dualEngineManager routes YouTube author playlist saved as EXO to WEB engine`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val playerView = PlayerView(context)
        val webView = WebView(context)
        val repo = Repository.getInstance(context)
        val engines = mutableListOf<EngineType>()

        val manager = DualEngineManager(
            context = context,
            playerView = playerView,
            webView = webView,
            repository = repo,
            listener = object : DualEngineManager.Listener {
                override fun onEngineChanged(channel: Channel, sourceIndex: Int, engineType: EngineType) {
                    engines.add(engineType)
                }
                override fun onLoadingChanged(isLoading: Boolean) = Unit
                override fun onFirstFrameRendered(channel: Channel, sourceIndex: Int) = Unit
                override fun onOsdNotice(message: String) = Unit
                override fun onPlaybackError(channel: Channel, reason: String) = Unit
            }
        )

        val brokenPlaylist = Channel(
            id = "yt_broken_playlist",
            name = "BBC Playlists",
            group = Repository.GROUP_YOUTUBE,
            sources = mutableListOf(
                StreamSource(
                    url = "https://www.youtube.com/@BBCNews/playlists",
                    engine = EngineType.EXO,
                    label = "YouTube 播放列表"
                )
            ),
            sourceType = SourceType.CUSTOM
        )

        manager.playChannel(brokenPlaylist)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("YouTube playlist must route to WEB engine, got $engines", engines.contains(EngineType.WEB))
        assertFalse("YouTube playlist must never enter raw EXO engine", engines.contains(EngineType.EXO))

        manager.release()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `parseMultipleM3uWithOrigins assigns WEB to YouTube URLs and EXO to HLS streams`() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 group-title="YouTube",BBC Author Playlists
            https://www.youtube.com/@BBCNews/playlists
            #EXTINF:-1 group-title="News",Sample HLS
            https://live.example.com/channel/index.m3u8
        """.trimIndent()

        val parsed = Repository.parseMultipleM3uWithOrigins(listOf("https://example.com/list.m3u" to m3u))
        assertEquals(2, parsed.size)
        val ytChannel = parsed.first { it.name == "BBC Author Playlists" }
        val hlsChannel = parsed.first { it.name == "Sample HLS" }

        assertEquals(EngineType.WEB, ytChannel.sources.first().engine)
        assertEquals(EngineType.EXO, hlsChannel.sources.first().engine)
    }

    @Test
    fun `isRetryableCronetFallbackError retries QUIC and network errors but skips fatal HTTP 403 and 404`() {
        val networkErr = PlaybackException(
            "Connection failed",
            IOException("ERR_QUIC_PROTOCOL_ERROR"),
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        )
        assertTrue(ExoPlayerController.isRetryableCronetFallbackError(networkErr))

        val timeoutErr = PlaybackException(
            "Timeout",
            IOException("timed out"),
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        )
        assertTrue(ExoPlayerController.isRetryableCronetFallbackError(timeoutErr))

        val dataSpec = DataSpec(android.net.Uri.parse("https://rr1.googlevideo.com/videoplayback"))
        val http403 = PlaybackException(
            "HTTP 403",
            HttpDataSource.InvalidResponseCodeException(403, "Forbidden", null, emptyMap(), dataSpec, ByteArray(0)),
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )
        assertFalse(ExoPlayerController.isRetryableCronetFallbackError(http403))

        val http404 = PlaybackException(
            "HTTP 404",
            HttpDataSource.InvalidResponseCodeException(404, "Not Found", null, emptyMap(), dataSpec, ByteArray(0)),
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )
        assertFalse(ExoPlayerController.isRetryableCronetFallbackError(http404))
    }

    @Test
    fun `extractVideoIdFromHtml recognizes localized live badges including LIVE NOW and 正在直播`() {
        val htmlLiveNow = """
            <script>var ytInitialData = {"contents":{"items":[
              {"videoRenderer":{"videoId":"LIVE_NOW_01","title":{"simpleText":"World News Live"},"badges":[{"metadataBadgeRenderer":{"label":"LIVE NOW"}}]}}
            ]}};</script>
        """.trimIndent()
        val pickedEn = YouTubeStreamResolver.extractVideoIdFromHtml(htmlLiveNow, preferLiveOnly = true)
        assertNotNull(pickedEn)
        assertEquals("LIVE_NOW_01", pickedEn?.videoId)
        assertEquals(true, pickedEn?.isLive)

        val htmlZh = """
            <script>var ytInitialData = {"contents":{"items":[
              {"lockupViewModel":{"contentId":"ZH_LIVE_002","contentImage":{"thumbnailViewModel":{"overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"正在直播","badgeStyle":"THUMBNAIL_OVERLAY_BADGE_STYLE_DEFAULT"}}]}}]}},"metadata":{"lockupMetadataViewModel":{"title":{"content":"新聞台 24小時直播"}}}}}
            ]}};</script>
        """.trimIndent()
        val pickedZh = YouTubeStreamResolver.extractVideoIdFromHtml(htmlZh, preferLiveOnly = true)
        assertNotNull(pickedZh)
        assertEquals("ZH_LIVE_002", pickedZh?.videoId)
        assertEquals(true, pickedZh?.isLive)
    }

    @Test
    fun `NewPipe ExtractedStreams keeps HLS separate from progressive fallback slot`() {
        val streams = NewPipeYouTubeExtractor.ExtractedStreams(
            hlsManifestUrl = null,
            progressiveUrl = "https://rr1.googlevideo.com/videoplayback?itag=22",
            fallbackProgressiveUrl = "https://rr1.googlevideo.com/videoplayback?itag=18",
            isLive = false
        )
        assertNull(streams.hlsManifestUrl)
        assertTrue(streams.hasPlayableStream())
    }
}
