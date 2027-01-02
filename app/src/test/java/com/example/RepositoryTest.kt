package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.Repository
import com.example.model.EngineType
import com.example.model.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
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
        assertTrue(scripts.size >= 9)
        assertTrue(scripts.any { it.matchPattern == "cctv.com" && it.jsCode.contains("__TVAUTO_SITE_INJECTED__") })
        assertTrue(scripts.any { it.matchPattern == "jstv.com" && it.enabled })
        assertTrue(scripts.any { it.matchPattern == "sztv.com.cn" && it.enabled })
        assertTrue(scripts.any { it.matchPattern == "cztv.com" && it.enabled })
        assertTrue(scripts.any { it.matchPattern == "rthk.hk" && it.jsCode.contains("__TVAUTO_SITE_INJECTED__") })
        assertTrue(scripts.any { it.matchPattern == "tvbs.com.tw" && it.jsCode.contains("__TVAUTO_SITE_INJECTED__") })
        assertTrue(scripts.any { it.matchPattern == "fengshows.com" && it.jsCode.contains("__TVAUTO_SITE_INJECTED__") })
        assertTrue(scripts.any { it.matchPattern == "youtube.com" && it.jsCode.contains("__TVAUTO_SITE_INJECTED__") })

        val matchedCctv = repo.findMatchingScripts("https://tv.cctv.com/live/cctv1/")
        assertTrue(matchedCctv.isNotEmpty())
        val matchedTvbs = repo.findMatchingScripts("https://news.tvbs.com.tw/live/news4k")
        assertTrue(matchedTvbs.isNotEmpty())

        val guangzhou = channels.firstOrNull { it.name == "广州综合" }
        assertNotNull(guangzhou)
        assertFalse(guangzhou!!.sources.first().url.contains("&amp%3B"))
        assertTrue(guangzhou.sources.first().url.contains("&txSecret="))
        assertEquals(EngineType.EXO, guangzhou.sources.first().engine)

        val officialWebChannels = channels.filter { it.group == Repository.OFFICIAL_WEB_GROUP }
        val streamChannels = channels.filter { it.sourceType == SourceType.SUBSCRIPTION }
        assertEquals(80, officialWebChannels.size)
        val removedKeywords = listOf("南京新闻综合", "汕尾新闻综合", "哔哩哔哩直播", "斗鱼直播", "虎牙直播", "深圳都市")
        assertTrue(channels.none { ch -> removedKeywords.any { kw -> ch.name.contains(kw) } })
        assertNotNull(officialWebChannels.firstOrNull { it.name == "TVBS 新闻台 (24H)" && it.sources.any { s -> s.url == "https://news.tvbs.com.tw/live/news4k" } })
        assertNotNull(officialWebChannels.firstOrNull { it.name == "东森新闻 EBC (24H)" && it.sources.size == 1 && it.sources.first().url == "https://www.youtube.com/@newsebc/streams" })
        assertNotNull(officialWebChannels.firstOrNull { it.name == "民视新闻 FTV (24H)" && it.sources.any { s -> s.url == "https://www.ftvnews.com.tw/live/live-video/1/live.html" } })
        assertTrue(officialWebChannels.all { it.sources.all { src -> src.engine == EngineType.WEB } })
        assertTrue(streamChannels.all { it.sources.all { src -> src.engine == EngineType.EXO } })
        assertTrue(channels.filterNot { it.group == Repository.GROUP_NEWS }.all { ch -> ch.sources.map { it.engine }.distinct().size == 1 })
        assertTrue(channels.filter { it.group == Repository.GROUP_NEWS }.all { ch -> ch.sources.isNotEmpty() })
        val jstv = officialWebChannels.firstOrNull { it.name == "江苏卫视" }
        val jstvOfficial = officialWebChannels.firstOrNull { it.name == "江苏卫视（官网）" }
        assertNotNull(jstv)
        assertNotNull(jstvOfficial)
        assertEquals(1, jstv!!.sources.size)
        assertEquals(1, jstvOfficial!!.sources.size)
    }

    @Test
    fun `default subscriptions and mirror helpers match specification`() {
        assertEquals(2, Repository.DEFAULT_SUBSCRIPTIONS.size)
        assertEquals(
            listOf(
                "https://raw.githubusercontent.com/YueChan/Live/refs/heads/main/GNTV.m3u",
                "https://raw.githubusercontent.com/YueChan/Live/refs/heads/main/APTV.m3u"
            ),
            Repository.DEFAULT_SUBSCRIPTIONS
        )
        assertEquals(
            listOf("gh-proxy.com", "ghproxy.net", "mirror.ghproxy.com"),
            Repository.GITHUB_MIRROR_HOSTS
        )
        assertTrue(Repository.isGitHubRawUrl(Repository.DEFAULT_SUBSCRIPTIONS.first()))
        assertFalse(Repository.isGitHubRawUrl("https://example.com/list.m3u"))
        assertEquals(
            "https://gh-proxy.com/https://raw.githubusercontent.com/YueChan/Live/refs/heads/main/APTV.m3u",
            Repository.buildMirrorUrl("gh-proxy.com", Repository.DEFAULT_SUBSCRIPTIONS[1])
        )
    }

    @Test
    fun `normalizeGroupName and priority sorting follow HK TW order`() {
        assertEquals(
            Repository.GROUP_TAIWAN,
            Repository.normalizeGroupName("General", "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/tw.m3u")
        )
        assertEquals(
            Repository.GROUP_HK_TW,
            Repository.normalizeGroupName("News", "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/hk.m3u")
        )
        assertEquals(Repository.GROUP_TAIWAN, Repository.normalizeGroupName("Taiwan Live"))
        assertEquals(Repository.GROUP_TAIWAN, Repository.normalizeGroupName("台湾新闻"))
        assertEquals(Repository.GROUP_HK_TW, Repository.normalizeGroupName("Hong Kong"))
        assertEquals(Repository.GROUP_HK_TW, Repository.normalizeGroupName("港台精选"))
        assertEquals("体育频道", Repository.normalizeGroupName("体育频道"))

        fun dummyChannel(name: String, group: String) = com.example.model.Channel(
            id = name,
            name = name,
            group = group,
            sources = mutableListOf(com.example.model.StreamSource(url = "https://example.com/$name.m3u8"))
        )

        val unsorted = listOf(
            dummyChannel("other", "其他频道"),
            dummyChannel("intl", Repository.GROUP_INTERNATIONAL),
            dummyChannel("local", Repository.GROUP_LOCAL),
            dummyChannel("web", Repository.OFFICIAL_WEB_GROUP),
            dummyChannel("tw", Repository.GROUP_TAIWAN),
            dummyChannel("hk", Repository.GROUP_HK_TW)
        )
        val sorted = Repository.sortChannelsByGroupPriority(unsorted)
        assertEquals(
            listOf(
                Repository.GROUP_HK_TW,
                Repository.GROUP_TAIWAN,
                Repository.OFFICIAL_WEB_GROUP,
                Repository.GROUP_LOCAL,
                Repository.GROUP_INTERNATIONAL,
                "其他频道"
            ),
            sorted.map { it.group }
        )
    }

    @Test
    fun `parseMultipleM3uWithOrigins aggregates across spaces and dashes and deduplicates exact urls`() {
        val twPayload = """
            #EXTM3U
            #EXTINF:-1 group-title="General",TVBS - 新闻台
            https://example.com/tvbs1.m3u8
            #EXTINF:-1 group-title="General",TVBS新闻台
            https://example.com/tvbs1.m3u8
        """.trimIndent()
        val hkPayload = """
            #EXTM3U
            #EXTINF:-1 group-title="News",TVBS — 新闻台
            https://example.com/tvbs2.m3u8
        """.trimIndent()

        val result = Repository.parseMultipleM3uWithOrigins(
            payloads = listOf(
                "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/tw.m3u" to twPayload,
                "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/hk.m3u" to hkPayload
            ),
            sourceType = SourceType.SUBSCRIPTION
        )
        assertEquals(1, result.size)
        val channel = result.first()
        assertEquals(Repository.GROUP_TAIWAN, channel.group)
        assertEquals(2, channel.sources.size)
        assertEquals("https://example.com/tvbs1.m3u8", channel.sources[0].url)
        assertEquals("https://example.com/tvbs2.m3u8", channel.sources[1].url)
    }

    @Test
    fun `initialize performs atomic incremental migration while preserving custom entries`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val instanceField = Repository::class.java.getDeclaredField("instance").apply {
            isAccessible = true
        }
        instanceField.set(null, null)
        val repo = Repository.getInstance(context)
        val customSub = "https://custom.example.com/my.m3u"
        val customScript = com.example.model.UserScript(
            id = "user_custom_1",
            name = "My Custom Script",
            matchPattern = "custom.example.com",
            jsCode = "console.log('ok');",
            enabled = true
        )
        val customChannel = com.example.model.Channel(
            id = "custom_local_1",
            name = "我的自建台",
            group = "自建频道",
            sources = mutableListOf(com.example.model.StreamSource(url = "https://custom.example.com/live.m3u8")),
            sourceType = SourceType.CUSTOM
        )

        val initializedField = Repository::class.java.getDeclaredField("initialized").apply {
            isAccessible = true
        }
        try {
            java.io.File(context.filesDir, "config.json").writeText(
                com.example.data.local.JsonCodec.json.encodeToString(
                    com.example.model.AppConfig.serializer(),
                    com.example.model.AppConfig(
                        subscriptions = listOf(
                            customSub,
                            "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/tw.m3u",
                            "https://raw.githubusercontent.com/iptv-org/iptv/master/streams/hk.m3u"
                        )
                    )
                )
            )
            java.io.File(context.filesDir, "scripts.json").writeText(
                com.example.data.local.JsonCodec.json.encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(com.example.model.UserScript.serializer()),
                    listOf(customScript)
                )
            )
            java.io.File(context.filesDir, "channels.json").writeText(
                com.example.data.local.JsonCodec.json.encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(com.example.model.Channel.serializer()),
                    listOf(customChannel)
                )
            )

            initializedField.setBoolean(repo, false)
            repo.initialize()

            val config = repo.getConfigSnapshot()
            assertTrue(config.subscriptions.contains(customSub))
            assertTrue(config.subscriptions.containsAll(Repository.DEFAULT_SUBSCRIPTIONS))
            assertFalse(config.subscriptions.any { it.contains("streams/tw.m3u") || it.contains("streams/hk.m3u") })

            val scripts = repo.getScriptsSnapshot()
            assertTrue(scripts.any { it.id == "user_custom_1" })
            assertTrue(scripts.size >= 10)

            val channels = repo.getChannelsSnapshot()
            assertTrue(channels.any { it.id == "custom_local_1" })
            assertEquals(80, channels.count { it.group == Repository.OFFICIAL_WEB_GROUP })
            assertEquals(Repository.OFFICIAL_WEB_GROUP, channels.first().group)
        } finally {
            repo.resetToDefaults()
            instanceField.set(null, null)
        }
    }

    @Test
    fun `cold start bundles YueChan IPTV m3u channels with original groups and no name collisions`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        repo.resetToDefaults()

        val channels = repo.getChannelsSnapshot()
        assertEquals(channels.map { it.name }.distinct().size, channels.size)
        assertEquals(21, channels.count { it.group == Repository.GROUP_CCTV })
        assertEquals(38, channels.count { it.group == Repository.GROUP_SATELLITE })
        assertEquals(37, channels.count { it.group == Repository.GROUP_DIGITAL })

        val cctv1Multicast = channels.firstOrNull { it.group == Repository.GROUP_CCTV && it.name == "CCTV-1 综合（组播）" }
        assertNotNull(cctv1Multicast)
        assertEquals("rtp://239.3.1.129:8008", cctv1Multicast!!.sources.first().url)
        assertEquals("1", cctv1Multicast.tvgId)
        assertEquals(EngineType.EXO, cctv1Multicast.sources.first().engine)
        assertEquals(SourceType.CUSTOM, cctv1Multicast.sourceType)
        assertTrue(com.example.player.ExoPlayerController.isMulticastScheme(cctv1Multicast.sources.first().url))
        assertFalse(com.example.player.ExoPlayerController.isMulticastScheme("https://example.com/live.m3u8"))
    }

    @Test
    fun `enhanced import supports json, exthttp, kodiprop, fullwidth comma, multicast, blob url normalization, and gb18030`() {
        assertEquals(
            "https://raw.githubusercontent.com/YueChan/Live/main/IPTV.m3u",
            Repository.normalizeRemotePlaylistUrl("https://github.com/YueChan/Live/blob/main/IPTV.m3u")
        )
        assertEquals(
            "https://gitee.com/demo/iptv/raw/master/tv.m3u",
            Repository.normalizeRemotePlaylistUrl("https://gitee.com/demo/iptv/blob/master/tv.m3u")
        )

        val gbBytes = "\u4e2d\u592e\u4e00\u5957,http://example.com/live.m3u8".toByteArray(java.nio.charset.Charset.forName("GB18030"))
        assertEquals("中央一套,http://example.com/live.m3u8", Repository.decodePlaylistBytes(gbBytes))

        val jsonList = """
            [
              {"name":"新闻台","group":"新闻","urls":["https://a.example.com/news.m3u8","https://b.example.com/news.flv"],"referer":"https://a.example.com/"}
            ]
        """.trimIndent()
        val jsonPreview = Repository.previewMixedPlaylist(jsonList, "自定义")
        assertEquals("JSON", jsonPreview.formatLabel)
        assertEquals(1, jsonPreview.channelCount)
        assertEquals(2, jsonPreview.sourceCount)
        assertEquals(listOf("新闻"), jsonPreview.groups)

        val mixed = """
            #EXTM3U
            #EXTINF:-1 group-title="测试组",测试台A
            #EXTHTTP:{"User-Agent":"CustomUA/1.0","Referer":"https://ref.example.com/"}
            https://s1.example.com/a.m3u8#rtp://239.3.1.1:8008
            #EXTINF:-1 group-title="测试组",测试台B
            #KODIPROP:inputstream.adaptive.stream_headers=User-Agent=KodiUA&Referer=https://kodi.example.com/
            https://s2.example.com/b.m3u8
            // 注释行应跳过
            地方组，#genre#
            本地频道，https://s3.example.com/local.m3u8
        """.trimIndent()
        val parsed = Repository.parseMixedPlaylist(mixed, "默认")
        assertEquals(3, parsed.size)
        val chA = parsed.first { it.name == "测试台A" }
        assertEquals(2, chA.sources.size)
        assertEquals("CustomUA/1.0", chA.sources[0].userAgent)
        assertEquals("https://ref.example.com/", chA.sources[0].referer)
        assertEquals(EngineType.EXO, chA.sources[1].engine)

        val chB = parsed.first { it.name == "测试台B" }
        assertEquals("KodiUA", chB.sources[0].userAgent)
        assertEquals("https://kodi.example.com/", chB.sources[0].referer)

        val chLocal = parsed.first { it.name == "本地频道" }
        assertEquals("地方组", chLocal.group)
    }

    @Test
    fun `all 9 HK TW broadcasters have dedicated scripts and multi-line backup sources including RTHK HLS`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        repo.resetToDefaults()

        val channels = repo.getChannelsSnapshot()
        val rthk31Hls = channels.firstOrNull { it.name == "RTHK 31（高清直连）" }
        val rthk32Hls = channels.firstOrNull { it.name == "RTHK 32（高清直连）" }
        assertNotNull(rthk31Hls)
        assertNotNull(rthk32Hls)
        assertEquals(Repository.GROUP_HK_TW, rthk31Hls!!.group)
        assertEquals(2, rthk31Hls.sources.size)
        assertTrue(rthk31Hls.sources.all { it.engine == EngineType.EXO })
        assertTrue(rthk31Hls.sources.first().url.contains("rthktv31-live.akamaized.net"))
        assertTrue(channels.any { it.name == "RTHK 33（高清直连）" && it.sources.first().engine == EngineType.EXO })
        assertTrue(channels.any { it.name == "RTHK 34（高清直连）" && it.sources.first().engine == EngineType.EXO })
        assertTrue(channels.any { it.name == "RTHK 35（高清直连）" && it.sources.first().engine == EngineType.EXO })

        val webBackupExpectations = mapOf(
            "亚视新闻 ATV" to "youtube.com/@atvhongkong/streams",
            "TVBS 新闻台 (24H)" to "youtube.com/@TVBSNEWS01/streams",
            "三立新闻 iNEWS (24H)" to "youtube.com/@setnews-ch54/streams",
            "东森新闻 EBC (24H)" to "youtube.com/@newsebc/streams",
            "民视新闻 FTV (24H)" to "youtube.com/@FTV_News/streams",
            "中天新闻 CTi (24H)" to "youtube.com/@中天電視CtiTv/streams",
            "公视 PTS Live" to "youtube.com/@PNNPTS/streams",
            "镜新闻 MNews" to "youtube.com/@mnews-tw/streams"
        )
        webBackupExpectations.forEach { (name, expectedSub) ->
            val ch = channels.firstOrNull { it.name == name }
            assertNotNull("Missing channel: $name", ch)
            val ytCount = ch!!.sources.count { com.example.player.YouTubeStreamResolver.isYouTubeUrl(it.url) }
            assertEquals("$name must keep exactly one official YouTube source", 1, ytCount)
            assertTrue("$name missing $expectedSub", ch.sources.any { it.url.contains(expectedSub) })
            if (name != "东森新闻 EBC (24H)") {
                assertTrue("$name should retain official website backup", ch.sources.size >= 2)
            }
        }

        val scriptUrls = listOf(
            "https://www.rthk.hk/tv/dtt31",
            "https://www.hkatv.com/",
            "https://news.tvbs.com.tw/live/news4k",
            "https://www.setn.com/Live/Default.aspx",
            "https://news.ebc.net.tw/live",
            "https://www.ftvnews.com.tw/live/live-video/1/live.html",
            "https://ctinews.com/live",
            "https://news.pts.org.tw/",
            "https://www.mnews.tw/",
            "https://www.youtube.com/@TVBSNEWS01/live"
        )
        scriptUrls.forEach { url ->
            val matched = repo.findMatchingScripts(url)
            assertTrue("Missing dedicated script for $url", matched.isNotEmpty())
            assertTrue("Script for $url missing guard", matched.first().jsCode.contains("__TVAUTO_SITE_INJECTED__"))
        }
    }

    @Test
    fun `news and kids groups include DreamWorks, HK TW news, and YouTube scripts without altering existing groups`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        repo.resetToDefaults()

        val channels = repo.getChannelsSnapshot()
        assertEquals(channels.map { it.name }.distinct().size, channels.size)
        // Non-news groups keep homogeneous engine lines; merged news channels intentionally retain both EXO + WEB valid lines.
        assertTrue(channels.filter { it.group != Repository.GROUP_NEWS }.all { ch -> ch.sources.map { it.engine }.distinct().size == 1 })

        val news = channels.filter { it.group == Repository.GROUP_NEWS }
        val kids = channels.filter { it.group == Repository.GROUP_KIDS }
        assertTrue("Expected news channels", news.size >= 15)
        assertTrue("Expected kids channels", kids.size >= 15)

        val alJazeera = news.firstOrNull { it.name == "半岛电视台 Al Jazeera" }
        assertNotNull(alJazeera)
        assertEquals(EngineType.EXO, alJazeera!!.sources.first().engine)
        assertEquals("https://www.aljazeera.com/", alJazeera.sources.first().referer)
        assertTrue("Merged Al Jazeera should retain YT backup", alJazeera.sources.any { it.engine == EngineType.WEB })

        val dw = news.firstOrNull { it.name == "德国之声 DW English" }
        assertNotNull(dw)
        assertTrue(dw!!.sources.any { it.engine == EngineType.EXO })
        assertTrue(dw.sources.any { it.engine == EngineType.WEB })

        val f24 = news.firstOrNull { it.name == "法兰西24 France 24" }
        assertNotNull(f24)
        assertEquals(EngineType.EXO, f24!!.sources.first().engine)
        assertTrue(f24.sources.any { it.engine == EngineType.WEB })

        val ttv = news.firstOrNull { it.name == "台视新闻 TTV News" }
        assertNotNull(ttv)
        assertTrue(ttv!!.sources.any { it.engine == EngineType.EXO })
        assertTrue(ttv.sources.any { it.engine == EngineType.WEB })

        val bbc = news.firstOrNull { it.name == "BBC News 国际" }
        assertNotNull(bbc)
        assertTrue(bbc!!.sources.any { it.engine == EngineType.EXO })
        assertTrue(bbc.sources.any { it.engine == EngineType.WEB })

        assertTrue("Duplicate YT news rows should be merged", news.none { it.name.contains("BBC News Live（YT）") })
        assertTrue("Duplicate YT news rows should be merged", news.none { it.name.contains("Al Jazeera Live（YT）") })
        assertTrue("Duplicate direct news rows should be merged", news.none { it.name == "台视新闻（直连）" })
        assertNotNull(news.firstOrNull { it.name == "无綫新闻 TVB News" && it.sources.first().engine == EngineType.WEB })
        assertNotNull(news.firstOrNull { it.name == "有线新闻 HOY 76" && it.sources.first().engine == EngineType.WEB })

        assertNotNull(kids.firstOrNull { it.name == "Cartoon Network Asia 卡通频道" && it.sources.first().engine == EngineType.EXO })
        assertNotNull(kids.firstOrNull { it.name == "MeTV Toons 经典卡通" && it.sources.first().engine == EngineType.EXO })
        assertNotNull(kids.firstOrNull { it.name == "梦工厂动画 DreamWorksTV" && it.sources.first().engine == EngineType.WEB && it.sources.size == 1 && it.sources.first().url == "https://www.youtube.com/@DreamworksTVWorld/streams" })
        assertNotNull(kids.firstOrNull { it.name == "Universal Kids 环球儿童" && it.sources.first().engine == EngineType.WEB })
        assertNotNull(kids.firstOrNull { it.name == "Nick Jr. 幼儿频道（YT）" && it.sources.first().engine == EngineType.WEB })
        assertNotNull(kids.firstOrNull { it.name == "Cartoon Network（YT）" && it.sources.first().engine == EngineType.WEB })
        assertNotNull(kids.firstOrNull { it.name == "Nickelodeon（YT）" && it.sources.first().engine == EngineType.WEB })
        assertNotNull(kids.firstOrNull { it.name == "PBS Kids" && it.sources.first().engine == EngineType.EXO && it.sources.size >= 3 })
        assertNotNull(kids.firstOrNull { it.name == "东森幼幼 YOYO TV" && it.sources.first().engine == EngineType.WEB })
        assertNotNull(kids.firstOrNull { it.name == "宝宝巴士 BabyBus" && it.sources.first().engine == EngineType.WEB })

        val intl = channels.filter { it.group == Repository.GROUP_INTERNATIONAL }
        assertNotNull(intl.firstOrNull { it.name == "Discovery 探索频道" && it.sources.size >= 3 && it.sources.all { s -> s.engine == EngineType.EXO } })
        assertNotNull(intl.firstOrNull { it.name == "国家地理 National Geographic" && it.sources.size >= 3 && it.sources.all { s -> s.engine == EngineType.EXO } })
        assertNotNull(intl.firstOrNull { it.name == "动物星球 Animal Planet" && it.sources.size >= 3 && it.sources.all { s -> s.engine == EngineType.EXO } })
        assertNotNull(intl.firstOrNull { it.name == "BBC Earth" && it.sources.size >= 4 && it.sources.all { s -> s.engine == EngineType.EXO } })
        assertNotNull(intl.firstOrNull { it.name == "BBC Lifestyle 家居园艺" && it.sources.size >= 3 && it.sources.all { s -> s.engine == EngineType.EXO } })
        assertNotNull(intl.firstOrNull { it.name == "BBC Lifestyle 美食生活" && it.sources.all { s -> s.engine == EngineType.EXO } })
        assertNotNull(intl.firstOrNull { it.name == "History Channel 历史频道" && it.sources.size >= 3 && it.sources.all { s -> s.engine == EngineType.EXO } })

        val knownDeadUrls = listOf(
            "live-hls-web-aje.getaj.net/AJE/index.m3u8",
            "euronews.alteox.app/hls/en_stream.m3u8",
            "cbsnews.akamaized.net/hls/live/2020607/cbsnlineup_8/master.m3u8",
            "152.32.229.52:5050/4gtv-live017/index.m3u8",
            "livestream.pbskids.org/out/v1/1e3d77b418ad4a819b3f4c80ac0373b5/est.m3u8",
            "@FRANCE24English/live",
            "@DreamWorksTV/live",
            "@PeacockKids/live",
            "@DreamWorksJR/live",
            "NgpfFUWr7Z0",
            "wRdG0h6Y6xo",
            "@MoonbugKids/",
            "61.221.215.25:8800/hls/9/index.m3u8",
            "edge02.cdn.omxx.net/live/en/us/unit/cartoon_network/index.m3u8",
            "edge02.cdn.omxx.net/live/en/us/unit/disney_channel/index.m3u8"
        )
        (news + kids).forEach { ch ->
            ch.sources.forEach { src ->
                knownDeadUrls.forEach { dead ->
                    assertFalse("Dead URL still present in ${ch.name}: ${src.url}", src.url.contains(dead, ignoreCase = true))
                }
            }
        }

        val ytUrls = listOf(
            "https://www.youtube.com/@DreamworksTVWorld/live",
            "https://www.youtube-nocookie.com/embed/abc",
            "https://youtu.be/abc123"
        )
        ytUrls.forEach { url ->
            val matched = repo.findMatchingScripts(url)
            assertTrue("Missing YouTube script for $url", matched.isNotEmpty())
            val code = matched.first().jsCode
            assertTrue("Script for $url missing live-chat drop", code.contains("dropChatFrames"))
            assertTrue("Script for $url missing ad fast-skip", code.contains("skipOrAccelerateAd"))
            assertTrue("Script for $url missing smooth quality cap", code.contains("applySmoothQuality"))
            assertTrue("Script for $url missing live-edge sync", code.contains("jumpLiveEdgeIfLagging"))
            assertTrue("Script for $url missing stall failover", code.contains("onPlaybackStalled"))
            assertTrue("Script for $url missing currentVideoEndpoint parser", code.contains("currentVideoEndpoint"))
            assertTrue("Script for $url missing embed-disabled error detection", code.contains("error 153"))
        }
    }

    @Test
    fun `syncSubscriptions merges latest remote playlist without wiping built-in default m3u channels`() = runBlocking(Dispatchers.IO) {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val payload = """
            #EXTM3U
            #EXTINF:-1 group-title="国际频道",Remote Fresh Test
            https://example.com/fresh.m3u8
        """.trimIndent().toByteArray(Charsets.UTF_8)
        server.createContext("/live.m3u") { ex ->
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        server.start()
        try {
            val port = server.address.port
            val context = ApplicationProvider.getApplicationContext<Context>()
            val repo = Repository.getInstance(context)
            repo.resetToDefaults()

            val res = repo.syncSubscriptions(listOf("http://127.0.0.1:$port/live.m3u"))
            assertTrue("Expected sync success, got: ${res.errorMessage}", res.success)

            val channels = repo.getChannelsSnapshot()
            assertTrue(channels.any { it.name == "Remote Fresh Test" })
            assertTrue(channels.any { it.name == "Discovery 探索频道" })
            assertTrue(channels.any { it.name == "国家地理 National Geographic" })
            assertTrue(channels.any { it.name == "动物星球 Animal Planet" })
            assertTrue(channels.any { it.name == "BBC Earth" })
            assertTrue(channels.any { it.name == "BBC Lifestyle 家居园艺" })
            assertTrue(channels.any { it.name == "History Channel 历史频道" })
            assertTrue(channels.any { it.name == "BBC News 国际" && it.sources.any { s -> s.engine == EngineType.EXO } && it.sources.any { s -> s.engine == EngineType.WEB } })
            assertTrue(channels.any { it.name == "PBS Kids" && it.sources.size >= 3 })
            assertTrue(channels.any { it.name == "RTHK 31（高清直连）" })
            assertTrue(channels.any { it.name == "河北4K" })
            assertEquals(80, channels.count { it.group == Repository.OFFICIAL_WEB_GROUP })
            assertEquals(channels.map { it.name }.distinct().size, channels.size)
            assertTrue(channels.filter { it.group != Repository.GROUP_NEWS }.all { ch -> ch.sources.map { it.engine }.distinct().size == 1 })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `previewMixedPlaylist and parseMixedPlaylist support bare YouTube URLs and share text`() {
        val raw = """
            推荐频道 https://youtu.be/gCNeDWCI0vo?si=abc
            https://www.youtube.com/@TVBSNEWS01/live
        """.trimIndent()

        val preview = Repository.previewMixedPlaylist(raw, Repository.GROUP_CUSTOM)
        assertEquals("YouTube 直播源", preview.formatLabel)
        assertEquals(2, preview.channelCount)
        assertTrue(preview.groups.contains(Repository.GROUP_YOUTUBE))

        val parsed = Repository.parseMixedPlaylist(raw, Repository.GROUP_CUSTOM)
        assertEquals(2, parsed.size)
        assertTrue(parsed.all { it.group == Repository.GROUP_YOUTUBE })
        assertTrue(parsed.all { it.sources.all { s -> s.engine == EngineType.WEB } })
        assertTrue(parsed.any { it.sources.first().url == "https://www.youtube.com/watch?v=gCNeDWCI0vo" })
        assertTrue(parsed.any { it.sources.first().url == "https://www.youtube.com/@TVBSNEWS01/live" })
    }

    @Test
    fun `built-in channel and source deletions persist across restart and restoreBuiltinSources recovers them cleanly`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val instanceField = Repository::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val initializedField = Repository::class.java.getDeclaredField("initialized").apply { isAccessible = true }
        instanceField.set(null, null)

        val repo = Repository.getInstance(context)
        repo.resetToDefaults()

        val customChannel = com.example.model.Channel(
            id = "user_keep_custom_1",
            name = "我的保留自定义台",
            group = Repository.GROUP_CUSTOM,
            sources = mutableListOf(com.example.model.StreamSource("https://custom.example.com/keep.m3u8", EngineType.EXO, label = "线路1")),
            sourceType = SourceType.CUSTOM
        )
        repo.addOrUpdateCustomChannel(customChannel)
        repo.toggleFavoriteChannel(customChannel.id)

        val allBefore = repo.getChannelsSnapshot()
        val builtinToDelete = allBefore.first { it.group == Repository.OFFICIAL_WEB_GROUP }
        val multiSourceBuiltin = allBefore.first { it.id != builtinToDelete.id && it.sources.size >= 2 }
        val removedSrcUrl = multiSourceBuiltin.sources.first().url
        val initialBuiltinTotal = allBefore.size
        val initialMultiSourceCount = multiSourceBuiltin.sources.size

        // Delete one built-in channel and one built-in source line
        assertTrue(repo.removeChannel(builtinToDelete.id))
        val (srcRemoved, chRemoved) = repo.removeChannelSource(multiSourceBuiltin.id, 0)
        assertTrue(srcRemoved)
        assertFalse(chRemoved)

        val (dismissedCh, dismissedSrc) = repo.getDismissedBuiltinCounts()
        assertTrue(dismissedCh >= 1)
        assertEquals(1, dismissedSrc)

        // Simulate cold restart on the same app filesDir by clearing initialized flag and singleton
        initializedField.setBoolean(repo, false)
        instanceField.set(null, null)

        val restarted = Repository.getInstance(context)
        val afterRestart = restarted.getChannelsSnapshot()
        assertFalse("Deleted built-in channel must stay deleted after restart", afterRestart.any { it.id == builtinToDelete.id })
        val restartedMulti = afterRestart.firstOrNull { it.id == multiSourceBuiltin.id }
        assertNotNull(restartedMulti)
        assertFalse("Deleted built-in source line must stay deleted after restart", restartedMulti!!.sources.any { it.url == removedSrcUrl })
        assertEquals(initialMultiSourceCount - 1, restartedMulti.sources.size)

        // One-tap restore built-in sources must recover deleted built-ins AND keep custom channel & favorite
        val restoreRes = restarted.restoreBuiltinSources()
        assertTrue(restoreRes.restoredChannels >= 1)
        assertTrue(restoreRes.restoredSources >= 1)

        val afterRestore = restarted.getChannelsSnapshot()
        assertEquals(initialBuiltinTotal, afterRestore.size)
        assertTrue(afterRestore.any { it.id == builtinToDelete.id })
        assertTrue(afterRestore.first { it.id == multiSourceBuiltin.id }.sources.any { it.url == removedSrcUrl })
        assertTrue("User custom channel must be preserved", afterRestore.any { it.id == customChannel.id })
        assertTrue("User favorite must be preserved", customChannel.id in restarted.getFavoriteChannelIdsSnapshot())
        assertEquals(0 to 0, restarted.getDismissedBuiltinCounts())
    }

    @Test
    fun `built-in channels keep at most one official YouTube source while legacy duplicates collapse and user imports stay exempt`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val instanceField = Repository::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val initializedField = Repository::class.java.getDeclaredField("initialized").apply { isAccessible = true }
        instanceField.set(null, null)

        val repo = Repository.getInstance(context)
        repo.resetToDefaults()

        // 1) Cold-start invariant: every built-in channel has at most 1 canonical official YouTube URL
        repo.getChannelsSnapshot().forEach { ch ->
            val ytSources = ch.sources.filter { com.example.player.YouTubeStreamResolver.isYouTubeUrl(it.url) }
            assertTrue(
                "Built-in channel ${ch.name} has ${ytSources.size} YouTube lines: ${ytSources.map { it.url }}",
                ytSources.size <= 1
            )
            ytSources.forEach { src ->
                assertTrue(
                    "Built-in channel ${ch.name} should use canonical @handle/streams, got ${src.url}",
                    src.url.contains("youtube.com/@") && src.url.endsWith("/streams")
                )
            }
        }

        // 2) Legacy upgrade migration: persisted channels.json with 3-5 YouTube lines collapses cleanly
        //    while user-imported YouTube channels remain strictly exempt.
        val legacyTvbs = com.example.model.Channel(
            id = "custom_legacy_tvbs",
            name = "TVBS 新闻台 (24H)",
            group = Repository.OFFICIAL_WEB_GROUP,
            sources = mutableListOf(
                com.example.model.StreamSource("https://www.youtube.com/watch?v=2mCSYvcfhtc", EngineType.WEB, label = "线路1"),
                com.example.model.StreamSource("https://www.youtube.com/watch?v=m_dhMSvUCIc", EngineType.WEB, label = "线路2"),
                com.example.model.StreamSource("https://www.youtube.com/@TVBSNEWS01/streams", EngineType.WEB, label = "线路3"),
                com.example.model.StreamSource("https://news.tvbs.com.tw/live/news4k", EngineType.WEB, label = "线路4")
            ),
            sourceType = SourceType.CUSTOM
        )
        val legacyBabyBus = com.example.model.Channel(
            id = "custom_legacy_babybus",
            name = "宝宝巴士 BabyBus",
            group = Repository.GROUP_KIDS,
            sources = mutableListOf(
                com.example.model.StreamSource("https://www.youtube.com/watch?v=Y94z3s1peU8", EngineType.WEB, label = "线路1"),
                com.example.model.StreamSource("https://www.youtube.com/@BabyBusTC/streams", EngineType.WEB, label = "线路2"),
                com.example.model.StreamSource("https://www.youtube.com/@babybus/streams", EngineType.WEB, label = "线路3")
            ),
            sourceType = SourceType.CUSTOM
        )
        val legacyMergedBbc = com.example.model.Channel(
            id = "custom_legacy_bbc",
            name = "BBC News 国际",
            group = Repository.GROUP_NEWS,
            sources = mutableListOf(
                com.example.model.StreamSource("https://example.com/bbc.m3u8", EngineType.EXO, label = "线路1"),
                com.example.model.StreamSource("https://www.youtube.com/watch?v=-NabWfv-VdA", EngineType.WEB, label = "线路2"),
                com.example.model.StreamSource("https://www.youtube.com/@BBCNews/live", EngineType.WEB, label = "线路3"),
                com.example.model.StreamSource("https://www.youtube.com/@BBCNews/streams", EngineType.WEB, label = "线路4")
            ),
            sourceType = SourceType.CUSTOM
        )
        val userImportedYtGroup = com.example.model.Channel(
            id = "custom_user_yt_group",
            name = "我的YouTube合集",
            group = Repository.GROUP_YOUTUBE,
            sources = mutableListOf(
                com.example.model.StreamSource("https://www.youtube.com/watch?v=aaa111bbb22", EngineType.WEB, label = "线路1"),
                com.example.model.StreamSource("https://www.youtube.com/@SomeCreator/videos", EngineType.WEB, label = "线路2")
            ),
            sourceType = SourceType.CUSTOM
        )
        val userImportedCustom = com.example.model.Channel(
            id = "custom_user_multi_yt",
            name = "用户自导入频道",
            group = Repository.GROUP_CUSTOM,
            sources = mutableListOf(
                com.example.model.StreamSource("https://www.youtube.com/watch?v=ccc333ddd44", EngineType.WEB, label = "线路1"),
                com.example.model.StreamSource("https://www.youtube.com/watch?v=eee555fff66", EngineType.WEB, label = "线路2")
            ),
            sourceType = SourceType.CUSTOM
        )

        try {
            java.io.File(context.filesDir, "channels.json").writeText(
                com.example.data.local.JsonCodec.json.encodeToString(
                    kotlinx.serialization.builtins.ListSerializer(com.example.model.Channel.serializer()),
                    listOf(legacyTvbs, legacyBabyBus, legacyMergedBbc, userImportedYtGroup, userImportedCustom)
                )
            )
            initializedField.setBoolean(repo, false)
            repo.initialize()

            val migrated = repo.getChannelsSnapshot()
            val tvbs = migrated.first { it.name == "TVBS 新闻台 (24H)" }
            assertEquals(
                listOf("https://www.youtube.com/@TVBSNEWS01/streams", "https://news.tvbs.com.tw/live/news4k"),
                tvbs.sources.map { it.url }
            )

            val babyBus = migrated.first { it.name == "宝宝巴士 BabyBus" }
            assertEquals(listOf("https://www.youtube.com/@BabyBusTC/streams"), babyBus.sources.map { it.url })

            val bbc = migrated.first { it.name == "BBC News 国际" }
            assertEquals(1, bbc.sources.count { com.example.player.YouTubeStreamResolver.isYouTubeUrl(it.url) })
            assertTrue(bbc.sources.any { it.url == "https://www.youtube.com/@BBCNews/streams" })
            assertEquals(EngineType.EXO, bbc.sources.first().engine)

            val keptYtGroup = migrated.first { it.id == "custom_user_yt_group" }
            assertEquals(2, keptYtGroup.sources.size)

            val keptCustom = migrated.first { it.id == "custom_user_multi_yt" }
            assertEquals(2, keptCustom.sources.size)
        } finally {
            repo.resetToDefaults()
            instanceField.set(null, null)
        }
    }

    @Test
    fun `parseMixedPlaylist preserves multiple bare YouTube author tabs and playlists without title collision`() {
        val raw = """
            https://www.youtube.com/@bbc/videos
            https://www.youtube.com/@bbc/playlists
            https://www.youtube.com/playlist?list=PL1111111111
            https://www.youtube.com/playlist?list=PL2222222222
        """.trimIndent()

        val parsed = Repository.parseMixedPlaylist(raw, Repository.GROUP_CUSTOM)
        assertEquals(4, parsed.size)
        val urls = parsed.map { it.sources.first().url }.toSet()
        assertEquals(4, urls.size)
        assertTrue(urls.contains("https://www.youtube.com/@bbc/videos"))
        assertTrue(urls.contains("https://www.youtube.com/@bbc/playlists"))
        assertTrue(urls.contains("https://www.youtube.com/playlist?list=PL1111111111"))
        assertTrue(urls.contains("https://www.youtube.com/playlist?list=PL2222222222"))
    }

    @Test
    fun `addOrUpdateCustomChannel keeps distinct yt_ channels even when they share the same fallback title`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val instanceField = Repository::class.java.getDeclaredField("instance").apply { isAccessible = true }
        instanceField.set(null, null)
        val repo = Repository.getInstance(context)
        repo.resetToDefaults()
        try {
            val url1 = "https://www.youtube.com/playlist?list=PLAAAAAAAAAA"
            val url2 = "https://www.youtube.com/playlist?list=PLBBBBBBBBBB"
            val ch1 = com.example.model.Channel(
                id = "yt_${Integer.toHexString(url1.hashCode())}",
                name = "YouTube 直播",
                group = Repository.GROUP_YOUTUBE,
                sources = mutableListOf(com.example.model.StreamSource(url1, EngineType.WEB, label = "YouTube")),
                sourceType = SourceType.CUSTOM
            )
            val ch2 = com.example.model.Channel(
                id = "yt_${Integer.toHexString(url2.hashCode())}",
                name = "YouTube 直播",
                group = Repository.GROUP_YOUTUBE,
                sources = mutableListOf(com.example.model.StreamSource(url2, EngineType.WEB, label = "YouTube")),
                sourceType = SourceType.CUSTOM
            )
            repo.addOrUpdateCustomChannel(ch1)
            repo.addOrUpdateCustomChannel(ch2)

            val saved = repo.getChannelsSnapshot().filter { it.id == ch1.id || it.id == ch2.id }
            assertEquals(2, saved.size)
            assertEquals(setOf(url1, url2), saved.map { it.sources.first().url }.toSet())
        } finally {
            repo.resetToDefaults()
            instanceField.set(null, null)
        }
    }

    @Test
    fun `corrupt proto config recovers via ReplaceFileCorruptionHandler and Repository forceRetry emits channels`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val corruptFile = java.io.File(context.cacheDir, "corrupt_tiviauto_config_test.pb").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0x7F, 0x12, 0x34, 0x00, 0x80.toByte()))
        }
        try {
            var replaced = false
            val store = androidx.datastore.core.DataStoreFactory.create(
                serializer = com.example.data.local.AppConfigProtoSerializer,
                corruptionHandler = androidx.datastore.core.handlers.ReplaceFileCorruptionHandler {
                    replaced = true
                    com.example.data.local.AppConfigProto(hasStoredConfig = false)
                },
                produceFile = { corruptFile }
            )
            val recovered = store.data.first()
            assertTrue("Expected ReplaceFileCorruptionHandler to run on corrupt bytes", replaced)
            assertFalse(recovered.hasStoredConfig)

            val repo = Repository.getInstance(context)
            repo.initialize(forceRetry = true)
            assertTrue("Expected Repository.channels to be non-empty after forceRetry", repo.channels.value.isNotEmpty())
        } finally {
            corruptFile.delete()
        }
    }
}
