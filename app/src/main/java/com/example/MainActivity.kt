package com.example

import android.app.PictureInPictureParams
import android.app.UiModeManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import android.util.Rational
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.ui.PlayerView
import androidx.webkit.WebViewCompat
import com.example.data.Repository
import com.example.dvr.ActiveRecordingSnapshot
import com.example.dvr.DvrQualityPolicy
import com.example.dvr.DvrRecordFormat
import com.example.dvr.DvrRecordingFilter
import com.example.dvr.DvrReconnectPolicy
import com.example.dvr.DvrSettings
import com.example.dvr.DvrStorageLocation
import com.example.dvr.DvrStorageManager
import com.example.dvr.RecordingItem
import com.example.dvr.RecordingStatus
import com.example.dvr.StreamRecorder
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.SourceType
import com.example.model.StreamSource
import com.example.player.CronetEngineProvider
import com.example.player.DualEngineManager
import com.example.player.NewPipeYouTubeExtractor
import com.example.player.YouTubeStreamResolver
import com.example.server.LocalWebServer
import com.example.ui.MobileGestureMath
import com.example.ui.tv.ChannelDisplayItem
import com.example.ui.tv.DialogOption
import com.example.ui.tv.EpisodePickerState
import com.example.ui.tv.GroupEntry
import com.example.ui.tv.ImportSheetState
import com.example.ui.tv.OverlayMode
import com.example.ui.tv.SourcePickerEntry
import com.example.ui.tv.TiviActions
import com.example.ui.tv.TiviDialogState
import com.example.ui.tv.TiviTvRoot
import com.example.ui.tv.TiviTvTheme
import com.example.ui.tv.TiviUiState
import com.example.ui.tv.YouTubeHubState
import com.example.utils.NetworkUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var repository: Repository
    private lateinit var dualEngine: DualEngineManager
    private lateinit var dvrStorageManager: DvrStorageManager
    private lateinit var streamRecorder: StreamRecorder
    private lateinit var playerView: PlayerView
    private lateinit var webView: WebView

    private val _uiState = MutableStateFlow(TiviUiState())
    internal val uiState: StateFlow<TiviUiState> = _uiState.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager: AudioManager? by lazy { getSystemService(AudioManager::class.java) }
    private val prefs by lazy { getSharedPreferences(UI_PREFS_NAME, Context.MODE_PRIVATE) }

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
    private var currentRatioLabel = "自适应"
    private var currentDecoderLabel = "硬解优先"
    private var currentWebRenderLabel = "硬件层"
    private var lastLeftTapMs = 0L
    private var lastBackTapMs = 0L
    private var isMuted = false
    private var isScreenLocked = false
    private var isDrawerCardMode = true
    private var lastSelectedGroupName: String? = null
    private var currentSearchQuery = ""
    private var sleepTimerMinutes = 0
    private var sleepTimerEndElapsedMs = 0L
    private var lastQrBitmap: Bitmap? = null
    private var lastLanServerUrl: String = ""
    private var lastActiveWebClients = 0
    private var isRecordingPlaybackActive = false
    private var lastLiveChannelIdBeforePlayback: String? = null
    private var isSafeModeActive = false
    private var safeModeReasonText = ""
    private var lastActiveRecSnapshot: ActiveRecordingSnapshot? = null
    private var activeDvrFilter: DvrRecordingFilter = DvrRecordingFilter.ALL
    private var latestRecordingsList: List<RecordingItem> = emptyList()
    private var latestRemuxProgress: Map<String, Int> = emptyMap()
    private var pendingExportMp4RecordingId: String? = null
    private val recentChannelIds = mutableListOf<String>()
    private val numericBuffer = StringBuilder()
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
    private var lastPinchRatioMs = 0L
    private var lastYoutubeAuthPromptMs = 0L
    private var activeEpisodeParentChannel: Channel? = null
    private var activeYouTubeVideoId: String = ""
    private val episodeCache = LinkedHashMap<String, YouTubeStreamResolver.YouTubePlaylistInfo>()
    private var youtubeTrendingLoaded = false
    private var youtubeBrowseJob: kotlinx.coroutines.Job? = null
    private var episodeLoadJob: kotlinx.coroutines.Job? = null

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) handlePickedLocalFile(uri)
        }

    private val openDvrTreeLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                val label = extractSafFolderLabel(uri)
                val saved = dvrStorageManager.saveSafTreeLocation(uri, label)
                refreshDvrState()
                showToast(if (saved) "已选择外接存储：$label" else "外接目录授权失败")
            }
        }

    private val createMp4DocumentLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
            val recId = pendingExportMp4RecordingId
            pendingExportMp4RecordingId = null
            if (uri != null && !recId.isNullOrBlank() && ::streamRecorder.isInitialized) {
                showToast("正在无损封装并导出 MP4…")
                streamRecorder.exportRecordingToSafUri(recId, uri)
            }
        }

    private val hideHudRunnable = Runnable {
        if (!isFinishing && !isDestroyed && _uiState.value.overlay == OverlayMode.None) {
            _uiState.update { it.copy(isHudVisible = false, osdNotice = "") }
        }
    }

    private val hideToastRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            _uiState.update { it.copy(toastText = "") }
        }
    }

    private val hideGestureHudRunnable = Runnable {
        if (!isFinishing && !isDestroyed) {
            _uiState.update { it.copy(gestureHudText = "") }
        }
    }

    private val channelSwitchRunnable = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        isSwitchPending = false
        if (previewChannelIndex in allChannels.indices) {
            playChannelAtIndex(previewChannelIndex)
        }
    }

    private val numericCommitRunnable = Runnable {
        if (isFinishing || isDestroyed) return@Runnable
        commitNumericBufferImmediate()
    }

    private val sleepTimerTickRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed || sleepTimerEndElapsedMs <= 0L) return
            val remainingMs = sleepTimerEndElapsedMs - SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) {
                sleepTimerMinutes = 0
                sleepTimerEndElapsedMs = 0L
                if (::dualEngine.isInitialized && !dualEngine.isUserPaused()) {
                    dualEngine.toggleUserPlayPause()
                }
                syncTelemetryState()
                showToast("定时关闭时间已到，已暂停播放")
                return
            }
            syncTelemetryState()
            mainHandler.postDelayed(this, minOf(15_000L, remainingMs + 250L))
        }
    }

    private val dualEngineListener = object : DualEngineManager.Listener {
        override fun onEngineChanged(channel: Channel, sourceIndex: Int, engineType: EngineType) {
            if (isFinishing || isDestroyed) return
            val idx = allChannels.indexOfFirst { it.id == channel.id }.takeIf { it >= 0 } ?: currentChannelIndex
            currentChannelIndex = idx
            val src = channel.sources.getOrNull(sourceIndex)
            val (curProg, nextProg) = repository.getCurrentAndNextProgram(channel)
            _uiState.update {
                it.copy(
                    currentChannel = channel,
                    currentChannelNumber = idx + 1,
                    totalChannels = allChannels.size,
                    currentSourceIndex = sourceIndex,
                    currentSourceLabel = src?.label.orEmpty(),
                    currentSourceHealth = src?.let { s -> dualEngine.getSourceHealthLabel(s.url) }.orEmpty(),
                    currentEngineType = engineType,
                    isFavorite = channel.id in repository.getFavoriteChannelIdsSnapshot(),
                    isPaused = dualEngine.isUserPaused(),
                    isLoading = !isCurrentlyInPip(),
                    playbackError = "",
                    loadingChannelName = channel.name,
                    loadingStatus = "正在连接直播信号…",
                    epgCurrentTitle = curProg?.title.orEmpty(),
                    epgNextTitle = nextProg?.title.orEmpty(),
                    epgProgressPercent = computeEpgProgress(curProg?.startMs, curProg?.endMs),
                    networkTransportLabel = dualEngine.exoController.getNetworkTransportLabel(),
                    youtubeQualityLabel = dualEngine.getShortYouTubeQualityLabel(),
                    sourceEntries = buildSourceEntries(channel, sourceIndex)
                )
            }
            if (!isCurrentlyInPip() && _uiState.value.overlay == OverlayMode.None) {
                showHudTemporarily()
            }
            localWebServer?.broadcastStatus()
        }

        override fun onLoadingChanged(isLoading: Boolean) {
            if (isFinishing || isDestroyed) return
            _uiState.update { it.copy(isLoading = isLoading && !isCurrentlyInPip()) }
        }

        override fun onFirstFrameRendered(channel: Channel, sourceIndex: Int) {
            if (isFinishing || isDestroyed) return
            _uiState.update {
                it.copy(
                    isLoading = false,
                    playbackError = "",
                    currentSourceHealth = channel.sources.getOrNull(sourceIndex)
                        ?.let { s -> dualEngine.getSourceHealthLabel(s.url) }.orEmpty(),
                    networkTransportLabel = dualEngine.exoController.getNetworkTransportLabel(),
                    sourceEntries = buildSourceEntries(channel, sourceIndex)
                )
            }
            val activeIdx = allChannels.indexOfFirst { it.id == channel.id }.takeIf { it >= 0 } ?: currentChannelIndex
            dualEngine.prewarmAdjacentChannels(allChannels, activeIdx)
        }

        override fun onOsdNotice(message: String) {
            if (isFinishing || isDestroyed || isCurrentlyInPip()) return
            _uiState.update { it.copy(osdNotice = message) }
            showHudTemporarily()
        }

        override fun onPlaybackError(channel: Channel, reason: String) {
            if (isFinishing || isDestroyed) return
            val shortReason = reason.lineSequence().firstOrNull().orEmpty().trim().take(48).ifBlank { "线路异常" }
            Log.w("MainActivity", "Playback error on ${channel.name}: $shortReason")
            _uiState.update { it.copy(isLoading = false, osdNotice = shortReason, playbackError = shortReason) }
            if (!isCurrentlyInPip()) {
                showHudTemporarily()
                if (isYouTubeLoginRestriction(reason, channel)) {
                    maybeShowYouTubeUnlockDialog(channel)
                }
            }
        }
    }

    private val actions = object : TiviActions {
        override fun onShowHud() {
            if (_uiState.value.isHudVisible && _uiState.value.overlay == OverlayMode.None) {
                mainHandler.removeCallbacks(hideHudRunnable)
                _uiState.update { it.copy(isHudVisible = false) }
            } else {
                showHudTemporarily()
            }
        }

        override fun onCloseOverlay() = closeActiveOverlay()
        override fun onOpenDrawer() = openDrawerAtCurrentChannel()
        override fun onOpenSources() = openSourcePickerDialog()
        override fun onOpenControlCenter() = openControlCenter()
        override fun onOpenImport() = openImportSheet()
        override fun onOpenDvr() = openDvrOverlay()
        override fun onOpenQrZoom() {
            ensureLocalWebServerStarted()
            _uiState.update { it.copy(overlay = OverlayMode.QrZoom, isHudVisible = false) }
        }
        override fun onOpenYouTubeHub() = openYouTubeHub()
        override fun onOpenEpisodes() = openEpisodePicker()

        override fun onReload() {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
            isRecordingPlaybackActive = false
            _uiState.update { it.copy(playbackError = "", osdNotice = "") }
            dualEngine.playChannel(ch, dualEngine.getCurrentSourceIndex())
            showToast("正在重载：${ch.name}")
        }

        override fun onRetryLoadChannels() {
            _uiState.update { it.copy(channelsLoadError = "") }
            lifecycleScope.launch {
                runCatching {
                    repository.initialize(forceRetry = true)
                }.onFailure { err ->
                    Log.e("MainActivity", "repository.initialize(forceRetry = true) failed", err)
                    val msg = "频道初始化失败：${err.message?.take(48) ?: "未知错误"}"
                    _uiState.update { it.copy(channelsLoadError = msg) }
                    showToast(msg)
                }.onSuccess {
                    if (repository.channels.value.isEmpty()) {
                        _uiState.update { it.copy(channelsLoadError = "未加载到内置频道数据，请点击重试") }
                    }
                }
            }
        }

        override fun onRetryPlayback() {
            onReload()
        }

        override fun onToggleRawMode() = toggleRawMode()
        override fun onTogglePip() = enterPictureInPictureSafe()

        override fun onToggleTouchLock() {
            isScreenLocked = !isScreenLocked
            _uiState.update { it.copy(isTouchLocked = isScreenLocked, isHudVisible = !isScreenLocked) }
            showToast(if (isScreenLocked) "已锁定屏幕触控" else "已解锁屏幕触控")
        }

        override fun onTogglePlayPause() = togglePlayPause()
        override fun onToggleMute() = toggleMutePlayback()
        override fun onToggleFavoriteCurrent() = toggleFavoriteCurrentChannel()
        override fun onAdjustVolume(deltaStep: Int) = adjustVolumeByStep(deltaStep)
        override fun onSetVolumePercent(percent: Int) = setVolumePercent(percent)
        override fun onSetBrightnessPercent(percent: Int) = setBrightnessPercent(percent)
        override fun onCycleResizeMode() = cycleResizeModeAndNotify()
        override fun onToggleDecoderMode() = toggleDecoderModeAndNotify()

        override fun onToggleWebRenderMode() {
            currentWebRenderLabel = dualEngine.cycleWebRenderMode()
            syncTelemetryState()
            showToast("网页渲染：$currentWebRenderLabel")
        }

        override fun onToggleAutoTakeover() {
            val label = dualEngine.toggleAutoNativeTakeover()
            syncTelemetryState()
            showToast(label)
        }

        override fun onCycleYouTubeQuality() = cycleYouTubeQuality()
        override fun onSetSleepTimer(minutes: Int) = setSleepTimerMinutes(minutes)
        override fun onSyncSubscriptions() = triggerSyncSubscriptions(manual = true)
        override fun onSyncEpg() = triggerSyncEpg(manual = true)
        override fun onRestoreBuiltinSources() = confirmRestoreBuiltinSources()

        override fun onResetSourceHealth() {
            dualEngine.resetSourceHealth()
            syncTelemetryState()
            showToast("已重置全部线路健康测速")
        }

        override fun onShowCrashReport() = showCrashReportDialog()
        override fun onStepChannel(delta: Int) = stepChannelImmediate(delta)
        override fun onPreviousChannel() = switchToPreviousChannel()

        override fun onSelectGroup(index: Int) {
            val target = groupEntries.getOrNull(index) ?: return
            if (target.name == GROUP_YOUTUBE) {
                openYouTubeHub()
                return
            }
            lastSelectedGroupName = target.name
            _uiState.update { it.copy(selectedGroupIndex = index) }
            rebuildDrawerChannels()
        }

        override fun onSearchQueryChanged(query: String) {
            currentSearchQuery = query
            _uiState.update { it.copy(searchQuery = query) }
            rebuildDrawerChannels()
        }

        override fun onToggleCardMode() {
            isDrawerCardMode = !isDrawerCardMode
            prefs.edit().putBoolean(KEY_DRAWER_CARD_MODE, isDrawerCardMode).apply()
            _uiState.update { it.copy(isCardMode = isDrawerCardMode) }
        }

        override fun onClickChannel(item: ChannelDisplayItem) {
            val idx = allChannels.indexOfFirst { it.id == item.channel.id }
            if (idx >= 0) {
                _uiState.update { it.copy(overlay = OverlayMode.None) }
                playChannelAtIndex(idx)
            }
        }

        override fun onChannelOptions(item: ChannelDisplayItem) = showChannelOptionsDialog(item.channel)

        override fun onSelectSource(index: Int) {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
            if (index in ch.sources.indices) {
                isRecordingPlaybackActive = false
                dualEngine.playChannel(ch, index)
                _uiState.update { it.copy(overlay = OverlayMode.None, isPaused = false) }
                showToast("已切换至 ${ch.sources[index].label}")
            }
        }

        override fun onDeleteSource(index: Int) = confirmDeleteSource(index)

        override fun onImportTextChanged(text: String) {
            _uiState.update { it.copy(importState = it.importState.copy(rawText = text)) }
            refreshImportPreview(text)
        }

        override fun onImportGroupChanged(group: String) {
            _uiState.update { it.copy(importState = it.importState.copy(groupName = group)) }
        }

        override fun onPickLocalImportFile() {
            openDocumentLauncher.launch(arrayOf("*/*"))
        }

        override fun onConfirmImport() = executeImport()

        override fun onToggleRecordCurrent() = toggleRecordCurrentChannel()

        override fun onSetDvrFilter(filter: DvrRecordingFilter) {
            activeDvrFilter = filter
            _uiState.update { it.copy(dvrFilter = filter) }
        }

        override fun onSelectStorage(location: DvrStorageLocation) {
            dvrStorageManager.selectStorage(location.id)
            refreshDvrState()
            showToast("录像目录已切换为：${location.label}")
        }

        override fun onPickSafFolder() {
            openDvrTreeLauncher.launch(null)
        }

        override fun onCycleDvrFormat() {
            val cur = dvrStorageManager.getSettings()
            val all = DvrRecordFormat.entries
            val next = all[(all.indexOf(cur.format) + 1) % all.size]
            dvrStorageManager.saveSettings(cur.copy(format = next))
            refreshDvrState()
            showToast("录像格式：${next.displayName}")
        }

        override fun onCycleDvrQuality() {
            val cur = dvrStorageManager.getSettings()
            val all = DvrQualityPolicy.entries
            val next = all[(all.indexOf(cur.qualityPolicy) + 1) % all.size]
            dvrStorageManager.saveSettings(cur.copy(qualityPolicy = next))
            refreshDvrState()
            showToast("画质策略：${next.displayName}")
        }

        override fun onCycleDvrReconnect() {
            val cur = dvrStorageManager.getSettings()
            val all = DvrReconnectPolicy.entries
            val next = all[(all.indexOf(cur.reconnectPolicy) + 1) % all.size]
            dvrStorageManager.saveSettings(cur.copy(reconnectPolicy = next))
            refreshDvrState()
            showToast("重连策略：${next.displayName}")
        }

        override fun onToggleDvrKeepOriginal() {
            val cur = dvrStorageManager.getSettings()
            val next = !cur.keepOriginalAfterRemux
            dvrStorageManager.saveSettings(cur.copy(keepOriginalAfterRemux = next))
            refreshDvrState()
            showToast(if (next) "导出 MP4 后保留原片" else "导出 MP4 后自动删除原片")
        }

        override fun onPlayRecording(item: RecordingItem) = playRecordingItem(item)

        override fun onExportRecordingMp4(item: RecordingItem) {
            if (!item.canExportToMp4() || streamRecorder.isRemuxing(item.id)) return
            pendingExportMp4RecordingId = item.id
            val safeName = item.channelName.replace(Regex("[^\\p{L}\\p{N}_-]"), "_").ifBlank { "recording" }
            createMp4DocumentLauncher.launch("${safeName}_${item.id.takeLast(6)}.mp4")
        }

        override fun onDeleteRecording(item: RecordingItem) {
            showDialog(
                TiviDialogState(
                    title = "删除录像",
                    message = "确定删除「${item.channelName}」的这条录像文件吗？",
                    primaryLabel = "删除",
                    primaryDestructive = true,
                    onPrimary = {
                        streamRecorder.deleteRecording(item.id)
                        showToast("已删除录像")
                    }
                )
            )
        }

        override fun onDoubleTapVideo() = togglePlayPause()

        override fun onBrightnessDelta(deltaPercent: Int) {
            val targetPct = (_uiState.value.brightnessPercent + deltaPercent).coerceIn(0, 100)
            setBrightnessPercent(targetPct)
            showGestureHud("亮度 $targetPct%")
        }

        override fun onVolumeDelta(deltaPercent: Int) {
            val targetPct = (_uiState.value.volumePercent + deltaPercent).coerceIn(0, 100)
            setVolumePercent(targetPct)
            showGestureHud("音量 $targetPct%")
        }

        override fun onGestureEnd() {
            mainHandler.removeCallbacks(hideGestureHudRunnable)
            mainHandler.postDelayed(hideGestureHudRunnable, 650L)
        }

        override fun onPinchZoomChanged(zoomScale: Float) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastPinchRatioMs < 600L) return
            when (MobileGestureMath.computePinchAction(zoomScale)) {
                MobileGestureMath.PinchAction.ZOOM_COVER -> {
                    lastPinchRatioMs = now
                    currentRatioLabel = dualEngine.setResizeModeIndex(2)
                    syncTelemetryState()
                    showGestureHud("满屏裁剪")
                }
                MobileGestureMath.PinchAction.FIT_ORIGINAL -> {
                    lastPinchRatioMs = now
                    currentRatioLabel = dualEngine.setResizeModeIndex(0)
                    syncTelemetryState()
                    showGestureHud("原始比例")
                }
                MobileGestureMath.PinchAction.NONE -> Unit
            }
        }

        override fun onDismissDialog() {
            _uiState.update { it.copy(dialog = null) }
        }

        override fun onYouTubeTabSelected(tab: Int) {
            _uiState.update { it.copy(youtubeHub = it.youtubeHub.copy(selectedTab = tab, errorText = "")) }
            if (tab == 0 && !youtubeTrendingLoaded) {
                loadYouTubeTrending(forceRefresh = false)
            } else if (tab == 2) {
                refreshImportedYouTubeChannels()
            }
        }

        override fun onYouTubeSearchQueryChanged(query: String) {
            _uiState.update { it.copy(youtubeHub = it.youtubeHub.copy(searchQuery = query)) }
        }

        override fun onYouTubeSubmitSearch() = submitYouTubeSearch()

        override fun onYouTubeRefreshTrending() = loadYouTubeTrending(forceRefresh = true)

        override fun onPlayYouTubeVideo(item: NewPipeYouTubeExtractor.YouTubeBrowseItem) =
            playYouTubeBrowseItem(item)

        override fun onSelectImportedYouTubeChannel(channel: Channel) {
            val idx = allChannels.indexOfFirst { it.id == channel.id }
            if (idx >= 0) {
                _uiState.update { it.copy(overlay = OverlayMode.None) }
                playChannelAtIndex(idx)
            } else {
                activeEpisodeParentChannel = channel
                activeYouTubeVideoId = ""
                _uiState.update { it.copy(overlay = OverlayMode.None, isPaused = false) }
                dualEngine.playChannel(channel, 0)
                syncTelemetryState()
            }
        }

        override fun onSelectEpisode(item: YouTubeStreamResolver.YouTubeVideoItem) =
            playEpisodeItem(item)

        override fun onRefreshEpisodes() = loadEpisodesForCurrentChannel(forceRefresh = true)

        override fun getEpgPreview(channel: Channel): Pair<String, Int>? {
            val (cur, _) = repository.getCurrentAndNextProgram(channel)
            if (cur == null || cur.title.isBlank()) return null
            return cur.title to computeEpgProgress(cur.startMs, cur.endMs)
        }
    }

    private val remoteControlListener = object : LocalWebServer.RemoteControlListener {
        override fun onRemoteUp() = stepChannelImmediate(-1)
        override fun onRemoteDown() = stepChannelImmediate(1)
        override fun onRemoteNextSource() = switchToNextSource()
        override fun onRemoteToggleRawMode() = toggleRawMode()
        override fun onRemoteReload() = actions.onReload()

        override fun onRemotePlayChannel(channelId: String) {
            val idx = allChannels.indexOfFirst { it.id == channelId }
            if (idx >= 0) {
                _uiState.update { it.copy(overlay = OverlayMode.None) }
                playChannelAtIndex(idx)
            }
        }

        override fun getStatusSnapshot(): LocalWebServer.PlayerStatusSnapshot {
            val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
            val favIds = repository.getFavoriteChannelIdsSnapshot()
            val curIdx = ch?.let { c -> allChannels.indexOfFirst { it.id == c.id }.takeIf { it >= 0 } ?: currentChannelIndex } ?: -1
            val srcIdx = dualEngine.getCurrentSourceIndex()
            val engineType = dualEngine.getCurrentEngineType()
            val volPct = readVolumePercent()
            val brightPct = readBrightnessPercent()
            val remainingMin = computeSleepRemainingMinutes()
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
                quality = "",
                isPaused = dualEngine.isUserPaused(),
                isMuted = isMuted,
                isRawMode = dualEngine.webController.isRawMode,
                volumePercent = volPct,
                brightnessPercent = brightPct,
                resizeModeLabel = currentRatioLabel,
                decoderLabel = dualEngine.getShortDecoderLabel(),
                webRenderLabel = currentWebRenderLabel,
                autoTakeoverLabel = dualEngine.getShortAutoNativeTakeoverLabel(),
                sleepTimerRemainingMinutes = remainingMin,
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
        override fun onRemoteTogglePlayPause() = togglePlayPause()
        override fun onRemoteToggleMute() = toggleMutePlayback()
        override fun onRemoteSetVolume(percent: Int) = setVolumePercent(percent)
        override fun onRemoteSetBrightness(percent: Int) = setBrightnessPercent(percent)
        override fun onRemoteSelectSource(sourceIndex: Int) = actions.onSelectSource(sourceIndex)
        override fun onRemoteCycleResizeMode() = cycleResizeModeAndNotify()
        override fun onRemoteToggleDecoder() = toggleDecoderModeAndNotify()
        override fun onRemoteToggleFavorite(channelId: String): Boolean {
            lifecycleScope.launch {
                val nowFav = repository.toggleFavoriteChannel(channelId)
                val cur = dualEngine.getCurrentChannel()
                if (cur != null && cur.id == channelId) {
                    _uiState.update { it.copy(isFavorite = nowFav) }
                }
            }
            return channelId in repository.getFavoriteChannelIdsSnapshot()
        }

        override fun onRemoteSetSleepTimer(minutes: Int) = setSleepTimerMinutes(minutes)
        override fun onRemoteResetSourceHealth() = actions.onResetSourceHealth()
        override fun onRemoteTogglePip() = enterPictureInPictureSafe()
        override fun onRemoteSyncEpg() = triggerSyncEpg(manual = false)

        override fun onActiveClientsChanged(activeCount: Int) {
            lastActiveWebClients = activeCount
            _uiState.update { it.copy(remoteClientCount = activeCount) }
        }

        override fun onRemoteCast(channel: Channel, savedToFavorites: Boolean) {
            val prevId = dualEngine.getCurrentChannel()?.id ?: allChannels.getOrNull(currentChannelIndex)?.id
            if (prevId != null && prevId != channel.id && allChannels.any { it.id == prevId }) {
                previousChannelId = prevId
            }
            isRecordingPlaybackActive = false
            _uiState.update { it.copy(overlay = OverlayMode.None, isRawMode = false) }
            dualEngine.playChannel(channel, 0)
            showToast(if (savedToFavorites) "已投屏并收藏：${channel.name}" else "正在播放投屏：${channel.name}")
        }

        override fun onRemoteLastChannel() = switchToPreviousChannel()
        override fun onRemoteFavoriteCurrent() = toggleFavoriteCurrentChannel()
        override fun onRemoteAdjustVolume(deltaStep: Int) = adjustVolumeByStep(deltaStep)
        override fun onRemoteJumpNumber(channelNumber: Int) = jumpToChannelNumber(channelNumber)

        override fun onRemoteToggleDrawer() {
            if (_uiState.value.overlay == OverlayMode.Drawer) closeActiveOverlay()
            else openDrawerAtCurrentChannel()
        }

        override fun onRemoteOpenSources() {
            if (_uiState.value.overlay == OverlayMode.SourcePicker) closeActiveOverlay()
            else openSourcePickerDialog()
        }

        override fun onRemoteToggleManage() {
            if (_uiState.value.overlay == OverlayMode.ControlCenter) closeActiveOverlay()
            else openControlCenter()
        }

        override fun onRemoteKey(keyName: String) {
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
            dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        }

        override fun onRemoteToggleRecord() = toggleRecordCurrentChannel()

        override fun onRemoteStartRecord(channelId: String, durationMinutes: Int): Boolean {
            if (!::streamRecorder.isInitialized) return false
            val targetCh = if (channelId.isNotBlank()) {
                allChannels.firstOrNull { it.id == channelId }
            } else {
                dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
            } ?: return false
            val endMs = if (durationMinutes > 0) System.currentTimeMillis() + durationMinutes * 60_000L else 0L
            return startRecordingChannel(targetCh, endMs)
        }

        override fun onRemoteStopRecord(): Boolean {
            if (!::streamRecorder.isInitialized || !streamRecorder.isRecording()) return false
            streamRecorder.stopRecording()
            return true
        }

        override fun onRemoteDeleteRecording(recordingId: String): Boolean {
            return ::streamRecorder.isInitialized && streamRecorder.deleteRecording(recordingId)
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
            mainHandler.post { if (!isFinishing && !isDestroyed) refreshDvrState() }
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
        val startupState = TiviAutoApp.onActivityStartupBegin(this)
        isSafeModeActive = startupState.safeModeActive
        safeModeReasonText = startupState.safeModeReason
        if (isSafeModeActive) {
            CronetEngineProvider.disabled = true
            Log.w("MainActivity", "Safe mode active: ${startupState.safeModeReason}")
        }
        runCatching { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        runCatching { loadRecentChannelIds() }
        isDrawerCardMode = runCatching { prefs.getBoolean(KEY_DRAWER_CARD_MODE, true) }.getOrDefault(true)

        val initFailure = runCatching {
            TiviAutoApp.recordStage(this, "before_app_container")
            val tiviApp = (application as? TiviAutoApp)
                ?: throw IllegalStateException("Application 实例异常")
            tiviApp.appContainerInitError?.let { throw it }
            val appContainer = tiviApp.appContainerOrNull()
                ?: throw IllegalStateException("AppContainer 未能完成初始化")
            repository = appContainer.repository
            dvrStorageManager = appContainer.dvrStorageManager
            TiviAutoApp.recordStage(this, "before_player_view")
            playerView = PlayerView(this).apply {
                useController = false
                isFocusable = false
                isFocusableInTouchMode = false
            }
            val webViewPkg = runCatching { WebViewCompat.getCurrentWebViewPackage(this) }.getOrNull()
            val webViewTag = if (webViewPkg != null) {
                "before_webview_${webViewPkg.packageName}_${webViewPkg.versionName}"
            } else {
                "before_webview_none"
            }
            TiviAutoApp.recordStage(this, webViewTag)
            webView = WebView(this).apply {
                isFocusable = false
                isFocusableInTouchMode = false
            }
            TiviAutoApp.recordStage(this, "before_dual_engine")
            dualEngine = DualEngineManager(
                applicationContext,
                playerView,
                webView,
                repository,
                dualEngineListener,
                appContainer.youtubeResolver
            )
            TiviAutoApp.recordStage(this, "before_stream_recorder")
            streamRecorder = StreamRecorder(
                context = applicationContext,
                storageManager = dvrStorageManager,
                httpClient = dualEngine.exoController.getSharedOkHttpClient(),
                youtubeResolver = appContainer.youtubeResolver,
                recordingDao = appContainer.database.recordingDao(),
                onEvent = { msg -> mainHandler.post { if (!isFinishing && !isDestroyed) showToast(msg) } }
            )
            TiviAutoApp.recordStage(this, "before_newpipe_config")
            runCatching { NewPipeYouTubeExtractor.loadPersistedConfig(applicationContext) }
        }.exceptionOrNull()

        if (initFailure != null) {
            Log.e("MainActivity", "Fatal startup initialization error", initFailure)
            TiviAutoApp.recordCrashReport(this, TiviAutoApp.lastRecordedStage(this), Thread.currentThread().name, initFailure)
            showNativeFatalRecoveryView(initFailure)
            return
        }

        currentDecoderLabel = runCatching { dualEngine.getShortDecoderLabel() }.getOrDefault("硬解")
        currentWebRenderLabel = runCatching { dualEngine.getShortWebRenderModeLabel() }.getOrDefault("硬件层")
        val previousCrashSummary = TiviAutoApp.readLastCrashSummary(filesDir)
        val hasPreviousCrash = previousCrashSummary != null || startupState.hadIncompleteLastStartup
        _uiState.update {
            it.copy(
                isCardMode = isDrawerCardMode,
                isCompactDrawer = !isTvDevice(),
                networkTransportLabel = CronetEngineProvider.transportLabel(),
                decoderLabel = currentDecoderLabel,
                webRenderLabel = currentWebRenderLabel,
                resizeModeLabel = currentRatioLabel,
                volumePercent = runCatching { readVolumePercent() }.getOrDefault(100),
                brightnessPercent = runCatching { readBrightnessPercent() }.getOrDefault(100),
                hasCrashReport = hasPreviousCrash
            )
        }
        runCatching { refreshDvrState() }
        runCatching { setupBackCallback() }

        TiviAutoApp.recordStage(this, "before_set_content")
        val composeFailure = runCatching {
            setContent {
                TiviTvTheme {
                    val state = _uiState.collectAsStateWithLifecycle().value
                    TiviTvRoot(
                        state = state,
                        actions = actions,
                        playerView = playerView,
                        webView = webView
                    )
                }
            }
        }.exceptionOrNull()
        if (composeFailure != null) {
            Log.e("MainActivity", "Compose setContent failed", composeFailure)
            TiviAutoApp.recordCrashReport(this, "before_set_content", Thread.currentThread().name, composeFailure)
            showNativeFatalRecoveryView(composeFailure)
            return
        }
        TiviAutoApp.recordStage(this, "after_set_content")
        window.decorView.post { enableImmersiveMode() }
        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) {
                TiviAutoApp.markStartupHealthy(this)
            }
        }, 1_200L)

        runCatching { observeChannels() }
        runCatching { observeDvrState() }
        runCatching { showHudTemporarily() }
        if (hasPreviousCrash) {
            val detail = buildString {
                if (isSafeModeActive && safeModeReasonText.isNotBlank()) {
                    appendLine("已自动进入安全模式（禁用 Cronet HTTP/3 并跳过启动自动同步）")
                    appendLine("触发原因：$safeModeReasonText")
                    appendLine()
                }
                append(previousCrashSummary ?: "上次启动未完成，未捕获到 JVM 堆栈（可能为原生崩溃或系统强杀）。")
            }.trim()
            window.decorView.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    showDialog(
                        TiviDialogState(
                            title = if (isSafeModeActive) "安全模式 · 上次异常记录" else "上次异常日志",
                            message = detail.take(1400),
                            primaryLabel = "复制日志",
                            onPrimary = {
                                val cm = getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("TiviAuto Crash", detail))
                                showToast("已复制异常日志")
                            },
                            secondaryLabel = if (isSafeModeActive) "退出安全模式" else "清除记录",
                            onSecondary = {
                                val wasSafe = isSafeModeActive
                                TiviAutoApp.clearLastCrash(filesDir)
                                if (wasSafe) {
                                    TiviAutoApp.setManualSafeMode(this, false)
                                    isSafeModeActive = false
                                    CronetEngineProvider.disabled = false
                                }
                                _uiState.update { it.copy(hasCrashReport = false) }
                                showToast(if (wasSafe) "已清除记录并退出安全模式" else "已清除记录")
                            }
                        )
                    )
                }
            }, 650L)
        }
    }

    /**
     * Zero-dependency Android View recovery screen used when initialization or Compose crashes.
     * Deliberately avoids Compose, tv-material, and custom fonts so it cannot double-crash.
     */
    private fun showNativeFatalRecoveryView(error: Throwable) {
        val stage = TiviAutoApp.lastRecordedStage(this)
        val fullLog = buildString {
            appendLine("stage=$stage")
            appendLine("safeMode=$isSafeModeActive")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("exception=${error.javaClass.name}: ${error.message}")
            append(Log.getStackTraceString(error).take(4000))
        }
        val pad = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 20f, resources.displayMetrics).toInt()
        val gap = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, resources.displayMetrics).toInt()
        val root = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0D12"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad * 2)
        }
        val title = TextView(this).apply {
            text = "播放器启动异常（阶段：$stage）"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val hint = TextView(this).apply {
            text = "已自动记录完整错误日志并开启安全模式。请复制以下日志以便精确修复，或尝试安全模式重启："
            setTextColor(Color.parseColor("#B8C0CC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, gap, 0, gap)
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, gap)
        }
        val copyBtn = Button(this).apply {
            text = "复制完整日志"
            setOnClickListener {
                runCatching {
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("TiviAuto Crash", fullLog))
                    Toast.makeText(this@MainActivity, "已复制错误日志", Toast.LENGTH_SHORT).show()
                }
            }
        }
        val safeBtn = Button(this).apply {
            text = "安全模式重启"
            setOnClickListener {
                TiviAutoApp.setManualSafeMode(this@MainActivity, true)
                recreate()
            }
        }
        val retryBtn = Button(this).apply {
            text = "重试"
            setOnClickListener { recreate() }
        }
        btnRow.addView(copyBtn)
        btnRow.addView(safeBtn)
        btnRow.addView(retryBtn)

        val logView = TextView(this).apply {
            text = fullLog
            setTextColor(Color.parseColor("#E6EDF3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setBackgroundColor(Color.parseColor("#161B22"))
            setPadding(gap, gap, gap, gap)
        }
        col.addView(title)
        col.addView(hint)
        col.addView(btnRow)
        col.addView(logView)
        root.addView(col)
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        enableImmersiveMode()
        if (::dualEngine.isInitialized && hasRestoredInitialChannel && allChannels.isNotEmpty() && dualEngine.getCurrentChannel() == null) {
            playChannelAtIndex(currentChannelIndex)
        }
        if (hasRestoredInitialChannel && !isCurrentlyInPip()) {
            triggerAutoSyncOnEntry(force = false)
        }
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveMode()
        if (::dualEngine.isInitialized && hasRestoredInitialChannel && dualEngine.getCurrentChannel() != null) {
            dualEngine.onHostResume()
        }
    }

    override fun onStop() {
        super.onStop()
        if (::dualEngine.isInitialized && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isInPictureInPictureMode)) {
            dualEngine.onHostStop()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        _uiState.update {
            it.copy(
                isInPip = isInPictureInPictureMode,
                overlay = if (isInPictureInPictureMode) OverlayMode.None else it.overlay,
                isHudVisible = if (isInPictureInPictureMode) false else it.isHudVisible
            )
        }
        if (!isInPictureInPictureMode) {
            enableImmersiveMode()
            if (::dualEngine.isInitialized) dualEngine.refreshWebLayout()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableImmersiveMode()
        if (::dualEngine.isInitialized) dualEngine.refreshWebLayout()
        _uiState.update { it.copy(isCompactDrawer = !isTvDevice()) }
    }

    override fun onDestroy() {
        sleepTimerMinutes = 0
        sleepTimerEndElapsedMs = 0L
        mainHandler.removeCallbacksAndMessages(null)
        stopLocalWebServer()
        if (::streamRecorder.isInitialized) streamRecorder.release()
        if (::dualEngine.isInitialized) dualEngine.release()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN
        val state = _uiState.value

        // Active modal dialog intercepts BACK/MENU
        if (state.dialog != null) {
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU) {
                if (isDown && event.repeatCount == 0) _uiState.update { it.copy(dialog = null) }
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // Layer 1 & 2: Any open overlay (Control Center, Drawer, Source Picker, Import, DVR, QR Zoom)
        if (state.overlay != OverlayMode.None) {
            if (code == KeyEvent.KEYCODE_BACK) {
                if (isDown && event.repeatCount == 0) closeActiveOverlay()
                return true
            }
            if (code == KeyEvent.KEYCODE_MENU) {
                if (isDown && event.repeatCount == 0) {
                    if (state.overlay == OverlayMode.Drawer) openControlCenter()
                    else closeActiveOverlay()
                }
                return true
            }
            if (state.overlay == OverlayMode.QrZoom &&
                (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)
            ) {
                if (isDown && event.repeatCount == 0) closeActiveOverlay()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // Layer 3: Raw Web Mode
        if (::dualEngine.isInitialized && dualEngine.webController.isRawMode) {
            if (code == KeyEvent.KEYCODE_BACK) {
                if (isDown) exitRawMode()
                return true
            }
            if (code == KeyEvent.KEYCODE_MENU) {
                if (isDown) openControlCenter()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        // Active numeric jump editing
        if (numericBuffer.isNotEmpty()) {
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

        // Layer 4: Live Playback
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
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_GUIDE -> {
                if (isDown && event.repeatCount == 0) openDrawerAtCurrentChannel()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isDown && event.repeatCount == 0) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastLeftTapMs < 450L) {
                        lastLeftTapMs = 0L
                        enterRawMode()
                    } else {
                        lastLeftTapMs = now
                        showHudTemporarily()
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isDown && event.repeatCount == 0) openSourcePickerDialog()
                return true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_PROG_BLUE, KeyEvent.KEYCODE_SETTINGS -> {
                if (isDown && event.repeatCount == 0) openControlCenter()
                return true
            }
            KeyEvent.KEYCODE_INFO -> {
                if (isDown && event.repeatCount == 0) actions.onShowHud()
                return true
            }
            KeyEvent.KEYCODE_LAST_CHANNEL -> {
                if (isDown && event.repeatCount == 0) switchToPreviousChannel()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (isDown && event.repeatCount == 0) togglePlayPause()
                return true
            }
            KeyEvent.KEYCODE_VOLUME_MUTE -> {
                if (isDown && event.repeatCount == 0) toggleMutePlayback()
                return true
            }
            KeyEvent.KEYCODE_BOOKMARK -> {
                if (isDown && event.repeatCount == 0) toggleFavoriteCurrentChannel()
                return true
            }
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_2,
            KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_5,
            KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_8,
            KeyEvent.KEYCODE_9 -> {
                if (isDown && event.repeatCount == 0) {
                    appendNumericDigit(code - KeyEvent.KEYCODE_0)
                }
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (isDown && event.repeatCount == 0) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastBackTapMs < 1800L) {
                        finish()
                    } else {
                        lastBackTapMs = now
                        showToast("再按一次返回键退出")
                    }
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun setupBackCallback() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    _uiState.value.dialog != null -> _uiState.update { it.copy(dialog = null) }
                    _uiState.value.overlay != OverlayMode.None -> closeActiveOverlay()
                    ::dualEngine.isInitialized && dualEngine.webController.isRawMode -> exitRawMode()
                    else -> {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastBackTapMs < 1800L) finish()
                        else {
                            lastBackTapMs = now
                            showToast("再按一次返回键退出")
                        }
                    }
                }
            }
        })
    }

    private fun observeChannels() {
        lifecycleScope.launch {
            runCatching {
                repository.initialize()
            }.onFailure { err ->
                Log.e("MainActivity", "repository.initialize() failed", err)
                val msg = "频道数据初始化异常：${err.message?.take(48) ?: "未知错误"}"
                _uiState.update { it.copy(channelsLoadError = msg) }
                showToast(msg)
            }.onSuccess {
                if (repository.channels.value.isEmpty()) {
                    _uiState.update { it.copy(channelsLoadError = "未加载到内置频道数据，请点击重试") }
                }
            }
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    repository.channels.collect { list ->
                        allChannels = list
                        rebuildGroups()
                        if (list.isNotEmpty() && _uiState.value.channelsLoadError.isNotBlank()) {
                            _uiState.update { it.copy(channelsLoadError = "") }
                        }
                        if (!hasRestoredInitialChannel && list.isNotEmpty()) {
                            hasRestoredInitialChannel = true
                            val lastId = runCatching { repository.getConfigSnapshot().lastChannelId }.getOrDefault("")
                            val initialIdx = list.indexOfFirst { it.id == lastId }.takeIf { it >= 0 } ?: 0
                            currentChannelIndex = initialIdx
                            previewChannelIndex = initialIdx
                            playChannelAtIndex(initialIdx)
                            triggerAutoSyncOnEntry(force = false)
                        } else if (list.isNotEmpty()) {
                            currentChannelIndex = currentChannelIndex.coerceIn(0, list.lastIndex)
                            syncTelemetryState()
                        }
                        rebuildDrawerChannels()
                    }
                }
                launch {
                    repository.config.collect { cfg ->
                        val favSet = cfg.favoriteChannelIds.toSet()
                        val curCh = if (::dualEngine.isInitialized) {
                            dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
                        } else {
                            allChannels.getOrNull(currentChannelIndex)
                        }
                        val syncLabel = if (cfg.lastSyncTimestampMs > 0L) {
                            timeFormat.format(Date(cfg.lastSyncTimestampMs))
                        } else "未同步"
                        _uiState.update {
                            it.copy(
                                favoriteChannelIds = favSet,
                                isFavorite = curCh != null && curCh.id in favSet,
                                subscriptionCount = cfg.subscriptions.size,
                                lastSyncLabel = syncLabel
                            )
                        }
                        rebuildGroups()
                        rebuildDrawerChannels()
                    }
                }
            }
        }
    }

    private fun observeDvrState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    streamRecorder.recordings.collect { list ->
                        latestRecordingsList = list
                        _uiState.update { it.copy(recordings = list) }
                        localWebServer?.broadcastEvent("recordings_updated")
                    }
                }
                launch {
                    streamRecorder.activeSnapshot.collect { snap ->
                        lastActiveRecSnapshot = snap
                        _uiState.update { it.copy(activeRecording = snap) }
                        localWebServer?.broadcastStatus()
                    }
                }
                launch {
                    streamRecorder.remuxProgress.collect { map ->
                        latestRemuxProgress = map
                        _uiState.update { it.copy(remuxProgressMap = map) }
                    }
                }
            }
        }
    }

    private fun rebuildGroups() {
        val list = allChannels
        val favIds = repository.getFavoriteChannelIdsSnapshot()
        val favCount = list.count { it.id in favIds }
        val recentCount = recentChannelIds.count { id -> list.any { it.id == id } }
        val ytCount = list.count { ch -> ch.sources.any { YouTubeStreamResolver.isYouTubeUrl(it.url) } }
        val entries = mutableListOf(GroupEntry(GROUP_ALL, list.size))
        if (favCount > 0) entries += GroupEntry(GROUP_FAVORITES, favCount)
        if (recentCount > 0) entries += GroupEntry(GROUP_RECENTS, recentCount)
        // Always place YouTube hub entry directly below 最近观看
        entries += GroupEntry(GROUP_YOUTUBE, ytCount)
        list.groupBy { it.group.ifBlank { "综合频道" } }.forEach { (group, chs) ->
            entries += GroupEntry(group, chs.size)
        }
        groupEntries = entries
        val activeIdx = entries.indexOfFirst { it.name == lastSelectedGroupName && it.name != GROUP_YOUTUBE }
            .takeIf { it >= 0 } ?: 0
        _uiState.update { it.copy(groups = entries, selectedGroupIndex = activeIdx) }
    }

    private fun rebuildDrawerChannels() {
        val list = allChannels
        val q = currentSearchQuery.trim().lowercase(Locale.getDefault())
        val selectedGroup = groupEntries.getOrNull(_uiState.value.selectedGroupIndex)?.name ?: GROUP_ALL
        val favIds = repository.getFavoriteChannelIdsSnapshot()
        val indexed = list.mapIndexed { idx, ch -> ChannelDisplayItem(idx + 1, ch) }
        val filtered = when {
            q.isNotBlank() -> indexed.filter {
                it.channel.name.lowercase(Locale.getDefault()).contains(q) ||
                    it.channel.group.lowercase(Locale.getDefault()).contains(q) ||
                    it.globalNumber.toString() == q
            }
            selectedGroup == GROUP_FAVORITES -> indexed.filter { it.channel.id in favIds }
            selectedGroup == GROUP_RECENTS -> recentChannelIds.mapNotNull { id ->
                indexed.firstOrNull { it.channel.id == id }
            }
            selectedGroup == GROUP_ALL -> indexed
            else -> indexed.filter { it.channel.group.ifBlank { "综合频道" } == selectedGroup }
        }
        _uiState.update { it.copy(drawerChannels = filtered) }
    }

    private fun playChannelAtIndex(index: Int) {
        if (index !in allChannels.indices) return
        val target = allChannels[index]
        val prevId = dualEngine.getCurrentChannel()?.id ?: allChannels.getOrNull(currentChannelIndex)?.id
        if (prevId != null && prevId != target.id && allChannels.any { it.id == prevId }) {
            previousChannelId = prevId
        }
        currentChannelIndex = index
        previewChannelIndex = index
        isRecordingPlaybackActive = false
        val targetYtUrl = target.sources.firstOrNull { YouTubeStreamResolver.isYouTubeUrl(it.url) }?.url
        activeEpisodeParentChannel = if (targetYtUrl != null) target.deepCopy() else null
        activeYouTubeVideoId = targetYtUrl?.let { YouTubeStreamResolver.extractDirectVideoId(it) }.orEmpty()
        _uiState.update {
            it.copy(
                playbackError = "",
                osdNotice = "",
                youtubeHub = it.youtubeHub.copy(activeVideoId = activeYouTubeVideoId),
                episodePicker = it.episodePicker.copy(activeVideoId = activeYouTubeVideoId)
            )
        }
        recordRecentChannel(target.id)
        dualEngine.playChannel(target, 0)
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { repository.updateLastChannelId(target.id) }
        }
        syncTelemetryState()
    }

    private fun stepChannelDebounced(delta: Int) {
        if (allChannels.isEmpty()) return
        val base = if (isSwitchPending) previewChannelIndex else currentChannelIndex
        val next = (base + delta + allChannels.size) % allChannels.size
        previewChannelIndex = next
        isSwitchPending = true
        val preview = allChannels[next]
        _uiState.update {
            it.copy(
                currentChannel = preview,
                currentChannelNumber = next + 1,
                totalChannels = allChannels.size,
                isHudVisible = true
            )
        }
        mainHandler.removeCallbacks(channelSwitchRunnable)
        mainHandler.postDelayed(channelSwitchRunnable, 220L)
        scheduleHideHud()
    }

    private fun stepChannelImmediate(delta: Int) {
        if (allChannels.isEmpty()) return
        mainHandler.removeCallbacks(channelSwitchRunnable)
        isSwitchPending = false
        val next = (currentChannelIndex + delta + allChannels.size) % allChannels.size
        playChannelAtIndex(next)
    }

    private fun switchToPreviousChannel() {
        val prevIdx = resolvePreviousChannelIndex(dualEngine.getCurrentChannel()?.id) ?: return
        playChannelAtIndex(prevIdx)
    }

    private fun resolvePreviousChannelIndex(currentId: String?): Int? {
        val prev = previousChannelId?.takeIf { it != currentId } ?: return null
        return allChannels.indexOfFirst { it.id == prev }.takeIf { it >= 0 }
    }

    private fun switchToNextSource() {
        val ch = dualEngine.getCurrentChannel() ?: return
        if (ch.sources.size <= 1) {
            showToast("当前频道仅有一条线路")
            return
        }
        val nextIdx = (dualEngine.getCurrentSourceIndex() + 1) % ch.sources.size
        dualEngine.playChannel(ch, nextIdx)
        showToast("已切换至 ${ch.sources[nextIdx].label}")
    }

    private fun jumpToChannelNumber(number: Int) {
        if (number in 1..allChannels.size) {
            playChannelAtIndex(number - 1)
        } else {
            showToast("未找到台号 $number")
        }
    }

    private fun appendNumericDigit(digit: Int) {
        if (numericBuffer.length >= 4) return
        numericBuffer.append(digit)
        _uiState.update { it.copy(numericBuffer = numericBuffer.toString(), isHudVisible = false) }
        mainHandler.removeCallbacks(numericCommitRunnable)
        mainHandler.postDelayed(numericCommitRunnable, 1500L)
    }

    private fun backspaceNumericBuffer() {
        if (numericBuffer.isEmpty()) return
        numericBuffer.deleteCharAt(numericBuffer.length - 1)
        _uiState.update { it.copy(numericBuffer = numericBuffer.toString()) }
        mainHandler.removeCallbacks(numericCommitRunnable)
        if (numericBuffer.isNotEmpty()) {
            mainHandler.postDelayed(numericCommitRunnable, 1500L)
        }
    }

    private fun cancelNumericBuffer() {
        numericBuffer.clear()
        mainHandler.removeCallbacks(numericCommitRunnable)
        _uiState.update { it.copy(numericBuffer = "") }
    }

    private fun commitNumericBufferImmediate() {
        mainHandler.removeCallbacks(numericCommitRunnable)
        val number = numericBuffer.toString().toIntOrNull()
        numericBuffer.clear()
        _uiState.update { it.copy(numericBuffer = "") }
        if (number != null) {
            jumpToChannelNumber(number)
            showHudTemporarily()
        }
    }

    private fun openDrawerAtCurrentChannel() {
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
        rebuildGroups()
        if (ch != null) {
            val targetGroup = resolveDrawerReturnGroupName(
                channel = ch,
                lastSelectedGroup = lastSelectedGroupName,
                availableGroupNames = groupEntries.map { it.name },
                favoriteIds = repository.getFavoriteChannelIdsSnapshot(),
                recentIds = recentChannelIds
            )
            lastSelectedGroupName = targetGroup
            val gIdx = groupEntries.indexOfFirst { it.name == targetGroup }.takeIf { it >= 0 } ?: 0
            _uiState.update {
                it.copy(
                    overlay = OverlayMode.Drawer,
                    selectedGroupIndex = gIdx,
                    isHudVisible = false
                )
            }
        } else {
            _uiState.update { it.copy(overlay = OverlayMode.Drawer, isHudVisible = false) }
        }
        rebuildDrawerChannels()
    }

    private fun openControlCenter() {
        ensureLocalWebServerStarted()
        syncTelemetryState()
        _uiState.update { it.copy(overlay = OverlayMode.ControlCenter, isHudVisible = false) }
    }

    private fun openSourcePickerDialog() {
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
        val curIdx = dualEngine.getCurrentSourceIndex()
        _uiState.update {
            it.copy(
                overlay = OverlayMode.SourcePicker,
                isHudVisible = false,
                sourceEntries = buildSourceEntries(ch, curIdx)
            )
        }
    }

    private fun openImportSheet() {
        _uiState.update { it.copy(overlay = OverlayMode.NativeImport, isHudVisible = false) }
    }

    private fun openDvrOverlay() {
        refreshDvrState()
        _uiState.update { it.copy(overlay = OverlayMode.Dvr, isHudVisible = false) }
    }

    private fun refreshImportedYouTubeChannels() {
        val imported = allChannels.filter { ch ->
            ch.sources.any { YouTubeStreamResolver.isYouTubeUrl(it.url) }
        }
        _uiState.update { it.copy(youtubeHub = it.youtubeHub.copy(importedChannels = imported)) }
    }

    private fun openYouTubeHub() {
        refreshImportedYouTubeChannels()
        _uiState.update {
            it.copy(
                overlay = OverlayMode.YouTubeHub,
                isHudVisible = false,
                youtubeHub = it.youtubeHub.copy(activeVideoId = activeYouTubeVideoId)
            )
        }
        if (!youtubeTrendingLoaded && _uiState.value.youtubeHub.trendingItems.isEmpty()) {
            loadYouTubeTrending(forceRefresh = false)
        }
    }

    private fun loadYouTubeTrending(forceRefresh: Boolean) {
        if (!forceRefresh && youtubeTrendingLoaded && _uiState.value.youtubeHub.trendingItems.isNotEmpty()) return
        youtubeBrowseJob?.cancel()
        _uiState.update {
            it.copy(youtubeHub = it.youtubeHub.copy(isLoading = true, errorText = ""))
        }
        youtubeBrowseJob = lifecycleScope.launch {
            val kioskItems = NewPipeYouTubeExtractor.fetchTrendingVideos(maxItems = 24)
            val resolved = if (kioskItems.isNotEmpty()) {
                kioskItems
            } else {
                NewPipeYouTubeExtractor.searchVideos("新闻 直播 热门 中文", maxItems = 24)
            }
            if (resolved.isNotEmpty()) {
                youtubeTrendingLoaded = true
                _uiState.update {
                    it.copy(
                        youtubeHub = it.youtubeHub.copy(
                            trendingItems = resolved,
                            isLoading = false,
                            errorText = ""
                        )
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        youtubeHub = it.youtubeHub.copy(
                            isLoading = false,
                            errorText = "加载 YouTube 热门失败，请检查网络或重试"
                        )
                    )
                }
            }
        }
    }

    private fun submitYouTubeSearch() {
        val query = _uiState.value.youtubeHub.searchQuery.trim()
        if (query.isEmpty()) {
            showToast("请输入搜索关键词")
            return
        }
        youtubeBrowseJob?.cancel()
        _uiState.update {
            it.copy(
                youtubeHub = it.youtubeHub.copy(
                    selectedTab = 1,
                    isLoading = true,
                    errorText = ""
                )
            )
        }
        youtubeBrowseJob = lifecycleScope.launch {
            val results = NewPipeYouTubeExtractor.searchVideos(query, maxItems = 24)
            _uiState.update {
                it.copy(
                    youtubeHub = it.youtubeHub.copy(
                        searchResults = results,
                        isLoading = false,
                        errorText = if (results.isEmpty()) "未找到与「$query」相关的视频" else ""
                    )
                )
            }
        }
    }

    private fun playYouTubeBrowseItem(item: NewPipeYouTubeExtractor.YouTubeBrowseItem) {
        val watchUrl = YouTubeStreamResolver.buildWatchUrl(item.videoId)
        val transientChannel = Channel(
            id = "yt_hub_${item.videoId}",
            name = item.title.ifBlank { "YouTube 视频" },
            group = GROUP_YOUTUBE,
            sources = mutableListOf(
                StreamSource(
                    url = watchUrl,
                    engine = EngineType.WEB,
                    label = item.uploaderName.ifBlank { "YouTube 直连" }
                )
            ),
            sourceType = SourceType.CUSTOM
        )
        isRecordingPlaybackActive = false
        activeEpisodeParentChannel = transientChannel
        activeYouTubeVideoId = item.videoId
        _uiState.update {
            it.copy(
                overlay = OverlayMode.None,
                playbackError = "",
                osdNotice = "",
                isPaused = false,
                youtubeHub = it.youtubeHub.copy(activeVideoId = item.videoId),
                episodePicker = it.episodePicker.copy(activeVideoId = item.videoId)
            )
        }
        dualEngine.playTemporaryYouTubeVideo(transientChannel, item.toVideoItem())
        syncTelemetryState()
    }

    private fun resolveActiveYouTubeSourceForEpisodes(): Pair<Channel, String>? {
        val parent = activeEpisodeParentChannel
            ?: dualEngine.getCurrentChannel()
            ?: allChannels.getOrNull(currentChannelIndex)
            ?: return null
        val ytUrl = parent.sources
            .firstOrNull { YouTubeStreamResolver.isYouTubePlaylistOrVideosUrl(it.url) }?.url
            ?: parent.sources.firstOrNull { YouTubeStreamResolver.isYouTubeUrl(it.url) }?.url
            ?: return null
        return parent to ytUrl
    }

    private fun openEpisodePicker() {
        _uiState.update {
            it.copy(
                overlay = OverlayMode.EpisodePicker,
                isHudVisible = false,
                episodePicker = it.episodePicker.copy(activeVideoId = activeYouTubeVideoId)
            )
        }
        loadEpisodesForCurrentChannel(forceRefresh = false)
    }

    private fun loadEpisodesForCurrentChannel(forceRefresh: Boolean) {
        val pair = resolveActiveYouTubeSourceForEpisodes()
        if (pair == null) {
            _uiState.update {
                it.copy(
                    episodePicker = EpisodePickerState(
                        playlistTitle = dualEngine.getCurrentChannel()?.name ?: "选集",
                        errorText = "当前频道不是 YouTube 播放列表或频道"
                    )
                )
            }
            return
        }
        val (parentChannel, rawUrl) = pair
        val normalizedUrl = YouTubeStreamResolver.normalizeYouTubeUrl(rawUrl)
        if (!forceRefresh) {
            val cached = episodeCache[normalizedUrl]
                ?: dualEngine.youtubeResolver.getCachedPlaylist(normalizedUrl)
            if (cached != null && cached.videos.isNotEmpty()) {
                episodeCache[normalizedUrl] = cached
                val currentEpId = activeYouTubeVideoId.ifBlank {
                    YouTubeStreamResolver.extractDirectVideoId(
                        dualEngine.getCurrentChannel()?.sources?.firstOrNull()?.url.orEmpty()
                    ).orEmpty()
                }
                _uiState.update {
                    it.copy(
                        currentChannelEpisodeCount = cached.videos.size,
                        episodePicker = EpisodePickerState(
                            playlistTitle = cached.title.ifBlank { parentChannel.name },
                            sourceUrl = normalizedUrl,
                            episodes = cached.videos,
                            activeVideoId = currentEpId,
                            isLoading = false
                        )
                    )
                }
                return
            }
        }
        episodeLoadJob?.cancel()
        _uiState.update {
            it.copy(
                episodePicker = it.episodePicker.copy(
                    playlistTitle = parentChannel.name,
                    sourceUrl = normalizedUrl,
                    isLoading = true,
                    errorText = ""
                )
            )
        }
        episodeLoadJob = lifecycleScope.launch {
            val fetched = NewPipeYouTubeExtractor.extractVideoList(normalizedUrl, maxItems = 50)
            if (fetched != null && fetched.videos.isNotEmpty()) {
                episodeCache[normalizedUrl] = fetched
                val currentEpId = activeYouTubeVideoId.ifBlank {
                    YouTubeStreamResolver.extractDirectVideoId(
                        dualEngine.getCurrentChannel()?.sources?.firstOrNull()?.url.orEmpty()
                    ).orEmpty()
                }
                _uiState.update {
                    it.copy(
                        currentChannelEpisodeCount = fetched.videos.size,
                        episodePicker = EpisodePickerState(
                            playlistTitle = fetched.title.ifBlank { parentChannel.name },
                            sourceUrl = normalizedUrl,
                            episodes = fetched.videos,
                            activeVideoId = currentEpId,
                            isLoading = false
                        )
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        episodePicker = it.episodePicker.copy(
                            isLoading = false,
                            errorText = "未能获取到可选剧集，请检查链接或重试"
                        )
                    )
                }
            }
        }
    }

    private fun playEpisodeItem(item: YouTubeStreamResolver.YouTubeVideoItem) {
        val parent = activeEpisodeParentChannel
            ?: dualEngine.getCurrentChannel()
            ?: allChannels.getOrNull(currentChannelIndex)
            ?: return
        // Preserve the original channel & playlist source so re-opening 选集 always keeps the full list
        activeEpisodeParentChannel = parent.deepCopy()
        activeYouTubeVideoId = item.videoId
        isRecordingPlaybackActive = false
        _uiState.update {
            it.copy(
                overlay = OverlayMode.None,
                playbackError = "",
                osdNotice = "",
                isPaused = false,
                youtubeHub = it.youtubeHub.copy(activeVideoId = item.videoId),
                episodePicker = it.episodePicker.copy(activeVideoId = item.videoId)
            )
        }
        dualEngine.playTemporaryYouTubeVideo(parent, item)
        syncTelemetryState()
    }

    private fun closeActiveOverlay() {
        val wasOpen = _uiState.value.overlay
        if (wasOpen == OverlayMode.ControlCenter || wasOpen == OverlayMode.QrZoom) {
            // keep local server running lazily or stop if needed
        }
        _uiState.update { it.copy(overlay = OverlayMode.None) }
        showHudTemporarily()
    }

    private fun enterRawMode() {
        dualEngine.webController.setRawMode(true)
        _uiState.update { it.copy(isRawMode = true, isHudVisible = false) }
        showToast("已进入纯净网页模式，按返回键退出")
    }

    private fun exitRawMode() {
        dualEngine.webController.setRawMode(false)
        _uiState.update { it.copy(isRawMode = false) }
        showHudTemporarily()
    }

    private fun toggleRawMode() {
        if (dualEngine.webController.isRawMode) exitRawMode() else enterRawMode()
    }

    private fun togglePlayPause() {
        val paused = dualEngine.toggleUserPlayPause()
        _uiState.update { it.copy(isPaused = paused) }
        showGestureHud(if (paused) "已暂停" else "继续播放")
        mainHandler.removeCallbacks(hideGestureHudRunnable)
        mainHandler.postDelayed(hideGestureHudRunnable, 900L)
    }

    private fun toggleMutePlayback() {
        isMuted = !isMuted
        dualEngine.setMuted(isMuted)
        syncTelemetryState()
        showGestureHud(if (isMuted) "已静音" else "恢复声音")
        mainHandler.removeCallbacks(hideGestureHudRunnable)
        mainHandler.postDelayed(hideGestureHudRunnable, 900L)
    }

    private fun toggleFavoriteCurrentChannel() {
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
        lifecycleScope.launch {
            runCatching {
                repository.toggleFavoriteChannel(ch.id)
            }.onSuccess { nowFav ->
                _uiState.update { it.copy(isFavorite = nowFav) }
                showToast(if (nowFav) "已收藏：${ch.name}" else "已取消收藏：${ch.name}")
            }.onFailure { err ->
                Log.w("MainActivity", "toggleFavoriteChannel failed", err)
                showToast("收藏状态更新失败")
            }
        }
    }

    private fun cycleResizeModeAndNotify() {
        currentRatioLabel = dualEngine.cycleResizeMode()
        syncTelemetryState()
        showToast("画面比例：$currentRatioLabel")
    }

    private fun toggleDecoderModeAndNotify() {
        dualEngine.exoController.toggleDecoderMode()
        currentDecoderLabel = dualEngine.getShortDecoderLabel()
        syncTelemetryState()
        showToast("解码模式：$currentDecoderLabel")
    }

    private fun cycleYouTubeQuality() {
        val all = YouTubeStreamResolver.YouTubeQualityPref.entries
        val cur = dualEngine.getYouTubeQualityPref()
        val next = all[(all.indexOf(cur) + 1) % all.size]
        val label = dualEngine.setYouTubeQualityPref(next)
        syncTelemetryState()
        showToast("YouTube 画质：$label")
    }

    private fun setSleepTimerMinutes(minutes: Int) {
        mainHandler.removeCallbacks(sleepTimerTickRunnable)
        sleepTimerMinutes = minutes.coerceAtLeast(0)
        sleepTimerEndElapsedMs = if (sleepTimerMinutes > 0) {
            SystemClock.elapsedRealtime() + sleepTimerMinutes * 60_000L
        } else 0L
        if (sleepTimerMinutes > 0) {
            mainHandler.postDelayed(sleepTimerTickRunnable, 15_000L)
            showToast("已设置 $sleepTimerMinutes 分钟后暂停播放")
        } else {
            showToast("已取消定时关闭")
        }
        syncTelemetryState()
    }

    private fun adjustVolumeByStep(deltaStep: Int) {
        val am = audioManager ?: return
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val target = (cur + deltaStep).coerceIn(0, maxVol)
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
        if (target > 0 && isMuted) {
            isMuted = false
            if (::dualEngine.isInitialized) dualEngine.setMuted(false)
        }
        syncTelemetryState()
    }

    private fun setVolumePercent(percent: Int) {
        val safe = percent.coerceIn(0, 100)
        val am = audioManager ?: return
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val targetVol = Math.round((safe / 100f) * maxVol).coerceIn(0, maxVol)
        runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0) }
        isMuted = targetVol == 0
        if (::dualEngine.isInitialized) dualEngine.setMuted(isMuted)
        _uiState.update { it.copy(volumePercent = safe, isMuted = isMuted) }
    }

    private fun setBrightnessPercent(percent: Int) {
        val safe = percent.coerceIn(0, 100)
        val span = (MobileGestureMath.MAX_BRIGHTNESS - MobileGestureMath.MIN_BRIGHTNESS).coerceAtLeast(0.01f)
        val target = MobileGestureMath.MIN_BRIGHTNESS + (safe / 100f) * span
        val attrs = window.attributes
        attrs.screenBrightness = target.coerceIn(MobileGestureMath.MIN_BRIGHTNESS, MobileGestureMath.MAX_BRIGHTNESS)
        window.attributes = attrs
        _uiState.update { it.copy(brightnessPercent = safe) }
    }

    private fun readVolumePercent(): Int {
        val am = audioManager ?: return 50
        return runCatching {
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val curVol = if (isMuted) 0 else am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxVol)
            Math.round((curVol.toFloat() / maxVol.toFloat()) * 100f).coerceIn(0, 100)
        }.getOrDefault(50)
    }

    private fun readBrightnessPercent(): Int {
        val b = window.attributes.screenBrightness.takeIf { it in 0f..1f } ?: 0.5f
        val span = (MobileGestureMath.MAX_BRIGHTNESS - MobileGestureMath.MIN_BRIGHTNESS).coerceAtLeast(0.01f)
        return Math.round(((b - MobileGestureMath.MIN_BRIGHTNESS) / span) * 100f).coerceIn(0, 100)
    }

    private fun computeSleepRemainingMinutes(): Int {
        if (sleepTimerMinutes <= 0 || sleepTimerEndElapsedMs <= 0L) return 0
        val remainingMs = (sleepTimerEndElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        return if (remainingMs > 0L) ((remainingMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1) else 0
    }

    private fun syncTelemetryState() {
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex)
        val srcIdx = dualEngine.getCurrentSourceIndex()
        val (curProg, nextProg) = ch?.let { repository.getCurrentAndNextProgram(it) } ?: (null to null)
        val src = ch?.sources?.getOrNull(srcIdx)
        val ytSourceUrl = (activeEpisodeParentChannel ?: ch)
            ?.sources
            ?.firstOrNull { YouTubeStreamResolver.isYouTubeUrl(it.url) }
            ?.url
        val isYt = ytSourceUrl != null
        val cachedEpCount = ytSourceUrl?.let { raw ->
            val norm = YouTubeStreamResolver.normalizeYouTubeUrl(raw)
            (episodeCache[norm] ?: dualEngine.youtubeResolver.getCachedPlaylist(norm))?.videos?.size ?: 0
        } ?: 0
        _uiState.update {
            it.copy(
                currentChannel = ch,
                currentChannelNumber = ch?.let { c -> allChannels.indexOfFirst { it.id == c.id } + 1 } ?: 0,
                totalChannels = allChannels.size,
                currentSourceIndex = srcIdx,
                currentSourceLabel = src?.label.orEmpty(),
                currentSourceHealth = src?.let { s -> dualEngine.getSourceHealthLabel(s.url) }.orEmpty(),
                currentEngineType = dualEngine.getCurrentEngineType(),
                isPaused = dualEngine.isUserPaused(),
                isMuted = isMuted,
                volumePercent = readVolumePercent(),
                brightnessPercent = readBrightnessPercent(),
                resizeModeLabel = currentRatioLabel,
                decoderLabel = dualEngine.getShortDecoderLabel(),
                webRenderLabel = dualEngine.getShortWebRenderModeLabel(),
                networkTransportLabel = dualEngine.exoController.getNetworkTransportLabel(),
                autoTakeoverEnabled = dualEngine.isAutoNativeTakeoverEnabled(),
                youtubeQualityLabel = dualEngine.getShortYouTubeQualityLabel(),
                sleepTimerMinutes = computeSleepRemainingMinutes(),
                epgCurrentTitle = curProg?.title.orEmpty(),
                epgNextTitle = nextProg?.title.orEmpty(),
                epgProgressPercent = computeEpgProgress(curProg?.startMs, curProg?.endMs),
                sourceEntries = if (ch != null) buildSourceEntries(ch, srcIdx) else emptyList(),
                isCurrentChannelYouTube = isYt,
                currentChannelEpisodeCount = cachedEpCount
            )
        }
    }

    private fun buildSourceEntries(channel: Channel, activeIdx: Int): List<SourcePickerEntry> {
        return channel.sources.mapIndexed { idx, s ->
            SourcePickerEntry(
                index = idx,
                source = s,
                isActive = idx == activeIdx,
                healthLabel = dualEngine.getSourceHealthLabel(s.url)
            )
        }
    }

    private fun showHudTemporarily() {
        mainHandler.removeCallbacks(hideHudRunnable)
        _uiState.update { it.copy(isHudVisible = true) }
        scheduleHideHud()
    }

    private fun scheduleHideHud() {
        mainHandler.removeCallbacks(hideHudRunnable)
        mainHandler.postDelayed(hideHudRunnable, 4800L)
    }

    private fun showGestureHud(text: String) {
        _uiState.update { it.copy(gestureHudText = text) }
    }

    private fun showToast(message: String) {
        mainHandler.removeCallbacks(hideToastRunnable)
        _uiState.update { it.copy(toastText = message) }
        mainHandler.postDelayed(hideToastRunnable, 2400L)
    }

    private fun showDialog(dialog: TiviDialogState) {
        _uiState.update { it.copy(dialog = dialog) }
    }

    private fun showChannelOptionsDialog(channel: Channel) {
        val isFav = channel.id in repository.getFavoriteChannelIdsSnapshot()
        val opts = mutableListOf(
            DialogOption(if (isFav) "取消收藏" else "加入收藏") {
                lifecycleScope.launch {
                    val now = repository.toggleFavoriteChannel(channel.id)
                    showToast(if (now) "已收藏：${channel.name}" else "已取消收藏：${channel.name}")
                }
            },
            DialogOption("开始录制此频道") {
                startRecordingChannel(channel)
            }
        )
        if (channel.sourceType == SourceType.CUSTOM) {
            opts += DialogOption("删除此频道", destructive = true) {
                lifecycleScope.launch {
                    repository.removeChannel(channel.id)
                    showToast("已删除频道：${channel.name}")
                }
            }
        }
        showDialog(TiviDialogState(title = channel.name, message = channel.group, options = opts))
    }

    private fun confirmDeleteSource(sourceIndex: Int) {
        val ch = dualEngine.getCurrentChannel() ?: return
        val src = ch.sources.getOrNull(sourceIndex) ?: return
        showDialog(
            TiviDialogState(
                title = "移除线路",
                message = "确定从「${ch.name}」移除线路「${src.label}」吗？",
                primaryLabel = "移除",
                primaryDestructive = true,
                onPrimary = {
                    lifecycleScope.launch {
                        val (removed, chRemoved) = repository.removeChannelSource(ch.id, sourceIndex)
                        if (removed) {
                            showToast(if (chRemoved) "已移除最后线路并隐藏频道" else "已移除线路：${src.label}")
                            if (!chRemoved) openSourcePickerDialog() else closeActiveOverlay()
                        }
                    }
                }
            )
        )
    }

    private fun confirmRestoreBuiltinSources() {
        val (hiddenCh, hiddenSrc) = repository.getDismissedBuiltinCounts()
        showDialog(
            TiviDialogState(
                title = "恢复内置频道与线路",
                message = "当前已屏蔽内置频道 $hiddenCh 个、线路 $hiddenSrc 条，确定全部恢复吗？",
                primaryLabel = "恢复",
                onPrimary = {
                    lifecycleScope.launch {
                        val result = repository.restoreBuiltinSources()
                        showToast("已恢复 ${result.restoredChannels} 个频道、${result.restoredSources} 条线路")
                    }
                }
            )
        )
    }

    private fun showCrashReportDialog() {
        val summary = TiviAutoApp.readLastCrashSummary(filesDir) ?: run {
            showToast("暂无异常记录")
            return
        }
        showDialog(
            TiviDialogState(
                title = "上次异常日志",
                message = summary.take(1200),
                primaryLabel = "复制并关闭",
                onPrimary = {
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("TiviAuto Crash", summary))
                    showToast("已复制异常日志")
                },
                secondaryLabel = "清除记录",
                onSecondary = {
                    TiviAutoApp.clearLastCrash(filesDir)
                    _uiState.update { it.copy(hasCrashReport = false) }
                    showToast("已清除异常记录")
                }
            )
        )
    }

    private fun triggerAutoSyncOnEntry(force: Boolean) {
        if (isSafeModeActive && !force) return
        val now = System.currentTimeMillis()
        if (isEntrySyncRunning) return
        if (!force && (now - lastEntrySyncAttemptMs < ENTRY_SYNC_DEBOUNCE_MS || !repository.shouldAutoSync())) return
        lastEntrySyncAttemptMs = now
        isEntrySyncRunning = true
        lifecycleScope.launch {
            try {
                if (repository.getConfigSnapshot().subscriptions.isNotEmpty()) {
                    repository.syncSubscriptions()
                }
                repository.syncEpg()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w("MainActivity", "Auto sync on entry failed", t)
            } finally {
                isEntrySyncRunning = false
            }
        }
    }

    private fun triggerSyncSubscriptions(manual: Boolean) {
        lifecycleScope.launch {
            if (manual) showToast("正在同步订阅源…")
            try {
                val res = repository.syncSubscriptions()
                if (manual) showToast("同步完成：更新 ${res.totalChannelCount} 个频道")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w("MainActivity", "Sync subscriptions failed", t)
                if (manual) showToast("同步失败：${t.message?.take(48) ?: "网络或解析异常"}")
            }
        }
    }

    private fun triggerSyncEpg(manual: Boolean) {
        lifecycleScope.launch {
            if (manual) showToast("正在同步 EPG 节目单…")
            try {
                repository.syncEpg()
                syncTelemetryState()
                if (manual) showToast("EPG 同步完成")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w("MainActivity", "Sync EPG failed", t)
                if (manual) showToast("EPG 同步失败：${t.message?.take(48) ?: "网络异常"}")
            }
        }
    }

    private fun refreshImportPreview(rawText: String) {
        val trimmed = rawText.trim()
        val summary = when {
            trimmed.isEmpty() -> "粘贴 M3U/TXT、单条直播链接或 YouTube 频道/播放列表链接"
            trimmed.contains("youtube.com", true) || trimmed.contains("youtu.be", true) ->
                "识别到 YouTube 链接，导入时将自动解析官方源"
            else -> {
                val p = Repository.previewMixedPlaylist(trimmed, _uiState.value.importState.groupName)
                "预计解析 ${p.channelCount} 个频道 · ${p.sourceCount} 条线路"
            }
        }
        _uiState.update { it.copy(importState = it.importState.copy(previewSummary = summary)) }
    }

    private fun handlePickedLocalFile(uri: Uri) {
        lifecycleScope.launch {
            val content = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.use { ins ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (total < MAX_IMPORT_FILE_BYTES) {
                            val r = ins.read(buf)
                            if (r <= 0) break
                            out.write(buf, 0, r)
                            total += r
                        }
                        Repository.decodePlaylistBytes(out.toByteArray())
                    }.orEmpty()
                }.getOrDefault("")
            }
            if (content.isNotBlank()) {
                _uiState.update {
                    it.copy(importState = it.importState.copy(rawText = content))
                }
                refreshImportPreview(content)
                showToast("已载入本地播放列表")
            } else {
                showToast("读取本地文件失败")
            }
        }
    }

    private fun executeImport() {
        if (isImportInProgress) return
        val cur = _uiState.value.importState
        val text = cur.rawText.trim()
        if (text.isEmpty()) {
            showToast("请先输入或粘贴链接/列表")
            return
        }
        isImportInProgress = true
        _uiState.update { it.copy(importState = cur.copy(isBusy = true)) }
        lifecycleScope.launch {
            try {
                if (text.startsWith("http", true) && !text.contains('\n')) {
                    if (YouTubeStreamResolver.isYouTubeUrl(text)) {
                        val normalizedUrl = YouTubeStreamResolver.normalizeYouTubeUrl(text)
                        val title = withContext(Dispatchers.IO) {
                            dualEngine.youtubeResolver.fetchFriendlyTitle(normalizedUrl)
                        }.ifBlank { YouTubeStreamResolver.deriveFallbackTitle(normalizedUrl) }
                        val targetGroup = cur.groupName.trim().ifBlank { Repository.GROUP_YOUTUBE }
                        val sourceLabel = if (YouTubeStreamResolver.isYouTubePlaylistOrVideosUrl(normalizedUrl)) {
                            "YouTube 播放列表"
                        } else {
                            "YouTube 官方源"
                        }
                        repository.addOrUpdateCustomChannel(
                            Channel(
                                id = "yt_${Integer.toHexString(normalizedUrl.hashCode())}",
                                name = title,
                                group = targetGroup,
                                sources = mutableListOf(StreamSource(normalizedUrl, EngineType.WEB, label = sourceLabel)),
                                sourceType = SourceType.CUSTOM
                            )
                        )
                        showToast("已导入：$title")
                    } else {
                        val res = repository.importFromUrlWithOptions(text, cur.groupName.ifBlank { "自导入频道" })
                        showToast("已导入 ${res.first} 个频道")
                    }
                } else {
                    val count = repository.importMixedPlaylist(text, cur.groupName.ifBlank { "自导入频道" })
                    showToast("已导入 $count 个频道")
                }
                _uiState.update {
                    it.copy(
                        overlay = OverlayMode.None,
                        importState = ImportSheetState(groupName = cur.groupName)
                    )
                }
            } catch (e: Exception) {
                showToast("导入失败：${e.message?.take(36) ?: "未知错误"}")
            } finally {
                isImportInProgress = false
                _uiState.update { it.copy(importState = it.importState.copy(isBusy = false)) }
            }
        }
    }

    private fun toggleRecordCurrentChannel() {
        if (streamRecorder.isRecording()) {
            streamRecorder.stopRecording()
            showToast("正在停止录像并保存文件…")
            return
        }
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
        startRecordingChannel(ch)
    }

    private fun startRecordingChannel(channel: Channel, plannedEndAtMs: Long = 0L): Boolean {
        val activeStream = dualEngine.getActivePlayableStreamForRecording()
            ?: channel.sources.firstOrNull()
            ?: run {
                showToast("当前频道无可录制线路")
                return false
            }
        val (curProg, _) = repository.getCurrentAndNextProgram(channel)
        val ok = streamRecorder.startRecording(
            channel = channel,
            activePlayableSource = activeStream,
            programTitle = curProg?.title.orEmpty(),
            plannedEndAtMs = plannedEndAtMs
        )
        showToast(if (ok) "已开始后台录制：${channel.name}" else "录像启动失败，请检查存储空间")
        return ok
    }

    private fun playRecordingItem(item: RecordingItem) {
        val targetPath = item.exportedMp4Uri.takeIf { it.isNotBlank() } ?: item.filePathOrUri
        val uri = dvrStorageManager.toPlayableUri(targetPath)
        if (uri == null || item.status == RecordingStatus.FAILED) {
            showToast("录像文件不可用")
            return
        }
        lastLiveChannelIdBeforePlayback = dualEngine.getCurrentChannel()?.id
        isRecordingPlaybackActive = true
        dualEngine.playLocalRecording(listOf(uri), if (targetPath.endsWith(".mp4", true)) "video/mp4" else "video/mp2t")
        _uiState.update { it.copy(overlay = OverlayMode.None, isHudVisible = true) }
        showToast("正在回放：${item.channelName}")
    }

    private fun refreshDvrState() {
        if (!::dvrStorageManager.isInitialized) return
        val locs = dvrStorageManager.listStorageLocations()
        val sel = dvrStorageManager.getSelectedStorage()
        val settings = dvrStorageManager.getSettings()
        _uiState.update {
            it.copy(
                storageLocations = locs,
                selectedStorageId = sel.id,
                dvrSettings = settings,
                dvrFilter = activeDvrFilter,
                recordings = latestRecordingsList,
                remuxProgressMap = latestRemuxProgress
            )
        }
    }

    private fun ensureLocalWebServerStarted() {
        if (localWebServer != null) return
        lifecycleScope.launch(Dispatchers.IO) {
            val server = runCatching {
                LocalWebServer.startAvailable(
                    context = applicationContext,
                    repository = repository,
                    remoteListener = remoteControlListener,
                    preferredPort = LocalWebServer.DEFAULT_PORT
                )
            }.getOrNull()
            if (server != null) {
                localWebServer = server
                val ip = NetworkUtils.getLocalIpv4Address(applicationContext) ?: "127.0.0.1"
                val url = "http://$ip:${server.listeningPort}"
                lastLanServerUrl = url
                val qr = runCatching { NetworkUtils.generateQrCodeBitmap(url, 640) }.getOrNull()
                lastQrBitmap = qr
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        _uiState.update {
                            it.copy(
                                remoteUrl = url,
                                qrBitmap = qr,
                                remoteClientCount = lastActiveWebClients
                            )
                        }
                    }
                }
            }
        }
    }

    private fun stopLocalWebServer() {
        runCatching { localWebServer?.stop() }
        localWebServer = null
    }

    private fun enterPictureInPictureSafe() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            showToast("当前系统不支持画中画")
            return
        }
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .apply {
                val r = Rect()
                if (playerView.getGlobalVisibleRect(r)) setSourceRectHint(r)
            }
            .build()
        runCatching { enterPictureInPictureMode(params) }
    }

    private fun isCurrentlyInPip(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode

    private fun isTvDevice(): Boolean {
        val uiMode = getSystemService(UiModeManager::class.java)?.currentModeType
        return uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    private fun isYouTubeLoginRestriction(reason: String, channel: Channel): Boolean {
        val lower = reason.lowercase(Locale.US)
        val isYt = channel.sources.any { it.url.contains("youtube.com", true) || it.url.contains("youtu.be", true) }
        return isYt && (lower.contains("sign in") || lower.contains("bot") || lower.contains("age") || lower.contains("login"))
    }

    private fun maybeShowYouTubeUnlockDialog(channel: Channel) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastYoutubeAuthPromptMs < 60_000L) return
        lastYoutubeAuthPromptMs = now
        showDialog(
            TiviDialogState(
                title = "需要 YouTube 验证",
                message = "「${channel.name}」触发了 YouTube 访问限制，可打开内嵌登录页完成后自动恢复播放。",
                primaryLabel = "去验证",
                onPrimary = { dualEngine.openYouTubeLoginMode() }
            )
        )
    }

    private fun loadRecentChannelIds() {
        val raw = prefs.getString(KEY_RECENT_CHANNEL_IDS, "").orEmpty()
        recentChannelIds.clear()
        if (raw.isNotBlank()) {
            raw.split(',').filter { it.isNotBlank() }.take(MAX_RECENT_CHANNELS).forEach {
                recentChannelIds += it
            }
        }
    }

    private fun recordRecentChannel(id: String) {
        recentChannelIds.remove(id)
        recentChannelIds.add(0, id)
        while (recentChannelIds.size > MAX_RECENT_CHANNELS) {
            recentChannelIds.removeAt(recentChannelIds.lastIndex)
        }
        prefs.edit().putString(KEY_RECENT_CHANNEL_IDS, recentChannelIds.joinToString(",")).apply()
    }

    private fun computeEpgProgress(startMs: Long?, endMs: Long?): Int {
        if (startMs == null || endMs == null || endMs <= startMs) return 0
        val now = System.currentTimeMillis()
        if (now <= startMs) return 0
        if (now >= endMs) return 100
        return (((now - startMs).toDouble() / (endMs - startMs).toDouble()) * 100.0).toInt().coerceIn(0, 100)
    }

    private fun enableImmersiveMode() {
        runCatching {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val decor = window.decorView
            val controller = WindowInsetsControllerCompat(window, decor)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun extractSafFolderLabel(treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull().orEmpty()
        val tail = docId.substringAfterLast(':').substringAfterLast('/').trim()
        return tail.ifBlank { "外接存储目录" }
    }

    companion object {
        internal const val GROUP_ALL = "全部频道"
        internal const val GROUP_FAVORITES = "⭐ 我的收藏"
        internal const val GROUP_RECENTS = "🕒 最近观看"
        internal const val GROUP_YOUTUBE = "YouTube"
        private const val UI_PREFS_NAME = "tiviauto_ui_prefs"
        private const val KEY_RECENT_CHANNEL_IDS = "recent_channel_ids"
        private const val KEY_DRAWER_CARD_MODE = "drawer_card_mode"
        private const val MAX_RECENT_CHANNELS = 15
        private const val ENTRY_SYNC_DEBOUNCE_MS = 30_000L
        private const val MAX_IMPORT_FILE_BYTES = 5 * 1024 * 1024

        internal fun resolveDrawerReturnGroupName(
            channel: Channel,
            lastSelectedGroup: String?,
            availableGroupNames: List<String>,
            favoriteIds: Set<String>,
            recentIds: List<String>,
            preferAllGroup: Boolean = false
        ): String {
            if (preferAllGroup && GROUP_ALL in availableGroupNames) return GROUP_ALL
            val last = lastSelectedGroup?.takeIf { it.isNotBlank() && it in availableGroupNames }
            if (last != null && last != GROUP_ALL) {
                val belongsToLast = when (last) {
                    GROUP_FAVORITES -> channel.id in favoriteIds
                    GROUP_RECENTS -> channel.id in recentIds
                    else -> channel.group == last
                }
                if (belongsToLast) return last
            }
            if (channel.group in availableGroupNames) return channel.group
            return availableGroupNames.firstOrNull { it == GROUP_ALL } ?: availableGroupNames.firstOrNull().orEmpty()
        }
    }
}
