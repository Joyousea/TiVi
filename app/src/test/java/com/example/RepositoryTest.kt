package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.Repository
import com.example.model.EngineType
import com.example.model.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RepositoryTest {

    @Test
    fun `parseM3u aggregates same-name lines and cleans entities`() {
        val sampleM3u = """
            #EXTM3U
            #EXTINF:-1 group-title="地方频道",广州综合
            https://tencentplaygsm.gztv.com/live/zonghes.m3u8?txTime=65797c44&amp%3BtxSecret=7e4590b2
            #EXTINF:-1 tvg-logo="https://example.com/gz.png" group-title="地方频道",广州综合
            https://backup.gztv.com/live/zonghes.m3u8?a=1&amp;b=2
        """.trimIndent()

        val channels = Repository.parseM3u(sampleM3u, SourceType.SUBSCRIPTION)
        assertEquals(1, channels.size)
        val gz = channels.first()
        assertEquals("广州综合", gz.name)
        assertEquals("地方频道", gz.group)
        assertEquals("https://example.com/gz.png", gz.logo)
        assertEquals(2, gz.sources.size)
        assertEquals(EngineType.EXO, gz.sources[0].engine)
        assertEquals(
            "https://tencentplaygsm.gztv.com/live/zonghes.m3u8?txTime=65797c44&txSecret=7e4590b2",
            gz.sources[0].url
        )
        assertEquals("线路1", gz.sources[0].label)
        assertEquals(
            "https://backup.gztv.com/live/zonghes.m3u8?a=1&b=2",
            gz.sources[1].url
        )
        assertEquals("线路2", gz.sources[1].label)
    }

    @Test
    fun `tvauto bidirectional codec roundtrip preserves channels and web engine`() {
        val raw = """
            "CCTV-1 综合","https://cctv.com";
            "CCTV-1 综合","https://tv.cctv.com/live/cctv1/";
            "江苏卫视","https://jstv.com";
        """.trimIndent()

        val parsed = Repository.parseTvAutoFormat(raw)
        assertEquals(2, parsed.size)
        assertEquals(2, parsed[0].sources.size)
        assertEquals(EngineType.WEB, parsed[0].sources[0].engine)
        assertEquals(SourceType.CUSTOM, parsed[0].sourceType)

        val exported = Repository.exportTvAutoFormat(parsed)
        assertEquals(raw, exported)
    }

    @Test
    fun `cold start loads default m3u and built-in web fallback channels`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        repo.resetToDefaults()

        val channels = repo.getChannelsSnapshot()
        assertEquals(93, channels.size)

        val guangzhou = channels.firstOrNull { it.name == "广州综合" }
        assertNotNull(guangzhou)
        assertFalse(guangzhou!!.sources.first().url.contains("&amp%3B"))
        assertTrue(guangzhou.sources.first().url.contains("&txSecret="))

        val webChannels = channels.filter { it.group == Repository.DEFAULT_WEB_GROUP }
        assertEquals(3, webChannels.size)
        assertTrue(webChannels.all { it.sources.all { src -> src.engine == EngineType.WEB } })
    }
}
