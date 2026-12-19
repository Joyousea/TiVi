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
            binding.tvCurtainSourceInfo.text = "播放失败：$reason"
            mainHandler.postDelayed({ fadeOutLoadingCurtain() }, 1800L)
            val globalIdx = allChannels.indexOfFirst { it.id == channel.id }
                .takeIf { it >= 0 } ?: currentChannelIndex
            showOsd(
                channel = channel,
                globalIndex = globalIdx,
                sourceIndex = dualEngine.getCurrentSourceIndex(),
                engineType = dualEngine.getCurrentEngineType(),
                notice = "线路全部异常：$reason"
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

        enableImmersiveMode()
        applyOverscanAndEdgeToEdgePadding()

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
                else -> return super.dispatchKeyEvent(event)
            }
        }

        // Layer 3: Raw Web Mode Active
        if (dualEngine.webController.isRawMode) {
            return when (keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    if (isDown) exitRawMode()
                    true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (isDown) openManageDialog()
                    true
                }
                else -> super.dispatchKeyEvent(event)
            }
        }

        // Layer 4: Normal Fullscreen Playback State
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (isDown) stepChannelDebounced(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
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
                    if (now - lastLeftTapMs <= DOUBLE_TAP_WINDOW_MS) {
                        lastLeftTapMs = 0L
                        toggleRawMode()
                    } else {
                        lastLeftTapMs = now
                    }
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
                if (isDown) appendNumericDigit(keyCode - KeyEvent.KEYCODE_0)
                return true
            }
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> {
                if (isDown) appendNumericDigit(keyCode - KeyEvent.KEYCODE_NUMPAD_0)
                return true
            }
        }

        if (isUp && isHandledFullscreenKey(keyCode)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isManageDialogVisible() || dualEngine.webController.isRawMode) {
            return super.dispatchTouchEvent(ev)
        }

        if (isDrawerVisible()) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                val drawerRect = Rect()
                binding.drawerPanel.getGlobalVisibleRect(drawerRect)
                if (!drawerRect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    closeDrawer()
                    return true
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = ev.rawX
                touchDownY = ev.rawY
                touchMoved = false
                longPressTriggered = false
                mainHandler.removeCallbacks(longPressRunnable)
                mainHandler.postDelayed(longPressRunnable, LONG_PRESS_THRESHOLD_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - touchDownX
                val dy = ev.rawY - touchDownY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    touchMoved = true
                    mainHandler.removeCallbacks(longPressRunnable)
                }
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (longPressTriggered) {
                    return true
                }
                val dx = ev.rawX - touchDownX
                val dy = ev.rawY - touchDownY
                val edgeThresholdPx = dpToPx(72f)
                val swipeThresholdPx = dpToPx(64f)

                if (touchDownX <= edgeThresholdPx && dx >= swipeThresholdPx && abs(dx) > abs(dy) * 1.2f) {
                    openDrawerAtCurrentChannel()
                    return true
                }
                if (!touchMoved) {
                    showCurrentOsd()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(longPressRunnable)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun setupDrawerRecyclerViews() {
        groupAdapter = GroupAdapter { _, group ->
            populateChannelsForGroup(group.name)
        }
        channelAdapter = ChannelAdapter { item ->
            val globalIdx = item.globalNumber - 1
            closeDrawer()
            if (globalIdx in allChannels.indices) {
                playChannelAtIndex(globalIdx)
            }
        }

        binding.rvGroups.layoutManager = LinearLayoutManager(this)
        binding.rvGroups.adapter = groupAdapter

        binding.rvChannels.layoutManager = LinearLayoutManager(this)
        binding.rvChannels.adapter = channelAdapter

        binding.btnDrawerManage.setOnClickListener {
            closeDrawer()
            openManageDialog()
        }
    }

    private fun setupManageDialogButtons() {
        binding.btnToggleRawMode.setOnClickListener {
            toggleRawMode()
            updateRawModeUi()
        }

        binding.btnSyncNow.setOnClickListener {
            binding.tvManageHint.text = "正在同步远程 M3U 订阅..."
            lifecycleScope.launch(Dispatchers.IO) {
                val result = repository.syncSubscriptions()
                mainHandler.post {
                    binding.tvManageHint.text = if (result.success) {
                        "同步完成：订阅 ${result.subscriptionChannelCount} 频道，总计 ${result.totalChannelCount} 频道"
                    } else {
                        "同步失败：${result.errorMessage ?: "请检查网络"}"
                    }
                }
            }
        }

        binding.btnResetDefaults.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                repository.resetToDefaults()
                mainHandler.post {
                    binding.tvManageHint.text = "已恢复默认内置流媒体与网页频道"
                    showToast("已恢复默认源")
                }
            }
        }

        binding.btnCloseManage.setOnClickListener {
            closeManageDialog()
        }
    }

    private fun setupBackGestureHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isManageDialogVisible() -> closeManageDialog()
                    isDrawerVisible() -> closeDrawer()
                    dualEngine.webController.isRawMode -> exitRawMode()
                    else -> handleDoubleBackExit()
                }
            }
        })
    }

    private fun observeChannels() {
        lifecycleScope.launch {
            repository.initialize()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.channels.collect { channels ->
                    allChannels = channels
                    groupEntries = channels
                        .groupBy { it.group }
                        .map { (groupName, list) -> GroupEntry(groupName, list.size) }

                    if (isDrawerVisible()) {
                        val currentGroupName = groupEntries.getOrNull(groupAdapter.selectedPosition)?.name
                            ?: groupEntries.firstOrNull()?.name.orEmpty()
                        val targetIdx = groupEntries.indexOfFirst { it.name == currentGroupName }
                            .coerceAtLeast(0)
                        groupAdapter.submitList(groupEntries, targetIdx)
                        populateChannelsForGroup(groupEntries.getOrNull(targetIdx)?.name.orEmpty())
                    }

                    if (!hasRestoredInitialChannel && channels.isNotEmpty()) {
                        hasRestoredInitialChannel = true
                        val lastId = repository.getConfigSnapshot().lastChannelId
                        val startIndex = channels.indexOfFirst { it.id == lastId }
                            .takeIf { it >= 0 } ?: 0
                        playChannelAtIndex(startIndex)

                        if (!hasTriggeredStartupSync) {
                            hasTriggeredStartupSync = true
                            lifecycleScope.launch(Dispatchers.IO) {
                                repository.syncSubscriptions()
                            }
                        }
                    } else if (channels.isNotEmpty()) {
                        val activeId = dualEngine.getCurrentChannel()?.id.orEmpty()
                        val updatedIdx = channels.indexOfFirst { it.id == activeId }
                        if (updatedIdx >= 0) {
                            currentChannelIndex = updatedIdx
                        }
                    }
                }
            }
        }
    }

    private fun playChannelAtIndex(index: Int) {
        if (allChannels.isEmpty()) return
        val safeIdx = index.coerceIn(0, allChannels.lastIndex)
        currentChannelIndex = safeIdx
        previewChannelIndex = safeIdx
        isSwitchPending = false

        val channel = allChannels[safeIdx]
        dualEngine.playChannel(channel, preferredSourceIndex = 0)
        updateRawModeUi()

        lifecycleScope.launch(Dispatchers.IO) {
            repository.updateLastChannelId(channel.id)
        }
    }

    private fun stepChannelDebounced(delta: Int) {
        if (allChannels.isEmpty()) return
        val baseIndex = if (isSwitchPending) previewChannelIndex else currentChannelIndex
        val nextIndex = (baseIndex + delta + allChannels.size) % allChannels.size
        previewChannelIndex = nextIndex
        isSwitchPending = true

        val previewChannel = allChannels[nextIndex]
        val previewEngine = previewChannel.sources.firstOrNull()?.engine ?: EngineType.AUTO
        showOsd(previewChannel, nextIndex, sourceIndex = 0, engineType = previewEngine)

        mainHandler.removeCallbacks(channelSwitchRunnable)
        mainHandler.postDelayed(channelSwitchRunnable, CHANNEL_SWITCH_DEBOUNCE_MS)
    }

    private fun stepChannelImmediate(delta: Int) {
        if (allChannels.isEmpty()) return
        mainHandler.removeCallbacks(channelSwitchRunnable)
        val nextIndex = (currentChannelIndex + delta + allChannels.size) % allChannels.size
        playChannelAtIndex(nextIndex)
    }

    private fun switchToNextSource() {
        val channel = dualEngine.getCurrentChannel() ?: return
        if (channel.sources.size <= 1) {
            showToast("当前频道仅有一条线路")
            showCurrentOsd()
            return
        }
        val nextSourceIdx = (dualEngine.getCurrentSourceIndex() + 1) % channel.sources.size
        dualEngine.switchSource(nextSourceIdx)
    }

    private fun appendNumericDigit(digit: Int) {
        if (numericBuffer.length >= 4) {
            numericBuffer.clear()
        }
        numericBuffer.append(digit)
        val number = numericBuffer.toString().toIntOrNull()
        val matched = if (number != null && number in 1..allChannels.size) {
            allChannels[number - 1].name
        } else {
            "无此台号"
        }

        binding.numericJumpCard.visibility = View.VISIBLE
        binding.tvNumericInput.text = numericBuffer.toString()
        binding.tvNumericPreview.text = matched

        mainHandler.removeCallbacks(numericCommitRunnable)
        mainHandler.postDelayed(numericCommitRunnable, NUMERIC_INPUT_DEBOUNCE_MS)
    }

    private fun openDrawerAtCurrentChannel() {
        if (allChannels.isEmpty()) return
        val current = allChannels.getOrNull(currentChannelIndex) ?: allChannels.first()
        val groupIdx = groupEntries.indexOfFirst { it.name == current.group }.coerceAtLeast(0)
        val selectedGroupName = groupEntries.getOrNull(groupIdx)?.name.orEmpty()

        groupAdapter.submitList(groupEntries, groupIdx)
        populateChannelsForGroup(selectedGroupName)

        binding.drawerPanel.visibility = View.VISIBLE
        binding.rvGroups.scrollToPosition(groupIdx)

        val chPosInGroup = channelAdapter.indexOfChannelId(current.id).coerceAtLeast(0)
        binding.rvChannels.scrollToPosition(chPosInGroup)
        binding.rvChannels.post {
            val vh = binding.rvChannels.findViewHolderForAdapterPosition(chPosInGroup)
            if (vh != null) {
                vh.itemView.requestFocus()
            } else {
                binding.rvChannels.requestFocus()
            }
        }
    }

    private fun closeDrawer() {
        binding.drawerPanel.visibility = View.GONE
    }

    private fun populateChannelsForGroup(groupName: String) {
        val filtered = allChannels.mapIndexedNotNull { globalIdx, ch ->
            if (ch.group == groupName) {
                ChannelDisplayItem(globalNumber = globalIdx + 1, channel = ch)
            } else {
                null
            }
        }
        val activeId = dualEngine.getCurrentChannel()?.id
            ?: allChannels.getOrNull(currentChannelIndex)?.id.orEmpty()
        channelAdapter.submitList(filtered, activeId)
    }

    private fun openManageDialog() {
        binding.manageDialogOverlay.visibility = View.VISIBLE
        updateRawModeUi()
        startLocalWebServer()
        binding.btnCloseManage.post {
            binding.btnToggleRawMode.requestFocus()
        }
    }

    private fun closeManageDialog() {
        binding.manageDialogOverlay.visibility = View.GONE
        stopLocalWebServer()
    }

    private fun startLocalWebServer() {
        if (localWebServer != null) return
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                LocalWebServer.startAvailable(
                    context = applicationContext,
                    repository = repository,
                    remoteListener = remoteControlListener,
                    preferredPort = LocalWebServer.DEFAULT_PORT
                )
            }.onSuccess { server ->
                val url = NetworkUtils.buildLanServerUrl(applicationContext, server.boundPort)
                val qr = NetworkUtils.generateQrCodeBitmap(url, sizePx = 512)
                mainHandler.post {
                    if (!isManageDialogVisible()) {
                        server.stop()
                        return@post
                    }
                    localWebServer = server
                    binding.tvServerUrl.text = url
                    binding.ivQrCode.setImageBitmap(qr)
                }
            }.onFailure { err ->
                mainHandler.post {
                    binding.tvServerUrl.text = "服务启动失败: ${err.message}"
                }
            }
        }
    }

    private fun stopLocalWebServer() {
        val server = localWebServer ?: return
        localWebServer = null
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { server.stop() }
        }
    }

    private fun toggleRawMode() {
        val target = !dualEngine.webController.isRawMode
        dualEngine.webController.setRawMode(target, reloadCurrent = true)
        updateRawModeUi()
        showToast(if (target) "已开启原始网页模式（可登录交互）" else "已退出原始网页模式")
    }

    private fun exitRawMode() {
        if (!dualEngine.webController.isRawMode) return
        dualEngine.webController.setRawMode(false, reloadCurrent = true)
        updateRawModeUi()
        showToast("已恢复自动全屏模式")
    }

    private fun updateRawModeUi() {
        val raw = dualEngine.webController.isRawMode
        binding.rawModeBadge.visibility = if (raw) View.VISIBLE else View.GONE
        binding.btnToggleRawMode.text = if (raw) "原始网页模式：开" else "原始网页模式：关"
    }

    private fun showLoadingCurtain(channel: Channel, sourceIndex: Int, engineType: EngineType) {
        binding.overlayLoadingCurtain.animate().cancel()
        binding.overlayLoadingCurtain.alpha = 1f
        binding.overlayLoadingCurtain.visibility = View.VISIBLE
        binding.tvCurtainLogo.text = ChannelAdapter.buildLogoMonogram(channel.name)
        binding.tvCurtainChannelName.text = channel.name
        val total = channel.sources.size.coerceAtLeast(1)
        val safeSourceIdx = sourceIndex.coerceIn(0, total - 1)
        val label = channel.sources.getOrNull(safeSourceIdx)?.label ?: "线路${safeSourceIdx + 1}"
        binding.tvCurtainSourceInfo.text = "$label (${safeSourceIdx + 1}/$total) · ${engineType.name}"
        binding.curtainSpinner.visibility = View.VISIBLE
    }

    private fun fadeOutLoadingCurtain() {
        if (binding.overlayLoadingCurtain.visibility != View.VISIBLE) return
        binding.overlayLoadingCurtain.animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction {
                binding.overlayLoadingCurtain.visibility = View.GONE
            }
            .start()
    }

    private fun showCurrentOsd() {
        val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
        val globalIdx = allChannels.indexOfFirst { it.id == ch.id }
            .takeIf { it >= 0 } ?: currentChannelIndex
        showOsd(
            channel = ch,
            globalIndex = globalIdx,
            sourceIndex = dualEngine.getCurrentSourceIndex(),
            engineType = dualEngine.getCurrentEngineType()
        )
    }

    private fun showOsd(
        channel: Channel,
        globalIndex: Int,
        sourceIndex: Int,
        engineType: EngineType,
        notice: String? = null
    ) {
        val total = channel.sources.size.coerceAtLeast(1)
        val safeSourceIdx = sourceIndex.coerceIn(0, total - 1)
        binding.tvOsdNumber.text = String.format(Locale.US, "%03d", globalIndex + 1)
        binding.tvOsdLogo.text = ChannelAdapter.buildLogoMonogram(channel.name)
        binding.tvOsdChannelName.text = channel.name
        binding.tvOsdGroup.text = channel.group
        binding.tvOsdSourceBadge.text = "线路 ${safeSourceIdx + 1}/$total · ${engineType.name}"

        if (!notice.isNullOrBlank()) {
            binding.tvOsdNotice.text = notice
            binding.tvOsdNotice.visibility = View.VISIBLE
        } else {
            binding.tvOsdNotice.visibility = View.GONE
        }

        binding.osdContainer.animate().cancel()
        binding.osdContainer.alpha = 1f
        binding.osdContainer.visibility = View.VISIBLE

        mainHandler.removeCallbacks(hideOsdRunnable)
        mainHandler.postDelayed(hideOsdRunnable, OSD_AUTO_HIDE_MS)
    }

    private fun handleDoubleBackExit() {
        val now = System.currentTimeMillis()
        if (now - lastBackTapMs <= DOUBLE_BACK_EXIT_MS) {
            finish()
        } else {
            lastBackTapMs = now
            showToast("再按一次返回键退出 ${getString(R.string.app_name)}")
        }
    }

    private fun isDrawerVisible(): Boolean = binding.drawerPanel.visibility == View.VISIBLE

    private fun isManageDialogVisible(): Boolean =
        binding.manageDialogOverlay.visibility == View.VISIBLE

    private fun isHandledFullscreenKey(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_CHANNEL_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_SETTINGS,
            KeyEvent.KEYCODE_INFO,
            KeyEvent.KEYCODE_BACK,
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9,
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> true
            else -> false
        }
    }

    private fun applyOverscanAndEdgeToEdgePadding() {
        val overscanPx = dpToPx(28f).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.overlaySafeAreaContainer) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars()
            )
            view.setPadding(
                maxOf(overscanPx, bars.left),
                maxOf(overscanPx, bars.top),
                maxOf(overscanPx, bars.right),
                maxOf(overscanPx, bars.bottom)
            )
            insets
        }
    }

    private fun enableImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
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
