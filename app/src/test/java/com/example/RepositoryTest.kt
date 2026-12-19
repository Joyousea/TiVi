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
    fun `cold start loads default m3u, tvauto web channels, and default scripts without duplicates`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        repo.resetToDefaults()
        val firstPassCount = repo.getChannelsSnapshot().size

        // Repeated resetToDefaults must not duplicate channels or scripts
        repo.resetToDefaults()
        val channels = repo.getChannelsSnapshot()
        assertEquals(firstPassCount, channels.size)
        assertEquals(channels.map { it.name }.distinct().size, channels.size)

        val scripts = repo.getScriptsSnapshot()
        assertTrue(scripts.size >= 5)
        assertTrue(scripts.any { it.matchPattern == "cctv.com" && it.jsCode.contains("__TVAUTO_SITE_INJECTED__") })
        assertTrue(scripts.any { it.matchPattern == "jstv.com" && it.enabled })
        assertTrue(scripts.any { it.matchPattern == "sztv.com.cn" && it.enabled })
        assertTrue(scripts.any { it.matchPattern == "cztv.com" && it.enabled })

        val matchedCctv = repo.findMatchingScripts("https://tv.cctv.com/live/cctv1/")
        assertTrue(matchedCctv.isNotEmpty())

        val guangzhou = channels.firstOrNull { it.name == "广州综合" }
        assertNotNull(guangzhou)
        assertFalse(guangzhou!!.sources.first().url.contains("&amp%3B"))
        assertTrue(guangzhou.sources.first().url.contains("&txSecret="))
        assertEquals(EngineType.EXO, guangzhou.sources.first().engine)

        val officialWebChannels = channels.filter { it.group == Repository.OFFICIAL_WEB_GROUP }
        val streamChannels = channels.filter { it.sourceType == SourceType.SUBSCRIPTION }
        assertEquals(74, officialWebChannels.size)
        assertTrue(officialWebChannels.all { it.sources.all { src -> src.engine == EngineType.WEB } })
        assertTrue(streamChannels.all { it.sources.all { src -> src.engine == EngineType.EXO } })
        assertTrue(channels.all { ch -> ch.sources.map { it.engine }.distinct().size == 1 })
        val jstv = officialWebChannels.firstOrNull { it.name == "江苏卫视" }
        val jstvOfficial = officialWebChannels.firstOrNull { it.name == "江苏卫视（官网）" }
        assertNotNull(jstv)
        assertNotNull(jstvOfficial)
        assertEquals(1, jstv!!.sources.size)
        assertEquals(1, jstvOfficial!!.sources.size)
    }
}
