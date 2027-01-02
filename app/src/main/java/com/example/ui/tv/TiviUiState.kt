package com.example.ui.tv

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import com.example.dvr.ActiveRecordingSnapshot
import com.example.dvr.DvrRecordingFilter
import com.example.dvr.DvrSettings
import com.example.dvr.DvrStorageLocation
import com.example.dvr.RecordingItem
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.StreamSource
import com.example.player.NewPipeYouTubeExtractor
import com.example.player.YouTubeStreamResolver

@Immutable
data class GroupEntry(
    val name: String,
    val count: Int
)

@Immutable
data class ChannelDisplayItem(
    val globalNumber: Int,
    val channel: Channel
)

@Immutable
data class SourcePickerEntry(
    val index: Int,
    val source: StreamSource,
    val isActive: Boolean,
    val healthLabel: String = ""
)

@Immutable
sealed class OverlayMode {
    data object None : OverlayMode()
    data object Drawer : OverlayMode()
    data object ControlCenter : OverlayMode()
    data object SourcePicker : OverlayMode()
    data object NativeImport : OverlayMode()
    data object Dvr : OverlayMode()
    data object QrZoom : OverlayMode()
    data object YouTubeHub : OverlayMode()
    data object EpisodePicker : OverlayMode()
}

@Immutable
data class YouTubeHubState(
    val selectedTab: Int = 0, // 0=热门发现, 1=搜索结果, 2=已导入频道
    val searchQuery: String = "",
    val trendingItems: List<NewPipeYouTubeExtractor.YouTubeBrowseItem> = emptyList(),
    val searchResults: List<NewPipeYouTubeExtractor.YouTubeBrowseItem> = emptyList(),
    val importedChannels: List<Channel> = emptyList(),
    val isLoading: Boolean = false,
    val errorText: String = "",
    val activeVideoId: String = ""
)

@Immutable
data class EpisodePickerState(
    val playlistTitle: String = "",
    val sourceUrl: String = "",
    val episodes: List<YouTubeStreamResolver.YouTubeVideoItem> = emptyList(),
    val activeVideoId: String = "",
    val isLoading: Boolean = false,
    val errorText: String = ""
)

@Immutable
data class DialogOption(
    val label: String,
    val destructive: Boolean = false,
    val onSelect: () -> Unit
)

@Immutable
data class TiviDialogState(
    val title: String,
    val message: String = "",
    val options: List<DialogOption> = emptyList(),
    val primaryLabel: String? = null,
    val primaryDestructive: Boolean = false,
    val onPrimary: (() -> Unit)? = null,
    val secondaryLabel: String? = "取消",
    val onSecondary: (() -> Unit)? = null,
    val onDismiss: (() -> Unit)? = null
)

@Immutable
data class ImportSheetState(
    val rawText: String = "",
    val groupName: String = "自导入频道",
    val previewSummary: String = "粘贴 M3U/TXT、单条直播链接或 YouTube 频道/播放列表链接",
    val isBusy: Boolean = false
)

@Immutable
data class TiviUiState(
    val overlay: OverlayMode = OverlayMode.None,
    val isInPip: Boolean = false,
    val isRawMode: Boolean = false,
    val isTouchLocked: Boolean = false,
    val isHudVisible: Boolean = true,
    val isLoading: Boolean = false,
    val loadingStatus: String = "正在连接直播信号…",
    val loadingChannelName: String = "",
    val numericBuffer: String = "",
    val gestureHudText: String = "",
    val toastText: String = "",
    val channelsLoadError: String = "",
    val playbackError: String = "",

    // Now playing & OSD
    val currentChannel: Channel? = null,
    val currentChannelNumber: Int = 0,
    val totalChannels: Int = 0,
    val currentSourceIndex: Int = 0,
    val currentSourceLabel: String = "",
    val currentSourceHealth: String = "",
    val currentEngineType: EngineType = EngineType.EXO,
    val isFavorite: Boolean = false,
    val isPaused: Boolean = false,
    val isMuted: Boolean = false,
    val volumePercent: Int = 60,
    val brightnessPercent: Int = 50,
    val resizeModeLabel: String = "自适应",
    val decoderLabel: String = "硬解优先",
    val webRenderLabel: String = "原生兼容",
    val networkTransportLabel: String = "OkHttp 5 · H2",
    val autoTakeoverEnabled: Boolean = false,
    val youtubeQualityLabel: String = "自动",
    val sleepTimerMinutes: Int = 0,
    val epgCurrentTitle: String = "",
    val epgNextTitle: String = "",
    val epgProgressPercent: Int = 0,
    val osdNotice: String = "",

    // Drawer state
    val groups: List<GroupEntry> = emptyList(),
    val selectedGroupIndex: Int = 0,
    val drawerChannels: List<ChannelDisplayItem> = emptyList(),
    val favoriteChannelIds: Set<String> = emptySet(),
    val searchQuery: String = "",
    val isCardMode: Boolean = true,
    val isCompactDrawer: Boolean = false,

    // Source picker
    val sourceEntries: List<SourcePickerEntry> = emptyList(),

    // LAN Remote QR
    val remoteUrl: String = "",
    val remoteClientCount: Int = 0,
    val qrBitmap: Bitmap? = null,

    // Import & Sync
    val importState: ImportSheetState = ImportSheetState(),
    val subscriptionCount: Int = 0,
    val lastSyncLabel: String = "未同步",
    val hasCrashReport: Boolean = false,

    // DVR
    val activeRecording: ActiveRecordingSnapshot? = null,
    val recordings: List<RecordingItem> = emptyList(),
    val dvrFilter: DvrRecordingFilter = DvrRecordingFilter.ALL,
    val dvrSettings: DvrSettings = DvrSettings(),
    val storageLocations: List<DvrStorageLocation> = emptyList(),
    val selectedStorageId: String = "",
    val remuxProgressMap: Map<String, Int> = emptyMap(),

    // YouTube Hub & Episode Picker
    val youtubeHub: YouTubeHubState = YouTubeHubState(),
    val episodePicker: EpisodePickerState = EpisodePickerState(),
    val isCurrentChannelYouTube: Boolean = false,
    val currentChannelEpisodeCount: Int = 0,

    // Modal dialog
    val dialog: TiviDialogState? = null
)

interface TiviActions {
    fun onShowHud()
    fun onCloseOverlay()
    fun onOpenDrawer()
    fun onOpenSources()
    fun onOpenControlCenter()
    fun onOpenImport()
    fun onOpenDvr()
    fun onOpenQrZoom()
    fun onOpenYouTubeHub()
    fun onOpenEpisodes()
    fun onReload()
    fun onRetryLoadChannels()
    fun onRetryPlayback()
    fun onToggleRawMode()
    fun onTogglePip()
    fun onToggleTouchLock()
    fun onTogglePlayPause()
    fun onToggleMute()
    fun onToggleFavoriteCurrent()
    fun onAdjustVolume(deltaStep: Int)
    fun onSetVolumePercent(percent: Int)
    fun onSetBrightnessPercent(percent: Int)
    fun onCycleResizeMode()
    fun onToggleDecoderMode()
    fun onToggleWebRenderMode()
    fun onToggleAutoTakeover()
    fun onCycleYouTubeQuality()
    fun onSetSleepTimer(minutes: Int)
    fun onSyncSubscriptions()
    fun onSyncEpg()
    fun onRestoreBuiltinSources()
    fun onResetSourceHealth()
    fun onShowCrashReport()
    fun onStepChannel(delta: Int)
    fun onPreviousChannel()

    // Drawer
    fun onSelectGroup(index: Int)
    fun onSearchQueryChanged(query: String)
    fun onToggleCardMode()
    fun onClickChannel(item: ChannelDisplayItem)
    fun onChannelOptions(item: ChannelDisplayItem)

    // Sources
    fun onSelectSource(index: Int)
    fun onDeleteSource(index: Int)

    // Import
    fun onImportTextChanged(text: String)
    fun onImportGroupChanged(group: String)
    fun onPickLocalImportFile()
    fun onConfirmImport()

    // DVR
    fun onToggleRecordCurrent()
    fun onSetDvrFilter(filter: DvrRecordingFilter)
    fun onSelectStorage(location: DvrStorageLocation)
    fun onPickSafFolder()
    fun onCycleDvrFormat()
    fun onCycleDvrQuality()
    fun onCycleDvrReconnect()
    fun onToggleDvrKeepOriginal()
    fun onPlayRecording(item: RecordingItem)
    fun onExportRecordingMp4(item: RecordingItem)
    fun onDeleteRecording(item: RecordingItem)

    // Gestures
    fun onDoubleTapVideo()
    fun onBrightnessDelta(deltaPercent: Int)
    fun onVolumeDelta(deltaPercent: Int)
    fun onGestureEnd()
    fun onPinchZoomChanged(zoomScale: Float)

    // Dialog
    fun onDismissDialog()

    // YouTube Hub & Episodes
    fun onYouTubeTabSelected(tab: Int)
    fun onYouTubeSearchQueryChanged(query: String)
    fun onYouTubeSubmitSearch()
    fun onYouTubeRefreshTrending()
    fun onPlayYouTubeVideo(item: NewPipeYouTubeExtractor.YouTubeBrowseItem)
    fun onSelectImportedYouTubeChannel(channel: Channel)
    fun onSelectEpisode(item: YouTubeStreamResolver.YouTubeVideoItem)
    fun onRefreshEpisodes()

    // EPG preview helper for channel card
    fun getEpgPreview(channel: Channel): Pair<String, Int>?
}
