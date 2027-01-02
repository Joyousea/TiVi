package com.example

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.data.Repository
import com.example.server.LocalWebServer
import com.example.utils.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalWebServerAndUtilsTest {

    @Test
    fun `qr bitmap generation creates valid non-empty bitmap`() {
        val bmp = NetworkUtils.generateQrCodeBitmap("http://192.168.1.100:8080", 256)
        assertNotNull(bmp)
        assertEquals(256, bmp!!.width)
        assertEquals(256, bmp.height)
    }

    @Test
    fun `localWebServer serves html, handles utf8 post, import export, and remote commands`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        runBlocking(Dispatchers.IO) {
            repo.resetToDefaults()
        }

        val remoteEvents = mutableListOf<String>()
        val server = LocalWebServer.startAvailable(
            context = context,
            repository = repo,
            remoteListener = object : LocalWebServer.RemoteControlListener {
                override fun onRemoteUp() { remoteEvents.add("UP") }
                override fun onRemoteDown() { remoteEvents.add("DOWN") }
                override fun onRemoteNextSource() { remoteEvents.add("NEXT_SOURCE") }
                override fun onRemoteToggleRawMode() { remoteEvents.add("RAW_MODE") }
                override fun onRemoteReload() { remoteEvents.add("RELOAD") }
                override fun onRemotePlayChannel(channelId: String) { remoteEvents.add("PLAY:$channelId") }
            },
            preferredPort = 18080
        )

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        try {
            val baseUrl = "http://127.0.0.1:${server.boundPort}"

            runBlocking(Dispatchers.IO) {
                // GET /
                client.newCall(Request.Builder().url("$baseUrl/").get().build()).execute().use { res ->
                    assertEquals(200, res.code)
                    val html = res.body.string().orEmpty()
                    assertTrue(html.contains("TiviAuto Pro 控制台"))
                }

                // POST /api/channels (UTF-8 without explicit charset in Content-Type)
                val channelJson = """
                    {
                      "action": "upsert",
                      "channel": {
                        "name": "中文测试高清台",
                        "group": "测试分组",
                        "sources": [
                          { "url": "https://example.com/live.m3u8", "engine": "EXO", "userAgent": "CustomUA", "referer": "https://ref.test" }
                        ]
                      }
                    }
                """.trimIndent()
                client.newCall(
                    Request.Builder()
                        .url("$baseUrl/api/channels")
                        .post(channelJson.toRequestBody("application/json".toMediaType()))
                        .build()
                ).execute().use { res ->
                    assertEquals(200, res.code)
                    assertTrue(res.body.string().orEmpty().contains("\"ok\":true"))
                }

                val channels = repo.getChannelsSnapshot()
                assertTrue(channels.any { it.name == "中文测试高清台" && it.sources.first().userAgent == "CustomUA" })

                // POST /api/import (TVAuto format)
                val tvAutoImport = "\"湖南卫视测试\",\"https://mgtv.com\";"
                client.newCall(
                    Request.Builder()
                        .url("$baseUrl/api/import")
                        .post(tvAutoImport.toRequestBody("text/plain".toMediaType()))
                        .build()
                ).execute().use { res ->
                    assertEquals(200, res.code)
                    assertTrue(res.body.string().orEmpty().contains("\"format\":\"tvauto\""))
                }

                // GET /api/export/txt
                client.newCall(Request.Builder().url("$baseUrl/api/export/txt").get().build()).execute().use { res ->
                    assertEquals(200, res.code)
                    val disposition = res.header("Content-Disposition").orEmpty()
                    assertTrue(disposition.contains("attachment; filename=\"tiviauto_channels_"))
                    assertTrue(res.body.string().orEmpty().contains("\"湖南卫视测试\",\"https://mgtv.com\";"))
                }

                // GET /api/export/m3u
                client.newCall(Request.Builder().url("$baseUrl/api/export/m3u").get().build()).execute().use { res ->
                    assertEquals(200, res.code)
                    val disposition = res.header("Content-Disposition").orEmpty()
                    assertTrue(disposition.contains(".m3u\""))
                    assertTrue(res.body.string().orEmpty().startsWith("#EXTM3U"))
                }

                // POST /api/remote
                client.newCall(
                    Request.Builder()
                        .url("$baseUrl/api/remote")
                        .post("""{"command":"NEXT_SOURCE"}""".toRequestBody("application/json".toMediaType()))
                        .build()
                ).execute().use { res ->
                    assertEquals(200, res.code)
                }
            }

            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("NEXT_SOURCE"), remoteEvents)
        } finally {
            client.connectionPool.evictAll()
            server.stop()
        }
    }

    @Test
    fun `upgraded scan manage endpoints support status, favorites, batch delete, backup, and remote controls`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        runBlocking(Dispatchers.IO) {
            repo.resetToDefaults()
        }

        val remoteEvents = mutableListOf<String>()
        val server = LocalWebServer.startAvailable(
            context = context,
            repository = repo,
            remoteListener = object : LocalWebServer.RemoteControlListener {
                override fun onRemoteUp() = Unit
                override fun onRemoteDown() = Unit
                override fun onRemoteNextSource() = Unit
                override fun onRemoteToggleRawMode() = Unit
                override fun onRemoteReload() = Unit
                override fun onRemotePlayChannel(channelId: String) = Unit
                override fun getStatusSnapshot() = LocalWebServer.PlayerStatusSnapshot(
                    channelName = "CCTV-1 综合",
                    channelNumber = 1,
                    totalChannels = 5,
                    sourceHealth = "极速 420ms",
                    engineType = "EXO",
                    quality = "1080p",
                    volumePercent = 66
                )
                override fun getSourceHealthLabel(url: String): String = "极速"
                override fun onRemoteSetVolume(percent: Int) { remoteEvents.add("VOL:$percent") }
                override fun onRemoteSetSleepTimer(minutes: Int) { remoteEvents.add("SLEEP:$minutes") }
                override fun onRemoteTogglePlayPause() { remoteEvents.add("PLAY_PAUSE") }
            },
            preferredPort = 18120
        )

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        try {
            val baseUrl = "http://127.0.0.1:${server.boundPort}"
            runBlocking(Dispatchers.IO) {
                // GET /api/status
                client.newCall(Request.Builder().url("$baseUrl/api/status").get().build()).execute().use { res ->
                    assertEquals(200, res.code)
                    assertEquals("nosniff", res.header("X-Content-Type-Options"))
                    val body = res.body.string().orEmpty()
                    assertTrue(body.contains("\"channelName\":\"CCTV-1 综合\""))
                    assertTrue(body.contains("\"volumePercent\":66"))
                }

                // Reject non-http scheme on /api/import/url
                client.newCall(
                    Request.Builder()
                        .url("$baseUrl/api/import/url")
                        .post("""{"url":"file:///etc/passwd"}""".toRequestBody("application/json".toMediaType()))
                        .build()
                ).execute().use { res ->
                    assertEquals(400, res.code)
                }

                // Create two custom channels and batch delete them
                for (name in listOf("批量测试A", "批量测试B")) {
                    client.newCall(
                        Request.Builder()
                            .url("$baseUrl/api/channels")
                            .post("""{"action":"upsert","channel":{"name":"$name","group":"测试","sources":[{"url":"https://example.com/$name.m3u8","engine":"EXO"}]}}""".toRequestBody("application/json".toMediaType()))
                            .build()
                    ).execute().use { res -> assertEquals(200, res.code) }
                }
                val added = repo.getChannelsSnapshot().filter { it.name.startsWith("批量测试") }
                assertEquals(2, added.size)

                // Toggle favorite
                val firstId = added.first().id
                client.newCall(
                    Request.Builder()
                        .url("$baseUrl/api/favorites")
                        .post("""{"channelId":"$firstId"}""".toRequestBody("application/json".toMediaType()))
                        .build()
                ).execute().use { res ->
                    assertEquals(200, res.code)
                    assertTrue(res.body.string().orEmpty().contains("\"isFavorite\":true"))
                }

                // Export JSON backup
                client.newCall(Request.Builder().url("$baseUrl/api/export/json").get().build()).execute().use { res ->
                    assertEquals(200, res.code)
                    val body = res.body.string().orEmpty()
                    assertTrue(body.contains("tiviauto-backup-v1"))
                    assertTrue(body.contains("批量测试A"))
                }

                // Batch delete
                val idsJson = added.joinToString(",") { "\"${it.id}\"" }
                client.newCall(
                    Request.Builder()
                        .url("$baseUrl/api/channels")
                        .post("""{"action":"batch_delete","ids":[$idsJson]}""".toRequestBody("application/json".toMediaType()))
                        .build()
                ).execute().use { res ->
                    assertEquals(200, res.code)
                    assertTrue(res.body.string().orEmpty().contains("\"deletedCount\":2"))
                }

                // Extended remote commands
                for (json in listOf(
                    """{"command":"SET_VOLUME","value":45}""",
                    """{"command":"SET_SLEEP","value":30}""",
                    """{"command":"PLAY_PAUSE"}"""
                )) {
                    client.newCall(
                        Request.Builder()
                            .url("$baseUrl/api/remote")
                            .post(json.toRequestBody("application/json".toMediaType()))
                            .build()
                    ).execute().use { res -> assertEquals(200, res.code) }
                }
            }

            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("VOL:45", "SLEEP:30", "PLAY_PAUSE"), remoteEvents)
        } finally {
            client.connectionPool.evictAll()
            server.stop()
        }
    }

    @Test
    fun `cast endpoint handles share text extraction, custom headers, favorite save, and validation`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        runBlocking(Dispatchers.IO) {
            repo.resetToDefaults()
        }

        val receivedCasts = mutableListOf<Pair<com.example.model.Channel, Boolean>>()
        val server = LocalWebServer.startAvailable(
            context = context,
            repository = repo,
            remoteListener = object : LocalWebServer.RemoteControlListener {
                override fun onRemoteUp() = Unit
                override fun onRemoteDown() = Unit
                override fun onRemoteNextSource() = Unit
                override fun onRemoteToggleRawMode() = Unit
                override fun onRemoteReload() = Unit
                override fun onRemotePlayChannel(channelId: String) = Unit
                override fun onRemoteCast(channel: com.example.model.Channel, savedToFavorites: Boolean) {
                    receivedCasts.add(channel to savedToFavorites)
                }
            },
            preferredPort = 18150
        )

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        try {
            val baseUrl = "http://127.0.0.1:${server.boundPort}"
            val initialCount = runBlocking(Dispatchers.IO) { repo.getChannelsSnapshot().size }

            runBlocking(Dispatchers.IO) {
                // 1. Temporary cast from noisy WeChat/YouTube share text
                client.newCall(
                    Request.Builder()
                        .url("$baseUrl/api/cast")
                        .post("""{"url":"我正在看直播 https://www.youtube.com/live/abc123 快来一起看！","saveFavorite":false}""".toRequestBody("application/json".toMediaType()))
                        .build()
                ).execute().use { res ->
                    assertEquals(200, res.code)
                    val body = res.body.string().orEmpty()
                    assertTrue(body.contains("\"mode\":\"temporary\""))
                    assertTrue(body.contains("https://www.youtube.com/live/abc123"))
                }
                assertEquals(initialCount, repo.getChannelsSnapshot().size)

                // 2. Favorite cast with custom User-Agent & Referer (with CR/LF stripped)
                client.newCall(
                    Request.Builder()
                        .url("$baseUrl/api/cast")
                        .post("""{"url":"https://live.example.com/stream.m3u8","name":"测试投屏台","saveFavorite":true,"userAgent":"CustomUA/1.0\r\nEvil:1","referer":"https://origin.example.com/"}""".toRequestBody("application/json".toMediaType()))
                        .build()
                ).execute().use { res ->
                    assertEquals(200, res.code)
                    val body = res.body.string().orEmpty()
                    assertTrue(body.contains("\"mode\":\"saved_favorite\""))
                    assertTrue(body.contains("\"engine\":\"EXO\""))
                    assertTrue(body.contains("\"hasCustomHeaders\":true"))
                }

                val saved = repo.getChannelsSnapshot().firstOrNull { it.name == "测试投屏台" }
                assertNotNull(saved)
                assertEquals("CustomUA/1.0Evil:1", saved!!.sources.first().userAgent)
                assertEquals("https://origin.example.com/", saved.sources.first().referer)
                assertTrue(saved.id in repo.getFavoriteChannelIdsSnapshot())

                // 3. Reject javascript: URL and non-http Referer
                client.newCall(
                    Request.Builder()
                        .url("$baseUrl/api/cast")
                        .post("""{"url":"javascript:alert(1)"}""".toRequestBody("application/json".toMediaType()))
                        .build()
                ).execute().use { res -> assertEquals(400, res.code) }

                client.newCall(
                    Request.Builder()
                        .url("$baseUrl/api/cast")
                        .post("""{"url":"https://live.example.com/a.m3u8","referer":"javascript:alert(1)"}""".toRequestBody("application/json".toMediaType()))
                        .build()
                ).execute().use { res -> assertEquals(400, res.code) }
            }

            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, receivedCasts.size)
            assertEquals(false, receivedCasts[0].second)
            assertEquals(true, receivedCasts[1].second)
        } finally {
            client.connectionPool.evictAll()
            server.stop()
        }
    }

    @Test
    fun `web server supports delete_source and restore-builtin endpoints with dismissed counts`() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        repo.resetToDefaults()

        val server = LocalWebServer.startAvailable(
            context = context,
            repository = repo,
            remoteListener = object : LocalWebServer.RemoteControlListener {
                override fun onRemoteUp() = Unit
                override fun onRemoteDown() = Unit
                override fun onRemoteNextSource() = Unit
                override fun onRemoteToggleRawMode() = Unit
                override fun onRemoteReload() = Unit
                override fun onRemotePlayChannel(channelId: String) = Unit
            },
            preferredPort = 18151
        )
        val baseUrl = "http://127.0.0.1:${server.boundPort}"
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        try {
            val all = repo.getChannelsSnapshot()
            val single = all.first { it.group == Repository.OFFICIAL_WEB_GROUP }
            val multi = all.first { it.id != single.id && it.sources.size >= 2 }

            // Delete a built-in channel via POST /api/channels
            client.newCall(
                Request.Builder()
                    .url("$baseUrl/api/channels")
                    .post("""{"action":"delete","id":"${single.id}"}""".toRequestBody("application/json".toMediaType()))
                    .build()
            ).execute().use { res ->
                assertEquals(200, res.code)
                assertTrue(res.body.string().orEmpty().contains("\"ok\":true"))
            }

            // Delete a single source line via POST /api/channels action=delete_source
            client.newCall(
                Request.Builder()
                    .url("$baseUrl/api/channels")
                    .post("""{"action":"delete_source","id":"${multi.id}","sourceIndex":0}""".toRequestBody("application/json".toMediaType()))
                    .build()
            ).execute().use { res ->
                assertEquals(200, res.code)
                val body = res.body.string().orEmpty()
                assertTrue(body.contains("\"ok\":true"))
                assertTrue(body.contains("\"channelRemoved\":false"))
            }

            // Verify /api/status reports dismissed counts
            client.newCall(Request.Builder().url("$baseUrl/api/status").build()).execute().use { res ->
                assertEquals(200, res.code)
                val body = res.body.string().orEmpty()
                assertTrue(body.contains("\"dismissedBuiltinChannels\":1"))
                assertTrue(body.contains("\"dismissedBuiltinSources\":1"))
            }

            // One-tap restore built-in sources
            client.newCall(
                Request.Builder()
                    .url("$baseUrl/api/system/restore-builtin")
                    .post("""{"syncRemote":false}""".toRequestBody("application/json".toMediaType()))
                    .build()
            ).execute().use { res ->
                assertEquals(200, res.code)
                val body = res.body.string().orEmpty()
                assertTrue(body.contains("\"ok\":true"))
                assertTrue(body.contains("\"restoredChannels\":1"))
            }

            assertEquals(0 to 0, repo.getDismissedBuiltinCounts())
            assertEquals(all.size, repo.getChannelsSnapshot().size)
        } finally {
            client.connectionPool.evictAll()
            server.stop()
        }
    }

    @Test
    fun `remote endpoint supports enhanced dpad, recall, favorite, overlays, volume steppers, and numeric jump`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        val events = mutableListOf<String>()

        val server = LocalWebServer.startAvailable(
            context = context,
            repository = repo,
            remoteListener = object : LocalWebServer.RemoteControlListener {
                override fun onRemoteUp() = Unit
                override fun onRemoteDown() = Unit
                override fun onRemoteNextSource() = Unit
                override fun onRemoteToggleRawMode() = Unit
                override fun onRemoteReload() = Unit
                override fun onRemotePlayChannel(channelId: String) = Unit
                override fun onRemoteLastChannel() { events.add("LAST_CHANNEL") }
                override fun onRemoteFavoriteCurrent() { events.add("FAV_CURRENT") }
                override fun onRemoteToggleDrawer() { events.add("TOGGLE_DRAWER") }
                override fun onRemoteOpenSources() { events.add("OPEN_SOURCES") }
                override fun onRemoteToggleManage() { events.add("TOGGLE_MANAGE") }
                override fun onRemoteAdjustVolume(deltaStep: Int) { events.add("VOL:$deltaStep") }
                override fun onRemoteJumpNumber(channelNumber: Int) { events.add("JUMP:$channelNumber") }
                override fun onRemoteKey(keyName: String) { events.add("KEY:$keyName") }
            },
            preferredPort = 18155
        )
        val baseUrl = "http://127.0.0.1:${server.boundPort}"
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        try {
            runBlocking(Dispatchers.IO) {
                for (payload in listOf(
                    """{"command":"LAST_CHANNEL"}""",
                    """{"command":"FAV_CURRENT"}""",
                    """{"command":"TOGGLE_DRAWER"}""",
                    """{"command":"OPEN_SOURCES"}""",
                    """{"command":"TOGGLE_MANAGE"}""",
                    """{"command":"VOL_UP","value":2}""",
                    """{"command":"VOL_DOWN"}""",
                    """{"command":"JUMP_NUMBER","value":12}""",
                    """{"command":"DPAD_LEFT"}""",
                    """{"command":"OK"}""",
                    """{"command":"BACK"}""",
                    """{"command":"MENU"}"""
                )) {
                    client.newCall(
                        Request.Builder()
                            .url("$baseUrl/api/remote")
                            .post(payload.toRequestBody("application/json".toMediaType()))
                            .build()
                    ).execute().use { res -> assertEquals(200, res.code) }
                }

                // Invalid jump number & unknown command rejected with 400
                for (bad in listOf(
                    """{"command":"JUMP_NUMBER","value":0}""",
                    """{"command":"JUMP_NUMBER"}""",
                    """{"command":"UNKNOWN_CMD"}"""
                )) {
                    client.newCall(
                        Request.Builder()
                            .url("$baseUrl/api/remote")
                            .post(bad.toRequestBody("application/json".toMediaType()))
                            .build()
                    ).execute().use { res -> assertEquals(400, res.code) }
                }
            }

            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                listOf(
                    "LAST_CHANNEL",
                    "FAV_CURRENT",
                    "TOGGLE_DRAWER",
                    "OPEN_SOURCES",
                    "TOGGLE_MANAGE",
                    "VOL:2",
                    "VOL:-1",
                    "JUMP:12",
                    "KEY:DPAD_LEFT",
                    "KEY:OK",
                    "KEY:BACK",
                    "KEY:MENU"
                ),
                events
            )
        } finally {
            client.connectionPool.evictAll()
            server.stop()
        }
    }

    @Test
    fun `ktor cio websocket endpoint pushes initial status, answers ping, and executes remote commands`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        val events = mutableListOf<String>()
        val server = LocalWebServer.startAvailable(
            context = context,
            repository = repo,
            remoteListener = object : LocalWebServer.RemoteControlListener {
                override fun onRemoteUp() { events.add("UP") }
                override fun onRemoteDown() = Unit
                override fun onRemoteNextSource() = Unit
                override fun onRemoteToggleRawMode() = Unit
                override fun onRemoteReload() = Unit
                override fun onRemotePlayChannel(channelId: String) = Unit
                override fun getStatusSnapshot() = LocalWebServer.PlayerStatusSnapshot(
                    channelName = "WS 实时测试台",
                    channelNumber = 7,
                    engineType = "EXO"
                )
            },
            preferredPort = 18160
        )

        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        val statusLatch = CountDownLatch(1)
        val pongLatch = CountDownLatch(1)
        val ackLatch = CountDownLatch(1)
        val messages = mutableListOf<String>()

        try {
            val wsRequest = Request.Builder()
                .url("ws://127.0.0.1:${server.boundPort}/ws")
                .build()

            val ws = client.newWebSocket(wsRequest, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send("""{"type":"ping","clientTs":12345}""")
                    webSocket.send("""{"type":"command","command":"UP"}""")
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    synchronized(messages) { messages.add(text) }
                    if (text.contains("\"type\":\"status\"") && text.contains("WS 实时测试台")) {
                        statusLatch.countDown()
                    }
                    if (text.contains("\"type\":\"pong\"") && text.contains("\"clientTs\":12345")) {
                        pongLatch.countDown()
                    }
                    if (text.contains("\"type\":\"ack\"") && text.contains("\"command\":\"UP\"") && text.contains("\"ok\":true")) {
                        ackLatch.countDown()
                    }
                }
            })

            assertTrue("Expected initial WS status push: $messages", statusLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Expected WS pong reply: $messages", pongLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Expected WS command ack: $messages", ackLatch.await(5, TimeUnit.SECONDS))
            assertTrue(messages.any { it.contains(LocalWebServer.SERVER_ENGINE_LABEL) })

            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("UP"), events)
            ws.close(1000, "done")
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            server.stop()
        }
    }
}
