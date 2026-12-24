package com.example

import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.Rational
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.data.Repository
import com.example.databinding.ActivityMainBinding
import com.example.model.Channel
import com.example.model.EngineType
import com.example.player.DualEngineManager
import com.example.server.LocalWebServer
import com.example.ui.ChannelAdapter
import com.example.ui.ChannelDisplayItem
import com.example.ui.ChannelLogoDrawable
import com.example.ui.GroupAdapter
import com.example.ui.GroupEntry
import com.example.ui.MobileGestureMath
import com.example.ui.SourcePickerAdapter
import com.example.ui.SourcePickerEntry
import com.example.utils.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: Repository
    private lateinit var dualEngine: DualEngineManager
    private lateinit var groupAdapter: GroupAdapter
    private lateinit var channelAdapter: ChannelAdapter
    private lateinit var sourcePickerAdapter: SourcePickerAdapter

    private val mainHandler = Handler(Looper.getMainLooper())
    private var allChannels: List<Channel> = emptyList()
    private var groupEntries: List<GroupEntry> = emptyList()
    private var currentChannelIndex = 0
    private var previewChannelIndex = 0
    private var isSwitchPending = false
    private var hasRestoredInitialChannel = false
    private var lastEntrySyncAttemptMs = 0L
    private var isEntrySyncRunning = false
    private var localWebServer: LocalWebServer? = null
    private var isImportInProgress = false
    private var currentRatioLabel = "画面比例"
    private var currentDecoderLabel = "解码切换"
    private var currentWebRenderLabel = "网页：硬件层"
    private var curtainGeneration = 0L
    private val previewUpdateRunnable = Runnable { refreshImportPreview() }

    private val openDocumentLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) handlePickedLocalFile(uri)
    }

    private val numericBuffer = StringBuilder()
    private var lastLeftTapMs = 0L
    private var lastBackTapMs = 0L
    private var lastFullscreenTapMs = 0L
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchMoved = false
    private var touchStartedInHud = false
    private var longPressTriggered = false
    private var currentSearchQuery = ""
    private var isDrawerClosing = false
    private var isManageClosing = false
    private var isImportClosing = false
    private var isSourcePickerClosing = false
    private var isMuted = false
    private var isScreenLocked = false
    private var isDrawerCardMode = true
    private var isUpdatingManageSliders = false
    private var sleepTimerMinutes = 0
    private var sleepTimerEndElapsedMs = 0L
    private var lastQrBitmap: android.graphics.Bitmap? = null
    private var lastLanServerUrl: String = ""
    private var lastActiveWebClients = 0
    private var activeVerticalDragMode: MobileGestureMath.VerticalDragMode? = null
    private var verticalDragLocked = false
    private var dragStartBrightness = 0.5f
    private var dragStartVolumeNorm = 0.5f
    private var lastAppliedVolumeStep = -1
    private var cumulativePinchScale = 1f
    private var pinchTriggeredThisGesture = false
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val sleepTimerTickRunnable = object : Runnable {
        override fun run() {
            if (sleepTimerEndElapsedMs <= 0L) return
            val remainingMs = sleepTimerEndElapsedMs - SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) {
                sleepTimerMinutes = 0
                sleepTimerEndElapsedMs = 0L
                if (!dualEngine.isUserPaused()) {
                    dualEngine.toggleUserPlayPause()
                    updateMobilePlayPauseIcon(true)
                }
                if (isManageDialogVisible()) updateManageSleepTimerUi()
                showToast("定时关闭时间已到，已暂停播放")
                return
            }
            if (isManageDialogVisible()) updateManageSleepTimerUi()
            mainHandler.postDelayed(this, minOf(15_000L, remainingMs + 250L))
        }
    }
    private val scaleGestureDetector by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                cumulativePinchScale = 1f
                pinchTriggeredThisGesture = false
                mainHandler.removeCallbacks(longPressRunnable)
                mainHandler.removeCallbacks(pendingSingleTapRunnable)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (isTvDevice() || isScreenLocked || pinchTriggeredThisGesture) return true
                cumulativePinchScale *= detector.scaleFactor
                when (MobileGestureMath.computePinchAction(cumulativePinchScale)) {
                    MobileGestureMath.PinchAction.ZOOM_COVER -> {
                        pinchTriggeredThisGesture = true
                        performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
                        currentRatioLabel = dualEngine.setResizeModeIndex(2)
                        showMobileGestureHud(R.drawable.ic_apple_layers, "满屏裁剪", null)
                        scheduleHideMobileGestureHud(1000L)
                    }
                    MobileGestureMath.PinchAction.FIT_ORIGINAL -> {
                        pinchTriggeredThisGesture = true
                        performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
                        currentRatioLabel = dualEngine.setResizeModeIndex(0)
                        showMobileGestureHud(R.drawable.ic_apple_layers, "原始比例", null)
                        scheduleHideMobileGestureHud(1000L)
                    }
                    MobileGestureMath.PinchAction.NONE -> Unit
                }
                return true
            }
        })
    }
    private val hideGestureHudRunnable = Runnable {
        binding.mobileGestureHud.animate().cancel()
        binding.mobileGestureHud.animate().alpha(0f).setDuration(180L).withEndAction {
            binding.mobileGestureHud.visibility = View.GONE
            binding.mobileGestureHud.alpha = 1f
        }.start()
    }
    private val hideUnlockBtnRunnable = Runnable {
        binding.btnMobileUnlock.animate().cancel()
        binding.btnMobileUnlock.animate().alpha(0f).setDuration(180L).withEndAction {
            binding.btnMobileUnlock.visibility = View.GONE
            binding.btnMobileUnlock.alpha = 1f
        }.start()
    }
    private val recentChannelIds = mutableListOf<String>()
    private val appleEaseOut = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val appleEaseIn = PathInterpolator(0.4f, 0f, 1f, 1f)
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    private val pendingSingleTapRunnable = Runnable {
        if (!isDrawerVisible() && !isManageDialogVisible() && !isNativeImportVisible() && !dualEngine.webController.isRawMode && !isCurrentlyInPip()) {
            toggleHudVisibility()
        }
    }

    private val clockTickRunnable = object : Runnable {
        override fun run() {
            if (binding.topRightQuickBar.visibility == View.VISIBLE || binding.osdContainer.visibility == View.VISIBLE) {
                binding.tvOsdClock.text = clockFormat.format(Date())
                mainHandler.postDelayed(this, 30_000L)
            }
        }
    }

    private val channelSwitchRunnable = Runnable {
        isSwitchPending = false
        if (previewChannelIndex in allChannels.indices) playChannelAtIndex(previewChannelIndex)
    }

    private val hideOsdRunnable = Runnable {
        val offsetY = dpToPx(12f)
        binding.osdContainer.animate().cancel()
        binding.osdContainer.animate()
            .alpha(0f)
            .translationY(offsetY)
            .setDuration(220L)
            .setInterpolator(appleEaseIn)
            .withEndAction {
                binding.osdContainer.visibility = View.GONE
                binding.osdContainer.translationY = 0f
                binding.tvOsdCurrentProgram.visibility = View.GONE
                binding.tvOsdTimeRemaining.visibility = View.GONE
                binding.pbOsdProgramProgress.visibility = View.GONE
                binding.tvOsdNextProgram.visibility = View.GONE
                binding.tvOsdNotice.visibility = View.GONE
            }.start()
        binding.topRightQuickBar.animate().cancel()
        binding.topRightQuickBar.animate()
            .alpha(0f)
            .translationY(-offsetY)
            .setDuration(220L)
            .setInterpolator(appleEaseIn)
            .withEndAction {
                binding.topRightQuickBar.visibility = View.GONE
                binding.topRightQuickBar.translationY = 0f
            }.start()
        binding.mobileRightDock.animate().cancel()
        binding.mobileRightDock.animate()
            .alpha(0f)
            .translationX(dpToPx(14f))
            .setDuration(200L)
            .setInterpolator(appleEaseIn)
            .withEndAction {
                binding.mobileRightDock.visibility = View.GONE
                binding.mobileRightDock.translationX = 0f
            }.start()
        binding.hudScrimTop.animate().cancel()
        binding.hudScrimTop.animate().alpha(0f).setDuration(240L).withEndAction {
            binding.hudScrimTop.visibility = View.GONE
            binding.hudScrimTop.alpha = 1f
        }.start()
        binding.hudScrimBottom.animate().cancel()
        binding.hudScrimBottom.animate().alpha(0f).setDuration(240L).withEndAction {
            binding.hudScrimBottom.visibility = View.GONE
            binding.hudScrimBottom.alpha = 1f
        }.start()
    }

    private val numericCommitRunnable = Runnable {
        val number = numericBuffer.toString().toIntOrNull()
        numericBuffer.clear()
        binding.numericJumpCard.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(140L).withEndAction {
            binding.numericJumpCard.visibility = View.GONE
            binding.numericJumpCard.alpha = 1f
            binding.numericJumpCard.scaleX = 1f
            binding.numericJumpCard.scaleY = 1f
        }.start()
        if (number != null && number in 1..allChannels.size) {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            playChannelAtIndex(number - 1)
        } else if (number != null) showToast("未找到台号 $number")
    }

    private val longPressRunnable = Runnable {
        if (!touchMoved && !isDrawerVisible() && !isManageDialogVisible() && !isNativeImportVisible() && !dualEngine.webController.isRawMode && !isCurrentlyInPip()) {
            longPressTriggered = true
            mainHandler.removeCallbacks(pendingSingleTapRunnable)
            performAppleHaptic(HapticFeedbackConstants.LONG_PRESS)
            openManageDialog()
        }
    }

    private val dualEngineListener = object : DualEngineManager.Listener {
        override fun onEngineChanged(channel: Channel, sourceIndex: Int, engineType: EngineType) {
            if (!isCurrentlyInPip()) {
                showLoadingCurtain(channel, sourceIndex, engineType)
                val idx = allChannels.indexOfFirst { it.id == channel.id }.takeIf { it >= 0 } ?: currentChannelIndex
                showOsd(channel, idx, sourceIndex, engineType)
                if (isManageDialogVisible()) updateManagePlaybackUi()
            }
        }

        override fun onLoadingChanged(isLoading: Boolean) {
            binding.curtainSpinner.visibility = if (isLoading && !isCurrentlyInPip()) View.VISIBLE else View.GONE
        }

        override fun onFirstFrameRendered(channel: Channel, sourceIndex: Int) {
            fadeOutLoadingCurtain()
            val quality = resolveRealQualityLabel(dualEngine.getCurrentEngineType())
            if (quality != null && binding.osdContainer.visibility == View.VISIBLE) {
                binding.tvOsdQualityBadge.text = quality
                binding.tvOsdQualityBadge.visibility = View.VISIBLE
            }
            if (isManageDialogVisible()) updateManagePlaybackUi()
            val activeIdx = allChannels.indexOfFirst { it.id == channel.id }.takeIf { it >= 0 } ?: currentChannelIndex
            dualEngine.prewarmAdjacentChannels(allChannels, activeIdx)
        }

        override fun onOsdNotice(message: String) {
            if (isCurrentlyInPip()) return
            val ch = dualEngine.getCurrentChannel() ?: return showToast(message)
            val idx = allChannels.indexOfFirst { it.id == ch.id }.takeIf { it >= 0 } ?: currentChannelIndex
            showOsd(ch, idx, dualEngine.getCurrentSourceIndex(), dualEngine.getCurrentEngineType(), message)
        }

        override fun onPlaybackError(channel: Channel, reason: String) {
            binding.curtainSpinner.visibility = View.GONE
            fadeOutLoadingCurtain()
            if (isCurrentlyInPip()) return
            val msg = reason.lineSequence().firstOrNull().orEmpty().trim().take(28).ifBlank { "线路异常" }
            val idx = allChannels.indexOfFirst { it.id == channel.id }.takeIf { it >= 0 } ?: currentChannelIndex
            showOsd(channel, idx, dualEngine.getCurrentSourceIndex(), dualEngine.getCurrentEngineType(), msg)
        }
    }

    private val remoteControlListener = object : LocalWebServer.RemoteControlListener {
        override fun onRemoteUp() = stepChannelImmediate(-1)
        override fun onRemoteDown() = stepChannelImmediate(1)
        override fun onRemoteNextSource() = switchToNextSource()
        override fun onRemoteToggleRawMode() = toggleRawMode()
        override fun onRemoteReload() {
            dualEngine.getCurrentChannel()?.let {
                dualEngine.playChannel(it, dualEngine.getCurrentSourceIndex())
                showToast("正在重载当前频道")
            }
        }

        override fun onRemotePlayChannel(channelId: String) {
            val idx = allChannels.indexOfFirst { it.id == channelId }
            if (idx >= 0) {
                if (isDrawerVisible()) closeDrawer()
                playChannelAtIndex(idx)
            }
        }

        override fun getStatusSnapshot(): LocalWebServer.PlayerStatusSnapshot {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
            val favIds = repository.getFavoriteChannelIdsSnapshot()
            val curIdx = ch?.let { c -> allChannels.indexOfFirst { it.id == c.id }.takeIf { it >= 0 } ?: currentChannelIndex } ?: -1
            val srcIdx = dualEngine.getCurrentSourceIndex()
            val engineType = dualEngine.getCurrentEngineType()
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val curVol = if (isMuted) 0 else audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxVol)
            val volPct = Math.round((curVol.toFloat() / maxVol.toFloat()) * 100f).coerceIn(0, 100)
            val bright = readCurrentWindowBrightness()
            val span = (MobileGestureMath.MAX_BRIGHTNESS - MobileGestureMath.MIN_BRIGHTNESS).coerceAtLeast(0.01f)
            val brightPct = Math.round(((bright - MobileGestureMath.MIN_BRIGHTNESS) / span) * 100f).coerceIn(0, 100)
            val remainingMs = (sleepTimerEndElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            val sleepRemainMin = if (sleepTimerMinutes > 0 && remainingMs > 0L) {
                ((remainingMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
            } else 0
            val (curProg, nextProg) = ch?.let { repository.getCurrentAndNextProgram(it) } ?: (null to null)
            val sources = ch?.sources.orEmpty().mapIndexed { idx, s ->
                LocalWebServer.SourceStatusOption(
                    index = idx,
                    label = s.label,
                    engine = s.engine.name,
                    health = dualEngine.getSourceHealthLabel(s.url)
                )
            }
            val safeSrcIdx = if (ch != null && ch.sources.isNotEmpty()) srcIdx.coerceIn(0, ch.sources.lastIndex) else 0
            val activeSource = ch?.sources?.getOrNull(safeSrcIdx)
            return LocalWebServer.PlayerStatusSnapshot(
                channelId = ch?.id.orEmpty(),
                channelName = ch?.name.orEmpty(),
                channelGroup = ch?.group.orEmpty(),
                channelNumber = if (curIdx >= 0) curIdx + 1 else 0,
                totalChannels = allChannels.size,
                favoriteCount = favIds.size,
                isFavorite = ch != null && ch.id in favIds,
                sourceIndex = safeSrcIdx,
                sourceTotal = ch?.sources?.size ?: 0,
                sourceLabel = activeSource?.label.orEmpty(),
                sourceHealth = activeSource?.let { dualEngine.getSourceHealthLabel(it.url) }.orEmpty(),
                engineType = engineType.name,
                quality = resolveRealQualityLabel(engineType).orEmpty(),
                isPaused = dualEngine.isUserPaused(),
                isMuted = isMuted,
                isRawMode = dualEngine.webController.isRawMode,
                volumePercent = volPct,
                brightnessPercent = brightPct,
                resizeModeLabel = currentRatioLabel,
                decoderLabel = dualEngine.getShortDecoderLabel(),
                webRenderLabel = currentWebRenderLabel,
                autoTakeoverLabel = dualEngine.getShortAutoNativeTakeoverLabel(),
                sleepTimerRemainingMinutes = sleepRemainMin,
                currentProgram = curProg?.title.orEmpty(),
                nextProgram = nextProg?.title.orEmpty(),
                sources = sources
            )
        }

        override fun getSourceHealthLabel(url: String): String = dualEngine.getSourceHealthLabel(url)

        override fun onRemoteTogglePlayPause() {
            toggleMobilePlayPause()
        }

        override fun onRemoteToggleMute() {
            isMuted = !isMuted
            dualEngine.exoController.setMuted(isMuted)
            dualEngine.webController.setMuted(isMuted)
            updateMuteIconUi()
            if (isManageDialogVisible()) {
                updateManagePlaybackUi()
                syncManageSliders()
            }
            showToast(if (isMuted) "已静音" else "已恢复声音")
        }

        override fun onRemoteSetVolume(percent: Int) {
            val safePct = percent.coerceIn(0, 100)
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val targetVol = Math.round((safePct / 100f) * maxVol).coerceIn(0, maxVol)
            runCatching { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0) }
            if (targetVol > 0 && isMuted) {
                isMuted = false
                dualEngine.exoController.setMuted(false)
                dualEngine.webController.setMuted(false)
                updateMuteIconUi()
            } else if (targetVol == 0 && !isMuted) {
                isMuted = true
                dualEngine.exoController.setMuted(true)
                dualEngine.webController.setMuted(true)
                updateMuteIconUi()
            }
            if (isManageDialogVisible()) {
                updateManagePlaybackUi()
                syncManageSliders()
            }
        }

        override fun onRemoteSetBrightness(percent: Int) {
            val ratio = percent.coerceIn(0, 100) / 100f
            val target = MobileGestureMath.MIN_BRIGHTNESS +
                ratio * (MobileGestureMath.MAX_BRIGHTNESS - MobileGestureMath.MIN_BRIGHTNESS)
            applyWindowBrightness(target)
            if (isManageDialogVisible()) syncManageSliders()
        }

        override fun onRemoteSelectSource(sourceIndex: Int) {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
            if (sourceIndex in ch.sources.indices) {
                dualEngine.playChannel(ch, sourceIndex)
                updateMobilePlayPauseIcon(false)
                if (isManageDialogVisible()) updateManageTelemetryUi()
                showToast("已切换至 ${ch.sources[sourceIndex].label}")
            }
        }

        override fun onRemoteCycleResizeMode() = cycleResizeModeAndNotify()
        override fun onRemoteToggleDecoder() = toggleDecoderModeAndNotify()

        override fun onRemoteToggleFavorite(channelId: String): Boolean {
            val curCh = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
            if (curCh != null && curCh.id == channelId) {
                updateOsdFavoriteIcon()
            }
            if (isManageDialogVisible()) updateManageTelemetryUi()
            return channelId in repository.getFavoriteChannelIdsSnapshot()
        }

        override fun onRemoteSetSleepTimer(minutes: Int) = setSleepTimerMinutes(minutes)

        override fun onRemoteResetSourceHealth() {
            dualEngine.resetSourceHealth()
            if (isManageDialogVisible()) updateManageTelemetryUi()
            showToast("已重置线路测速")
        }

        override fun onRemoteTogglePip() {
            closeQrZoomImmediate()
            if (isManageDialogVisible()) closeManageDialog()
            enterPictureInPictureSafe()
        }

        override fun onRemoteSyncEpg() {
            if (isManageDialogVisible()) updateManageTelemetryUi()
        }

        override fun onActiveClientsChanged(activeCount: Int) {
            lastActiveWebClients = activeCount
            updateQrStatusTexts()
        }

        override fun onRemoteCast(channel: Channel, savedToFavorites: Boolean) {
            closeQrZoomImmediate()
            if (isManageDialogVisible()) closeManageDialog(stopServer = false)
            if (isDrawerVisible()) closeDrawerImmediate()
            if (isSourcePickerVisible()) closeSourcePickerImmediate()
            if (isNativeImportVisible()) closeNativeImportDialog()
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            dualEngine.playChannel(channel, 0)
            updateMobilePlayPauseIcon(false)
            if (isMuted) {
                dualEngine.exoController.setMuted(true)
                dualEngine.webController.setMuted(true)
            }
            updateRawModeUi()
            showToast(
                if (savedToFavorites) "已投屏并收藏：${channel.name}"
                else "正在全屏播放投屏：${channel.name}"
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        listOf(binding.playerView, binding.webView).forEach {
            it.isFocusable = false
            it.isFocusableInTouchMode = false
        }
        enableImmersiveMode()
        applyOverscanAndEdgeToEdgePadding()
        loadRecentChannelIds()
        repository = Repository.getInstance(applicationContext)
        dualEngine = DualEngineManager(applicationContext, binding.playerView, binding.webView, repository, dualEngineListener)
        currentDecoderLabel = dualEngine.getDecoderModeLabel()
        currentWebRenderLabel = dualEngine.getShortWebRenderModeLabel()
        updateManagePlaybackUi()
        setupDrawerRecyclerViews()
        setupQuickBarButtons()
        setupManageDialogButtons()
        setupNativeImportDialogButtons()
        setupBackGestureHandler()
        observeChannels()
    }

    override fun onStart() {
        super.onStart()
        enableImmersiveMode()
        if (hasRestoredInitialChannel && allChannels.isNotEmpty() && dualEngine.getCurrentChannel() == null) {
            playChannelAtIndex(currentChannelIndex)
        }
        if (hasRestoredInitialChannel && !isCurrentlyInPip()) {
            triggerAutoSyncOnEntry(force = false)
        }
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveMode()
        if (hasRestoredInitialChannel && dualEngine.getCurrentChannel() != null) {
            if (dualEngine.getCurrentEngineType() == EngineType.WEB) dualEngine.webController.setPaused(false)
            else dualEngine.exoController.resume()
        }
    }

    override fun onStop() {
        super.onStop()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isInPictureInPictureMode) {
            if (dualEngine.getCurrentEngineType() == EngineType.WEB) dualEngine.webController.setPaused(true)
            else dualEngine.exoController.pause()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            hideAllOverlaysForPip()
        } else {
            enableImmersiveMode()
            updateRawModeUi()
            dualEngine.refreshWebLayout()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableImmersiveMode()
        dualEngine.refreshWebLayout()
        updateDrawerResponsiveLayout()
        applyDrawerViewMode(scrollToActive = false)
        ViewCompat.requestApplyInsets(binding.overlaySafeAreaContainer)
    }

    override fun onDestroy() {
        sleepTimerMinutes = 0
        sleepTimerEndElapsedMs = 0L
        mainHandler.removeCallbacksAndMessages(null)
        stopLocalWebServer()
        dualEngine.release()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN
        if (isNativeImportVisible()) {
            if (code == KeyEvent.KEYCODE_BACK) {
                if (isDown && event.repeatCount == 0) closeNativeImportDialog()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (isSourcePickerVisible()) {
            return when (code) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                    if (isDown && event.repeatCount == 0) closeSourcePickerDialog()
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER -> super.dispatchKeyEvent(event)
                else -> true
            }
        }
        if (isQrZoomVisible()) {
            return when (code) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (isDown && event.repeatCount == 0) closeQrZoomDialog()
                    true
                }
                else -> true
            }
        }
        if (isManageDialogVisible()) {
            return when (code) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                    if (isDown && event.repeatCount == 0) closeManageDialog()
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER -> super.dispatchKeyEvent(event)
                else -> true
            }
        }
        if (isDrawerVisible()) {
            if (code == KeyEvent.KEYCODE_BACK) {
                if (isDown) closeDrawer()
                return true
            }
            if (code == KeyEvent.KEYCODE_MENU) {
                if (isDown) {
                    closeDrawer()
                    openManageDialog()
                }
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (dualEngine.webController.isRawMode) {
            if (code == KeyEvent.KEYCODE_BACK) {
                if (isDown) exitRawMode()
                return true
            }
            if (code == KeyEvent.KEYCODE_MENU) {
                if (isDown) openManageDialog()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                if (isDown) stepChannelDebounced(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                if (isDown) stepChannelDebounced(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (isDown && event.repeatCount == 0) openDrawerAtCurrentChannel()
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isDown && event.repeatCount == 0) switchToNextSource()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isDown && event.repeatCount == 0) {
                    val now = System.currentTimeMillis()
                    if (now - lastLeftTapMs <= 450L) {
                        lastLeftTapMs = 0L
                        toggleRawMode()
                    } else lastLeftTapMs = now
                }
                return true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_INFO -> {
                if (isDown && event.repeatCount == 0) openManageDialog()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (isDown && event.repeatCount == 0) handleDoubleBackExit()
                return true
            }
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                if (isDown) appendNumericDigit(code - KeyEvent.KEYCODE_0)
                return true
            }
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> {
                if (isDown) appendNumericDigit(code - KeyEvent.KEYCODE_NUMPAD_0)
                return true
            }
        }
        return if (event.action == KeyEvent.ACTION_UP && isHandledFullscreenKey(code)) true else super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isCurrentlyInPip() || isNativeImportVisible() || isQrZoomVisible() || isManageDialogVisible() || isSourcePickerVisible() || dualEngine.webController.isRawMode) return super.dispatchTouchEvent(ev)
        if (isScreenLocked) {
            if (binding.btnMobileUnlock.visibility == View.VISIBLE) {
                val unlockRect = Rect()
                binding.btnMobileUnlock.getGlobalVisibleRect(unlockRect)
                if (unlockRect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    return super.dispatchTouchEvent(ev)
                }
            }
            if (ev.actionMasked == MotionEvent.ACTION_UP) {
                revealUnlockButtonTemporarily()
            }
            return true
        }
        if (isDrawerVisible()) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                val rect = Rect()
                binding.drawerPanel.getGlobalVisibleRect(rect)
                if (!rect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    closeDrawer()
                    return true
                }
            }
            return super.dispatchTouchEvent(ev)
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            touchStartedInHud = isTouchInsideHudControls(ev.rawX.toInt(), ev.rawY.toInt())
        }
        if (touchStartedInHud) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                touchStartedInHud = false
            }
            return super.dispatchTouchEvent(ev)
        }
        if (!isTvDevice()) {
            scaleGestureDetector.onTouchEvent(ev)
            if (ev.pointerCount > 1 || pinchTriggeredThisGesture) {
                mainHandler.removeCallbacks(longPressRunnable)
                mainHandler.removeCallbacks(pendingSingleTapRunnable)
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    pinchTriggeredThisGesture = false
                    activeVerticalDragMode = null
                    verticalDragLocked = false
                }
                return true
            }
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = ev.rawX
                touchDownY = ev.rawY
                touchMoved = false
                longPressTriggered = false
                activeVerticalDragMode = null
                verticalDragLocked = false
                lastAppliedVolumeStep = -1
                if (!isTvDevice()) {
                    dragStartBrightness = readCurrentWindowBrightness()
                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxVol)
                    dragStartVolumeNorm = curVol.toFloat() / maxVol.toFloat()
                }
                mainHandler.removeCallbacks(longPressRunnable)
                mainHandler.postDelayed(longPressRunnable, 550L)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - touchDownX
                val dy = ev.rawY - touchDownY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    touchMoved = true
                    mainHandler.removeCallbacks(longPressRunnable)
                }
                if (!isTvDevice() && !verticalDragLocked && abs(dy) > touchSlop * 1.4f && abs(dy) > abs(dx) * 1.15f) {
                    val zone = MobileGestureMath.classifyVerticalZone(touchDownX, resources.displayMetrics.widthPixels)
                    if (zone == MobileGestureMath.VerticalDragMode.BRIGHTNESS ||
                        zone == MobileGestureMath.VerticalDragMode.VOLUME
                    ) {
                        activeVerticalDragMode = zone
                        verticalDragLocked = true
                        mainHandler.removeCallbacks(pendingSingleTapRunnable)
                    }
                }
                if (verticalDragLocked) {
                    when (activeVerticalDragMode) {
                        MobileGestureMath.VerticalDragMode.BRIGHTNESS -> {
                            val next = MobileGestureMath.computeAdjustedBrightness(
                                dragStartBrightness,
                                dy,
                                resources.displayMetrics.heightPixels
                            )
                            applyWindowBrightness(next)
                            val pct = (next * 100f).toInt().coerceIn(2, 100)
                            showMobileGestureHud(R.drawable.ic_mobile_brightness, "亮度 $pct%", pct)
                            return true
                        }
                        MobileGestureMath.VerticalDragMode.VOLUME -> {
                            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                            val nextVol = MobileGestureMath.computeAdjustedVolume(
                                dragStartVolumeNorm,
                                dy,
                                resources.displayMetrics.heightPixels,
                                maxVol
                            )
                            if (nextVol != lastAppliedVolumeStep) {
                                lastAppliedVolumeStep = nextVol
                                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                                if (nextVol > 0 && isMuted) {
                                    isMuted = false
                                    dualEngine.exoController.setMuted(false)
                                    dualEngine.webController.setMuted(false)
                                    updateMuteIconUi()
                                }
                            }
                            val pct = ((nextVol.toFloat() / maxVol.toFloat()) * 100f).toInt().coerceIn(0, 100)
                            val icon = if (nextVol == 0) R.drawable.ic_apple_volume_off else R.drawable.ic_apple_volume_on
                            showMobileGestureHud(icon, if (nextVol == 0) "已静音" else "音量 $pct%", pct)
                            return true
                        }
                        else -> Unit
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (verticalDragLocked) {
                    activeVerticalDragMode = null
                    verticalDragLocked = false
                    scheduleHideMobileGestureHud(900L)
                    return true
                }
                if (longPressTriggered) return true
                val dx = ev.rawX - touchDownX
                val dy = ev.rawY - touchDownY
                val th = dpToPx(56f)
                if (dx >= th && abs(dx) > abs(dy) * 1.2f) {
                    mainHandler.removeCallbacks(pendingSingleTapRunnable)
                    performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
                    openDrawerAtCurrentChannel(preferAllGroup = true)
                    return true
                }
                if (dx <= -th && abs(dx) > abs(dy) * 1.2f) {
                    mainHandler.removeCallbacks(pendingSingleTapRunnable)
                    performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
                    switchToNextSource()
                    return true
                }
                if (abs(dy) >= th && abs(dy) > abs(dx) * 1.2f) {
                    mainHandler.removeCallbacks(pendingSingleTapRunnable)
                    performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
                    stepChannelImmediate(if (dy < 0) 1 else -1)
                    return true
                }
                if (!touchMoved) {
                    val width = resources.displayMetrics.widthPixels
                    val tapZone = MobileGestureMath.classifyTapZone(touchDownX, width)
                    if (!isTvDevice() && tapZone == MobileGestureMath.TapZone.LEFT_DRAWER) {
                        lastFullscreenTapMs = 0L
                        mainHandler.removeCallbacks(pendingSingleTapRunnable)
                        performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
                        openDrawerAtCurrentChannel(preferAllGroup = true)
                        return true
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastFullscreenTapMs <= 260L) {
                        lastFullscreenTapMs = 0L
                        mainHandler.removeCallbacks(pendingSingleTapRunnable)
                        performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
                        if (!isTvDevice()) {
                            if (tapZone == MobileGestureMath.TapZone.RIGHT_CONTROLS) {
                                switchToNextSource()
                            } else {
                                toggleMobilePlayPause()
                            }
                        } else {
                            openDrawerAtCurrentChannel()
                        }
                    } else {
                        lastFullscreenTapMs = now
                        mainHandler.removeCallbacks(pendingSingleTapRunnable)
                        mainHandler.postDelayed(pendingSingleTapRunnable, 230L)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (verticalDragLocked) {
                    activeVerticalDragMode = null
                    verticalDragLocked = false
                    scheduleHideMobileGestureHud(600L)
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun isTouchInsideHudControls(rawX: Int, rawY: Int): Boolean {
        val rect = Rect()
        if (binding.topRightQuickBar.visibility == View.VISIBLE &&
            binding.topRightQuickBar.getGlobalVisibleRect(rect) && rect.contains(rawX, rawY)
        ) return true
        if (binding.osdContainer.visibility == View.VISIBLE &&
            binding.osdContainer.getGlobalVisibleRect(rect) && rect.contains(rawX, rawY)
        ) return true
        if (binding.mobileRightDock.visibility == View.VISIBLE &&
            binding.mobileRightDock.getGlobalVisibleRect(rect) && rect.contains(rawX, rawY)
        ) return true
        return false
    }

    private fun setupDrawerRecyclerViews() {
        groupAdapter = GroupAdapter { _, group ->
            if (currentSearchQuery.isNotEmpty()) {
                currentSearchQuery = ""
                binding.etChannelSearch.text?.clear()
            }
            populateChannelsForGroup(group.name)
        }
        channelAdapter = ChannelAdapter(
            onChannelClicked = { item ->
                performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
                closeDrawer()
                val idx = item.globalNumber - 1
                if (idx in allChannels.indices) playChannelAtIndex(idx)
            },
            onItemLongClick = { item ->
                val prevPos = channelAdapter.indexOfChannelId(item.channel.id).coerceAtLeast(0)
                performAppleHaptic(HapticFeedbackConstants.LONG_PRESS)
                lifecycleScope.launch {
                    val isFav = repository.toggleFavoriteChannel(item.channel.id)
                    showToast(if (isFav) "已加入 $GROUP_FAVORITES" else "已取消收藏")
                    updateOsdFavoriteIcon()
                    refreshDrawerState(preserveChannelPos = prevPos)
                }
            },
            epgPreviewProvider = { ch ->
                val (cur, _) = repository.getCurrentAndNextProgram(ch)
                if (cur != null) {
                    val dur = cur.endMs - cur.startMs
                    val prog = if (dur > 0L) {
                        (((System.currentTimeMillis() - cur.startMs) * 100L) / dur).toInt().coerceIn(0, 100)
                    } else 0
                    cur.title to prog
                } else null
            }
        )
        sourcePickerAdapter = SourcePickerAdapter { selectedIndex ->
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            closeSourcePickerDialog()
            if (selectedIndex != dualEngine.getCurrentSourceIndex()) {
                dualEngine.switchSource(selectedIndex)
            }
        }
        binding.rvGroups.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = groupAdapter
        }
        binding.rvChannels.apply {
            adapter = channelAdapter
        }
        updateDrawerResponsiveLayout()
        applyDrawerViewMode(scrollToActive = false)
        binding.btnToggleViewMode.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            isDrawerCardMode = !isDrawerCardMode
            getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DRAWER_CARD_MODE, isDrawerCardMode)
                .apply()
            applyDrawerViewMode(scrollToActive = true)
            showToast(if (isDrawerCardMode) "已切换为卡片视图" else "已切换为列表视图")
        }
        binding.rvSourcePicker.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = sourcePickerAdapter
        }
        binding.sourcePickerOverlay.setOnClickListener { closeSourcePickerDialog() }
        binding.sourcePickerCard.setOnClickListener { /* Consume taps inside card */ }
        binding.btnCloseSourcePicker.setOnClickListener { closeSourcePickerDialog() }
        binding.btnDrawerManage.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            closeDrawer()
            openManageDialog()
        }
        binding.etChannelSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString()?.trim().orEmpty()
                currentSearchQuery = query
                binding.btnClearSearch.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
                if (isDrawerVisible()) {
                    if (query.isNotEmpty()) {
                        populateChannelsForSearch(query)
                    } else {
                        val gName = groupEntries.getOrNull(groupAdapter.selectedPosition)?.name.orEmpty()
                        populateChannelsForGroup(gName)
                    }
                }
            }
        })
        binding.etChannelSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                hideSoftKeyboard()
                binding.rvChannels.requestFocus()
                true
            } else false
        }
        binding.btnClearSearch.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            binding.etChannelSearch.text?.clear()
        }
    }

    private fun setupQuickBarButtons() {
        binding.btnQuickChannels.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            hideOsdImmediate()
            openDrawerAtCurrentChannel()
        }
        binding.btnQuickRatio.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            cycleResizeModeAndNotify()
            resetOsdTimeout()
        }
        binding.btnQuickDecoder.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            toggleDecoderModeAndNotify()
            resetOsdTimeout()
        }
        binding.btnQuickSource.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            switchToNextSource()
        }
        binding.btnQuickSource.setOnLongClickListener {
            performAppleHaptic(HapticFeedbackConstants.LONG_PRESS)
            hideOsdImmediate()
            openSourcePickerDialog()
            true
        }
        binding.btnQuickPip.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            enterPictureInPictureSafe()
        }
        binding.btnQuickManage.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            hideOsdImmediate()
            openManageDialog()
        }
        binding.btnOsdPrev.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            stepChannelImmediate(-1)
        }
        binding.btnOsdNext.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            stepChannelImmediate(1)
        }
        binding.btnOsdReload.setOnClickListener {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return@setOnClickListener
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            binding.btnOsdReload.animate().cancel()
            binding.btnOsdReload.rotation = 0f
            binding.btnOsdReload.animate().rotation(360f).setDuration(380L).setInterpolator(appleEaseOut).start()
            dualEngine.playChannel(ch, dualEngine.getCurrentSourceIndex())
            showToast("正在重载 ${ch.name}")
            resetOsdTimeout()
        }
        binding.btnOsdMute.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            isMuted = !isMuted
            dualEngine.exoController.setMuted(isMuted)
            dualEngine.webController.setMuted(isMuted)
            updateMuteIconUi()
            showToast(if (isMuted) "已静音" else "已恢复声音")
            resetOsdTimeout()
        }
        binding.btnOsdSources.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            hideOsdImmediate()
            openSourcePickerDialog()
        }
        binding.osdContainer.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            hideOsdImmediate()
            openSourcePickerDialog()
        }
        binding.tvOsdSourceBadge.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            hideOsdImmediate()
            openSourcePickerDialog()
        }
        binding.btnOsdFavorite.setOnClickListener {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return@setOnClickListener
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            lifecycleScope.launch {
                val isFav = repository.toggleFavoriteChannel(ch.id)
                updateOsdFavoriteIcon(isFav)
                binding.btnOsdFavorite.animate().cancel()
                binding.btnOsdFavorite.scaleX = 0.78f
                binding.btnOsdFavorite.scaleY = 0.78f
                binding.btnOsdFavorite.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(240L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2.2f))
                    .start()
                showToast(if (isFav) "已收藏 ${ch.name}" else "已取消收藏 ${ch.name}")
                resetOsdTimeout()
            }
        }
        binding.btnMobilePlayPause.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            toggleMobilePlayPause()
            resetOsdTimeout()
        }
        binding.btnMobileReload.setOnClickListener {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return@setOnClickListener
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            binding.btnMobileReload.animate().cancel()
            binding.btnMobileReload.rotation = 0f
            binding.btnMobileReload.animate().rotation(360f).setDuration(380L).setInterpolator(appleEaseOut).start()
            dualEngine.playChannel(ch, dualEngine.getCurrentSourceIndex())
            updateMobilePlayPauseIcon(false)
            showMobileGestureHud(R.drawable.ic_apple_reload, "正在刷新信号", null)
            scheduleHideMobileGestureHud(1100L)
            resetOsdTimeout()
        }
        binding.btnMobileLock.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.LONG_PRESS)
            setScreenLocked(true)
        }
        binding.btnMobileUnlock.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            setScreenLocked(false)
        }
    }

    private fun setupManageDialogButtons() {
        binding.manageDialogOverlay.setOnClickListener { closeManageDialog() }
        binding.manageDialogCard.setOnClickListener { /* Consume taps inside card so overlay does not dismiss */ }
        binding.btnManagePickSource.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            closeManageDialog()
            openSourcePickerDialog()
        }
        binding.btnManageReload.setOnClickListener {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return@setOnClickListener
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            binding.btnManageReload.animate().cancel()
            binding.btnManageReload.rotation = 0f
            binding.btnManageReload.animate().rotation(360f).setDuration(380L).setInterpolator(appleEaseOut).start()
            dualEngine.playChannel(ch, dualEngine.getCurrentSourceIndex())
            updateMobilePlayPauseIcon(false)
            updateManageTelemetryUi()
            showToast("正在重载 ${ch.name}")
        }
        binding.btnManageRatio.setOnClickListener {
            cycleResizeModeAndNotify()
        }
        binding.btnManageDecoder.setOnClickListener {
            toggleDecoderModeAndNotify()
        }
        binding.btnManageWebRender.setOnClickListener {
            toggleWebRenderModeAndNotify()
        }
        binding.btnManageWebSniff.setOnClickListener {
            toggleWebSniffModeAndNotify()
        }
        binding.btnManageMute.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            isMuted = !isMuted
            dualEngine.exoController.setMuted(isMuted)
            dualEngine.webController.setMuted(isMuted)
            updateMuteIconUi()
            updateManagePlaybackUi()
            syncManageSliders()
            showToast(if (isMuted) "已静音" else "已恢复声音")
        }
        binding.btnManagePip.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            closeManageDialog()
            enterPictureInPictureSafe()
        }
        binding.sbManageVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (isUpdatingManageSliders) return
                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val targetVol = Math.round((progress / 100f) * maxVol).coerceIn(0, maxVol)
                if (fromUser) {
                    runCatching { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0) }
                    if (targetVol > 0 && isMuted) {
                        isMuted = false
                        dualEngine.exoController.setMuted(false)
                        dualEngine.webController.setMuted(false)
                        updateMuteIconUi()
                        binding.btnManageMute.text = "声音：开"
                    } else if (targetVol == 0 && !isMuted) {
                        isMuted = true
                        dualEngine.exoController.setMuted(true)
                        dualEngine.webController.setMuted(true)
                        updateMuteIconUi()
                        binding.btnManageMute.text = "声音：静音"
                    }
                }
                binding.tvManageVolValue.text = "${progress}%"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.sbManageBrightness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (isUpdatingManageSliders) return
                val ratio = progress.coerceIn(0, 100) / 100f
                val target = MobileGestureMath.MIN_BRIGHTNESS +
                    ratio * (MobileGestureMath.MAX_BRIGHTNESS - MobileGestureMath.MIN_BRIGHTNESS)
                if (fromUser) applyWindowBrightness(target)
                binding.tvManageBrightValue.text = "${progress}%"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        binding.btnSleepOff.setOnClickListener { setSleepTimerMinutes(0) }
        binding.btnSleep15.setOnClickListener { setSleepTimerMinutes(15) }
        binding.btnSleep30.setOnClickListener { setSleepTimerMinutes(30) }
        binding.btnSleep60.setOnClickListener { setSleepTimerMinutes(60) }
        binding.ivQrCode.setOnClickListener {
            openQrZoomDialog()
        }
        binding.qrZoomOverlay.setOnClickListener { closeQrZoomDialog() }
        binding.qrZoomCard.setOnClickListener { /* Consume taps inside card */ }
        binding.btnCloseQrZoom.setOnClickListener { closeQrZoomDialog() }
        val copyLanUrl = {
            val url = lastLanServerUrl.ifBlank { binding.tvServerUrl.text?.toString()?.trim().orEmpty() }
            if (url.startsWith("http://") || url.startsWith("https://")) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("TiviAuto 管理地址", url))
                performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
                showToast("已复制管理地址")
            }
        }
        binding.tvServerUrl.setOnClickListener { copyLanUrl() }
        binding.tvQrZoomUrl.setOnClickListener { copyLanUrl() }
        binding.btnToggleRawMode.setOnClickListener {
            toggleRawMode()
            updateRawModeUi()
        }
        binding.btnSyncNow.setOnClickListener {
            binding.tvManageHint.text = "正在同步远程 M3U 订阅..."
            lifecycleScope.launch(Dispatchers.IO) {
                val res = repository.syncSubscriptions()
                launch { runCatching { repository.syncEpg() } }
                mainHandler.post {
                    updateManageTelemetryUi()
                    binding.tvManageHint.text = if (res.success) {
                        "同步完成：订阅 ${res.subscriptionChannelCount} 频道，总计 ${res.totalChannelCount} 频道"
                    } else {
                        "同步失败：${res.errorMessage ?: "请检查网络"}"
                    }
                }
            }
        }
        binding.btnManageResetHealth.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            dualEngine.resetSourceHealth()
            updateManageTelemetryUi()
            binding.tvManageHint.text = "已清除历史测速与冷却状态"
            showToast("已重置线路测速")
        }
        binding.btnOpenNativeImport.setOnClickListener {
            closeManageDialog()
            openNativeImportDialog()
        }
        binding.btnResetDefaults.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                repository.resetToDefaults()
                mainHandler.post {
                    updateManageTelemetryUi()
                    binding.tvManageHint.text = "已恢复默认内置源"
                    showToast("已恢复默认源")
                }
            }
        }
        binding.btnCloseManage.setOnClickListener { closeManageDialog() }
    }

    private fun setupNativeImportDialogButtons() {
        binding.nativeImportOverlay.setOnClickListener {
            if (!isImportInProgress) closeNativeImportDialog()
        }
        binding.nativeImportCard.setOnClickListener { /* Consume taps inside card so overlay does not dismiss */ }
        binding.btnPasteClipboard.setOnClickListener {
            if (isImportInProgress) return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty().trim()
            if (text.isBlank()) {
                showToast("剪贴板为空")
                return@setOnClickListener
            }
            if (text.length > MAX_PREVIEW_CHARS) {
                val group = binding.etImportGroup.text?.toString()?.trim()?.ifBlank { Repository.GROUP_CUSTOM } ?: Repository.GROUP_CUSTOM
                hideSoftKeyboard()
                setImportBusy(true)
                executeDirectTextImport(text, group, binding.cbReplaceCustom.isChecked)
                return@setOnClickListener
            }
            binding.etImportInput.setText(text)
            binding.etImportInput.setSelection(text.length)
            refreshImportPreview()
            binding.btnConfirmImport.requestFocus()
            showToast("已粘贴剪贴板内容")
        }
        binding.btnClearImport.setOnClickListener {
            if (isImportInProgress) return@setOnClickListener
            binding.etImportInput.text?.clear()
            refreshImportPreview()
            binding.etImportInput.requestFocus()
        }
        binding.btnCancelImport.setOnClickListener {
            if (!isImportInProgress) closeNativeImportDialog()
        }
        binding.btnPickLocalFile.setOnClickListener {
            if (isImportInProgress) return@setOnClickListener
            runCatching {
                openDocumentLauncher.launch(arrayOf("*/*"))
            }.onFailure {
                showToast("当前设备精简了系统文件管理器，请直接粘贴链接或文本导入")
            }
        }
        binding.btnConfirmImport.setOnClickListener {
            handleConfirmNativeImport()
        }
        val previewWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                mainHandler.removeCallbacks(previewUpdateRunnable)
                mainHandler.postDelayed(previewUpdateRunnable, 180L)
            }
        }
        binding.etImportInput.addTextChangedListener(previewWatcher)
        binding.etImportGroup.addTextChangedListener(previewWatcher)
        binding.etImportGroup.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                hideSoftKeyboard()
                binding.btnConfirmImport.requestFocus()
                true
            } else {
                false
            }
        }
    }

    private fun refreshImportPreview() {
        val raw = binding.etImportInput.text?.toString()?.trim().orEmpty()
        if (raw.isBlank()) {
            binding.tvImportPreview.text = "支持：M3U/M3U8、TXT 分组源、TVAuto 骆驼源、JSON 直播列表、多链接批量导入（自动 UTF-8 / GB18030 解码）"
            return
        }
        val urls = extractAllHttpUrlsIfUrlList(raw)
        if (urls != null) {
            val hasGithubBlob = urls.any { it.contains("github.com/", true) && it.contains("/blob/", true) }
            val extra = if (hasGithubBlob) "（已检测到 GitHub 链接，将自动转为 raw 直链）" else ""
            binding.tvImportPreview.text = "已识别 ${urls.size} 条远程订阅链接$extra"
            return
        }
        if (raw.length > 40_000) {
            binding.tvImportPreview.text = "已读取大体积源文本（${raw.length} 字符），点击“立即导入”即可快速入库"
            return
        }
        val group = binding.etImportGroup.text?.toString()?.trim()?.ifBlank { Repository.GROUP_CUSTOM } ?: Repository.GROUP_CUSTOM
        val preview = Repository.previewMixedPlaylist(raw, group)
        binding.tvImportPreview.text = if (preview.channelCount > 0) {
            val gText = preview.groups.take(4).joinToString("、")
            val gSuffix = if (preview.groups.size > 4) " 等" else ""
            "已识别 ${preview.formatLabel}：约 ${preview.channelCount} 个频道 / ${preview.sourceCount} 条线路（$gText$gSuffix）"
        } else {
            "暂未识别到有效频道条目，请检查链接或格式"
        }
    }

    private fun extractAllHttpUrlsIfUrlList(rawInput: String): List<String>? {
        val lines = rawInput.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .toList()
        if (lines.isEmpty()) return null
        val allUrls = lines.all { it.startsWith("http://", true) || it.startsWith("https://", true) }
        return if (allUrls) lines.distinct() else null
    }

    private fun openNativeImportDialog() {
        if (isCurrentlyInPip()) return
        hideOsdImmediate()
        if (isDrawerVisible()) closeDrawerImmediate()
        isImportClosing = false
        binding.nativeImportOverlay.animate().cancel()
        binding.nativeImportCard.animate().cancel()
        binding.nativeImportOverlay.alpha = 0f
        binding.nativeImportOverlay.visibility = View.VISIBLE
        binding.nativeImportOverlay.bringToFront()
        binding.nativeImportCard.translationY = dpToPx(28f)
        binding.nativeImportCard.scaleX = 0.96f
        binding.nativeImportCard.scaleY = 0.96f
        binding.nativeImportOverlay.animate().alpha(1f).setDuration(200L).setInterpolator(appleEaseOut).start()
        binding.nativeImportCard.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(260L).setInterpolator(appleEaseOut).start()
        if (!isImportInProgress) {
            setImportBusy(false)
        }
        refreshImportPreview()
        binding.etImportInput.post {
            binding.etImportInput.requestFocus()
        }
    }

    private fun closeNativeImportDialog() {
        hideSoftKeyboard()
        binding.etImportInput.clearFocus()
        binding.etImportGroup.clearFocus()
        if (binding.nativeImportOverlay.visibility != View.VISIBLE || isImportClosing) return
        isImportClosing = true
        binding.nativeImportOverlay.animate().cancel()
        binding.nativeImportCard.animate().cancel()
        binding.nativeImportCard.animate().translationY(dpToPx(18f)).scaleX(0.97f).scaleY(0.97f).setDuration(170L).setInterpolator(appleEaseIn).start()
        binding.nativeImportOverlay.animate().alpha(0f).setDuration(180L).setInterpolator(appleEaseIn).withEndAction {
            isImportClosing = false
            binding.nativeImportOverlay.visibility = View.GONE
            binding.nativeImportOverlay.alpha = 1f
            binding.nativeImportCard.translationY = 0f
            binding.nativeImportCard.scaleX = 1f
            binding.nativeImportCard.scaleY = 1f
        }.start()
    }

    private fun handlePickedLocalFile(uri: Uri) {
        val group = binding.etImportGroup.text?.toString()?.trim()?.ifBlank { Repository.GROUP_CUSTOM } ?: Repository.GROUP_CUSTOM
        setImportBusy(true)
        lifecycleScope.launch {
            val readOutcome = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = readBytesWithLimit(uri, MAX_IMPORT_FILE_BYTES)
                    decodeTextUtf8OrGb18030(bytes)
                }
            }
            if (isFinishing || isDestroyed) return@launch
            val decoded = readOutcome.getOrElse { err ->
                setImportBusy(false)
                showToast(err.message ?: "读取本地文件失败")
                return@launch
            }
            if (decoded.isBlank()) {
                setImportBusy(false)
                showToast("所选文件内容为空")
                return@launch
            }
            if (decoded.length < MAX_PREVIEW_CHARS) {
                setImportBusy(false)
                binding.etImportInput.setText(decoded)
                binding.etImportInput.setSelection(decoded.length)
                refreshImportPreview()
                binding.btnConfirmImport.requestFocus()
                showToast("已读取文件（${decoded.length} 字符），请确认后点击立即导入")
            } else {
                executeDirectTextImport(decoded, group, binding.cbReplaceCustom.isChecked)
            }
        }
    }

    private fun readBytesWithLimit(uri: Uri, maxBytes: Int): ByteArray {
        val inputStream = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法打开所选文件")
        return inputStream.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw IllegalArgumentException("文件超过 5MB 限制，请拆分后再导入")
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
    }

    private fun decodeTextUtf8OrGb18030(bytes: ByteArray): String = Repository.decodePlaylistBytes(bytes)

    private fun handleConfirmNativeImport() {
        if (isImportInProgress) return
        val rawInput = binding.etImportInput.text?.toString()?.trim().orEmpty()
        if (rawInput.isBlank()) {
            showToast("请先粘贴订阅链接或直播源文本")
            return
        }
        val group = binding.etImportGroup.text?.toString()?.trim()?.ifBlank { Repository.GROUP_CUSTOM } ?: Repository.GROUP_CUSTOM
        val saveAsSub = binding.cbSaveSubscription.isChecked
        val replaceCustom = binding.cbReplaceCustom.isChecked
        val urlList = extractAllHttpUrlsIfUrlList(rawInput)

        hideSoftKeyboard()
        setImportBusy(true)
        if (urlList != null && urlList.size == 1) {
            val singleUrl = urlList.first()
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        repository.importFromUrlWithOptions(
                            playlistUrl = singleUrl,
                            defaultGroup = group,
                            saveAsSubscription = saveAsSub,
                            replaceExistingCustom = replaceCustom
                        )
                    }
                }
                if (isFinishing || isDestroyed) return@launch
                setImportBusy(false)
                result.fold(
                    onSuccess = { (channels, sources) ->
                        if (channels > 0) {
                            finishNativeImportSuccess(channels, sources)
                        } else {
                            showToast("未从该链接识别到有效频道")
                        }
                    },
                    onFailure = { err ->
                        showToast("导入失败：${err.message ?: "请检查网络或链接"}")
                    }
                )
            }
        } else if (urlList != null && urlList.size > 1) {
            lifecycleScope.launch {
                val batchRes = withContext(Dispatchers.IO) {
                    repository.importMultipleUrls(
                        urls = urlList,
                        defaultGroup = group,
                        saveAsSubscription = saveAsSub,
                        replaceExistingCustom = replaceCustom
                    )
                }
                if (isFinishing || isDestroyed) return@launch
                setImportBusy(false)
                if (batchRes.succeededCount > 0) {
                    finishNativeImportSuccess(
                        batchRes.channels,
                        batchRes.sources,
                        "批量导入完成：成功 ${batchRes.succeededCount}/${batchRes.totalUrls} 个链接（共 ${batchRes.channels} 频道）"
                    )
                } else {
                    showToast("批量导入失败：${batchRes.lastError ?: "请检查网络或链接"}")
                }
            }
        } else {
            executeDirectTextImport(rawInput, group, replaceCustom)
        }
    }

    private fun executeDirectTextImport(rawContent: String, group: String, replaceExistingCustom: Boolean = false) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    repository.importMixedPlaylist(
                        rawContent = rawContent,
                        defaultGroup = group,
                        replaceExistingCustom = replaceExistingCustom
                    )
                }
            }
            if (isFinishing || isDestroyed) return@launch
            setImportBusy(false)
            result.fold(
                onSuccess = { (channels, sources) ->
                    if (channels > 0) {
                        finishNativeImportSuccess(channels, sources)
                    } else {
                        showToast("未识别到有效频道条目，请检查格式")
                    }
                },
                onFailure = { err ->
                    showToast("导入失败：${err.message ?: "请检查直播源格式"}")
                }
            )
        }
    }

    private suspend fun finishNativeImportSuccess(channels: Int, sources: Int, customToast: String? = null) {
        binding.etImportInput.text?.clear()
        binding.etImportGroup.text?.clear()
        binding.cbReplaceCustom.isChecked = false
        refreshImportPreview()
        closeNativeImportDialog()
        val updated = withContext(Dispatchers.IO) { repository.getChannelsSnapshot() }
        allChannels = updated
        groupEntries = buildGroupEntries(updated, repository.getFavoriteChannelIdsSnapshot())
        showToast(customToast ?: "导入成功：共 $channels 个频道，$sources 条线路")
        openDrawerAtCurrentChannel()
    }

    private fun setImportBusy(busy: Boolean) {
        isImportInProgress = busy
        binding.btnConfirmImport.isEnabled = !busy
        binding.btnConfirmImport.text = if (busy) "导入中..." else "立即导入"
        binding.btnPickLocalFile.isEnabled = !busy
        binding.btnCancelImport.isEnabled = !busy
        binding.btnPasteClipboard.isEnabled = !busy
        binding.btnClearImport.isEnabled = !busy
        binding.cbSaveSubscription.isEnabled = !busy
        binding.cbReplaceCustom.isEnabled = !busy
    }

    private fun hideSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val token = currentFocus?.windowToken ?: binding.nativeImportOverlay.windowToken ?: return
        imm.hideSoftInputFromWindow(token, 0)
    }

    private fun setupBackGestureHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isScreenLocked -> setScreenLocked(false)
                    isNativeImportVisible() -> closeNativeImportDialog()
                    isQrZoomVisible() -> closeQrZoomDialog()
                    isSourcePickerVisible() -> closeSourcePickerDialog()
                    isManageDialogVisible() -> closeManageDialog()
                    isDrawerVisible() -> closeDrawer()
                    dualEngine.webController.isRawMode -> exitRawMode()
                    else -> handleDoubleBackExit()
                }
            }
        })
    }

    private fun observeChannels() {
        lifecycleScope.launch { repository.initialize() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    while (true) {
                        delay(AUTO_SYNC_CHECK_INTERVAL_MS)
                        if (repository.shouldAutoSync()) {
                            withContext(Dispatchers.IO) {
                                runCatching { repository.syncSubscriptions() }
                                runCatching { repository.syncEpg() }
                            }
                        }
                    }
                }
                repository.channels.collect { channels ->
                    allChannels = channels
                    groupEntries = buildGroupEntries(channels, repository.getFavoriteChannelIdsSnapshot())
                    if (isDrawerVisible()) refreshDrawerState()
                    if (!hasRestoredInitialChannel && channels.isNotEmpty()) {
                        hasRestoredInitialChannel = true
                        val lastId = repository.getConfigSnapshot().lastChannelId
                        playChannelAtIndex(channels.indexOfFirst { it.id == lastId }.takeIf { it >= 0 } ?: 0)
                        triggerAutoSyncOnEntry(force = true)
                    } else if (channels.isNotEmpty()) {
                        val activeId = dualEngine.getCurrentChannel()?.id.orEmpty()
                        channels.indexOfFirst { it.id == activeId }.takeIf { it >= 0 }?.let { currentChannelIndex = it }
                    }
                }
            }
        }
    }

    private fun triggerAutoSyncOnEntry(force: Boolean) {
        val now = System.currentTimeMillis()
        if (isEntrySyncRunning) return
        if (!force && now - lastEntrySyncAttemptMs < ENTRY_SYNC_DEBOUNCE_MS) return
        isEntrySyncRunning = true
        lastEntrySyncAttemptMs = now
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val res = runCatching { repository.syncSubscriptions() }.getOrNull()
                runCatching { repository.syncEpg() }
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    if (res != null && res.success) {
                        val msg = "订阅源已自动更新：${res.totalChannelCount} 频道"
                        if (isManageDialogVisible()) binding.tvManageHint.text = msg
                        if (!isCurrentlyInPip()) showToast(msg)
                    }
                }
            } finally {
                isEntrySyncRunning = false
            }
        }
    }

    private fun playChannelAtIndex(index: Int) {
        if (allChannels.isEmpty()) return
        val safeIdx = index.coerceIn(0, allChannels.lastIndex)
        currentChannelIndex = safeIdx
        previewChannelIndex = safeIdx
        isSwitchPending = false
        val ch = allChannels[safeIdx]
        recordRecentChannel(ch.id)
        dualEngine.playChannel(ch, 0)
        updateMobilePlayPauseIcon(false)
        if (isMuted) {
            dualEngine.exoController.setMuted(true)
            dualEngine.webController.setMuted(true)
        }
        updateRawModeUi()
        lifecycleScope.launch(Dispatchers.IO) { repository.updateLastChannelId(ch.id) }
    }

    private fun stepChannelDebounced(delta: Int) {
        if (allChannels.isEmpty()) return
        val next = ((if (isSwitchPending) previewChannelIndex else currentChannelIndex) + delta + allChannels.size) % allChannels.size
        previewChannelIndex = next
        isSwitchPending = true
        val ch = allChannels[next]
        showOsd(ch, next, 0, ch.sources.firstOrNull()?.engine ?: EngineType.AUTO)
        mainHandler.removeCallbacks(channelSwitchRunnable)
        mainHandler.postDelayed(channelSwitchRunnable, 180L)
    }

    private fun stepChannelImmediate(delta: Int) {
        if (allChannels.isNotEmpty()) {
            mainHandler.removeCallbacks(channelSwitchRunnable)
            playChannelAtIndex((currentChannelIndex + delta + allChannels.size) % allChannels.size)
        }
    }

    private fun switchToNextSource() {
        val ch = dualEngine.getCurrentChannel() ?: return
        if (ch.sources.size <= 1) {
            showToast("当前频道仅有一条线路")
            showCurrentOsd()
            return
        }
        dualEngine.switchSource((dualEngine.getCurrentSourceIndex() + 1) % ch.sources.size)
    }

    private fun enterPictureInPictureSafe() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            showToast("当前设备不支持画中画")
            return
        }
        runCatching {
            hideAllOverlaysForPip()
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            val entered = enterPictureInPictureMode(params)
            if (!entered) showToast("当前设备不支持画中画")
        }.onFailure {
            showToast("当前设备不支持画中画")
        }
    }

    private fun hideAllOverlaysForPip() {
        mainHandler.removeCallbacks(pendingSingleTapRunnable)
        hideOsdImmediate()
        closeDrawerImmediate()
        closeSourcePickerImmediate()
        closeQrZoomImmediate()
        isManageClosing = false
        binding.manageDialogOverlay.animate().cancel()
        binding.manageDialogCard.animate().cancel()
        binding.manageDialogOverlay.visibility = View.GONE
        binding.manageDialogOverlay.alpha = 1f
        binding.manageDialogCard.alpha = 1f
        binding.manageDialogCard.scaleX = 1f
        binding.manageDialogCard.scaleY = 1f
        stopLocalWebServer()
        isImportClosing = false
        hideSoftKeyboard()
        binding.nativeImportOverlay.animate().cancel()
        binding.nativeImportCard.animate().cancel()
        binding.nativeImportOverlay.visibility = View.GONE
        binding.nativeImportOverlay.alpha = 1f
        binding.nativeImportCard.translationY = 0f
        binding.nativeImportCard.scaleX = 1f
        binding.nativeImportCard.scaleY = 1f
        numericBuffer.clear()
        mainHandler.removeCallbacks(numericCommitRunnable)
        binding.numericJumpCard.animate().cancel()
        binding.numericJumpCard.visibility = View.GONE
        binding.rawModeBadge.visibility = View.GONE
        mainHandler.removeCallbacks(hideGestureHudRunnable)
        binding.mobileGestureHud.animate().cancel()
        binding.mobileGestureHud.visibility = View.GONE
        mainHandler.removeCallbacks(hideUnlockBtnRunnable)
        binding.btnMobileUnlock.animate().cancel()
        binding.btnMobileUnlock.visibility = View.GONE
        binding.tvCurtainLogo.animate().cancel()
        binding.overlayLoadingCurtain.animate().cancel()
        binding.overlayLoadingCurtain.visibility = View.GONE
    }

    private fun isCurrentlyInPip(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode

    private fun appendNumericDigit(digit: Int) {
        if (numericBuffer.length >= 4) numericBuffer.clear()
        numericBuffer.append(digit)
        val num = numericBuffer.toString().toIntOrNull()
        binding.topRightQuickBar.animate().cancel()
        binding.topRightQuickBar.visibility = View.GONE
        binding.numericJumpCard.animate().cancel()
        if (binding.numericJumpCard.visibility != View.VISIBLE) {
            binding.numericJumpCard.alpha = 0f
            binding.numericJumpCard.scaleX = 0.92f
            binding.numericJumpCard.scaleY = 0.92f
            binding.numericJumpCard.visibility = View.VISIBLE
            binding.numericJumpCard.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(180L)
                .setInterpolator(appleEaseOut)
                .start()
        } else {
            binding.numericJumpCard.alpha = 1f
            binding.numericJumpCard.scaleX = 1f
            binding.numericJumpCard.scaleY = 1f
        }
        binding.tvNumericInput.text = numericBuffer.toString()
        binding.tvNumericPreview.text = if (num != null && num in 1..allChannels.size) allChannels[num - 1].name else "无此台号"
        mainHandler.removeCallbacks(numericCommitRunnable)
        mainHandler.postDelayed(numericCommitRunnable, 1500L)
    }

    private fun openDrawerAtCurrentChannel(preferAllGroup: Boolean = isCompactDrawerMode()) {
        if (isCurrentlyInPip()) return
        if (allChannels.isEmpty()) return showToast("频道列表为空")
        hideOsdImmediate()
        isDrawerClosing = false
        val cur = allChannels.getOrNull(currentChannelIndex) ?: allChannels.first()
        val favIds = repository.getFavoriteChannelIdsSnapshot()
        groupEntries = buildGroupEntries(allChannels, favIds)
        val gIdx = if (preferAllGroup) {
            groupEntries.indexOfFirst { it.name == GROUP_ALL }.coerceAtLeast(0)
        } else {
            groupEntries.indexOfFirst { it.name == cur.group }.coerceAtLeast(0)
        }
        if (currentSearchQuery.isNotEmpty()) {
            currentSearchQuery = ""
            binding.etChannelSearch.text?.clear()
        }
        updateDrawerResponsiveLayout()
        applyDrawerViewMode(scrollToActive = false)
        binding.tvDrawerSubtitle.text = "共 ${allChannels.size} 个频道 · 长按收藏"
        groupAdapter.submitList(groupEntries, gIdx)
        populateChannelsForGroup(groupEntries.getOrNull(gIdx)?.name.orEmpty(), favIds)
        binding.overlaySafeAreaContainer.bringToFront()
        binding.drawerPanel.animate().cancel()
        binding.drawerPanel.alpha = 0f
        binding.drawerPanel.translationX = -dpToPx(24f)
        binding.drawerPanel.visibility = View.VISIBLE
        binding.drawerPanel.bringToFront()
        binding.drawerPanel.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(if (isCompactDrawerMode()) 190L else 240L)
            .setInterpolator(appleEaseOut)
            .start()
        binding.rvGroups.scrollToPosition(gIdx)
        val cPos = channelAdapter.indexOfChannelId(cur.id).coerceAtLeast(0)
        binding.rvChannels.scrollToPosition(cPos)
        if (!isCompactDrawerMode() || isTvDevice()) {
            binding.rvChannels.post {
                binding.rvChannels.findViewHolderForAdapterPosition(cPos)?.itemView?.requestFocus()
                    ?: binding.rvChannels.requestFocus()
            }
        }
    }

    private fun closeDrawer() {
        hideSoftKeyboard()
        binding.etChannelSearch.clearFocus()
        if (binding.drawerPanel.visibility != View.VISIBLE || isDrawerClosing) return
        isDrawerClosing = true
        binding.drawerPanel.animate().cancel()
        binding.drawerPanel.animate()
            .alpha(0f)
            .translationX(-dpToPx(24f))
            .setDuration(180L)
            .setInterpolator(appleEaseIn)
            .withEndAction {
                isDrawerClosing = false
                binding.drawerPanel.visibility = View.GONE
                binding.drawerPanel.alpha = 1f
                binding.drawerPanel.translationX = 0f
            }.start()
    }

    private fun closeDrawerImmediate() {
        hideSoftKeyboard()
        binding.etChannelSearch.clearFocus()
        isDrawerClosing = false
        binding.drawerPanel.animate().cancel()
        binding.drawerPanel.alpha = 1f
        binding.drawerPanel.translationX = 0f
        binding.drawerPanel.visibility = View.GONE
    }

    private fun buildGroupEntries(channels: List<Channel>, favoriteIds: Set<String>): List<GroupEntry> {
        val grouped = channels.groupBy { it.group }.map { GroupEntry(it.key, it.value.size) }
        val pinned = mutableListOf(GroupEntry(GROUP_ALL, channels.size))
        val favCount = channels.count { it.id in favoriteIds }
        if (favCount > 0) pinned.add(GroupEntry(GROUP_FAVORITES, favCount))
        val channelIdSet = channels.map { it.id }.toSet()
        val recentCount = recentChannelIds.count { it in channelIdSet }
        if (recentCount > 0) pinned.add(GroupEntry(GROUP_RECENTS, recentCount))
        return pinned + grouped
    }

    private fun refreshDrawerState(preserveChannelPos: Int? = null) {
        val favIds = repository.getFavoriteChannelIdsSnapshot()
        val prevGroupName = groupEntries.getOrNull(groupAdapter.selectedPosition)?.name
        groupEntries = buildGroupEntries(allChannels, favIds)
        if (!isDrawerVisible()) return

        binding.tvDrawerSubtitle.text = "共 ${allChannels.size} 个频道 · 长按收藏"
        val targetIdx = prevGroupName?.let { name -> groupEntries.indexOfFirst { it.name == name }.takeIf { it >= 0 } } ?: 0
        groupAdapter.submitList(groupEntries, targetIdx)
        if (currentSearchQuery.isNotEmpty()) {
            populateChannelsForSearch(currentSearchQuery, favIds)
        } else {
            populateChannelsForGroup(groupEntries.getOrNull(targetIdx)?.name.orEmpty(), favIds)
        }

        if (preserveChannelPos != null && channelAdapter.itemCount > 0) {
            val safePos = preserveChannelPos.coerceIn(0, channelAdapter.itemCount - 1)
            binding.rvChannels.scrollToPosition(safePos)
            binding.rvChannels.post {
                binding.rvChannels.findViewHolderForAdapterPosition(safePos)?.itemView?.requestFocus()
                    ?: binding.rvChannels.requestFocus()
            }
        }
    }

    private fun populateChannelsForSearch(
        query: String,
        favoriteIds: Set<String> = repository.getFavoriteChannelIdsSnapshot()
    ) {
        val needle = query.lowercase(Locale.ROOT)
        val list = allChannels.mapIndexedNotNull { idx, ch ->
            val numStr = String.format(Locale.US, "%03d", idx + 1)
            val curTitle = repository.getCurrentAndNextProgram(ch).first?.title.orEmpty().lowercase(Locale.ROOT)
            val matched = ch.name.lowercase(Locale.ROOT).contains(needle) ||
                ch.group.lowercase(Locale.ROOT).contains(needle) ||
                numStr.contains(needle) ||
                curTitle.contains(needle)
            if (matched) ChannelDisplayItem(idx + 1, ch) else null
        }
        val activeId = dualEngine.getCurrentChannel()?.id ?: allChannels.getOrNull(currentChannelIndex)?.id.orEmpty()
        binding.tvDrawerSubtitle.text = "搜索 “$query” · 找到 ${list.size} 个频道"
        channelAdapter.submitList(list, activeId, favoriteIds)
    }

    private fun populateChannelsForGroup(
        groupName: String,
        favoriteIds: Set<String> = repository.getFavoriteChannelIdsSnapshot()
    ) {
        val list = when (groupName) {
            GROUP_ALL -> allChannels.mapIndexed { idx, ch -> ChannelDisplayItem(idx + 1, ch) }
            GROUP_RECENTS -> {
                val indexMap = allChannels.mapIndexed { idx, ch -> ch.id to Pair(idx + 1, ch) }.toMap()
                recentChannelIds.mapNotNull { id ->
                    indexMap[id]?.let { (num, ch) -> ChannelDisplayItem(num, ch) }
                }
            }
            else -> allChannels.mapIndexedNotNull { idx, ch ->
                val matched = if (groupName == GROUP_FAVORITES) ch.id in favoriteIds else ch.group == groupName
                if (matched) ChannelDisplayItem(idx + 1, ch) else null
            }
        }
        val activeId = dualEngine.getCurrentChannel()?.id ?: allChannels.getOrNull(currentChannelIndex)?.id.orEmpty()
        binding.tvDrawerSubtitle.text = if (groupName.isNotBlank()) "$groupName · ${list.size} 个频道" else "共 ${allChannels.size} 个频道"
        channelAdapter.submitList(list, activeId, favoriteIds)
    }

    private fun openSourcePickerDialog() {
        if (isCurrentlyInPip()) return
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
        if (ch.sources.isEmpty()) return
        val activeSrcIdx = dualEngine.getCurrentSourceIndex().coerceIn(0, ch.sources.lastIndex)
        val entries = ch.sources.mapIndexed { i, src ->
            SourcePickerEntry(
                index = i,
                source = src,
                isActive = i == activeSrcIdx,
                healthLabel = dualEngine.getSourceHealthLabel(src.url)
            )
        }
        binding.tvSourcePickerTitle.text = ch.name
        binding.tvSourcePickerSubtitle.text = "共 ${ch.sources.size} 条线路 · 点击立即切换"
        sourcePickerAdapter.submitList(entries)
        isSourcePickerClosing = false
        binding.sourcePickerOverlay.animate().cancel()
        binding.sourcePickerCard.animate().cancel()
        binding.sourcePickerCard.layoutParams.width = minOf(dpToPx(420f).toInt(), (resources.displayMetrics.widthPixels * 0.88f).toInt())
        binding.sourcePickerOverlay.alpha = 0f
        binding.sourcePickerOverlay.visibility = View.VISIBLE
        binding.sourcePickerOverlay.bringToFront()
        binding.sourcePickerCard.alpha = 0f
        binding.sourcePickerCard.scaleX = 0.94f
        binding.sourcePickerCard.scaleY = 0.94f
        binding.sourcePickerOverlay.animate().alpha(1f).setDuration(200L).setInterpolator(appleEaseOut).start()
        binding.sourcePickerCard.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(240L).setInterpolator(appleEaseOut).start()
        binding.rvSourcePicker.post {
            binding.rvSourcePicker.findViewHolderForAdapterPosition(activeSrcIdx)?.itemView?.requestFocus()
                ?: binding.btnCloseSourcePicker.requestFocus()
        }
    }

    private fun closeSourcePickerDialog() {
        if (binding.sourcePickerOverlay.visibility != View.VISIBLE || isSourcePickerClosing) return
        isSourcePickerClosing = true
        binding.sourcePickerOverlay.animate().cancel()
        binding.sourcePickerCard.animate().cancel()
        binding.sourcePickerCard.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(160L).setInterpolator(appleEaseIn).start()
        binding.sourcePickerOverlay.animate().alpha(0f).setDuration(170L).setInterpolator(appleEaseIn).withEndAction {
            isSourcePickerClosing = false
            binding.sourcePickerOverlay.visibility = View.GONE
            binding.sourcePickerOverlay.alpha = 1f
            binding.sourcePickerCard.alpha = 1f
            binding.sourcePickerCard.scaleX = 1f
            binding.sourcePickerCard.scaleY = 1f
        }.start()
    }

    private fun closeSourcePickerImmediate() {
        isSourcePickerClosing = false
        binding.sourcePickerOverlay.animate().cancel()
        binding.sourcePickerCard.animate().cancel()
        binding.sourcePickerOverlay.visibility = View.GONE
        binding.sourcePickerOverlay.alpha = 1f
        binding.sourcePickerCard.alpha = 1f
        binding.sourcePickerCard.scaleX = 1f
        binding.sourcePickerCard.scaleY = 1f
    }

    private fun isTvDevice(): Boolean {
        val uiMode = getSystemService(UiModeManager::class.java)?.currentModeType
        return uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private fun isCompactDrawerMode(): Boolean {
        if (!isTvDevice()) return true
        val dm = resources.displayMetrics
        val heightDp = dm.heightPixels / dm.density
        val widthDp = dm.widthPixels / dm.density
        return heightDp < 520f || widthDp < 600f
    }

    private data class DrawerGeometry(
        val drawerWidthPx: Int,
        val groupRailWidthPx: Int,
        val cardSpanCount: Int,
        val isCompact: Boolean
    )

    private fun computeDrawerGeometry(): DrawerGeometry {
        val dm = resources.displayMetrics
        val density = dm.density
        val widthPx = dm.widthPixels
        val widthDp = widthPx / density
        val compact = isCompactDrawerMode()
        val isLandscape = widthPx >= dm.heightPixels

        val targetDrawerPx: Int
        val railDp: Float
        if (compact) {
            if (isLandscape) {
                targetDrawerPx = (widthPx * 0.27f).toInt().coerceIn(
                    dpToPx(236f).toInt(),
                    dpToPx(296f).toInt()
                )
                railDp = 76f
            } else {
                targetDrawerPx = minOf(dpToPx(276f).toInt(), (widthPx * 0.72f).toInt())
                railDp = 76f
            }
        } else {
            targetDrawerPx = (widthPx * 0.26f).toInt().coerceIn(
                dpToPx(256f).toInt(),
                dpToPx(340f).toInt()
            )
            railDp = if (widthDp >= 1080f) 88f else 82f
        }

        val railPx = dpToPx(railDp).toInt()
        val chromeHorizontalPx = dpToPx(if (compact) 18f else 26f).toInt()
        val channelPaneDp = ((targetDrawerPx - railPx - chromeHorizontalPx) / density).coerceAtLeast(120f)
        val spanCount = if (isDrawerCardMode) {
            if (channelPaneDp < 240f) 1 else 2
        } else 1

        return DrawerGeometry(targetDrawerPx, railPx, spanCount, compact)
    }

    private fun updateDrawerResponsiveLayout() {
        val geo = computeDrawerGeometry()
        val compact = geo.isCompact
        val drawerWidthDp = geo.drawerWidthPx / resources.displayMetrics.density
        val ultra = drawerWidthDp < 345f
        val tv = isTvDevice()

        binding.drawerPanel.setBackgroundResource(
            if (compact || ultra) R.drawable.bg_glass_panel_compact else R.drawable.bg_glass_panel
        )
        val padH = dpToPx(if (compact) 6f else 8f).toInt()
        val padV = dpToPx(if (compact) 6f else 10f).toInt()
        binding.drawerPanel.setPadding(padH, padV, padH, padV)

        binding.drawerHeaderRow.visibility = if (compact) View.GONE else View.VISIBLE
        binding.drawerDividerBottom.visibility = if (compact || ultra) View.GONE else View.VISIBLE
        binding.tvDrawerFooterHint.visibility = if (compact || ultra) View.GONE else View.VISIBLE
        binding.tvDrawerFooterHint.text = if (tv) {
            "方向键选台 · 确认播放 · 长按收藏"
        } else {
            "轻点左侧展开频道 · 长按收藏 · 左滑切线"
        }

        (binding.drawerSearchRow.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val bottomM = dpToPx(if (compact || ultra) 4f else 6f).toInt()
            if (lp.bottomMargin != bottomM) {
                lp.bottomMargin = bottomM
                binding.drawerSearchRow.layoutParams = lp
            }
        }
        (binding.drawerDividerTop.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val bottomM = dpToPx(if (compact || ultra) 4f else 6f).toInt()
            if (lp.bottomMargin != bottomM) {
                lp.bottomMargin = bottomM
                binding.drawerDividerTop.layoutParams = lp
            }
        }
        (binding.drawerRailDivider.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val sideM = dpToPx(if (compact || ultra) 3f else 5f).toInt()
            if (lp.leftMargin != sideM || lp.rightMargin != sideM) {
                lp.marginStart = sideM
                lp.marginEnd = sideM
                binding.drawerRailDivider.layoutParams = lp
            }
        }

        binding.btnDrawerManage.text = "管理"
        binding.btnDrawerManage.textSize = if (ultra) 11f else 12f
        binding.btnDrawerManage.setBackgroundResource(
            if (compact || ultra) R.drawable.bg_focus_button else R.drawable.bg_focus_button_primary
        )
        binding.btnDrawerManage.setTextColor(
            if (compact || ultra) {
                ContextCompat.getColorStateList(this, R.color.selector_apple_button_text)
            } else {
                ContextCompat.getColorStateList(this, R.color.white)
            }
        )
        val managePadH = dpToPx(if (ultra) 6f else 10f).toInt()
        binding.btnDrawerManage.setPadding(managePadH, 0, managePadH, 0)
        (binding.btnDrawerManage.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val startM = dpToPx(if (ultra) 4f else 6f).toInt()
            if (lp.marginStart != startM) {
                lp.marginStart = startM
                binding.btnDrawerManage.layoutParams = lp
            }
        }
        (binding.btnToggleViewMode.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            val startM = dpToPx(if (ultra) 4f else 6f).toInt()
            if (lp.marginStart != startM) {
                lp.marginStart = startM
                binding.btnToggleViewMode.layoutParams = lp
            }
        }

        binding.etChannelSearch.textSize = if (ultra) 11.5f else 12.5f
        binding.etChannelSearch.hint = if (ultra) {
            "搜频道"
        } else if (compact) {
            if (allChannels.isNotEmpty()) "共 ${allChannels.size} 台 · 搜频道" else "搜频道"
        } else {
            "搜索频道或节目..."
        }

        groupAdapter.compactMode = compact
        groupAdapter.ultraCompact = ultra
        channelAdapter.compactMode = compact
        channelAdapter.ultraCompact = ultra

        binding.drawerPanel.layoutParams?.let { params ->
            if (params.width != geo.drawerWidthPx) {
                params.width = geo.drawerWidthPx
                binding.drawerPanel.layoutParams = params
            }
        }
        binding.rvGroups.layoutParams?.let { params ->
            if (params.width != geo.groupRailWidthPx) {
                params.width = geo.groupRailWidthPx
                binding.rvGroups.layoutParams = params
            }
        }
    }

    private fun applyDrawerViewMode(scrollToActive: Boolean) {
        val geo = computeDrawerGeometry()
        val ultra = (geo.drawerWidthPx / resources.displayMetrics.density) < 345f
        groupAdapter.compactMode = geo.isCompact
        groupAdapter.ultraCompact = ultra
        channelAdapter.compactMode = geo.isCompact
        channelAdapter.ultraCompact = ultra
        channelAdapter.isCardMode = isDrawerCardMode
        val currentLm = binding.rvChannels.layoutManager
        if (isDrawerCardMode) {
            if (currentLm !is GridLayoutManager || currentLm.spanCount != geo.cardSpanCount) {
                binding.rvChannels.layoutManager = GridLayoutManager(this@MainActivity, geo.cardSpanCount)
            }
        } else if (currentLm !is LinearLayoutManager || currentLm is GridLayoutManager) {
            binding.rvChannels.layoutManager = LinearLayoutManager(this@MainActivity)
        }
        binding.btnToggleViewMode.setImageResource(
            if (isDrawerCardMode) R.drawable.ic_aptv_list else R.drawable.ic_aptv_grid
        )
        binding.btnToggleViewMode.contentDescription = if (isDrawerCardMode) "切换为列表视图" else "切换为卡片视图"
        updateDrawerPanelWidth()
        if (scrollToActive) {
            val activeId = dualEngine.getCurrentChannel()?.id ?: allChannels.getOrNull(currentChannelIndex)?.id.orEmpty()
            val pos = channelAdapter.indexOfChannelId(activeId).coerceAtLeast(0)
            if (channelAdapter.itemCount > 0) binding.rvChannels.scrollToPosition(pos)
        }
    }

    private fun updateDrawerPanelWidth() {
        val geo = computeDrawerGeometry()
        val params = binding.drawerPanel.layoutParams
        if (params.width != geo.drawerWidthPx) {
            params.width = geo.drawerWidthPx
            binding.drawerPanel.layoutParams = params
        }
        val railParams = binding.rvGroups.layoutParams
        if (railParams.width != geo.groupRailWidthPx) {
            railParams.width = geo.groupRailWidthPx
            binding.rvGroups.layoutParams = railParams
        }
    }

    private fun loadRecentChannelIds() {
        val prefs = getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
        isDrawerCardMode = if (prefs.contains(KEY_DRAWER_CARD_MODE)) {
            prefs.getBoolean(KEY_DRAWER_CARD_MODE, false)
        } else {
            false
        }
        val raw = prefs.getString(KEY_RECENT_CHANNEL_IDS, "").orEmpty()
        recentChannelIds.clear()
        if (raw.isNotBlank()) {
            recentChannelIds.addAll(raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.take(MAX_RECENT_CHANNELS))
        }
    }

    private fun recordRecentChannel(channelId: String) {
        if (channelId.isBlank()) return
        recentChannelIds.remove(channelId)
        recentChannelIds.add(0, channelId)
        while (recentChannelIds.size > MAX_RECENT_CHANNELS) {
            recentChannelIds.removeAt(recentChannelIds.lastIndex)
        }
        getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECENT_CHANNEL_IDS, recentChannelIds.joinToString(","))
            .apply()
    }

    private fun openManageDialog() {
        if (isCurrentlyInPip()) return
        hideOsdImmediate()
        isManageClosing = false
        val targetWidth = minOf(dpToPx(680f).toInt(), (resources.displayMetrics.widthPixels * 0.94f).toInt())
        binding.manageDialogCard.layoutParams = binding.manageDialogCard.layoutParams.apply {
            width = targetWidth
        }
        binding.manageDialogOverlay.animate().cancel()
        binding.manageDialogCard.animate().cancel()
        binding.manageDialogOverlay.alpha = 0f
        binding.manageDialogOverlay.visibility = View.VISIBLE
        binding.manageDialogOverlay.bringToFront()
        binding.manageDialogCard.alpha = 0f
        binding.manageDialogCard.scaleX = 0.94f
        binding.manageDialogCard.scaleY = 0.94f
        binding.manageDialogOverlay.animate().alpha(1f).setDuration(200L).setInterpolator(appleEaseOut).start()
        binding.manageDialogCard.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(250L).setInterpolator(appleEaseOut).start()
        updateRawModeUi()
        updateManagePlaybackUi()
        syncManageSliders()
        updateManageSleepTimerUi()
        startLocalWebServer()
        binding.manageDialogCard.postDelayed({
            if (isManageDialogVisible()) binding.btnToggleRawMode.requestFocus()
        }, 60L)
    }

    private fun cycleResizeModeAndNotify() {
        val modeLabel = dualEngine.cycleResizeMode()
        currentRatioLabel = modeLabel
        updateManagePlaybackUi()
        showToast(modeLabel)
    }

    private fun toggleDecoderModeAndNotify() {
        val decoderLabel = dualEngine.exoController.toggleDecoderMode()
        currentDecoderLabel = decoderLabel
        updateManagePlaybackUi()
        showToast(decoderLabel)
    }

    private fun toggleWebRenderModeAndNotify() {
        val fullLabel = dualEngine.cycleWebRenderMode()
        currentWebRenderLabel = dualEngine.getShortWebRenderModeLabel()
        updateManagePlaybackUi()
        showToast("已切换为$fullLabel")
    }

    private fun toggleWebSniffModeAndNotify() {
        val fullLabel = dualEngine.toggleAutoNativeTakeover()
        updateManagePlaybackUi()
        showToast(fullLabel)
    }

    private fun updateManagePlaybackUi() {
        binding.btnManageRatio.text = currentRatioLabel
        binding.btnManageDecoder.text = "解码：${dualEngine.getShortDecoderLabel()}"
        binding.btnQuickDecoder.text = dualEngine.getShortDecoderLabel()
        binding.btnManageWebRender.text = currentWebRenderLabel
        binding.btnManageWebSniff.text = dualEngine.getShortAutoNativeTakeoverLabel()
        binding.btnManageMute.text = if (isMuted) "声音：静音" else "声音：开"
        updateManageTelemetryUi()
    }

    private fun updateManageTelemetryUi() {
        val favCount = repository.getFavoriteChannelIdsSnapshot().size
        binding.tvManageStats.text = "${allChannels.size} 频道 · ${favCount} 收藏"
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
        if (ch == null) {
            binding.ivManageChannelLogo.text = ""
            binding.tvManageChannelName.text = "当前未播放"
            binding.tvManageHealthPill.text = "待测速"
            binding.tvManageNowPlaying.text = "等待连接直播信号..."
            return
        }
        binding.ivManageChannelLogo.text = ""
        binding.ivManageChannelLogo.contentDescription = ch.name
        binding.ivManageChannelLogo.background = ChannelLogoDrawable.forChannel(
            channel = ch,
            cornerRatio = 0.28f,
            highlightRim = true
        )
        binding.tvManageChannelName.text = ch.name
        val total = ch.sources.size.coerceAtLeast(1)
        val idx = dualEngine.getCurrentSourceIndex().coerceIn(0, total - 1)
        val src = ch.sources.getOrNull(idx)
        val health = src?.let { dualEngine.getSourceHealthLabel(it.url) }.orEmpty().ifBlank { "待测速" }
        binding.tvManageHealthPill.text = health
        val engineType = dualEngine.getCurrentEngineType()
        val quality = resolveRealQualityLabel(engineType)
        binding.tvManageNowPlaying.text = "线路 ${idx + 1}/$total · ${engineType.name}${quality?.let { " · $it" }.orEmpty()}"
    }

    private fun syncManageSliders() {
        isUpdatingManageSliders = true
        try {
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val curVol = if (isMuted) 0 else audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxVol)
            val volPct = Math.round((curVol.toFloat() / maxVol.toFloat()) * 100f).coerceIn(0, 100)
            binding.sbManageVolume.progress = volPct
            binding.tvManageVolValue.text = "${volPct}%"

            val bright = readCurrentWindowBrightness()
            val span = (MobileGestureMath.MAX_BRIGHTNESS - MobileGestureMath.MIN_BRIGHTNESS).coerceAtLeast(0.01f)
            val brightPct = Math.round(((bright - MobileGestureMath.MIN_BRIGHTNESS) / span) * 100f).coerceIn(0, 100)
            binding.sbManageBrightness.progress = brightPct
            binding.tvManageBrightValue.text = "${brightPct}%"
        } finally {
            isUpdatingManageSliders = false
        }
    }

    private fun setSleepTimerMinutes(minutes: Int) {
        performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
        mainHandler.removeCallbacks(sleepTimerTickRunnable)
        sleepTimerMinutes = minutes
        if (minutes <= 0) {
            sleepTimerEndElapsedMs = 0L
            updateManageSleepTimerUi()
            showToast("已关闭定时")
        } else {
            sleepTimerEndElapsedMs = SystemClock.elapsedRealtime() + minutes * 60_000L
            updateManageSleepTimerUi()
            mainHandler.postDelayed(sleepTimerTickRunnable, 15_000L)
            showToast("将在 ${minutes} 分钟后暂停播放")
        }
    }

    private fun updateManageSleepTimerUi() {
        val remainingMs = (sleepTimerEndElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        binding.tvManageSleepStatus.text = if (sleepTimerMinutes <= 0 || remainingMs <= 0L) {
            "未开启"
        } else {
            val remainMin = ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L)
            "约 ${remainMin} 分钟后暂停"
        }
        val activeChoice = if (sleepTimerEndElapsedMs > SystemClock.elapsedRealtime()) sleepTimerMinutes else 0
        listOf(
            0 to binding.btnSleepOff,
            15 to binding.btnSleep15,
            30 to binding.btnSleep30,
            60 to binding.btnSleep60
        ).forEach { (value, button) ->
            val selected = value == activeChoice
            button.setBackgroundResource(
                if (selected) R.drawable.bg_focus_button_primary else R.drawable.bg_focus_button
            )
        }
    }

    private fun closeManageDialog(stopServer: Boolean = true) {
        if (binding.manageDialogOverlay.visibility != View.VISIBLE || isManageClosing) return
        isManageClosing = true
        binding.manageDialogOverlay.animate().cancel()
        binding.manageDialogCard.animate().cancel()
        binding.manageDialogCard.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(160L).setInterpolator(appleEaseIn).start()
        binding.manageDialogOverlay.animate().alpha(0f).setDuration(170L).setInterpolator(appleEaseIn).withEndAction {
            isManageClosing = false
            binding.manageDialogOverlay.visibility = View.GONE
            binding.manageDialogOverlay.alpha = 1f
            binding.manageDialogCard.alpha = 1f
            binding.manageDialogCard.scaleX = 1f
            binding.manageDialogCard.scaleY = 1f
        }.start()
        closeQrZoomImmediate()
        if (stopServer) stopLocalWebServer()
    }

    private fun openQrZoomDialog() {
        val qr = lastQrBitmap ?: return
        performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
        binding.ivQrZoomImage.setImageBitmap(qr)
        binding.tvQrZoomUrl.text = lastLanServerUrl.ifBlank { binding.tvServerUrl.text }
        updateQrStatusTexts()
        binding.qrZoomOverlay.animate().cancel()
        binding.qrZoomCard.animate().cancel()
        binding.qrZoomOverlay.alpha = 0f
        binding.qrZoomCard.scaleX = 0.92f
        binding.qrZoomCard.scaleY = 0.92f
        binding.qrZoomOverlay.visibility = View.VISIBLE
        binding.qrZoomOverlay.bringToFront()
        binding.qrZoomOverlay.animate().alpha(1f).setDuration(180L).setInterpolator(appleEaseOut).start()
        binding.qrZoomCard.animate().scaleX(1f).scaleY(1f).setDuration(220L).setInterpolator(appleEaseOut).start()
        binding.btnCloseQrZoom.requestFocus()
    }

    private fun closeQrZoomDialog() {
        if (!isQrZoomVisible()) return
        binding.qrZoomOverlay.animate().cancel()
        binding.qrZoomCard.animate().cancel()
        binding.qrZoomCard.animate().scaleX(0.94f).scaleY(0.94f).setDuration(140L).setInterpolator(appleEaseIn).start()
        binding.qrZoomOverlay.animate().alpha(0f).setDuration(150L).setInterpolator(appleEaseIn).withEndAction {
            closeQrZoomImmediate()
        }.start()
    }

    private fun closeQrZoomImmediate() {
        binding.qrZoomOverlay.animate().cancel()
        binding.qrZoomCard.animate().cancel()
        binding.qrZoomOverlay.visibility = View.GONE
        binding.qrZoomOverlay.alpha = 1f
        binding.qrZoomCard.scaleX = 1f
        binding.qrZoomCard.scaleY = 1f
    }

    private fun updateQrStatusTexts() {
        val active = lastActiveWebClients
        if (lastLanServerUrl.isNotBlank()) {
            val statusLine = if (active > 0) {
                "服务运行中 · 已连接 $active 台管理设备"
            } else {
                "同 Wi-Fi 轻点二维码放大 · 点链接复制"
            }
            binding.tvManageHint.text = statusLine
            binding.tvQrZoomStatus.text = if (active > 0) {
                "已连接 $active 台管理设备 · 实时双向同步中"
            } else {
                "同 Wi-Fi 手机扫码即可遥控与管理频道"
            }
        }
    }

    private fun startLocalWebServer() {
        if (localWebServer != null) return
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { LocalWebServer.startAvailable(applicationContext, repository, remoteControlListener, LocalWebServer.DEFAULT_PORT) }
                .onSuccess { server ->
                    val url = NetworkUtils.buildLanServerUrl(applicationContext, server.boundPort)
                    val qr = NetworkUtils.generateQrCodeBitmap(url, 640)
                    mainHandler.post {
                        if (!isManageDialogVisible()) {
                            server.stop()
                            return@post
                        }
                        localWebServer = server
                        lastLanServerUrl = url
                        lastQrBitmap = qr
                        lastActiveWebClients = 0
                        binding.tvServerUrl.text = url
                        binding.tvQrZoomUrl.text = url
                        binding.ivQrCode.setImageBitmap(qr)
                        binding.ivQrZoomImage.setImageBitmap(qr)
                        updateQrStatusTexts()
                    }
                }.onFailure {
                    mainHandler.post { binding.tvServerUrl.text = "服务启动失败: ${it.message}" }
                }
        }
    }

    private fun stopLocalWebServer() {
        val s = localWebServer ?: return
        localWebServer = null
        lastActiveWebClients = 0
        lifecycleScope.launch(Dispatchers.IO) { runCatching { s.stop() } }
    }

    private fun toggleRawMode() {
        val t = !dualEngine.webController.isRawMode
        dualEngine.webController.setRawMode(t, true)
        updateRawModeUi()
        showToast(if (t) "已开启原始网页模式" else "已退出原始网页模式")
    }

    private fun exitRawMode() {
        if (dualEngine.webController.isRawMode) {
            dualEngine.webController.setRawMode(false, true)
            updateRawModeUi()
            showToast("已恢复自动全屏模式")
        }
    }

    private fun updateRawModeUi() {
        val r = dualEngine.webController.isRawMode && !isCurrentlyInPip()
        binding.rawModeBadge.visibility = if (r) View.VISIBLE else View.GONE
        binding.btnToggleRawMode.text = if (dualEngine.webController.isRawMode) "原始网页模式：开" else "原始网页模式：关"
    }

    private fun showLoadingCurtain(channel: Channel, sourceIndex: Int, engineType: EngineType) {
        if (isCurrentlyInPip()) return
        curtainGeneration += 1L
        binding.overlayLoadingCurtain.animate().cancel()
        binding.overlayLoadingCurtain.alpha = 1f
        binding.overlayLoadingCurtain.visibility = View.VISIBLE
        binding.curtainCenterContent.visibility = View.GONE
        binding.tvCurtainLogo.animate().cancel()
    }

    private fun fadeOutLoadingCurtain() {
        val gen = curtainGeneration
        binding.tvCurtainLogo.animate().cancel()
        binding.overlayLoadingCurtain.animate().cancel()
        if (dualEngine.getCurrentEngineType() == EngineType.WEB) {
            binding.webView.alpha = 1f
            // Wait for Chromium to commit a clean frame, then hide curtain directly without alpha-blending over live video (eliminates tearing flashes).
            dualEngine.webController.runWhenVisualFrameCommitted {
                if (gen != curtainGeneration || isFinishing || isDestroyed) return@runWhenVisualFrameCommitted
                binding.overlayLoadingCurtain.alpha = 1f
                binding.overlayLoadingCurtain.visibility = View.GONE
            }
            return
        }
        if (binding.overlayLoadingCurtain.visibility == View.VISIBLE) {
            binding.overlayLoadingCurtain.animate().alpha(0f).setDuration(90L).withEndAction {
                if (gen == curtainGeneration) {
                    binding.overlayLoadingCurtain.alpha = 1f
                    binding.overlayLoadingCurtain.visibility = View.GONE
                }
            }.start()
        }
    }

    private fun showCurrentOsd() {
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
        showOsd(
            ch,
            allChannels.indexOfFirst { it.id == ch.id }.takeIf { it >= 0 } ?: currentChannelIndex,
            dualEngine.getCurrentSourceIndex(),
            dualEngine.getCurrentEngineType()
        )
    }

    private fun toggleHudVisibility() {
        if (binding.osdContainer.visibility == View.VISIBLE ||
            binding.topRightQuickBar.visibility == View.VISIBLE ||
            binding.mobileRightDock.visibility == View.VISIBLE
        ) {
            mainHandler.removeCallbacks(hideOsdRunnable)
            hideOsdRunnable.run()
        } else {
            showCurrentOsd()
        }
    }

    private fun toggleMobilePlayPause() {
        val paused = dualEngine.toggleUserPlayPause()
        updateMobilePlayPauseIcon(paused)
        showMobileGestureHud(
            iconRes = if (paused) R.drawable.ic_mobile_pause else R.drawable.ic_mobile_play,
            label = if (paused) "已暂停" else "继续播放",
            progress = null
        )
        scheduleHideMobileGestureHud(1100L)
    }

    private fun updateMobilePlayPauseIcon(paused: Boolean) {
        binding.btnMobilePlayPause.setImageResource(
            if (paused) R.drawable.ic_mobile_play else R.drawable.ic_mobile_pause
        )
        binding.btnMobilePlayPause.contentDescription = if (paused) "继续播放" else "暂停播放"
    }

    private fun setScreenLocked(locked: Boolean) {
        isScreenLocked = locked
        if (locked) {
            hideOsdImmediate()
            revealUnlockButtonTemporarily()
            showMobileGestureHud(R.drawable.ic_mobile_lock, "触控已锁定", null)
            scheduleHideMobileGestureHud(1200L)
        } else {
            mainHandler.removeCallbacks(hideUnlockBtnRunnable)
            binding.btnMobileUnlock.animate().cancel()
            binding.btnMobileUnlock.visibility = View.GONE
            binding.btnMobileUnlock.alpha = 1f
            showMobileGestureHud(R.drawable.ic_mobile_unlock, "已解锁触控", null)
            scheduleHideMobileGestureHud(1000L)
            showCurrentOsd()
        }
    }

    private fun revealUnlockButtonTemporarily() {
        mainHandler.removeCallbacks(hideUnlockBtnRunnable)
        binding.btnMobileUnlock.animate().cancel()
        if (binding.btnMobileUnlock.visibility != View.VISIBLE) {
            binding.btnMobileUnlock.alpha = 0f
            binding.btnMobileUnlock.visibility = View.VISIBLE
        }
        binding.btnMobileUnlock.bringToFront()
        binding.btnMobileUnlock.animate().alpha(1f).setDuration(140L).start()
        mainHandler.postDelayed(hideUnlockBtnRunnable, 3200L)
    }

    private fun showMobileGestureHud(iconRes: Int, label: String, progress: Int?) {
        if (isCurrentlyInPip()) return
        mainHandler.removeCallbacks(hideGestureHudRunnable)
        binding.ivMobileGestureIcon.setImageResource(iconRes)
        binding.tvMobileGestureLabel.text = label
        if (progress != null) {
            binding.pbMobileGesture.progress = progress.coerceIn(0, 100)
            binding.pbMobileGesture.visibility = View.VISIBLE
        } else {
            binding.pbMobileGesture.visibility = View.GONE
        }
        binding.mobileGestureHud.animate().cancel()
        if (binding.mobileGestureHud.visibility != View.VISIBLE) {
            binding.mobileGestureHud.alpha = 0f
            binding.mobileGestureHud.visibility = View.VISIBLE
        }
        binding.mobileGestureHud.bringToFront()
        binding.mobileGestureHud.animate().alpha(1f).setDuration(110L).start()
    }

    private fun scheduleHideMobileGestureHud(delayMs: Long) {
        mainHandler.removeCallbacks(hideGestureHudRunnable)
        mainHandler.postDelayed(hideGestureHudRunnable, delayMs)
    }

    private fun readCurrentWindowBrightness(): Float {
        val current = window.attributes.screenBrightness
        if (current in 0f..1f) return current.coerceIn(MobileGestureMath.MIN_BRIGHTNESS, MobileGestureMath.MAX_BRIGHTNESS)
        val sysBrightness = runCatching {
            android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(140)
        return (sysBrightness / 255f).coerceIn(MobileGestureMath.MIN_BRIGHTNESS, MobileGestureMath.MAX_BRIGHTNESS)
    }

    private fun applyWindowBrightness(value: Float) {
        val clamped = value.coerceIn(MobileGestureMath.MIN_BRIGHTNESS, MobileGestureMath.MAX_BRIGHTNESS)
        val lp = window.attributes
        lp.screenBrightness = clamped
        window.attributes = lp
    }

    private fun updateOsdFavoriteIcon(overrideFav: Boolean? = null) {
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
        val isFav = overrideFav ?: (ch.id in repository.getFavoriteChannelIdsSnapshot())
        binding.btnOsdFavorite.setImageResource(
            if (isFav) R.drawable.ic_apple_star_filled else R.drawable.ic_apple_star_outline
        )
        binding.btnOsdFavorite.contentDescription = if (isFav) "取消收藏 ${ch.name}" else "收藏 ${ch.name}"
    }

    private fun updateMuteIconUi() {
        binding.btnOsdMute.setImageResource(
            if (isMuted) R.drawable.ic_apple_volume_off else R.drawable.ic_apple_volume_on
        )
        binding.btnOsdMute.contentDescription = if (isMuted) "取消静音" else "静音"
    }

    private fun resolveRealQualityLabel(engineType: EngineType): String? {
        if (engineType == EngineType.WEB) return "WEB"
        val size = binding.playerView.player?.videoSize ?: return null
        val h = size.height
        val w = size.width
        return when {
            h >= 2100 || w >= 3800 -> "4K"
            h >= 1000 || w >= 1900 -> "1080p"
            h >= 680 || w >= 1200 -> "720p"
            h >= 400 -> "${h}p"
            h > 0 -> "SD"
            else -> null
        }
    }

    private fun showOsd(channel: Channel, globalIndex: Int, sourceIndex: Int, engineType: EngineType, notice: String? = null) {
        if (isCurrentlyInPip()) return
        binding.osdContainer.layoutParams.width = minOf(dpToPx(312f).toInt(), (resources.displayMetrics.widthPixels * 0.56f).toInt())
        val total = channel.sources.size.coerceAtLeast(1)
        val idx = sourceIndex.coerceIn(0, total - 1)
        binding.tvOsdClock.text = clockFormat.format(Date())
        binding.tvOsdNumber.text = String.format(Locale.US, "%03d", globalIndex + 1)
        binding.tvOsdLogo.text = ""
        binding.tvOsdLogo.contentDescription = channel.name
        binding.tvOsdLogo.background = ChannelLogoDrawable.forChannel(
            channel = channel,
            cornerRatio = 0.28f,
            highlightRim = true
        )
        binding.tvOsdChannelName.text = channel.name
        binding.tvOsdGroup.text = channel.group
        binding.tvOsdSourceBadge.text = if (total > 1) "${idx + 1}/$total ▾" else engineType.name
        binding.btnOsdSources.text = if (total > 1) "${total}线" else "线路"
        val quality = resolveRealQualityLabel(engineType)
        binding.tvOsdQualityBadge.text = quality.orEmpty()
        binding.tvOsdQualityBadge.visibility = if (quality != null) View.VISIBLE else View.GONE
        updateMuteIconUi()
        updateOsdFavoriteIcon(channel.id in repository.getFavoriteChannelIdsSnapshot())

        val (currentProgram, _) = repository.getCurrentAndNextProgram(channel)
        if (currentProgram != null) {
            val nowMs = System.currentTimeMillis()
            binding.tvOsdCurrentProgram.text = currentProgram.title
            binding.tvOsdCurrentProgram.visibility = View.VISIBLE
            val duration = currentProgram.endMs - currentProgram.startMs
            val progress = if (duration > 0L) {
                (((nowMs - currentProgram.startMs) * 100L) / duration).toInt().coerceIn(0, 100)
            } else 0
            val remainMin = ((currentProgram.endMs - nowMs) / 60_000L).coerceAtLeast(0L)
            binding.tvOsdTimeRemaining.text = if (remainMin > 0L) "${remainMin}m" else "即将结束"
            binding.tvOsdTimeRemaining.visibility = View.VISIBLE
            binding.pbOsdProgramProgress.progress = progress
            binding.pbOsdProgramProgress.visibility = View.VISIBLE
        } else {
            binding.tvOsdCurrentProgram.visibility = View.GONE
            binding.tvOsdTimeRemaining.visibility = View.GONE
            binding.pbOsdProgramProgress.visibility = View.GONE
        }
        binding.tvOsdNextProgram.visibility = View.GONE

        binding.tvOsdNotice.apply {
            text = notice.orEmpty()
            visibility = if (!notice.isNullOrBlank()) View.VISIBLE else View.GONE
        }
        fadeScrimIn(binding.hudScrimTop)
        fadeScrimIn(binding.hudScrimBottom)
        slideInView(binding.osdContainer, dpToPx(14f))
        if (binding.numericJumpCard.visibility != View.VISIBLE || numericBuffer.isEmpty()) {
            slideInView(binding.topRightQuickBar, -dpToPx(14f))
            binding.topRightQuickBar.bringToFront()
        }
        if (!isTvDevice() && !isScreenLocked) {
            updateMobilePlayPauseIcon(dualEngine.isUserPaused())
            binding.mobileRightDock.animate().cancel()
            if (binding.mobileRightDock.visibility != View.VISIBLE) {
                binding.mobileRightDock.alpha = 0f
                binding.mobileRightDock.translationX = dpToPx(14f)
                binding.mobileRightDock.visibility = View.VISIBLE
            }
            binding.mobileRightDock.bringToFront()
            binding.mobileRightDock.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(220L)
                .setInterpolator(appleEaseOut)
                .start()
        }
        mainHandler.removeCallbacks(clockTickRunnable)
        mainHandler.postDelayed(clockTickRunnable, 30_000L)
        resetOsdTimeout()
    }

    private fun fadeScrimIn(scrim: View) {
        scrim.animate().cancel()
        if (scrim.visibility != View.VISIBLE) {
            scrim.alpha = 0f
            scrim.visibility = View.VISIBLE
        }
        scrim.animate().alpha(1f).setDuration(240L).setInterpolator(appleEaseOut).start()
    }

    private fun slideInView(view: View, fromTranslationY: Float) {
        view.animate().cancel()
        if (view.visibility != View.VISIBLE) {
            view.alpha = 0f
            view.translationY = fromTranslationY
            view.visibility = View.VISIBLE
        }
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(240L)
            .setInterpolator(appleEaseOut)
            .start()
    }

    private fun resetOsdTimeout() {
        mainHandler.removeCallbacks(hideOsdRunnable)
        mainHandler.postDelayed(hideOsdRunnable, 5000L)
    }

    private fun hideOsdImmediate() {
        mainHandler.removeCallbacks(hideOsdRunnable)
        mainHandler.removeCallbacks(clockTickRunnable)
        binding.hudScrimTop.animate().cancel()
        binding.hudScrimTop.visibility = View.GONE
        binding.hudScrimTop.alpha = 1f
        binding.hudScrimBottom.animate().cancel()
        binding.hudScrimBottom.visibility = View.GONE
        binding.hudScrimBottom.alpha = 1f
        binding.osdContainer.animate().cancel()
        binding.osdContainer.visibility = View.GONE
        binding.osdContainer.alpha = 1f
        binding.osdContainer.translationY = 0f
        binding.tvOsdCurrentProgram.visibility = View.GONE
        binding.tvOsdTimeRemaining.visibility = View.GONE
        binding.pbOsdProgramProgress.visibility = View.GONE
        binding.tvOsdNextProgram.visibility = View.GONE
        binding.tvOsdNotice.visibility = View.GONE
        binding.topRightQuickBar.animate().cancel()
        binding.topRightQuickBar.visibility = View.GONE
        binding.topRightQuickBar.alpha = 1f
        binding.topRightQuickBar.translationY = 0f
        binding.mobileRightDock.animate().cancel()
        binding.mobileRightDock.visibility = View.GONE
        binding.mobileRightDock.alpha = 1f
        binding.mobileRightDock.translationX = 0f
    }

    private fun performAppleHaptic(feedbackConstant: Int) {
        runCatching {
            binding.root.performHapticFeedback(feedbackConstant)
        }
    }

    private fun handleDoubleBackExit() {
        val now = System.currentTimeMillis()
        if (now - lastBackTapMs <= 2000L) finish()
        else {
            lastBackTapMs = now
            showToast("再按一次返回键退出 ${getString(R.string.app_name)}")
        }
    }

    private fun isDrawerVisible() = binding.drawerPanel.visibility == View.VISIBLE
    private fun isManageDialogVisible() = binding.manageDialogOverlay.visibility == View.VISIBLE
    private fun isQrZoomVisible() = binding.qrZoomOverlay.visibility == View.VISIBLE
    private fun isNativeImportVisible() = binding.nativeImportOverlay.visibility == View.VISIBLE
    private fun isSourcePickerVisible() = binding.sourcePickerOverlay.visibility == View.VISIBLE

    private fun isHandledFullscreenKey(code: Int) = code in listOf(
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_CHANNEL_UP,
        KeyEvent.KEYCODE_PAGE_UP,
        KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_CHANNEL_DOWN,
        KeyEvent.KEYCODE_PAGE_DOWN,
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_SETTINGS,
        KeyEvent.KEYCODE_INFO,
        KeyEvent.KEYCODE_BACK
    ) || code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 || code in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9

    private fun applyOverscanAndEdgeToEdgePadding() {
        val tv = isTvDevice()
        val padH = dpToPx(if (tv) 28f else 10f).toInt()
        val padV = dpToPx(if (tv) 24f else 6f).toInt()
        val dialogPad = dpToPx(if (tv) 16f else 10f).toInt()
        val importPad = dpToPx(8f).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.overlaySafeAreaContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val safeBottom = maxOf(padV, bars.bottom)
            v.setPadding(maxOf(padH, bars.left), maxOf(padV, bars.top), maxOf(padH, bars.right), safeBottom)
            binding.manageDialogOverlay.setPadding(maxOf(dialogPad, bars.left), maxOf(dialogPad, bars.top), maxOf(dialogPad, bars.right), maxOf(dialogPad, bars.bottom))
            binding.sourcePickerOverlay.setPadding(maxOf(dialogPad, bars.left), maxOf(dialogPad, bars.top), maxOf(dialogPad, bars.right), maxOf(dialogPad, bars.bottom))
            val extraImeBottom = (imeBottom - safeBottom).coerceAtLeast(0)
            binding.nativeImportOverlay.setPadding(importPad, importPad, importPad, importPad + extraImeBottom)
            insets
        }
    }

    private fun enableImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun dpToPx(dp: Float) = dp * resources.displayMetrics.density
    private fun showToast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val GROUP_ALL = "全部频道"
        private const val GROUP_FAVORITES = "⭐ 我的收藏"
        private const val GROUP_RECENTS = "🕒 最近观看"
        private const val UI_PREFS_NAME = "tiviauto_ui_prefs"
        private const val KEY_RECENT_CHANNEL_IDS = "recent_channel_ids"
        private const val KEY_DRAWER_CARD_MODE = "drawer_card_mode"
        private const val MAX_RECENT_CHANNELS = 15
        private const val LEFT_TAP_ZONE_RATIO = 0.34f
        private const val AUTO_SYNC_CHECK_INTERVAL_MS = 30 * 60_000L
        private const val ENTRY_SYNC_DEBOUNCE_MS = 30_000L
        private const val MAX_IMPORT_FILE_BYTES = 5 * 1024 * 1024
        private const val MAX_PREVIEW_CHARS = 50_000
    }
}
