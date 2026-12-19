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
}
