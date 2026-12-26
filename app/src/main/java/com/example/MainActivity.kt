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
import android.provider.DocumentsContract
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
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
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
import com.example.dvr.ActiveRecordingSnapshot
import com.example.dvr.DvrQualityPolicy
import com.example.dvr.DvrRecordFormat
import com.example.dvr.DvrRecordingAdapter
import com.example.dvr.DvrRecordingFilter
import com.example.dvr.DvrReconnectPolicy
import com.example.dvr.DvrSettings
import com.example.dvr.DvrStorageManager
import com.example.dvr.RecordingItem
import com.example.dvr.RecordingStatus
import com.example.dvr.StreamRecorder
import com.example.dvr.StreamRecorderMath
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.SourceType
import com.example.model.StreamSource
import com.example.player.DualEngineManager
import com.example.player.YouTubeStreamResolver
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
    private var previousChannelId: String? = null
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
    private val youtubeMetaResolver by lazy { YouTubeStreamResolver() }
    private val lastPlaylistUrlByChannelId = HashMap<String, String>()

    private val openDocumentLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) handlePickedLocalFile(uri)
    }

    private lateinit var dvrStorageManager: DvrStorageManager
    private lateinit var streamRecorder: StreamRecorder
    private lateinit var dvrRecordingAdapter: DvrRecordingAdapter
    private var isRecordingPlaybackActive = false
    private var lastLiveChannelIdBeforePlayback: String? = null
    private var isDvrClosing = false
    private var lastActiveRecSnapshot: ActiveRecordingSnapshot? = null
    private var activeDvrFilter: DvrRecordingFilter = DvrRecordingFilter.ALL
    private var latestRecordingsList: List<RecordingItem> = emptyList()
    private var latestRemuxProgress: Map<String, Int> = emptyMap()
    private var pendingExportMp4RecordingId: String? = null

    private val openDvrTreeLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            val label = extractSafFolderLabel(uri)
            val saved = dvrStorageManager.saveSafTreeLocation(uri, label)
            refreshDvrStorageUi()
            showToast(if (saved) "已选择外接存储：$label" else "外接目录授权失败")
        }
    }

    private val createMp4DocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("video/mp4")
    ) { uri ->
        val recId = pendingExportMp4RecordingId
        pendingExportMp4RecordingId = null
        if (uri != null && !recId.isNullOrBlank() && ::streamRecorder.isInitialized) {
            showToast("正在无损封装并导出 MP4…")
            streamRecorder.exportRecordingToSafUri(recId, uri)
        }
    }

    private val numericBuffer = StringBuilder()
    private var lastLeftTapMs = 0L
    private var lastBackTapMs = 0L
    private var lastFullscreenTapMs = 0L
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchMoved = false
    private var touchStartedInHud = false
    private var drawerSwipeTracking = false
    private var drawerTouchDownX = 0f
    private var drawerTouchDownY = 0f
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
            if (isYouTubeLoginRestriction(reason, channel) && !isFinishing && !isDestroyed) {
                maybeShowYouTubeUnlockDialog(channel)
            }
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
            val prevIdx = resolvePreviousChannelIndex(ch?.id)
            val prevCh = prevIdx?.let { allChannels.getOrNull(it) }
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
                previousChannelId = prevCh?.id.orEmpty(),
                previousChannelName = prevCh?.name.orEmpty(),
                previousChannelNumber = if (prevIdx != null) prevIdx + 1 else 0,
                isRecording = lastActiveRecSnapshot != null,
                recordingChannelId = lastActiveRecSnapshot?.channelId.orEmpty(),
                recordingChannelName = lastActiveRecSnapshot?.channelName.orEmpty(),
                recordingDurationSec = lastActiveRecSnapshot?.durationSec ?: 0L,
                recordingBytes = lastActiveRecSnapshot?.bytesWritten ?: 0L,
                recordingReconnectCount = lastActiveRecSnapshot?.reconnectCount ?: 0,
                recordingFormat = if (::dvrStorageManager.isInitialized) dvrStorageManager.getSettings().format.shortBadge else "TS",
                sources = sources
            )
        }

        override fun getSourceHealthLabel(url: String): String = dualEngine.getSourceHealthLabel(url)

        override fun onRemoteTogglePlayPause() {
            toggleMobilePlayPause()
        }

        override fun onRemoteToggleMute() {
            toggleMutePlayback()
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
            val prevId = dualEngine.getCurrentChannel()?.id ?: allChannels.getOrNull(currentChannelIndex)?.id
            if (prevId != null && prevId != channel.id && allChannels.any { it.id == prevId }) {
                previousChannelId = prevId
            }
            closeQrZoomImmediate()
            if (isManageDialogVisible()) closeManageDialog(stopServer = false)
            if (isDrawerVisible()) closeDrawerImmediate()
            if (isSourcePickerVisible()) closeSourcePickerImmediate()
            if (isNativeImportVisible()) closeNativeImportDialog()
            if (isDvrOverlayVisible()) closeDvrLibraryImmediate()
            isRecordingPlaybackActive = false
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            dualEngine.playChannel(channel, 0)
            updateRecBadgeUi()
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

        override fun onRemoteLastChannel() = switchToPreviousChannel()

        override fun onRemoteFavoriteCurrent() = toggleFavoriteCurrentChannel()

        override fun onRemoteAdjustVolume(deltaStep: Int) = adjustVolumeByStep(deltaStep)

        override fun onRemoteJumpNumber(channelNumber: Int) = jumpToChannelNumber(channelNumber)

        override fun onRemoteToggleDrawer() {
            if (isDrawerVisible()) {
                closeDrawer()
            } else {
                closeQrZoomImmediate()
                if (isManageDialogVisible()) closeManageDialog(stopServer = false)
                if (isSourcePickerVisible()) closeSourcePickerImmediate()
                openDrawerAtCurrentChannel()
            }
        }

        override fun onRemoteOpenSources() {
            if (isSourcePickerVisible()) {
                closeSourcePickerDialog()
            } else {
                closeQrZoomImmediate()
                if (isManageDialogVisible()) closeManageDialog(stopServer = false)
                if (isDrawerVisible()) closeDrawerImmediate()
                openSourcePickerDialog()
            }
        }

        override fun onRemoteToggleManage() {
            if (isManageDialogVisible()) {
                closeManageDialog(stopServer = false)
            } else {
                if (isDrawerVisible()) closeDrawerImmediate()
                if (isSourcePickerVisible()) closeSourcePickerImmediate()
                openManageDialog()
            }
        }

        override fun onRemoteKey(keyName: String) {
            if ((keyName == "BACK" || keyName == "MENU") && isManageDialogVisible()) {
                closeManageDialog(stopServer = false)
                return
            }
            val keyCode = when (keyName) {
                "DPAD_UP" -> KeyEvent.KEYCODE_DPAD_UP
                "DPAD_DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
                "DPAD_LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
                "DPAD_RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
                "OK" -> KeyEvent.KEYCODE_DPAD_CENTER
                "BACK" -> KeyEvent.KEYCODE_BACK
                "MENU" -> KeyEvent.KEYCODE_MENU
                else -> return
            }
            injectRemoteKeyEvent(keyCode)
        }

        override fun onRemoteToggleRecord() {
            toggleRecordCurrentChannel()
        }

        override fun onRemoteStartRecord(channelId: String, durationMinutes: Int): Boolean {
            if (!::streamRecorder.isInitialized) return false
            val targetCh = if (channelId.isNotBlank()) {
                allChannels.firstOrNull { it.id == channelId }
            } else {
                dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
            } ?: return false
            val endMs = if (durationMinutes > 0) System.currentTimeMillis() + durationMinutes * 60_000L else 0L
            return startRecordingChannel(targetCh, plannedEndAtMs = endMs)
        }

        override fun onRemoteStopRecord(): Boolean {
            if (!::streamRecorder.isInitialized || !streamRecorder.isRecording()) return false
            streamRecorder.stopRecording()
            return true
        }

        override fun onRemoteDeleteRecording(recordingId: String): Boolean {
            if (!::streamRecorder.isInitialized) return false
            return streamRecorder.deleteRecording(recordingId)
        }

        override fun onRemoteExportRecordingMp4(recordingId: String, replaceOriginal: Boolean): Boolean {
            if (!::streamRecorder.isInitialized || streamRecorder.isRemuxing(recordingId)) return false
            streamRecorder.exportRecordingToMp4(recordingId, replaceOriginal)
            return true
        }

        override fun getDvrSettingsSnapshot(): Map<String, Any> {
            if (!::dvrStorageManager.isInitialized) return emptyMap()
            val s = dvrStorageManager.getSettings()
            return mapOf(
                "format" to s.format.name,
                "formatDisplayName" to s.format.displayName,
                "formatShortBadge" to s.format.shortBadge,
                "keepOriginalAfterRemux" to s.keepOriginalAfterRemux,
                "qualityPolicy" to s.qualityPolicy.name,
                "reconnectPolicy" to s.reconnectPolicy.name,
                "defaultDurationMinutes" to s.defaultDurationMinutes,
                "minFreeSpaceMb" to s.minFreeSpaceMb
            )
        }

        override fun onRemoteUpdateDvrSettings(
            format: String?,
            keepOriginal: Boolean?,
            qualityPolicy: String?,
            reconnectPolicy: String?,
            minFreeSpaceMb: Int?
        ): Boolean {
            if (!::dvrStorageManager.isInitialized) return false
            val cur = dvrStorageManager.getSettings()
            val next = cur.copy(
                format = format?.let { runCatching { DvrRecordFormat.valueOf(it.uppercase(Locale.US)) }.getOrNull() } ?: cur.format,
                keepOriginalAfterRemux = keepOriginal ?: cur.keepOriginalAfterRemux,
                qualityPolicy = qualityPolicy?.let { runCatching { DvrQualityPolicy.valueOf(it.uppercase(Locale.US)) }.getOrNull() } ?: cur.qualityPolicy,
                reconnectPolicy = reconnectPolicy?.let { runCatching { DvrReconnectPolicy.valueOf(it.uppercase(Locale.US)) }.getOrNull() } ?: cur.reconnectPolicy,
                minFreeSpaceMb = minFreeSpaceMb?.coerceIn(50, 4096) ?: cur.minFreeSpaceMb
            )
            dvrStorageManager.saveSettings(next)
            mainHandler.post { if (!isFinishing && !isDestroyed) refreshDvrStorageUi() }
            return true
        }

        override fun getRecordingsSnapshot(): List<Map<String, Any>> {
            if (!::streamRecorder.isInitialized) return emptyList()
            return streamRecorder.recordings.value.map { item ->
                mapOf(
                    "id" to item.id,
                    "channelId" to item.channelId,
                    "channelName" to item.channelName,
                    "programTitle" to item.programTitle,
                    "status" to item.status.name,
                    "recordedFormat" to item.resolvedExtension(),
                    "canExportToMp4" to item.canExportToMp4(),
                    "hasExportedMp4" to item.hasExportedMp4(),
                    "startedAtMs" to item.startedAtMs,
                    "durationSec" to item.durationSec,
                    "bytesWritten" to item.bytesWritten,
                    "reconnectCount" to item.reconnectCount,
                    "segmentsStitched" to item.segmentsStitched,
                    "storageLabel" to item.storageLabel
                )
            }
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
        dvrStorageManager = DvrStorageManager(applicationContext)
        streamRecorder = StreamRecorder(
            context = applicationContext,
            storageManager = dvrStorageManager,
            httpClient = dualEngine.exoController.getSharedOkHttpClient(),
            youtubeResolver = youtubeMetaResolver,
            onEvent = { msg -> mainHandler.post { if (!isFinishing && !isDestroyed) showToast(msg) } }
        )
        currentDecoderLabel = dualEngine.getDecoderModeLabel()
        currentWebRenderLabel = dualEngine.getShortWebRenderModeLabel()
        updateManagePlaybackUi()
        setupDrawerRecyclerViews()
        setupQuickBarButtons()
        setupManageDialogButtons()
        setupNativeImportDialogButtons()
        setupDvrUi()
        setupBackGestureHandler()
        observeChannels()
        observeDvrState()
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
        applyAdaptiveOverlaySizing()
        ViewCompat.requestApplyInsets(binding.overlaySafeAreaContainer)
    }

    override fun onDestroy() {
        sleepTimerMinutes = 0
        sleepTimerEndElapsedMs = 0L
        mainHandler.removeCallbacksAndMessages(null)
        stopLocalWebServer()
        if (::streamRecorder.isInitialized) streamRecorder.release()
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
        if (isDvrOverlayVisible()) {
            return when (code) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                    if (isDown && event.repeatCount == 0) closeDvrLibraryDialog()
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
        if (numericBuffer.isNotEmpty() && binding.numericJumpCard.visibility == View.VISIBLE) {
            when (code) {
                KeyEvent.KEYCODE_DEL -> {
                    if (isDown) backspaceNumericBuffer()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (isDown && event.repeatCount == 0) commitNumericBufferImmediate()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (isDown && event.repeatCount == 0) cancelNumericBuffer()
                    return true
                }
            }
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
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                if (isDown) stepChannelImmediate(-1)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (isDown) stepChannelImmediate(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (isDown && event.repeatCount == 0) openDrawerAtCurrentChannel()
                return true
            }
            KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_TV -> {
                if (isDown && event.repeatCount == 0) openDrawerAtCurrentChannel()
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_PROG_GREEN -> {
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
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (isDown && event.repeatCount == 0) toggleMobilePlayPause()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (isDown && event.repeatCount == 0 && dualEngine.isUserPaused()) toggleMobilePlayPause()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (isDown && event.repeatCount == 0 && !dualEngine.isUserPaused()) toggleMobilePlayPause()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                if (isDown && event.repeatCount == 0 && !dualEngine.isUserPaused()) toggleMobilePlayPause()
                return true
            }
            KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_MUTE -> {
                if (isDown && event.repeatCount == 0) toggleMutePlayback()
                return true
            }
            KeyEvent.KEYCODE_LAST_CHANNEL, KeyEvent.KEYCODE_TV_INPUT, KeyEvent.KEYCODE_CAPTIONS -> {
                if (isDown && event.repeatCount == 0) switchToPreviousChannel()
                return true
            }
            KeyEvent.KEYCODE_BOOKMARK, KeyEvent.KEYCODE_PROG_YELLOW -> {
                if (isDown && event.repeatCount == 0) toggleFavoriteCurrentChannel()
                return true
            }
            KeyEvent.KEYCODE_PROG_RED -> {
                if (isDown && event.repeatCount == 0) {
                    dualEngine.getCurrentChannel()?.let { ch ->
                        dualEngine.playChannel(ch, dualEngine.getCurrentSourceIndex())
                        showToast("正在重载 ${ch.name}")
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_RECORD -> {
                if (isDown && event.repeatCount == 0) toggleRecordCurrentChannel(resetOsdAfter = true)
                return true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_PROG_BLUE -> {
                if (isDown && event.repeatCount == 0) openManageDialog()
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (isDown && event.repeatCount == 0) {
                    if (isRecordingPlaybackActive) exitRecordingPlaybackToLive()
                    else handleDoubleBackExit()
                }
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
        if (isCurrentlyInPip() || isNativeImportVisible() || isQrZoomVisible() || isDvrOverlayVisible() || isManageDialogVisible() || isSourcePickerVisible() || dualEngine.webController.isRawMode) return super.dispatchTouchEvent(ev)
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
            val rect = Rect()
            binding.drawerPanel.getGlobalVisibleRect(rect)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!rect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                        drawerSwipeTracking = false
                        closeDrawer()
                        return true
                    }
                    val searchRect = Rect()
                    val insideSearch = binding.etChannelSearch.getGlobalVisibleRect(searchRect) &&
                        searchRect.contains(ev.rawX.toInt(), ev.rawY.toInt())
                    drawerSwipeTracking = !isTvDevice() && !insideSearch
                    drawerTouchDownX = ev.rawX
                    drawerTouchDownY = ev.rawY
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    drawerSwipeTracking = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (drawerSwipeTracking &&
                        MobileGestureMath.shouldCloseDrawerOnSwipe(
                            ev.rawX - drawerTouchDownX,
                            ev.rawY - drawerTouchDownY,
                            dpToPx(64f)
                        )
                    ) {
                        drawerSwipeTracking = false
                        performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
                        closeDrawer()
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    drawerSwipeTracking = false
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
                    val zone = MobileGestureMath.classifyVerticalZone(
                        touchDownX,
                        windowWidthPx(),
                        isTablet = isTabletDevice()
                    )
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
                                windowHeightPx()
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
                                windowHeightPx(),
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
                    val width = windowWidthPx()
                    val tapZone = MobileGestureMath.classifyTapZone(touchDownX, width, isTablet = isTabletDevice())
                    if (!isTvDevice() && tapZone == MobileGestureMath.TapZone.LEFT_DRAWER) {
                        lastFullscreenTapMs = 0L
                        mainHandler.removeCallbacks(pendingSingleTapRunnable)
                        performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
                        openDrawerAtCurrentChannel()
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
        if (binding.recStatusBadge.visibility == View.VISIBLE &&
            binding.recStatusBadge.getGlobalVisibleRect(rect) && rect.contains(rawX, rawY)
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
                showChannelActionDialog(item, prevPos)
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
        sourcePickerAdapter = SourcePickerAdapter(
            onSourceSelected = { selectedIndex ->
                performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
                closeSourcePickerDialog()
                if (selectedIndex != dualEngine.getCurrentSourceIndex()) {
                    dualEngine.switchSource(selectedIndex)
                }
            },
            onSourceDeleted = { deleteIndex ->
                performAppleHaptic(HapticFeedbackConstants.LONG_PRESS)
                confirmAndDeleteCurrentChannelSource(deleteIndex)
            }
        )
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
        binding.btnQuickYtQuality.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            hideOsdImmediate()
            showYouTubeQualityPickerDialog()
        }
        binding.btnQuickPlaylist.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            hideOsdImmediate()
            openActiveYouTubePlaylistPicker()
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
            toggleMutePlayback()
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
            toggleFavoriteCurrentChannel(resetOsdAfter = true)
        }
        binding.btnOsdRecord.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            toggleRecordCurrentChannel(resetOsdAfter = true)
        }
        binding.btnOsdRecord.setOnLongClickListener {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
            if (ch != null) {
                performAppleHaptic(HapticFeedbackConstants.LONG_PRESS)
                showStartRecordingOptionsDialog(ch)
            }
            true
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
        binding.btnMobileRecord.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            toggleRecordCurrentChannel(resetOsdAfter = true)
        }
        binding.btnMobileRecord.setOnLongClickListener {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
            if (ch != null) {
                performAppleHaptic(HapticFeedbackConstants.LONG_PRESS)
                showStartRecordingOptionsDialog(ch)
            }
            true
        }
        binding.recStatusBadge.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            handleRecBadgeClick()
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
        binding.btnManageYtQuality.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            showYouTubeQualityPickerDialog()
        }
        binding.btnManagePlaylist.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            closeManageDialog()
            openActiveYouTubePlaylistPicker()
        }
        binding.btnManageRecord.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            toggleRecordCurrentChannel()
            updateManageDvrUi()
        }
        binding.btnManageRecord.setOnLongClickListener {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
            if (ch != null) {
                performAppleHaptic(HapticFeedbackConstants.LONG_PRESS)
                showStartRecordingOptionsDialog(ch)
            }
            true
        }
        binding.btnManageDvrLibrary.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            closeManageDialog(stopServer = false)
            openDvrLibraryDialog()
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
        binding.btnRestoreBuiltinSources.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            binding.tvManageHint.text = "正在恢复并同步内置源..."
            binding.btnRestoreBuiltinSources.isEnabled = false
            lifecycleScope.launch {
                val restored = withContext(Dispatchers.IO) { repository.restoreBuiltinSources() }
                val updated = withContext(Dispatchers.IO) { repository.getChannelsSnapshot() }
                allChannels = updated
                groupEntries = buildGroupEntries(updated, repository.getFavoriteChannelIdsSnapshot())
                val syncRes = withContext(Dispatchers.IO) { repository.syncSubscriptions() }
                val finalList = withContext(Dispatchers.IO) { repository.getChannelsSnapshot() }
                allChannels = finalList
                groupEntries = buildGroupEntries(finalList, repository.getFavoriteChannelIdsSnapshot())
                if (isFinishing || isDestroyed) return@launch
                binding.btnRestoreBuiltinSources.isEnabled = true
                refreshDrawerState()
                updateManageTelemetryUi()
                val msg = if (restored.restoredChannels > 0 || restored.restoredSources > 0) {
                    "已恢复 ${restored.restoredChannels} 个内置频道 / ${restored.restoredSources} 条线路" +
                        if (syncRes.success) "（已同步最新）" else ""
                } else if (syncRes.success) {
                    "内置源已是完整最新（共 ${finalList.size} 频道）"
                } else {
                    "已恢复本地全部内置源（共 ${finalList.size} 频道）"
                }
                binding.tvManageHint.text = msg
                showToast(msg)
            }
        }
        binding.btnResetDefaults.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("重置全部默认源？")
                .setMessage("这将清空你导入的自定义频道、脚本和收藏，并恢复出厂默认。\n\n如果只想找回删除的内置源，请使用上方的“恢复同步内置源”。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确定重置") { _, _ ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        repository.resetToDefaults()
                        mainHandler.post {
                            updateManageTelemetryUi()
                            binding.tvManageHint.text = "已重置为出厂默认源"
                            showToast("已重置全部默认源")
                        }
                    }
                }
                .show()
        }
        binding.btnCloseManage.setOnClickListener { closeManageDialog() }
    }

    private fun showChannelActionDialog(item: ChannelDisplayItem, preservePos: Int) {
        val ch = item.channel
        val isFav = ch.id in repository.getFavoriteChannelIdsSnapshot()
        val favLabel = if (isFav) "取消收藏" else "加入我的收藏"
        val isRecThis = ::streamRecorder.isInitialized && streamRecorder.isRecordingChannel(ch.id)
        val recLabel = if (isRecThis) "停止录制此频道" else "录制此频道（边录边看）"
        val actions = arrayOf(
            favLabel,
            recLabel,
            "删除此频道（可随时恢复）"
        )
        AlertDialog.Builder(this)
            .setTitle(ch.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> lifecycleScope.launch {
                        val nowFav = repository.toggleFavoriteChannel(ch.id)
                        showToast(if (nowFav) "已加入 $GROUP_FAVORITES" else "已取消收藏")
                        updateOsdFavoriteIcon()
                        refreshDrawerState(preserveChannelPos = preservePos)
                    }
                    1 -> {
                        if (isRecThis) streamRecorder.stopRecording()
                        else showStartRecordingOptionsDialog(ch)
                    }
                    2 -> confirmAndDeleteChannel(ch, preservePos)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmAndDeleteChannel(ch: Channel, preservePos: Int) {
        AlertDialog.Builder(this)
            .setTitle("删除「${ch.name}」？")
            .setMessage("删除后重启或同步订阅都不会再出现。\n若之后需要找回，可在控制中心一键「恢复同步内置源」。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                val wasPlaying = dualEngine.getCurrentChannel()?.id == ch.id
                lifecycleScope.launch {
                    val removed = withContext(Dispatchers.IO) { repository.removeChannel(ch.id) }
                    if (!removed || isFinishing || isDestroyed) return@launch
                    val updated = withContext(Dispatchers.IO) { repository.getChannelsSnapshot() }
                    allChannels = updated
                    groupEntries = buildGroupEntries(updated, repository.getFavoriteChannelIdsSnapshot())
                    if (wasPlaying && updated.isNotEmpty()) {
                        val nextIdx = currentChannelIndex.coerceIn(0, updated.lastIndex)
                        playChannelAtIndex(nextIdx)
                    }
                    updateOsdFavoriteIcon()
                    updateManageTelemetryUi()
                    refreshDrawerState(preserveChannelPos = preservePos)
                    showToast("已删除「${ch.name}」，可随时一键恢复")
                }
            }
            .show()
    }

    private fun confirmAndDeleteCurrentChannelSource(sourceIndex: Int) {
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
        val src = ch.sources.getOrNull(sourceIndex) ?: return
        val isLast = ch.sources.size <= 1
        val title = if (isLast) "删除最后一条线路？" else "删除线路「${src.label}」？"
        val message = if (isLast) {
            "这是「${ch.name}」的唯一线路，删除后该频道也会被移除。需要时可在控制中心一键「恢复同步内置源」。"
        } else {
            "删除后该线路不会再自动出现。需要时可在控制中心一键「恢复同步内置源」。"
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                val wasActiveSource = sourceIndex == dualEngine.getCurrentSourceIndex()
                lifecycleScope.launch {
                    val (removed, channelRemoved) = withContext(Dispatchers.IO) {
                        repository.removeChannelSource(ch.id, sourceIndex)
                    }
                    if (!removed || isFinishing || isDestroyed) return@launch
                    val updated = withContext(Dispatchers.IO) { repository.getChannelsSnapshot() }
                    allChannels = updated
                    groupEntries = buildGroupEntries(updated, repository.getFavoriteChannelIdsSnapshot())
                    if (channelRemoved) {
                        closeSourcePickerDialog()
                        if (updated.isNotEmpty()) {
                            playChannelAtIndex(currentChannelIndex.coerceIn(0, updated.lastIndex))
                        }
                        showToast("已删除「${ch.name}」，可随时一键恢复")
                    } else {
                        val updatedChannel = updated.firstOrNull { it.id == ch.id }
                        if (updatedChannel != null && updatedChannel.sources.isNotEmpty()) {
                            val nextSrcIdx = when {
                                wasActiveSource -> sourceIndex.coerceIn(0, updatedChannel.sources.lastIndex)
                                sourceIndex < dualEngine.getCurrentSourceIndex() -> (dualEngine.getCurrentSourceIndex() - 1).coerceIn(0, updatedChannel.sources.lastIndex)
                                else -> dualEngine.getCurrentSourceIndex().coerceIn(0, updatedChannel.sources.lastIndex)
                            }
                            if (wasActiveSource) {
                                dualEngine.playChannel(updatedChannel, nextSrcIdx)
                            }
                            val entries = updatedChannel.sources.mapIndexed { i, s ->
                                SourcePickerEntry(
                                    index = i,
                                    source = s,
                                    isActive = i == nextSrcIdx,
                                    healthLabel = dualEngine.getSourceHealthLabel(s.url)
                                )
                            }
                            binding.tvSourcePickerSubtitle.text = "共 ${updatedChannel.sources.size} 条线路 · 点击切换 / 右侧删除"
                            sourcePickerAdapter.submitList(entries)
                        }
                        showToast("已删除线路，可随时一键恢复")
                    }
                    updateManageTelemetryUi()
                    refreshDrawerState()
                }
            }
            .show()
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
            binding.tvImportPreview.text = "支持：YouTube 直播/视频网页链接与分享文案、M3U/M3U8、TXT 分组源、TVAuto 骆驼源、JSON 直播列表、多链接批量导入"
            return
        }
        val urls = extractAllHttpUrlsIfUrlList(raw)
        if (urls != null) {
            val ytUrls = urls.filter { YouTubeStreamResolver.isYouTubeUrl(it) }
            val subUrls = urls.filterNot { YouTubeStreamResolver.isYouTubeUrl(it) }
            if (ytUrls.isNotEmpty() && subUrls.isEmpty()) {
                binding.tvImportPreview.text = if (ytUrls.size == 1) {
                    "已识别 1 个 YouTube 直播/视频链接，点击“立即导入”自动解析标题并立即播放"
                } else {
                    "已识别 ${ytUrls.size} 个 YouTube 直播/视频链接，点击“立即导入”自动解析标题并加入频道列表"
                }
                return
            }
            if (ytUrls.isNotEmpty() && subUrls.isNotEmpty()) {
                binding.tvImportPreview.text = "已识别 ${subUrls.size} 条订阅链接 + ${ytUrls.size} 个 YouTube 链接，将自动分别导入"
                return
            }
            val hasGithubBlob = subUrls.any { it.contains("github.com/", true) && it.contains("/blob/", true) }
            val extra = if (hasGithubBlob) "（已检测到 GitHub 链接，将自动转为 raw 直链）" else ""
            binding.tvImportPreview.text = "已识别 ${subUrls.size} 条远程订阅链接$extra"
            return
        }
        val shareYtUrls = extractYouTubeUrlsFromShareText(raw)
        if (shareYtUrls.isNotEmpty()) {
            binding.tvImportPreview.text = if (shareYtUrls.size == 1) {
                "已从文本中识别 1 个 YouTube 直播/视频链接，点击“立即导入”自动解析标题并立即播放"
            } else {
                "已从文本中识别 ${shareYtUrls.size} 个 YouTube 直播/视频链接，点击“立即导入”自动解析标题并加入频道列表"
            }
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

    private fun extractYouTubeUrlsFromShareText(rawInput: String): List<String> {
        if (rawInput.length > 4_000) return emptyList()
        if (rawInput.contains("#EXT", ignoreCase = true) ||
            rawInput.contains("#genre#", ignoreCase = true) ||
            (rawInput.contains("{") && rawInput.contains("}"))
        ) {
            return emptyList()
        }
        val hasNamedCsvPair = rawInput.lineSequence().any { line ->
            val t = line.trim()
            val comma = t.indexOf(',')
            comma > 0 && (t.substring(comma + 1).trim().startsWith("http://", true) ||
                t.substring(comma + 1).trim().startsWith("https://", true))
        }
        if (hasNamedCsvPair) return emptyList()
        return YouTubeStreamResolver.extractAllYouTubeUrls(rawInput)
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
        applyAdaptiveOverlaySizing()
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
        if (isTvDevice()) {
            binding.etImportInput.post {
                binding.etImportInput.requestFocus()
            }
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
            showToast("请先粘贴订阅链接、YouTube 链接或直播源文本")
            return
        }
        val rawGroupInput = binding.etImportGroup.text?.toString()?.trim().orEmpty()
        val group = rawGroupInput.ifBlank { Repository.GROUP_CUSTOM }
        val ytTargetGroup = rawGroupInput.ifBlank { Repository.GROUP_YOUTUBE }
        val saveAsSub = binding.cbSaveSubscription.isChecked
        val replaceCustom = binding.cbReplaceCustom.isChecked
        val urlList = extractAllHttpUrlsIfUrlList(rawInput)
        val ytUrlsFromList = urlList?.filter { YouTubeStreamResolver.isYouTubeUrl(it) }.orEmpty()
        val subUrlsFromList = urlList?.filterNot { YouTubeStreamResolver.isYouTubeUrl(it) }.orEmpty()
        val shareYtUrls = if (urlList == null) extractYouTubeUrlsFromShareText(rawInput) else emptyList()

        hideSoftKeyboard()
        setImportBusy(true)
        if (ytUrlsFromList.isNotEmpty() || shareYtUrls.isNotEmpty()) {
            val ytUrls = (ytUrlsFromList + shareYtUrls).distinct()
            importYouTubeLinks(
                ytUrls = ytUrls,
                subUrls = subUrlsFromList,
                ytGroup = ytTargetGroup,
                subGroup = group,
                saveAsSubOrFav = saveAsSub,
                replaceCustom = replaceCustom
            )
            return
        }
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

    private fun importYouTubeLinks(
        ytUrls: List<String>,
        subUrls: List<String>,
        ytGroup: String,
        subGroup: String,
        saveAsSubOrFav: Boolean,
        replaceCustom: Boolean
    ) {
        lifecycleScope.launch {
            data class YtImportResult(
                val addedChannels: List<Channel>,
                val subSucceeded: Int,
                val subChannels: Int,
                val subSources: Int,
                val subError: String?
            )
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val savedChannels = mutableListOf<Channel>()
                    val favIdsToAdd = mutableListOf<String>()
                    for (rawUrl in ytUrls) {
                        val normalized = YouTubeStreamResolver.normalizeYouTubeUrl(rawUrl)
                        if (!normalized.startsWith("http://", true) && !normalized.startsWith("https://", true)) {
                            continue
                        }
                        val title = youtubeMetaResolver.fetchFriendlyTitle(normalized)
                            .ifBlank { YouTubeStreamResolver.deriveFallbackTitle(normalized) }
                        val channelId = "yt_${Integer.toHexString(normalized.hashCode())}"
                        val channel = Channel(
                            id = channelId,
                            name = title,
                            group = ytGroup,
                            logo = "",
                            sources = mutableListOf(
                                StreamSource(
                                    url = normalized,
                                    engine = EngineType.WEB,
                                    label = "YouTube"
                                )
                            ),
                            sourceType = SourceType.CUSTOM
                        )
                        repository.addOrUpdateCustomChannel(channel)
                        savedChannels.add(channel)
                        if (saveAsSubOrFav) favIdsToAdd.add(channelId)
                    }
                    if (favIdsToAdd.isNotEmpty()) {
                        repository.updateConfig { cfg ->
                            cfg.copy(favoriteChannelIds = cfg.favoriteChannelIds + favIdsToAdd)
                        }
                    }
                    var subSucceeded = 0
                    var subChannels = 0
                    var subSources = 0
                    var subError: String? = null
                    if (subUrls.isNotEmpty()) {
                        val batchRes = repository.importMultipleUrls(
                            urls = subUrls,
                            defaultGroup = subGroup,
                            saveAsSubscription = saveAsSubOrFav,
                            replaceExistingCustom = replaceCustom
                        )
                        subSucceeded = batchRes.succeededCount
                        subChannels = batchRes.channels
                        subSources = batchRes.sources
                        subError = batchRes.lastError
                    }
                    YtImportResult(savedChannels, subSucceeded, subChannels, subSources, subError)
                }
            }
            if (isFinishing || isDestroyed) return@launch
            setImportBusy(false)
            outcome.fold(
                onSuccess = { res ->
                    if (res.addedChannels.isEmpty() && res.subSucceeded == 0) {
                        showToast("导入失败：${res.subError ?: "未识别到有效的 YouTube 链接"}")
                        return@fold
                    }
                    if (res.addedChannels.size == 1 && subUrls.isEmpty()) {
                        val added = res.addedChannels.first()
                        binding.etImportInput.text?.clear()
                        binding.etImportGroup.text?.clear()
                        binding.cbReplaceCustom.isChecked = false
                        refreshImportPreview()
                        closeNativeImportDialog()
                        val updated = withContext(Dispatchers.IO) { repository.getChannelsSnapshot() }
                        allChannels = updated
                        groupEntries = buildGroupEntries(updated, repository.getFavoriteChannelIdsSnapshot())
                        val idx = updated.indexOfFirst { it.id == added.id }
                        val firstUrl = added.sources.firstOrNull()?.url.orEmpty()
                        if (YouTubeStreamResolver.isYouTubePlaylistOrVideosUrl(firstUrl)) {
                            lastPlaylistUrlByChannelId[added.id] = firstUrl
                            if (idx >= 0) currentChannelIndex = idx
                            updateQuickYouTubeButtons(added)
                            showToast("已保存列表频道：${added.name}，正在获取视频列表…")
                            openYouTubePlaylistPicker(added, firstUrl)
                        } else {
                            if (idx >= 0) {
                                playChannelAtIndex(idx)
                            } else {
                                dualEngine.playChannel(added, 0)
                            }
                            showToast("已添加并播放：${added.name}")
                        }
                    } else {
                        val totalChannels = res.addedChannels.size + res.subChannels
                        val totalSources = res.addedChannels.size + res.subSources
                        val msg = if (subUrls.isNotEmpty()) {
                            "导入完成：${res.addedChannels.size} 个 YouTube 频道 + ${res.subSucceeded}/${subUrls.size} 条订阅（共 $totalChannels 频道）"
                        } else {
                            "已导入 ${res.addedChannels.size} 个 YouTube 频道到「$ytGroup」"
                        }
                        finishNativeImportSuccess(totalChannels, totalSources, msg)
                    }
                },
                onFailure = { err ->
                    showToast("YouTube 导入失败：${err.message ?: "请检查网络或链接"}")
                }
            )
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
                    isDvrOverlayVisible() -> closeDvrLibraryDialog()
                    isSourcePickerVisible() -> closeSourcePickerDialog()
                    isManageDialogVisible() -> closeManageDialog()
                    isDrawerVisible() -> closeDrawer()
                    isRecordingPlaybackActive -> exitRecordingPlaybackToLive()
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
        val ch = allChannels[safeIdx]
        val prevId = dualEngine.getCurrentChannel()?.id ?: allChannels.getOrNull(currentChannelIndex)?.id
        if (prevId != null && prevId != ch.id && allChannels.any { it.id == prevId }) {
            previousChannelId = prevId
        }
        currentChannelIndex = safeIdx
        previewChannelIndex = safeIdx
        isSwitchPending = false
        isRecordingPlaybackActive = false
        recordRecentChannel(ch.id)
        dualEngine.playChannel(ch, 0)
        updateMobilePlayPauseIcon(false)
        if (isMuted) {
            dualEngine.exoController.setMuted(true)
            dualEngine.webController.setMuted(true)
        }
        updateRawModeUi()
        updateRecBadgeUi()
        lifecycleScope.launch(Dispatchers.IO) { repository.updateLastChannelId(ch.id) }
    }

    private fun resolvePreviousChannelIndex(currentId: String?): Int? {
        val candidateId = previousChannelId?.takeIf { it.isNotBlank() && it != currentId }
        if (candidateId != null) {
            val idx = allChannels.indexOfFirst { it.id == candidateId }
            if (idx >= 0) return idx
        }
        val fallbackId = recentChannelIds.firstOrNull { it != currentId && allChannels.any { ch -> ch.id == it } }
        return fallbackId?.let { id -> allChannels.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
    }

    private fun switchToPreviousChannel() {
        val currentId = dualEngine.getCurrentChannel()?.id ?: allChannels.getOrNull(currentChannelIndex)?.id
        val prevIdx = resolvePreviousChannelIndex(currentId)
        if (prevIdx == null) {
            showToast("暂无可回看的上次频道")
            return
        }
        performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
        val prevCh = allChannels[prevIdx]
        playChannelAtIndex(prevIdx)
        showToast("已回看：${prevCh.name}")
    }

    private fun jumpToChannelNumber(number: Int) {
        if (number in 1..allChannels.size) {
            if (isDrawerVisible()) closeDrawerImmediate()
            if (isSourcePickerVisible()) closeSourcePickerImmediate()
            performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
            playChannelAtIndex(number - 1)
        } else {
            showToast("未找到台号 $number")
        }
    }

    private fun toggleMutePlayback() {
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

    private fun adjustVolumeByStep(deltaStep: Int) {
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxVol)
        val targetVol = (currentVol + deltaStep).coerceIn(0, maxVol)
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
        val pct = Math.round((targetVol.toFloat() / maxVol.toFloat()) * 100f).coerceIn(0, 100)
        showMobileGestureHud(
            iconRes = if (targetVol == 0 || isMuted) R.drawable.ic_apple_volume_off else R.drawable.ic_apple_volume_on,
            label = if (targetVol == 0) "静音" else "音量 $pct%",
            progress = pct
        )
        scheduleHideMobileGestureHud(1100L)
    }

    private fun toggleFavoriteCurrentChannel(resetOsdAfter: Boolean = false) {
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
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
            if (isManageDialogVisible()) updateManageTelemetryUi()
            showToast(if (isFav) "已收藏 ${ch.name}" else "已取消收藏 ${ch.name}")
            if (resetOsdAfter) resetOsdTimeout()
        }
    }

    private fun injectRemoteKeyEvent(keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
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
        closeDvrLibraryImmediate()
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
        binding.recStatusBadge.visibility = View.GONE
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

    private fun backspaceNumericBuffer() {
        if (numericBuffer.isEmpty()) {
            cancelNumericBuffer()
            return
        }
        numericBuffer.deleteCharAt(numericBuffer.lastIndex)
        if (numericBuffer.isEmpty()) {
            cancelNumericBuffer()
            return
        }
        val num = numericBuffer.toString().toIntOrNull()
        binding.tvNumericInput.text = numericBuffer.toString()
        binding.tvNumericPreview.text = if (num != null && num in 1..allChannels.size) allChannels[num - 1].name else "无此台号"
        mainHandler.removeCallbacks(numericCommitRunnable)
        mainHandler.postDelayed(numericCommitRunnable, 1500L)
    }

    private fun commitNumericBufferImmediate() {
        mainHandler.removeCallbacks(numericCommitRunnable)
        numericCommitRunnable.run()
    }

    private fun cancelNumericBuffer() {
        numericBuffer.clear()
        mainHandler.removeCallbacks(numericCommitRunnable)
        binding.numericJumpCard.animate().cancel()
        binding.numericJumpCard.visibility = View.GONE
        binding.numericJumpCard.alpha = 1f
        binding.numericJumpCard.scaleX = 1f
        binding.numericJumpCard.scaleY = 1f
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

        binding.tvDrawerSubtitle.text = "共 ${allChannels.size} 个频道 · 长按收藏或删除"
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
        binding.tvSourcePickerSubtitle.text = "共 ${ch.sources.size} 条线路 · 点击切换 / 右侧删除"
        sourcePickerAdapter.submitList(entries)
        isSourcePickerClosing = false
        applyAdaptiveOverlaySizing()
        binding.sourcePickerOverlay.animate().cancel()
        binding.sourcePickerCard.animate().cancel()
        binding.sourcePickerOverlay.alpha = 0f
        binding.sourcePickerOverlay.visibility = View.VISIBLE
        binding.sourcePickerOverlay.bringToFront()
        binding.sourcePickerCard.alpha = 0f
        binding.sourcePickerCard.scaleX = 0.94f
        binding.sourcePickerCard.scaleY = 0.94f
        binding.sourcePickerOverlay.animate().alpha(1f).setDuration(200L).setInterpolator(appleEaseOut).start()
        binding.sourcePickerCard.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(240L).setInterpolator(appleEaseOut).start()
        if (isTvDevice()) {
            binding.rvSourcePicker.post {
                binding.rvSourcePicker.findViewHolderForAdapterPosition(activeSrcIdx)?.itemView?.requestFocus()
                    ?: binding.btnCloseSourcePicker.requestFocus()
            }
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

    private fun isTabletDevice(): Boolean =
        !isTvDevice() && resources.configuration.smallestScreenWidthDp >= 600

    private fun windowWidthPx(): Int =
        binding.root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels

    private fun windowHeightPx(): Int =
        binding.root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels

    private fun isCompactDrawerMode(): Boolean {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val heightDp = windowHeightPx() / density
        val widthDp = windowWidthPx() / density
        if (heightDp < 520f || widthDp < 600f) return true
        return !isTvDevice() && !isTabletDevice()
    }

    private fun applyAdaptiveOverlaySizing() {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val w = windowWidthPx()
        val h = windowHeightPx()
        val tablet = isTabletDevice()

        val manageW = MobileGestureMath.computeDialogCardWidthPx(
            windowWidthPx = w,
            maxDp = if (tablet) 760f else 680f,
            ratio = 0.94f,
            density = density
        )
        binding.manageDialogCard.layoutParams?.let { lp ->
            if (lp.width != manageW) {
                lp.width = manageW
                binding.manageDialogCard.layoutParams = lp
            }
        }

        val sourceW = MobileGestureMath.computeDialogCardWidthPx(
            windowWidthPx = w,
            maxDp = if (tablet) 480f else 420f,
            ratio = 0.90f,
            density = density
        )
        binding.sourcePickerCard.layoutParams?.let { lp ->
            if (lp.width != sourceW) {
                lp.width = sourceW
                binding.sourcePickerCard.layoutParams = lp
            }
        }

        val importW = MobileGestureMath.computeDialogCardWidthPx(
            windowWidthPx = w,
            maxDp = if (tablet) 640f else 580f,
            ratio = 0.92f,
            density = density
        )
        binding.nativeImportCard.layoutParams?.let { lp ->
            if (lp.width != importW) {
                lp.width = importW
                binding.nativeImportCard.layoutParams = lp
            }
        }

        val dvrW = MobileGestureMath.computeDialogCardWidthPx(
            windowWidthPx = w,
            maxDp = if (tablet) 720f else 640f,
            ratio = 0.94f,
            density = density
        )
        binding.dvrCard.layoutParams?.let { lp ->
            if (lp.width != dvrW) {
                lp.width = dvrW
                binding.dvrCard.layoutParams = lp
            }
        }

        val osdW = minOf(dpToPx(if (tablet) 360f else 312f).toInt(), (w * 0.56f).toInt())
        binding.osdContainer.layoutParams?.let { lp ->
            if (lp.width != osdW) {
                lp.width = osdW
                binding.osdContainer.layoutParams = lp
            }
        }

        val qrSize = MobileGestureMath.computeAdaptiveQrSizePx(h, w, density)
        binding.ivQrZoomImage.layoutParams?.let { lp ->
            if (lp.width != qrSize || lp.height != qrSize) {
                lp.width = qrSize
                lp.height = qrSize
                binding.ivQrZoomImage.layoutParams = lp
            }
        }
    }

    private data class DrawerGeometry(
        val drawerWidthPx: Int,
        val groupRailWidthPx: Int,
        val cardSpanCount: Int,
        val isCompact: Boolean
    )

    private fun computeDrawerGeometry(): DrawerGeometry {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val widthPx = windowWidthPx()
        val heightPx = windowHeightPx()
        val widthDp = widthPx / density
        val compact = isCompactDrawerMode()
        val tablet = isTabletDevice()
        val isLandscape = widthPx >= heightPx

        val targetDrawerPx: Int
        val railDp: Float
        if (compact) {
            if (isLandscape) {
                targetDrawerPx = (widthPx * 0.36f).toInt().coerceIn(
                    dpToPx(264f).toInt(),
                    dpToPx(348f).toInt()
                )
                railDp = 80f
            } else {
                targetDrawerPx = minOf(dpToPx(336f).toInt(), (widthPx * 0.84f).toInt())
                railDp = 78f
            }
        } else if (tablet) {
            targetDrawerPx = (widthPx * 0.36f).toInt().coerceIn(
                dpToPx(340f).toInt(),
                dpToPx(460f).toInt()
            )
            railDp = if (widthDp >= 1080f) 96f else 88f
        } else {
            targetDrawerPx = (widthPx * 0.28f).toInt().coerceIn(
                dpToPx(272f).toInt(),
                dpToPx(360f).toInt()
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
        val padH = dpToPx(if (compact) 6f else 10f).toInt()
        val padV = dpToPx(if (compact) 6f else 12f).toInt()
        binding.drawerPanel.setPadding(padH, padV, padH, padV)

        binding.drawerHeaderRow.visibility = if (compact) View.GONE else View.VISIBLE
        binding.drawerDividerBottom.visibility = if (compact || ultra) View.GONE else View.VISIBLE
        binding.tvDrawerFooterHint.visibility = if (compact || ultra) View.GONE else View.VISIBLE
        binding.tvDrawerFooterHint.text = if (tv) {
            "方向键选台 · 确认播放 · 长按收藏或删除"
        } else {
            "轻点左侧展开 · 左滑关闭 · 长按收藏或删除"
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
        applyAdaptiveOverlaySizing()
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
        if (isTvDevice()) {
            binding.manageDialogCard.postDelayed({
                if (isManageDialogVisible()) binding.btnToggleRawMode.requestFocus()
            }, 60L)
        }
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
        val ytQShort = dualEngine.getShortYouTubeQualityLabel()
        binding.btnManageYtQuality.text = "YT 画质：$ytQShort"
        binding.btnQuickYtQuality.text = dualEngine.getEffectiveYouTubeQuality().shortLabel
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
        val hasPlaylist = resolvePlaylistUrlForChannel(ch) != null
        binding.btnManagePlaylist.isEnabled = hasPlaylist
        binding.btnManagePlaylist.alpha = if (hasPlaylist) 1f else 0.5f
        binding.btnManagePlaylist.text = if (hasPlaylist) "YT 选集" else "YT 选集（无）"
        updateQuickYouTubeButtons(ch)
        updateManageDvrUi()
        updateManageTelemetryUi()
    }

    private fun resolvePlaylistUrlForChannel(channel: Channel?): String? {
        if (channel == null) return null
        lastPlaylistUrlByChannelId[channel.id]?.takeIf { it.isNotBlank() }?.let { return it }
        return channel.sources.firstOrNull {
            YouTubeStreamResolver.isYouTubePlaylistOrVideosUrl(it.url)
        }?.url
    }

    private fun updateQuickYouTubeButtons(channel: Channel?) {
        val isYt = channel?.sources?.any {
            YouTubeStreamResolver.isYouTubeUrl(it.url) || it.url.contains("googlevideo.com", true)
        } == true || dualEngine.isActiveChannelYouTube()
        val hasPlaylist = resolvePlaylistUrlForChannel(channel) != null
        binding.dividerQuickYtQuality.visibility = if (isYt) View.VISIBLE else View.GONE
        binding.btnQuickYtQuality.visibility = if (isYt) View.VISIBLE else View.GONE
        binding.btnQuickYtQuality.text = dualEngine.getEffectiveYouTubeQuality().shortLabel
        binding.dividerQuickPlaylist.visibility = if (hasPlaylist) View.VISIBLE else View.GONE
        binding.btnQuickPlaylist.visibility = if (hasPlaylist) View.VISIBLE else View.GONE
    }

    private fun showYouTubeQualityPickerDialog() {
        val options = YouTubeStreamResolver.YouTubeQualityPref.values()
        val currentPref = dualEngine.getYouTubeQualityPref()
        val checkedIdx = options.indexOf(currentPref).coerceAtLeast(0)
        val labels = options.map { it.displayLabel }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择 YouTube 画质")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = options.getOrNull(which) ?: return@setSingleChoiceItems
                val notice = dualEngine.setYouTubeQualityPref(chosen)
                updateManagePlaybackUi()
                showToast(notice)
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openActiveYouTubePlaylistPicker() {
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
        val playlistUrl = resolvePlaylistUrlForChannel(ch)
        if (ch == null || playlistUrl.isNullOrBlank()) {
            showToast("当前频道不是 YouTube 播放列表或视频页")
            return
        }
        openYouTubePlaylistPicker(ch, playlistUrl)
    }

    private fun openYouTubePlaylistPicker(channel: Channel, playlistUrl: String) {
        lastPlaylistUrlByChannelId[channel.id] = playlistUrl
        showToast("正在加载视频列表…")
        lifecycleScope.launch {
            val info = youtubeMetaResolver.fetchVideoList(playlistUrl, maxItems = 40)
            if (isFinishing || isDestroyed) return@launch
            if (info == null || info.videos.isEmpty()) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(channel.name)
                    .setMessage("暂时未能解析到可选视频，请确认网络可访问 YouTube，或直接打开网页浏览选择。")
                    .setPositiveButton("直接打开播放页") { _, _ ->
                        dualEngine.playChannel(channel, 0)
                    }
                    .setNegativeButton("取消", null)
                    .show()
                return@launch
            }
            val labels = info.videos.mapIndexed { i, item ->
                val badge = when {
                    item.isLive -> "[直播] "
                    item.durationText.isNotBlank() -> "[${item.durationText}] "
                    else -> ""
                }
                val meta = item.metaText.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
                "${i + 1}. $badge${item.title}$meta"
            }.toTypedArray()

            AlertDialog.Builder(this@MainActivity)
                .setTitle("${info.title}（共 ${info.videos.size} 个视频）")
                .setItems(labels) { _, which ->
                    val chosen = info.videos.getOrNull(which) ?: return@setItems
                    lastPlaylistUrlByChannelId[channel.id] = playlistUrl
                    dualEngine.playTemporaryYouTubeVideo(channel, chosen)
                }
                .setNeutralButton("刷新列表") { _, _ ->
                    openYouTubePlaylistPicker(channel, playlistUrl)
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun updateManageTelemetryUi() {
        val favCount = repository.getFavoriteChannelIdsSnapshot().size
        val (dismissedCh, dismissedSrc) = repository.getDismissedBuiltinCounts()
        val dismissedTotal = dismissedCh + dismissedSrc
        binding.tvManageStats.text = if (dismissedTotal > 0) {
            "${allChannels.size} 频道 · ${favCount} 收藏 · 已删 $dismissedTotal"
        } else {
            "${allChannels.size} 频道 · ${favCount} 收藏"
        }
        binding.btnRestoreBuiltinSources.text = if (dismissedTotal > 0) {
            "恢复同步内置源 ($dismissedTotal)"
        } else {
            "恢复同步内置源"
        }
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
        val audioExt = if (engineType != EngineType.WEB) dualEngine.getAudioExtensionLabel() else ""
        binding.tvManageNowPlaying.text = buildString {
            append("线路 ${idx + 1}/$total · ${engineType.name}")
            if (!quality.isNullOrBlank()) append(" · $quality")
            if (audioExt.isNotBlank()) append(" · $audioExt")
        }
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
        applyAdaptiveOverlaySizing()
        binding.qrZoomOverlay.animate().cancel()
        binding.qrZoomCard.animate().cancel()
        binding.qrZoomOverlay.alpha = 0f
        binding.qrZoomCard.scaleX = 0.92f
        binding.qrZoomCard.scaleY = 0.92f
        binding.qrZoomOverlay.visibility = View.VISIBLE
        binding.qrZoomOverlay.bringToFront()
        binding.qrZoomOverlay.animate().alpha(1f).setDuration(180L).setInterpolator(appleEaseOut).start()
        binding.qrZoomCard.animate().scaleX(1f).scaleY(1f).setDuration(220L).setInterpolator(appleEaseOut).start()
        if (isTvDevice()) binding.btnCloseQrZoom.requestFocus()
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

    private val promptedYouTubeUnlockIds = HashSet<String>()

    private fun isYouTubeLoginRestriction(reason: String, channel: Channel): Boolean {
        val hasYtSource = channel.sources.any { com.example.player.YouTubeStreamResolver.isYouTubeUrl(it.url) }
        return hasYtSource && com.example.player.YouTubeStreamResolver.isExplicitLoginOrBotReason(reason)
    }

    private fun maybeShowYouTubeUnlockDialog(channel: Channel) {
        if (!promptedYouTubeUnlockIds.add(channel.id)) return
        AlertDialog.Builder(this)
            .setTitle("YouTube 需要验证解锁")
            .setMessage("当前网络触发了 YouTube 登录/人机验证。点击“去登录解锁”将在手机版网页中打开，完成一次登录后所有 YouTube 频道均可自动恢复高清直连。")
            .setPositiveButton("去登录解锁") { _, _ ->
                dualEngine.openYouTubeLoginMode()
                updateRawModeUi()
                showToast("登录后按返回键即可自动恢复全屏播放")
            }
            .setNegativeButton("暂不处理", null)
            .show()
    }

    private fun exitRawMode() {
        if (dualEngine.webController.isRawMode) {
            dualEngine.webController.flushCookies()
            val curCh = dualEngine.getCurrentChannel()
            val onYouTube = curCh?.sources?.any { com.example.player.YouTubeStreamResolver.isYouTubeUrl(it.url) } == true
            dualEngine.webController.setRawMode(false, reloadCurrent = !onYouTube)
            updateRawModeUi()
            if (onYouTube) {
                promptedYouTubeUnlockIds.clear()
                dualEngine.notifyYouTubeAuthUpdated()
                showToast("已同步登录状态并重新解析 YouTube")
            } else {
                showToast("已恢复自动全屏模式")
            }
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
        val osdMaxDp = if (isTabletDevice()) 360f else 312f
        binding.osdContainer.layoutParams.width = minOf(dpToPx(osdMaxDp).toInt(), (windowWidthPx() * 0.56f).toInt())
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
        updateQuickYouTubeButtons(channel)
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
    private fun isDvrOverlayVisible() = binding.dvrOverlay.visibility == View.VISIBLE

    private fun isHandledFullscreenKey(code: Int) = code in listOf(
        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_CHANNEL_UP,
        KeyEvent.KEYCODE_PAGE_UP,
        KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_CHANNEL_DOWN,
        KeyEvent.KEYCODE_PAGE_DOWN,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_GUIDE,
        KeyEvent.KEYCODE_TV,
        KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_MEDIA_RECORD,
        KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_MUTE,
        KeyEvent.KEYCODE_LAST_CHANNEL,
        KeyEvent.KEYCODE_TV_INPUT,
        KeyEvent.KEYCODE_CAPTIONS,
        KeyEvent.KEYCODE_BOOKMARK,
        KeyEvent.KEYCODE_PROG_RED,
        KeyEvent.KEYCODE_PROG_GREEN,
        KeyEvent.KEYCODE_PROG_YELLOW,
        KeyEvent.KEYCODE_PROG_BLUE,
        KeyEvent.KEYCODE_DEL,
        KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_SETTINGS,
        KeyEvent.KEYCODE_INFO,
        KeyEvent.KEYCODE_BACK
    ) || code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 || code in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9

    private fun applyOverscanAndEdgeToEdgePadding() {
        val tv = isTvDevice()
        val tablet = isTabletDevice()
        val padH = dpToPx(when { tv -> 28f; tablet -> 20f; else -> 10f }).toInt()
        val padV = dpToPx(when { tv -> 24f; tablet -> 14f; else -> 6f }).toInt()
        val dialogPad = dpToPx(when { tv -> 16f; tablet -> 24f; else -> 10f }).toInt()
        val importPad = dpToPx(if (tablet) 18f else 10f).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.overlaySafeAreaContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val safeBottom = maxOf(padV, bars.bottom)
            val safeLeft = maxOf(padH, bars.left)
            val safeTop = maxOf(padV, bars.top)
            val safeRight = maxOf(padH, bars.right)
            v.setPadding(safeLeft, safeTop, safeRight, safeBottom)
            binding.manageDialogOverlay.setPadding(
                maxOf(dialogPad, bars.left),
                maxOf(dialogPad, bars.top),
                maxOf(dialogPad, bars.right),
                maxOf(dialogPad, bars.bottom)
            )
            binding.sourcePickerOverlay.setPadding(
                maxOf(dialogPad, bars.left),
                maxOf(dialogPad, bars.top),
                maxOf(dialogPad, bars.right),
                maxOf(dialogPad, bars.bottom)
            )
            binding.qrZoomOverlay.setPadding(
                maxOf(dialogPad, bars.left),
                maxOf(dialogPad, bars.top),
                maxOf(dialogPad, bars.right),
                maxOf(dialogPad, bars.bottom)
            )
            binding.dvrOverlay.setPadding(
                maxOf(dialogPad, bars.left),
                maxOf(dialogPad, bars.top),
                maxOf(dialogPad, bars.right),
                maxOf(dialogPad, bars.bottom)
            )
            val extraImeBottom = (imeBottom - safeBottom).coerceAtLeast(0)
            binding.nativeImportOverlay.setPadding(
                maxOf(importPad, bars.left),
                maxOf(importPad, bars.top),
                maxOf(importPad, bars.right),
                maxOf(importPad, bars.bottom) + extraImeBottom
            )
            insets
        }
    }

    private fun setupDvrUi() {
        dvrRecordingAdapter = DvrRecordingAdapter(
            onPlayClick = { item -> playSavedRecording(item) },
            onExportMp4Click = { item -> showRecordingExportMenu(item) },
            onDeleteClick = { item -> confirmDeleteRecording(item) },
            onItemMoreClick = { item -> showRecordingActionsDialog(item) }
        )
        binding.rvDvrRecordings.layoutManager = LinearLayoutManager(this)
        binding.rvDvrRecordings.adapter = dvrRecordingAdapter
        binding.dvrOverlay.setOnClickListener { closeDvrLibraryDialog() }
        binding.dvrCard.setOnClickListener { /* Consume taps inside DVR card */ }
        binding.btnCloseDvr.setOnClickListener { closeDvrLibraryDialog() }
        binding.btnDvrSettings.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            showDvrSettingsDialog()
        }
        binding.btnDvrChooseStorage.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            showDvrStoragePickerDialog()
        }
        binding.btnDvrFilterAll.setOnClickListener { selectDvrFilter(DvrRecordingFilter.ALL) }
        binding.btnDvrFilterCompleted.setOnClickListener { selectDvrFilter(DvrRecordingFilter.COMPLETED) }
        binding.btnDvrFilterTs.setOnClickListener { selectDvrFilter(DvrRecordingFilter.CONVERTIBLE_TS) }
        binding.btnDvrFilterPartial.setOnClickListener { selectDvrFilter(DvrRecordingFilter.PARTIAL) }
        binding.btnDvrStopActive.setOnClickListener {
            performAppleHaptic(HapticFeedbackConstants.VIRTUAL_KEY)
            streamRecorder.stopRecording()
        }
        binding.btnDvrGotoChannel.setOnClickListener {
            val active = lastActiveRecSnapshot ?: return@setOnClickListener
            val idx = allChannels.indexOfFirst { it.id == active.channelId }
            closeDvrLibraryDialog()
            if (idx >= 0) {
                playChannelAtIndex(idx)
                showToast("正在边录边看：${active.channelName}")
            }
        }
        updateDvrFilterButtonsUi()
        refreshDvrStorageUi()
        updateRecBadgeUi()
        updateManageDvrUi()
    }

    private fun observeDvrState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    streamRecorder.activeSnapshot.collect { snap ->
                        lastActiveRecSnapshot = snap
                        updateRecBadgeUi()
                        updateManageDvrUi()
                        updateDvrActiveBanner(snap)
                    }
                }
                launch {
                    streamRecorder.recordings.collect { list ->
                        latestRecordingsList = list
                        applyDvrFilterAndRender()
                        refreshDvrStorageUi()
                    }
                }
                launch {
                    streamRecorder.remuxProgress.collect { progressMap ->
                        latestRemuxProgress = progressMap
                        dvrRecordingAdapter.updateRemuxProgress(progressMap)
                    }
                }
            }
        }
    }

    private fun selectDvrFilter(filter: DvrRecordingFilter) {
        performAppleHaptic(HapticFeedbackConstants.CLOCK_TICK)
        activeDvrFilter = filter
        updateDvrFilterButtonsUi()
        applyDvrFilterAndRender()
    }

    private fun updateDvrFilterButtonsUi() {
        val pairs = listOf(
            DvrRecordingFilter.ALL to binding.btnDvrFilterAll,
            DvrRecordingFilter.COMPLETED to binding.btnDvrFilterCompleted,
            DvrRecordingFilter.CONVERTIBLE_TS to binding.btnDvrFilterTs,
            DvrRecordingFilter.PARTIAL to binding.btnDvrFilterPartial
        )
        pairs.forEach { (filter, button) ->
            val selected = filter == activeDvrFilter
            button.setBackgroundResource(
                if (selected) R.drawable.bg_focus_button_primary else R.drawable.bg_focus_button
            )
            button.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (selected) R.color.white else R.color.tivi_text_secondary
                )
            )
        }
    }

    private fun applyDvrFilterAndRender() {
        val filtered = when (activeDvrFilter) {
            DvrRecordingFilter.ALL -> latestRecordingsList
            DvrRecordingFilter.COMPLETED -> latestRecordingsList.filter { it.status == RecordingStatus.COMPLETED }
            DvrRecordingFilter.CONVERTIBLE_TS -> latestRecordingsList.filter {
                !it.isMp4Container() && it.canExportToMp4()
            }
            DvrRecordingFilter.PARTIAL -> latestRecordingsList.filter {
                it.status == RecordingStatus.PARTIAL || it.status == RecordingStatus.FAILED
            }
        }
        dvrRecordingAdapter.submitList(filtered, latestRemuxProgress)
        val empty = filtered.isEmpty()
        binding.tvDvrEmpty.text = if (latestRecordingsList.isEmpty()) {
            "暂无录制记录\n点击播放器上的录制圆点，或按遥控器录制键即可随时开始边录边看"
        } else {
            "当前筛选「${activeDvrFilter.label}」下暂无录像"
        }
        binding.tvDvrEmpty.visibility = if (empty) View.VISIBLE else View.GONE
        binding.rvDvrRecordings.visibility = if (empty) View.GONE else View.VISIBLE
    }

    private fun toggleRecordCurrentChannel(resetOsdAfter: Boolean = false) {
        if (!::streamRecorder.isInitialized) return
        if (streamRecorder.isRecording()) {
            streamRecorder.stopRecording()
            if (resetOsdAfter) resetOsdTimeout()
            return
        }
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
        if (ch == null) {
            showToast("当前没有正在播放的频道")
            return
        }
        val settings = dvrStorageManager.getSettings()
        val (curProg, _) = repository.getCurrentAndNextProgram(ch)
        val nowMs = System.currentTimeMillis()
        val plannedEndMs = when {
            settings.defaultDurationMinutes > 0 -> nowMs + settings.defaultDurationMinutes * 60_000L
            settings.defaultDurationMinutes == -1 && curProg != null && curProg.endMs > nowMs + 60_000L -> curProg.endMs
            else -> 0L
        }
        val started = startRecordingChannel(
            channel = ch,
            programTitle = curProg?.title.orEmpty(),
            plannedEndAtMs = plannedEndMs
        )
        if (started && resetOsdAfter) resetOsdTimeout()
    }

    private fun startRecordingChannel(
        channel: Channel,
        programTitle: String = "",
        plannedEndAtMs: Long = 0L
    ): Boolean {
        val activeSrc = if (dualEngine.getCurrentChannel()?.id == channel.id) {
            dualEngine.getActivePlayableStreamForRecording()
        } else {
            null
        }
        val resolvedTitle = programTitle.ifBlank {
            repository.getCurrentAndNextProgram(channel).first?.title.orEmpty()
        }
        return streamRecorder.startRecording(
            channel = channel,
            activePlayableSource = activeSrc,
            programTitle = resolvedTitle,
            plannedEndAtMs = plannedEndAtMs
        )
    }

    private fun showStartRecordingOptionsDialog(channel: Channel) {
        val settings = dvrStorageManager.getSettings()
        val (curProg, _) = repository.getCurrentAndNextProgram(channel)
        val nowMs = System.currentTimeMillis()
        val hasEpgEnd = curProg != null && curProg.endMs > nowMs + 60_000L
        val labels = mutableListOf(
            "立即开始（手动停止）",
            "录制 30 分钟后自动停录",
            "录制 60 分钟后自动停录",
            "录制 120 分钟后自动停录"
        )
        val endTimes = mutableListOf(
            0L,
            nowMs + 30 * 60_000L,
            nowMs + 60 * 60_000L,
            nowMs + 120 * 60_000L
        )
        if (hasEpgEnd) {
            labels.add("录至当前节目结束（${curProg.title}）")
            endTimes.add(curProg.endMs)
        }
        labels.add("切换录制格式与高级设置（当前：${settings.format.displayName}）")
        AlertDialog.Builder(this)
            .setTitle("录制「${channel.name}」· ${settings.format.shortBadge}")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < endTimes.size) {
                    startRecordingChannel(
                        channel = channel,
                        programTitle = curProg?.title.orEmpty(),
                        plannedEndAtMs = endTimes[which]
                    )
                } else {
                    showDvrSettingsDialog()
                }
            }
            .setNeutralButton("录制库 / 存储") { _, _ -> openDvrLibraryDialog() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showDvrSettingsDialog() {
        val s = dvrStorageManager.getSettings()
        val durLabel = when (s.defaultDurationMinutes) {
            0 -> "手动停止"
            -1 -> "当前 EPG 节目结束"
            else -> "${s.defaultDurationMinutes} 分钟"
        }
        val items = arrayOf(
            "录制格式：${s.format.displayName}",
            "自动转 MP4 后保留原 TS：${if (s.keepOriginalAfterRemux) "开启（占双倍空间）" else "关闭（推荐省空间）"}",
            "录制画质策略：${s.qualityPolicy.displayName}",
            "断流自动续录：${s.reconnectPolicy.displayName}",
            "默认定时时长：$durLabel",
            "存储空间保护阈值：${s.minFreeSpaceMb} MB"
        )
        AlertDialog.Builder(this)
            .setTitle("高级录制设置")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showDvrFormatPickerDialog()
                    1 -> {
                        val updated = s.copy(keepOriginalAfterRemux = !s.keepOriginalAfterRemux)
                        dvrStorageManager.saveSettings(updated)
                        refreshDvrStorageUi()
                        showToast(if (updated.keepOriginalAfterRemux) "转 MP4 后将保留原 TS" else "转 MP4 后自动清理原 TS 省空间")
                        showDvrSettingsDialog()
                    }
                    2 -> showDvrQualityPickerDialog()
                    3 -> showDvrReconnectPickerDialog()
                    4 -> showDvrDefaultDurationPickerDialog()
                    5 -> showDvrSpaceGuardPickerDialog()
                }
            }
            .setNegativeButton("完成", null)
            .show()
    }

    private fun showDvrFormatPickerDialog() {
        val cur = dvrStorageManager.getSettings()
        val formats = DvrRecordFormat.values()
        val labels = formats.map { fmt ->
            val mark = if (fmt == cur.format) "✓ " else ""
            "$mark${fmt.displayName}\n    ${fmt.description}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择录制格式")
            .setItems(labels) { _, which ->
                val chosen = formats[which]
                dvrStorageManager.saveSettings(cur.copy(format = chosen))
                refreshDvrStorageUi()
                showToast("已设置录制格式：${chosen.displayName}")
            }
            .setNegativeButton("返回", null)
            .show()
    }

    private fun showDvrQualityPickerDialog() {
        val cur = dvrStorageManager.getSettings()
        val policies = DvrQualityPolicy.values()
        val labels = policies.map { p ->
            val mark = if (p == cur.qualityPolicy) "✓ " else ""
            "$mark${p.displayName}\n    ${p.description}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择录制画质策略")
            .setItems(labels) { _, which ->
                val chosen = policies[which]
                dvrStorageManager.saveSettings(cur.copy(qualityPolicy = chosen))
                showToast("已切换画质策略：${chosen.displayName}")
            }
            .setNegativeButton("返回", null)
            .show()
    }

    private fun showDvrReconnectPickerDialog() {
        val cur = dvrStorageManager.getSettings()
        val policies = DvrReconnectPolicy.values()
        val labels = policies.map { p ->
            val mark = if (p == cur.reconnectPolicy) "✓ " else ""
            "$mark${p.displayName}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("断流自动续录策略")
            .setItems(labels) { _, which ->
                val chosen = policies[which]
                dvrStorageManager.saveSettings(cur.copy(reconnectPolicy = chosen))
                showToast("已设置续录策略：${chosen.displayName}")
            }
            .setNegativeButton("返回", null)
            .show()
    }

    private fun showDvrDefaultDurationPickerDialog() {
        val cur = dvrStorageManager.getSettings()
        val options = listOf(
            0 to "手动停止（推荐）",
            30 to "30 分钟",
            60 to "60 分钟",
            120 to "120 分钟",
            -1 to "自动录至当前 EPG 节目结束"
        )
        val labels = options.map { (mins, text) ->
            val mark = if (mins == cur.defaultDurationMinutes) "✓ " else ""
            "$mark$text"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("一键录制默认时长")
            .setItems(labels) { _, which ->
                val (mins, text) = options[which]
                dvrStorageManager.saveSettings(cur.copy(defaultDurationMinutes = mins))
                showToast("默认录制时长：$text")
            }
            .setNegativeButton("返回", null)
            .show()
    }

    private fun showDvrSpaceGuardPickerDialog() {
        val cur = dvrStorageManager.getSettings()
        val options = listOf(100, 500, 1024)
        val labels = options.map { mb ->
            val mark = if (mb == cur.minFreeSpaceMb) "✓ " else ""
            val txt = if (mb >= 1024) "${mb / 1024} GB" else "$mb MB"
            "${mark}剩余低于 $txt 时自动安全停录"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("存储空间保护阈值")
            .setItems(labels) { _, which ->
                val mb = options[which]
                dvrStorageManager.saveSettings(cur.copy(minFreeSpaceMb = mb))
                showToast("已设置空间保护阈值：$mb MB")
            }
            .setNegativeButton("返回", null)
            .show()
    }

    private fun showRecordingExportMenu(item: RecordingItem) {
        val isSingleMp4 = item.isMp4Container() && item.extraPartUris.isEmpty()
        val options = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        if (!isSingleMp4) {
            options.add("无损秒转 MP4（替换原文件，省空间）")
            actions.add {
                showToast("开始无损封装为 MP4…")
                streamRecorder.exportRecordingToMp4(item.id, replaceOriginal = true)
            }
            options.add("无损秒转 MP4（保留原 ${item.resolvedExtension().uppercase(Locale.US)} 备份）")
            actions.add {
                showToast("开始无损封装 MP4 并保留原文件…")
                streamRecorder.exportRecordingToMp4(item.id, replaceOriginal = false)
            }
        }
        options.add("导出 MP4 到系统影片库（Movies/TiviAutoPro）")
        actions.add {
            showToast("正在导出至系统影片库…")
            streamRecorder.exportRecordingToSystemMovies(item.id)
        }
        options.add("另存 MP4 到指定位置（U盘 / SD卡 / 文件夹）")
        actions.add {
            pendingExportMp4RecordingId = item.id
            val suggestedName = StreamRecorderMath.formatExportFileName(
                channelName = item.channelName,
                programTitle = item.programTitle,
                startedAtMs = item.startedAtMs,
                extension = "mp4"
            )
            runCatching { createMp4DocumentLauncher.launch(suggestedName) }
                .onFailure {
                    pendingExportMp4RecordingId = null
                    showToast("当前系统不支持文件保存选择器")
                }
        }

        AlertDialog.Builder(this)
            .setTitle("导出 MP4 · ${item.channelName}")
            .setItems(options.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showRecordingActionsDialog(item: RecordingItem) {
        val options = arrayOf(
            "回放此录像",
            "导出 / 无损秒转 MP4",
            "重命名录像标题",
            "查看文件详情",
            "删除此录像"
        )
        AlertDialog.Builder(this)
            .setTitle(item.programTitle.ifBlank { item.channelName })
            .setItems(options) { _, which ->
                when (which) {
                    0 -> playSavedRecording(item)
                    1 -> showRecordingExportMenu(item)
                    2 -> showRenameRecordingDialog(item)
                    3 -> showRecordingDetailsDialog(item)
                    4 -> confirmDeleteRecording(item)
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showRenameRecordingDialog(item: RecordingItem) {
        val input = EditText(this).apply {
            setText(item.programTitle)
            hint = "输入节目标题或备注名称"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("重命名录像")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val ok = streamRecorder.renameRecording(item.id, input.text?.toString().orEmpty())
                showToast(if (ok) "已更新录像名称" else "重命名失败")
            }
            .show()
    }

    private fun showRecordingDetailsDialog(item: RecordingItem) {
        val fmtTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val startStr = if (item.startedAtMs > 0L) fmtTime.format(Date(item.startedAtMs)) else "未知"
        val details = buildString {
            appendLine("频道：${item.channelName}")
            if (item.programTitle.isNotBlank()) appendLine("标题：${item.programTitle}")
            appendLine("容器格式：${item.displayFormatTag()}（${item.mimeType}）")
            appendLine("录制时长：${StreamRecorderMath.formatDuration(item.durationSec)}")
            appendLine("文件大小：${StreamRecorderMath.formatBytes(item.bytesWritten)}")
            appendLine("开始时间：$startStr")
            appendLine("存储位置：${item.storageLabel}")
            appendLine("分片数：${item.extraPartUris.size + 1} 段（拼接 ${item.segmentsStitched} 次）")
            appendLine("断流自动续录：${item.reconnectCount} 次")
            if (item.lastExportNote.isNotBlank()) appendLine("导出记录：${item.lastExportNote}")
            if (item.errorMessage.isNotBlank()) appendLine("状态备注：${item.errorMessage}")
            append("路径：${item.filePathOrUri}")
        }
        AlertDialog.Builder(this)
            .setTitle("录像详情")
            .setMessage(details)
            .setNeutralButton("导出 MP4") { _, _ -> showRecordingExportMenu(item) }
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun handleRecBadgeClick() {
        if (isRecordingPlaybackActive && lastActiveRecSnapshot == null) {
            exitRecordingPlaybackToLive()
            return
        }
        val active = lastActiveRecSnapshot
        if (active == null) {
            openDvrLibraryDialog()
            return
        }
        val options = mutableListOf(
            "停止录制「${active.channelName}」",
            "打开录制库 / 格式与存储"
        )
        val viewingRecCh = dualEngine.getCurrentChannel()?.id == active.channelId && !isRecordingPlaybackActive
        if (!viewingRecCh) {
            options.add(0, "切回正在录制的频道（边录边看）")
        }
        if (isRecordingPlaybackActive) {
            options.add("退出回放并返回直播")
        }
        AlertDialog.Builder(this)
            .setTitle("REC ${StreamRecorderMath.formatDuration(active.durationSec)} · ${active.formatLabel} · ${active.channelName}")
            .setItems(options.toTypedArray()) { _, which ->
                val picked = options[which]
                when {
                    picked.startsWith("切回正在录制") -> {
                        val idx = allChannels.indexOfFirst { it.id == active.channelId }
                        if (idx >= 0) playChannelAtIndex(idx)
                    }
                    picked.startsWith("停止录制") -> streamRecorder.stopRecording()
                    picked.startsWith("打开录制库") -> openDvrLibraryDialog()
                    picked.startsWith("退出回放") -> exitRecordingPlaybackToLive()
                }
            }
            .setNegativeButton("继续观看", null)
            .show()
    }

    private fun updateRecBadgeUi() {
        if (isCurrentlyInPip()) {
            binding.recStatusBadge.visibility = View.GONE
            return
        }
        val active = lastActiveRecSnapshot
        val iconRes = if (active != null) R.drawable.ic_dvr_stop else R.drawable.ic_dvr_record
        binding.btnOsdRecord.setImageResource(iconRes)
        binding.btnMobileRecord.setImageResource(iconRes)
        binding.btnOsdRecord.contentDescription = if (active != null) "停止当前录制" else "即时录制当前频道（长按可选定时录制）"
        binding.btnMobileRecord.contentDescription = if (active != null) "停止当前录制" else "即时录制当前频道"

        if (active != null) {
            val statusPrefix = if (active.status == RecordingStatus.RECONNECTING) "续录" else "REC"
            val dur = StreamRecorderMath.formatDuration(active.durationSec)
            val size = StreamRecorderMath.formatBytes(active.bytesWritten)
            binding.tvRecStatusBadge.text = "$statusPrefix $dur · ${active.formatLabel} · $size"
            binding.recStatusBadge.visibility = View.VISIBLE
        } else if (isRecordingPlaybackActive) {
            binding.tvRecStatusBadge.text = "回放录像 · 点此返回直播"
            binding.recStatusBadge.visibility = View.VISIBLE
        } else {
            binding.recStatusBadge.visibility = View.GONE
        }
    }

    private fun updateManageDvrUi() {
        val active = lastActiveRecSnapshot
        if (active != null) {
            val dur = StreamRecorderMath.formatDuration(active.durationSec)
            binding.btnManageRecord.text = "■ 停录 $dur"
            binding.btnManageRecord.setBackgroundResource(R.drawable.bg_focus_button_primary)
        } else {
            val fmt = if (::dvrStorageManager.isInitialized) dvrStorageManager.getSettings().format.shortBadge else "TS"
            binding.btnManageRecord.text = "● 录制 ($fmt)"
            binding.btnManageRecord.setBackgroundResource(R.drawable.bg_focus_button)
        }
    }

    private fun updateDvrActiveBanner(snap: ActiveRecordingSnapshot?) {
        if (snap == null) {
            binding.dvrActiveBanner.visibility = View.GONE
            return
        }
        val stateLabel = if (snap.status == RecordingStatus.RECONNECTING) "断流自动续录中" else "正在后台录制"
        binding.tvDvrActiveTitle.text = "$stateLabel：${snap.channelName}（${snap.formatLabel}）"
        val metaParts = buildList {
            add(StreamRecorderMath.formatDuration(snap.durationSec))
            add(StreamRecorderMath.formatBytes(snap.bytesWritten))
            if (snap.reconnectCount > 0) add("已续录 ${snap.reconnectCount} 次")
            if (snap.storageLabel.isNotBlank()) add(snap.storageLabel)
        }
        binding.tvDvrActiveMeta.text = metaParts.joinToString(" · ")
        binding.dvrActiveBanner.visibility = View.VISIBLE
    }

    private fun openDvrLibraryDialog() {
        if (isDvrOverlayVisible()) return
        isDvrClosing = false
        closeQrZoomImmediate()
        if (isDrawerVisible()) closeDrawerImmediate()
        if (isSourcePickerVisible()) closeSourcePickerImmediate()
        refreshDvrStorageUi()
        updateDvrFilterButtonsUi()
        applyDvrFilterAndRender()
        updateDvrActiveBanner(lastActiveRecSnapshot)
        applyAdaptiveOverlaySizing()
        binding.dvrOverlay.animate().cancel()
        binding.dvrCard.animate().cancel()
        binding.dvrOverlay.alpha = 0f
        binding.dvrCard.scaleX = 0.94f
        binding.dvrCard.scaleY = 0.94f
        binding.dvrOverlay.visibility = View.VISIBLE
        binding.dvrOverlay.animate().alpha(1f).setDuration(180L).setInterpolator(appleEaseOut).start()
        binding.dvrCard.animate().scaleX(1f).scaleY(1f).setDuration(200L).setInterpolator(appleEaseOut).start()
        if (isTvDevice()) binding.btnCloseDvr.post { binding.btnCloseDvr.requestFocus() }
    }

    private fun closeDvrLibraryDialog() {
        if (!isDvrOverlayVisible() || isDvrClosing) return
        isDvrClosing = true
        binding.dvrOverlay.animate().cancel()
        binding.dvrCard.animate().cancel()
        binding.dvrCard.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(150L).setInterpolator(appleEaseIn).start()
        binding.dvrOverlay.animate().alpha(0f).setDuration(160L).setInterpolator(appleEaseIn).withEndAction {
            isDvrClosing = false
            binding.dvrOverlay.visibility = View.GONE
            binding.dvrOverlay.alpha = 1f
            binding.dvrCard.alpha = 1f
            binding.dvrCard.scaleX = 1f
            binding.dvrCard.scaleY = 1f
        }.start()
    }

    private fun closeDvrLibraryImmediate() {
        isDvrClosing = false
        binding.dvrOverlay.animate().cancel()
        binding.dvrCard.animate().cancel()
        binding.dvrOverlay.visibility = View.GONE
        binding.dvrOverlay.alpha = 1f
        binding.dvrCard.alpha = 1f
        binding.dvrCard.scaleX = 1f
        binding.dvrCard.scaleY = 1f
    }

    private fun refreshDvrStorageUi() {
        if (!::dvrStorageManager.isInitialized) return
        val selected = dvrStorageManager.getSelectedStorage()
        val settings = dvrStorageManager.getSettings()
        val freeText = if (selected.freeBytes >= 0L) "（可用 ${StreamRecorderMath.formatBytes(selected.freeBytes)}）" else ""
        binding.tvDvrStorageLabel.text = "存储：${selected.label}$freeText"
        val totalUsed = latestRecordingsList.sumOf { it.bytesWritten }
        val libStats = if (latestRecordingsList.isNotEmpty()) {
            " · ${latestRecordingsList.size} 段 / ${StreamRecorderMath.formatBytes(totalUsed)}"
        } else ""
        binding.tvDvrFormatSummary.text = "格式：${settings.format.displayName}$libStats"
        updateManageDvrUi()
    }

    private fun showDvrStoragePickerDialog() {
        if (!::dvrStorageManager.isInitialized) return
        val locations = dvrStorageManager.listStorageLocations()
        val selected = dvrStorageManager.getSelectedStorage()
        val labels = locations.map { loc ->
            val mark = if (loc.id == selected.id) "✓ " else ""
            val space = if (loc.freeBytes >= 0L) " · 可用 ${StreamRecorderMath.formatBytes(loc.freeBytes)}" else ""
            val status = if (!loc.isAvailable) "（未挂载）" else ""
            "$mark${loc.label}$space$status"
        }.toMutableList()
        labels.add("＋ 选择外接存储目录（SD卡 / U盘 / 文件夹）")

        AlertDialog.Builder(this)
            .setTitle("选择录制存储位置")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == locations.size) {
                    runCatching { openDvrTreeLauncher.launch(null) }
                        .onFailure { showToast("当前系统不支持目录选择器") }
                } else {
                    val chosen = locations[which]
                    if (!chosen.isAvailable) {
                        showToast("该存储设备当前不可用")
                    } else {
                        dvrStorageManager.selectStorage(chosen.id)
                        refreshDvrStorageUi()
                        showToast("已切换录制存储至：${chosen.label}")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun playSavedRecording(item: RecordingItem) {
        val rawUris = if (!item.isMp4Container() && item.exportedMp4Uri.isNotBlank()) {
            listOf(item.exportedMp4Uri)
        } else {
            item.allPlayableUris()
        }
        val uris = rawUris.mapNotNull { raw ->
            dvrStorageManager.toPlayableUri(raw)
        }.ifEmpty {
            item.allPlayableUris().mapNotNull { dvrStorageManager.toPlayableUri(it) }
        }
        if (uris.isEmpty()) {
            showToast("录像文件不存在或已被移除")
            return
        }
        val playMime = if (!item.isMp4Container() && item.exportedMp4Uri.isNotBlank()) "video/mp4" else item.mimeType
        lastLiveChannelIdBeforePlayback = dualEngine.getCurrentChannel()?.id ?: allChannels.getOrNull(currentChannelIndex)?.id
        isRecordingPlaybackActive = true
        closeDvrLibraryImmediate()
        dualEngine.playLocalRecording(uris, playMime)
        updateMobilePlayPauseIcon(false)
        updateRecBadgeUi()
        showToast("正在回放：${item.channelName}（按返回键回到直播）")
    }

    private fun exitRecordingPlaybackToLive() {
        isRecordingPlaybackActive = false
        val targetId = lastLiveChannelIdBeforePlayback
        val idx = targetId?.let { id -> allChannels.indexOfFirst { it.id == id }.takeIf { it >= 0 } } ?: currentChannelIndex
        if (allChannels.isNotEmpty()) {
            playChannelAtIndex(idx.coerceIn(0, allChannels.lastIndex))
            showToast("已返回直播")
        } else {
            updateRecBadgeUi()
        }
    }

    private fun confirmDeleteRecording(item: RecordingItem) {
        AlertDialog.Builder(this)
            .setTitle("删除这段录像？")
            .setMessage("${item.channelName} · ${item.displayFormatTag()} · ${StreamRecorderMath.formatDuration(item.durationSec)} · ${StreamRecorderMath.formatBytes(item.bytesWritten)}")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                val ok = streamRecorder.deleteRecording(item.id)
                showToast(if (ok) "已删除录像并释放空间" else "当前无法删除此录像")
            }
            .show()
    }

    private fun extractSafFolderLabel(treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull().orEmpty()
        val tail = docId.substringAfterLast('/').substringAfterLast(':').trim()
        return if (tail.isNotBlank()) "外接目录 ($tail)" else "自定义外接存储"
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
