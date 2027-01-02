package com.example

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import com.example.data.Repository
import com.example.dvr.DvrRecordingFilter
import com.example.dvr.DvrStorageLocation
import com.example.dvr.RecordingItem
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.SourceType
import com.example.model.StreamSource
import com.example.ui.tv.ChannelDisplayItem
import com.example.ui.tv.GroupEntry
import com.example.ui.tv.OverlayMode
import com.example.ui.tv.TiviActions
import com.example.ui.tv.TiviTvRoot
import com.example.ui.tv.TiviTvTheme
import com.example.ui.tv.TiviUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w800dp-h360dp-land-xhdpi")
class TouchInteractionTest {

    private fun findComposeView(root: View): View? {
        if (root.javaClass.name.contains("AndroidComposeView")) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findComposeView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun collectTaggedNodes(composeView: View): Map<String, android.graphics.Rect> {
        val result = LinkedHashMap<String, android.graphics.Rect>()
        val getSemanticsOwner = composeView.javaClass.methods.firstOrNull {
            it.name.startsWith("getSemanticsOwner") && it.parameterCount == 0
        } ?: return result
        val owner = getSemanticsOwner.invoke(composeView) ?: return result
        val rootNode = owner.javaClass.methods.first {
            it.name == "getUnmergedRootSemanticsNode" || it.name == "getRootSemanticsNode"
        }.invoke(owner) ?: return result

        fun visit(node: Any) {
            val config = node.javaClass.methods.first { it.name == "getConfig" }.invoke(node)
            val boundsObj = node.javaClass.methods.first { it.name == "getBoundsInWindow" }.invoke(node)
            val left = boundsObj.javaClass.getMethod("getLeft").invoke(boundsObj) as Float
            val top = boundsObj.javaClass.getMethod("getTop").invoke(boundsObj) as Float
            val right = boundsObj.javaClass.getMethod("getRight").invoke(boundsObj) as Float
            val bottom = boundsObj.javaClass.getMethod("getBottom").invoke(boundsObj) as Float
            val rect = android.graphics.Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt())

            if (config is Iterable<*>) {
                for (entry in config) {
                    if (entry is Map.Entry<*, *>) {
                        val keyName = entry.key?.toString().orEmpty()
                        if (keyName.contains("TestTag")) {
                            result[entry.value.toString()] = rect
                        }
                    }
                }
            }
            val children = node.javaClass.methods.first { it.name == "getChildren" }.invoke(node) as? List<*>
            children?.forEach { child -> if (child != null) visit(child) }
        }
        visit(rootNode)
        return result
    }

    private fun tap(decorView: View, x: Float, y: Float) {
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(downTime, downTime + 40L, MotionEvent.ACTION_UP, x, y, 0)
        val dRes = decorView.dispatchTouchEvent(down)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val uRes = decorView.dispatchTouchEvent(up)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        down.recycle()
        up.recycle()
        println("  TAP($x, $y) downHandled=$dRes upHandled=$uRes")
    }

    private fun recordingActions(events: MutableList<String>, update: ((TiviUiState) -> TiviUiState) -> Unit): TiviActions =
        object : TiviActions {
            override fun onShowHud() { events += "show_hud"; update { it.copy(isHudVisible = true) } }
            override fun onCloseOverlay() { events += "close_overlay"; update { it.copy(overlay = OverlayMode.None) } }
            override fun onOpenDrawer() { events += "open_drawer"; update { it.copy(overlay = OverlayMode.Drawer, isHudVisible = false) } }
            override fun onOpenSources() { events += "open_sources"; update { it.copy(overlay = OverlayMode.SourcePicker, isHudVisible = false) } }
            override fun onOpenControlCenter() { events += "open_cc"; update { it.copy(overlay = OverlayMode.ControlCenter, isHudVisible = false) } }
            override fun onOpenImport() { events += "open_import"; update { it.copy(overlay = OverlayMode.NativeImport, isHudVisible = false) } }
            override fun onOpenDvr() { events += "open_dvr"; update { it.copy(overlay = OverlayMode.Dvr, isHudVisible = false) } }
            override fun onOpenQrZoom() { events += "open_qr" }
            override fun onReload() { events += "reload" }
            override fun onRetryLoadChannels() { events += "retry_load" }
            override fun onRetryPlayback() { events += "retry_play" }
            override fun onToggleRawMode() { events += "raw_mode" }
            override fun onTogglePip() { events += "pip" }
            override fun onToggleTouchLock() { events += "lock" }
            override fun onTogglePlayPause() { events += "play_pause" }
            override fun onToggleMute() { events += "mute" }
            override fun onToggleFavoriteCurrent() { events += "fav" }
            override fun onAdjustVolume(deltaStep: Int) { events += "vol:$deltaStep" }
            override fun onSetVolumePercent(percent: Int) {}
            override fun onSetBrightnessPercent(percent: Int) {}
            override fun onCycleResizeMode() {}
            override fun onToggleDecoderMode() {}
            override fun onToggleWebRenderMode() {}
            override fun onToggleAutoTakeover() {}
            override fun onCycleYouTubeQuality() {}
            override fun onSetSleepTimer(minutes: Int) {}
            override fun onSyncSubscriptions() {}
            override fun onSyncEpg() {}
            override fun onRestoreBuiltinSources() {}
            override fun onResetSourceHealth() {}
            override fun onShowCrashReport() {}
            override fun onStepChannel(delta: Int) { events += "step:$delta" }
            override fun onPreviousChannel() {}
            override fun onSelectGroup(index: Int) { events += "group:$index"; update { it.copy(selectedGroupIndex = index) } }
            override fun onSearchQueryChanged(query: String) {}
            override fun onToggleCardMode() { events += "card_mode"; update { it.copy(isCardMode = !it.isCardMode) } }
            override fun onClickChannel(item: ChannelDisplayItem) { events += "ch:${item.channel.id}"; update { it.copy(overlay = OverlayMode.None, currentChannel = item.channel) } }
            override fun onChannelOptions(item: ChannelDisplayItem) { events += "ch_opt:${item.channel.id}" }
            override fun onSelectSource(index: Int) {}
            override fun onDeleteSource(index: Int) {}
            override fun onImportTextChanged(text: String) {}
            override fun onImportGroupChanged(group: String) {}
            override fun onPickLocalImportFile() {}
            override fun onConfirmImport() {}
            override fun onToggleRecordCurrent() {}
            override fun onSetDvrFilter(filter: DvrRecordingFilter) {}
            override fun onSelectStorage(location: DvrStorageLocation) {}
            override fun onPickSafFolder() {}
            override fun onCycleDvrFormat() {}
            override fun onCycleDvrQuality() {}
            override fun onCycleDvrReconnect() {}
            override fun onToggleDvrKeepOriginal() {}
            override fun onPlayRecording(item: RecordingItem) {}
            override fun onExportRecordingMp4(item: RecordingItem) {}
            override fun onDeleteRecording(item: RecordingItem) {}
            override fun onDoubleTapVideo() { events += "double_tap" }
            override fun onBrightnessDelta(deltaPercent: Int) {}
            override fun onVolumeDelta(deltaPercent: Int) {}
            override fun onGestureEnd() {}
            override fun onPinchZoomChanged(zoomScale: Float) {}
            override fun onDismissDialog() {}
            override fun getEpgPreview(channel: Channel): Pair<String, Int>? = "新闻联播" to 40
        }

    @Test
    fun `every HUD button, right rail control, OSD button, and drawer item responds to real MotionEvent taps in landscape phone`() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val ch1 = Channel("ch1", "CCTV-1 综合", "央视", sources = mutableListOf(StreamSource("https://example.com/1.m3u8", EngineType.EXO, "线路1")), sourceType = SourceType.CUSTOM)
        val ch2 = Channel("ch2", "TVB星河", "港台频道", sources = mutableListOf(StreamSource("https://example.com/2.m3u8", EngineType.EXO, "线路1")), sourceType = SourceType.CUSTOM)

        var state by mutableStateOf(
            TiviUiState(
                isHudVisible = true,
                currentChannel = ch1,
                currentChannelNumber = 1,
                totalChannels = 2,
                currentSourceLabel = "线路1",
                currentEngineType = EngineType.EXO,
                groups = listOf(GroupEntry("全部频道", 2), GroupEntry("央视", 1), GroupEntry("港台频道", 1)),
                selectedGroupIndex = 0,
                drawerChannels = listOf(ChannelDisplayItem(1, ch1), ChannelDisplayItem(2, ch2))
            )
        )
        val events = mutableListOf<String>()
        val actions = recordingActions(events) { transform -> state = transform(state) }
        val playerView = PlayerView(activity).apply { useController = false; isFocusable = false; isFocusableInTouchMode = false }
        val webView = WebView(activity).apply { isFocusable = false; isFocusableInTouchMode = false }

        activity.setContent {
            TiviTvTheme {
                TiviTvRoot(state = state, actions = actions, playerView = playerView, webView = webView)
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val decor = activity.window.decorView
        val composeView = findComposeView(decor)!!
        println("DECOR size=${decor.width}x${decor.height}")
        val tags = collectTaggedNodes(composeView)
        println("TAGS (${tags.size}):")
        tags.forEach { (k, r) -> println("  $k -> $r (w=${r.width()}, h=${r.height()})") }

        fun assertTapTriggers(tag: String, expectedEvent: String) {
            events.clear()
            val curTags = collectTaggedNodes(composeView)
            val r = curTags[tag] ?: error("Missing tag $tag! Available: ${curTags.keys}")
            assertTrue("Empty bounds for $tag: $r", r.width() > 0 && r.height() > 0)
            tap(decor, r.exactCenterX(), r.exactCenterY())
            println("  ASSERT $tag -> expected='$expectedEvent' actual=$events")
            assertTrue("Expected '$expectedEvent' when tapping $tag ($r), got $events", expectedEvent in events)
        }

        // Top-right QuickBarCapsule buttons
        assertTapTriggers("quick_pip_button", "pip")
        assertTapTriggers("quick_reload_button", "reload")
        assertTapTriggers("quick_sources_button", "open_sources")
        state = state.copy(overlay = OverlayMode.None, isHudVisible = true); Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTapTriggers("quick_import_button", "open_import")
        state = state.copy(overlay = OverlayMode.None, isHudVisible = true); Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTapTriggers("quick_manage_button", "open_cc")
        state = state.copy(overlay = OverlayMode.None, isHudVisible = true); Shadows.shadowOf(Looper.getMainLooper()).idle()

        // Right rail MobileRightDock buttons
        assertTapTriggers("dock_vol_up", "vol:1")
        assertTapTriggers("dock_vol_down", "vol:-1")
        assertTapTriggers("dock_lock_button", "lock")
        assertTapTriggers("dock_dvr_button", "open_dvr")
        state = state.copy(overlay = OverlayMode.None, isHudVisible = true); Shadows.shadowOf(Looper.getMainLooper()).idle()

        // Bottom-left OSD buttons
        assertTapTriggers("osd_mute_button", "mute")
        assertTapTriggers("osd_favorite_button", "fav")

        // Open channel drawer via left-side handle button
        assertTapTriggers("left_drawer_button", "open_drawer")
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val openDrawerTags = collectTaggedNodes(composeView)
        println("OPEN DRAWER TAGS (${openDrawerTags.size}):")
        openDrawerTags.forEach { (k, r) -> println("  $k -> $r (w=${r.width()}, h=${r.height()})") }

        // Tap group tab and card tile directly in card mode
        assertTapTriggers("drawer_group_1", "group:1")
        assertTapTriggers("channel_card_ch2", "ch:ch2")

        // Re-open drawer, toggle to list mode, and verify channel row renders and responds to tap
        state = state.copy(overlay = OverlayMode.Drawer, isHudVisible = false)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTapTriggers("drawer_view_mode_button", "card_mode")
        composeView.requestLayout()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(32, java.util.concurrent.TimeUnit.MILLISECONDS)
        val listDrawerTags = collectTaggedNodes(composeView)
        println("LIST DRAWER TAGS (${listDrawerTags.size}):")
        listDrawerTags.forEach { (k, r) -> println("  $k -> $r (w=${r.width()}, h=${r.height()})") }
        assertTapTriggers("channel_row_ch2", "ch:ch2")

        // Verify left-edge frosted tab works even when HUD is auto-hidden
        state = state.copy(overlay = OverlayMode.None, isHudVisible = false)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTapTriggers("left_edge_drawer_tab", "open_drawer")

        // Return to HUD and verify top-right list button also opens drawer
        state = state.copy(overlay = OverlayMode.None, isHudVisible = true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTapTriggers("quick_drawer_button", "open_drawer")

        controller.pause().stop().destroy()
    }

    @Test
    fun `bundled assets seed populated channel list cleanly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = Repository.getInstance(context)
        runBlocking(Dispatchers.IO) {
            repo.initialize(forceRetry = true)
        }
        val channels = repo.channels.value
        println("BUNDLED ASSETS channels=${channels.size}, first=${channels.firstOrNull()?.name}")
        assertTrue("Expected bundled assets to seed > 0 channels", channels.isNotEmpty())
    }
}
