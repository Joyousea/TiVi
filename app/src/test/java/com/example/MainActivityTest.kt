package com.example

import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.example.data.Repository
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.SourceType
import com.example.model.StreamSource
import com.example.ui.tv.OverlayMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MainActivityTest {

    private lateinit var controller: ActivityController<MainActivity>

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        runBlocking<Unit>(Dispatchers.IO) {
            repo.initialize()
            repo.updateConfig { it.copy(subscriptions = emptyList(), lastChannelId = "") }
            repo.addOrUpdateCustomChannel(
                Channel(
                    id = "test_ch1",
                    name = "测试央视一",
                    group = "测试分组",
                    sources = mutableListOf(
                        StreamSource(
                            url = "https://example.com/live/cctv1.m3u8",
                            engine = EngineType.EXO,
                            label = "线路1"
                        ),
                        StreamSource(
                            url = "https://cctv.com",
                            engine = EngineType.WEB,
                            label = "线路2"
                        )
                    ),
                    sourceType = SourceType.CUSTOM
                )
            )
            repo.addOrUpdateCustomChannel(
                Channel(
                    id = "test_ch2",
                    name = "测试江苏卫视",
                    group = "测试分组",
                    sources = mutableListOf(
                        StreamSource(
                            url = "https://jstv.com",
                            engine = EngineType.WEB,
                            label = "网页线路"
                        )
                    ),
                    sourceType = SourceType.CUSTOM
                )
            )
        }
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun launchActivity(): MainActivity {
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    @Test
    fun `four layer dispatchKeyEvent state machine transitions cleanly`() {
        val activity = launchActivity()

        assertEquals(OverlayMode.None, activity.uiState.value.overlay)
        assertFalse(activity.uiState.value.isRawMode)

        // 1. Layer 4 -> OK opens dual-column TV drawer
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(OverlayMode.Drawer, activity.uiState.value.overlay)

        // 2. Layer 2 -> BACK closes drawer
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(OverlayMode.None, activity.uiState.value.overlay)

        // 3. Layer 4 -> MENU opens Control Center
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(OverlayMode.ControlCenter, activity.uiState.value.overlay)

        // 4. Layer 1 -> BACK closes Control Center
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(OverlayMode.None, activity.uiState.value.overlay)

        // 5. Layer 4 -> Double DPAD_LEFT enters Raw Web Mode, BACK exits Raw Mode (Layer 3)
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.uiState.value.isRawMode)

        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(activity.uiState.value.isRawMode)

        // 6. Layer 4 -> Numeric key buffers digit and commits after 1.5s debounce
        var hudVisibleAfterCommit = false
        val logJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            activity.uiState.collect { st ->
                if (st.numericBuffer.isEmpty() && st.isHudVisible) {
                    hudVisibleAfterCommit = true
                }
            }
        }
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_2))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("2", activity.uiState.value.numericBuffer)
        assertFalse(activity.uiState.value.isHudVisible)
        hudVisibleAfterCommit = false

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1600, TimeUnit.MILLISECONDS)
        logJob.cancel()
        assertEquals("", activity.uiState.value.numericBuffer)
        assertTrue(hudVisibleAfterCommit || activity.uiState.value.isHudVisible)
        assertTrue(activity.uiState.value.currentChannel?.name.orEmpty().isNotBlank())

        // 7. DPAD_RIGHT opens Source Picker, BACK closes
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(OverlayMode.SourcePicker, activity.uiState.value.overlay)
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(OverlayMode.None, activity.uiState.value.overlay)
    }

    @Test
    fun `enhanced TV remote supports numeric editing, media keys, color keys, and last channel recall`() {
        val activity = launchActivity()

        // 1. Enter "12", DEL backspaces to "1", ENTER commits immediately without opening drawer
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_1))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_2))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("12", activity.uiState.value.numericBuffer)

        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("1", activity.uiState.value.numericBuffer)

        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("", activity.uiState.value.numericBuffer)
        assertEquals(OverlayMode.None, activity.uiState.value.overlay)
        val firstChannelName = activity.uiState.value.currentChannel?.name.orEmpty()
        assertTrue(firstChannelName.isNotBlank())

        // 2. Numeric BACK cancels jump card cleanly
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_9))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("9", activity.uiState.value.numericBuffer)
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("", activity.uiState.value.numericBuffer)

        // 3. Switch to channel 2, then press LAST_CHANNEL to recall channel 1
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_2))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val secondChannelName = activity.uiState.value.currentChannel?.name.orEmpty()
        assertTrue(secondChannelName.isNotBlank())

        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_LAST_CHANNEL))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(firstChannelName, activity.uiState.value.currentChannel?.name.orEmpty())

        // 4. GUIDE opens drawer, BACK closes; PROG_BLUE opens Control Center, BACK closes
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_GUIDE))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(OverlayMode.Drawer, activity.uiState.value.overlay)
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(OverlayMode.None, activity.uiState.value.overlay)

        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PROG_BLUE))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(OverlayMode.ControlCenter, activity.uiState.value.overlay)
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(OverlayMode.None, activity.uiState.value.overlay)

        // 5. Media play/pause, mute & bookmark keys are handled without crashing
        assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE)))
        assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BOOKMARK)))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `resolveDrawerReturnGroupName restores channel category or active virtual group instead of all`() {
        val newsCh = Channel(
            id = "ch_news",
            name = "BBC News",
            group = "新闻频道",
            sources = mutableListOf(StreamSource("https://example.com/news.m3u8", EngineType.EXO, "主线")),
            sourceType = SourceType.CUSTOM
        )
        val sportCh = Channel(
            id = "ch_sport",
            name = "Sports HD",
            group = "体育频道",
            sources = mutableListOf(StreamSource("https://example.com/sport.m3u8", EngineType.EXO, "主线")),
            sourceType = SourceType.CUSTOM
        )
        val groups = listOf(
            MainActivity.GROUP_ALL,
            MainActivity.GROUP_FAVORITES,
            MainActivity.GROUP_RECENTS,
            "新闻频道",
            "体育频道"
        )

        assertEquals(
            "新闻频道",
            MainActivity.resolveDrawerReturnGroupName(newsCh, MainActivity.GROUP_ALL, groups, emptySet(), emptyList())
        )
        assertEquals(
            MainActivity.GROUP_FAVORITES,
            MainActivity.resolveDrawerReturnGroupName(newsCh, MainActivity.GROUP_FAVORITES, groups, setOf("ch_news"), emptyList())
        )
        assertEquals(
            "体育频道",
            MainActivity.resolveDrawerReturnGroupName(sportCh, "新闻频道", groups, emptySet(), emptyList())
        )
        assertEquals(
            MainActivity.GROUP_ALL,
            MainActivity.resolveDrawerReturnGroupName(sportCh, null, listOf(MainActivity.GROUP_ALL, "新闻频道"), emptySet(), emptyList())
        )
        assertEquals(
            MainActivity.GROUP_ALL,
            MainActivity.resolveDrawerReturnGroupName(newsCh, "新闻频道", groups, emptySet(), emptyList(), preferAllGroup = true)
        )
    }
}
