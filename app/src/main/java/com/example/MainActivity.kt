package com.example

import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.data.Repository
import com.example.databinding.ActivityMainBinding
import com.example.model.Channel
import com.example.model.EngineType
import com.example.player.DualEngineManager
import com.example.server.LocalWebServer
import com.example.ui.ChannelAdapter
import com.example.ui.ChannelDisplayItem
import com.example.ui.GroupAdapter
import com.example.ui.GroupEntry
import com.example.utils.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: Repository
    private lateinit var dualEngine: DualEngineManager

    private lateinit var groupAdapter: GroupAdapter
    private lateinit var channelAdapter: ChannelAdapter

    private val mainHandler = Handler(Looper.getMainLooper())

    private var allChannels: List<Channel> = emptyList()
    private var groupEntries: List<GroupEntry> = emptyList()
    private var currentChannelIndex: Int = 0
    private var previewChannelIndex: Int = 0
    private var isSwitchPending: Boolean = false

    private var hasRestoredInitialChannel: Boolean = false
    private var hasTriggeredStartupSync: Boolean = false
    private var localWebServer: LocalWebServer? = null

    private val numericBuffer = StringBuilder()
    private var lastLeftTapMs: Long = 0L
    private var lastBackTapMs: Long = 0L

    private var touchDownX: Float = 0f
    private var touchDownY: Float = 0f
    private var touchMoved: Boolean = false
    private var longPressTriggered: Boolean = false
    private val touchSlop: Int by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    private val channelSwitchRunnable = Runnable {
        isSwitchPending = false
        if (previewChannelIndex in allChannels.indices) {
            playChannelAtIndex(previewChannelIndex)
        }
    }

    private val hideOsdRunnable = Runnable {
        binding.osdContainer.animate()
            .alpha(0f)
            .setDuration(250L)
            .withEndAction {
                binding.osdContainer.visibility = View.GONE
                binding.tvOsdNotice.visibility = View.GONE
            }
            .start()
    }

    private val numericCommitRunnable = Runnable {
        val number = numericBuffer.toString().toIntOrNull()
        numericBuffer.clear()
        binding.numericJumpCard.visibility = View.GONE
        if (number != null && number in 1..allChannels.size) {
            playChannelAtIndex(number - 1)
        } else if (number != null) {
            showToast("未找到台号 $number")
        }
    }

    private val longPressRunnable = Runnable {
        if (!touchMoved &&
            !isDrawerVisible() &&
            !isManageDialogVisible() &&
            !dualEngine.webController.isRawMode
        ) {
            longPressTriggered = true
            openManageDialog()
        }
    }

    private val dualEngineListener = object : DualEngineManager.Listener {
        override fun onEngineChanged(channel: Channel, sourceIndex: Int, engineType: EngineType) {
            showLoadingCurtain(channel, sourceIndex, engineType)
            val globalIdx = allChannels.indexOfFirst { it.id == channel.id }
                .takeIf { it >= 0 } ?: currentChannelIndex
            showOsd(channel, globalIdx, sourceIndex, engineType)
        }

        override fun onLoadingChanged(isLoading: Boolean) {
            binding.curtainSpinner.visibility = if (isLoading) View.VISIBLE else View.GONE
        }

        override fun onFirstFrameRendered(channel: Channel, sourceIndex: Int) {
            fadeOutLoadingCurtain()
        }

        override fun onOsdNotice(message: String) {
            val ch = dualEngine.getCurrentChannel()
            if (ch != null) {
                val globalIdx = allChannels.indexOfFirst { it.id == ch.id }
                    .takeIf { it >= 0 } ?: currentChannelIndex
                showOsd(
                    channel = ch,
                    globalIndex = globalIdx,
                    sourceIndex = dualEngine.getCurrentSourceIndex(),
                    engineType = dualEngine.getCurrentEngineType(),
                    notice = message
                )
            } else {
                showToast(message)
            }
        }

        override fun onPlaybackError(channel: Channel, reason: String) {
            binding.curtainSpinner.visibility = View.GONE
            fadeOutLoadingCurtain()
            val concise = reason.lineSequence().firstOrNull().orEmpty().trim().take(28).ifBlank { "线路异常" }
            val globalIdx = allChannels.indexOfFirst { it.id == channel.id }
                .takeIf { it >= 0 } ?: currentChannelIndex
            showOsd(
                channel = channel,
                globalIndex = globalIdx,
                sourceIndex = dualEngine.getCurrentSourceIndex(),
                engineType = dualEngine.getCurrentEngineType(),
                notice = concise
            )
        }
    }

    private val remoteControlListener = object : LocalWebServer.RemoteControlListener {
        override fun onRemoteUp() {
            stepChannelImmediate(-1)
        }

        override fun onRemoteDown() {
            stepChannelImmediate(1)
        }

        override fun onRemoteNextSource() {
            switchToNextSource()
        }

        override fun onRemoteToggleRawMode() {
            toggleRawMode()
        }

        override fun onRemoteReload() {
            val current = dualEngine.getCurrentChannel() ?: return
            dualEngine.playChannel(current, dualEngine.getCurrentSourceIndex())
            showToast("正在重载当前频道")
        }

        override fun onRemotePlayChannel(channelId: String) {
            val idx = allChannels.indexOfFirst { it.id == channelId }
            if (idx >= 0) {
                if (isDrawerVisible()) closeDrawer()
                playChannelAtIndex(idx)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.playerView.isFocusable = false
        binding.playerView.isFocusableInTouchMode = false
        binding.webView.isFocusable = false
        binding.webView.isFocusableInTouchMode = false

        enableImmersiveMode()
        applyOverscanAndEdgeToEdgePadding()
        adaptDrawerWidthForScreen()

        repository = Repository.getInstance(applicationContext)
        dualEngine = DualEngineManager(
            context = applicationContext,
            playerView = binding.playerView,
            webView = binding.webView,
            repository = repository,
            listener = dualEngineListener
        )

        setupDrawerRecyclerViews()
        setupManageDialogButtons()
        setupBackGestureHandler()
        observeChannels()
    }

    override fun onStart() {
        super.onStart()
        enableImmersiveMode()
        if (hasRestoredInitialChannel && allChannels.isNotEmpty() && dualEngine.getCurrentChannel() == null) {
            playChannelAtIndex(currentChannelIndex)
        }
    }

    override fun onStop() {
        super.onStop()
        when (dualEngine.getCurrentEngineType()) {
            EngineType.EXO, EngineType.AUTO -> dualEngine.exoController.pause()
            EngineType.WEB -> dualEngine.webController.setPaused(true)
        }
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveMode()
        if (hasRestoredInitialChannel && dualEngine.getCurrentChannel() != null) {
            when (dualEngine.getCurrentEngineType()) {
                EngineType.EXO, EngineType.AUTO -> dualEngine.exoController.resume()
                EngineType.WEB -> dualEngine.webController.setPaused(false)
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopLocalWebServer()
        dualEngine.release()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN
        val isUp = event.action == KeyEvent.ACTION_UP

        // Layer 1: Management Dialog Open
        if (isManageDialogVisible()) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
                if (isDown) closeManageDialog()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // Layer 2: Left Dual-Column Drawer Open
        if (isDrawerVisible()) {
            when (keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    if (isDown) closeDrawer()
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (isDown) {
                        closeDrawer()
                        openManageDialog()
                    }
                    return true
                }
binding.root).apply {
hide(WindowInsetsCompat.Type.systemBars())
systemBarsBehavior =
WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
}
}
private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density
private fun showToast(message: String) {
Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
companion object {
private const val CHANNEL_SWITCH_DEBOUNCE_MS = 300L
private const val NUMERIC_INPUT_DEBOUNCE_MS = 1500L
private const val OSD_AUTO_HIDE_MS = 3000L
private const val DOUBLE_TAP_WINDOW_MS = 450L
private const val DOUBLE_BACK_EXIT_MS = 2000L
private const val LONG_PRESS_THRESHOLD_MS = 600L
}
}
