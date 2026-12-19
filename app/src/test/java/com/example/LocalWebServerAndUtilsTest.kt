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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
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
                    val html = res.body?.string().orEmpty()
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
                    assertTrue(res.body?.string().orEmpty().contains("\"ok\":true"))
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
                    assertTrue(res.body?.string().orEmpty().contains("\"format\":\"tvauto\""))
                }

                // GET /api/export/txt
                client.newCall(Request.Builder().url("$baseUrl/api/export/txt").get().build()).execute().use { res ->
                    assertEquals(200, res.code)
                    val disposition = res.header("Content-Disposition").orEmpty()
                    assertTrue(disposition.contains("attachment; filename=\"tiviauto_channels_"))
                    assertTrue(res.body?.string().orEmpty().contains("\"湖南卫视测试\",\"https://mgtv.com\";"))
                }

                // GET /api/export/m3u
                client.newCall(Request.Builder().url("$baseUrl/api/export/m3u").get().build()).execute().use { res ->
                    assertEquals(200, res.code)
                    val disposition = res.header("Content-Disposition").orEmpty()
                    assertTrue(disposition.contains(".m3u\""))
                    assertTrue(res.body?.string().orEmpty().startsWith("#EXTM3U"))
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
}
