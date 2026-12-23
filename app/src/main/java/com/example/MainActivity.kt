package com.example

import android.app.PictureInPictureParams
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.Rational
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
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
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchMoved = false
    private var touchStartedInQuickBar = false
    private var longPressTriggered = false
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }

    private val channelSwitchRunnable = Runnable {
        isSwitchPending = false
        if (previewChannelIndex in allChannels.indices) playChannelAtIndex(previewChannelIndex)
    }

    private val hideOsdRunnable = Runnable {
        binding.osdContainer.animate().alpha(0f).setDuration(250L).withEndAction {
            binding.osdContainer.visibility = View.GONE
            binding.tvOsdCurrentProgram.visibility = View.GONE
            binding.pbOsdProgramProgress.visibility = View.GONE
            binding.tvOsdNextProgram.visibility = View.GONE
            binding.tvOsdNotice.visibility = View.GONE
        }.start()
        binding.topRightQuickBar.animate().alpha(0f).setDuration(250L).withEndAction {
            binding.topRightQuickBar.visibility = View.GONE
        }.start()
    }

    private val numericCommitRunnable = Runnable {
        val number = numericBuffer.toString().toIntOrNull()
        numericBuffer.clear()
        binding.numericJumpCard.visibility = View.GONE
        if (number != null && number in 1..allChannels.size) playChannelAtIndex(number - 1)
        else if (number != null) showToast("未找到台号 $number")
    }

    private val longPressRunnable = Runnable {
        if (!touchMoved && !isDrawerVisible() && !isManageDialogVisible() && !isNativeImportVisible() && !dualEngine.webController.isRawMode && !isCurrentlyInPip()) {
            longPressTriggered = true
            openManageDialog()
        }
    }

    private val dualEngineListener = object : DualEngineManager.Listener {
        override fun onEngineChanged(channel: Channel, sourceIndex: Int, engineType: EngineType) {
            if (!isCurrentlyInPip()) {
                showLoadingCurtain(channel, sourceIndex, engineType)
                val idx = allChannels.indexOfFirst { it.id == channel.id }.takeIf { it >= 0 } ?: currentChannelIndex
                showOsd(channel, idx, sourceIndex, engineType)
            }
        }

        override fun onLoadingChanged(isLoading: Boolean) {
            binding.curtainSpinner.visibility = if (isLoading && !isCurrentlyInPip()) View.VISIBLE else View.GONE
        }

        override fun onFirstFrameRendered(channel: Channel, sourceIndex: Int) = fadeOutLoadingCurtain()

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
    }

    override fun onDestroy() {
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
        if (isCurrentlyInPip() || isNativeImportVisible() || isManageDialogVisible() || dualEngine.webController.isRawMode) return super.dispatchTouchEvent(ev)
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
            touchStartedInQuickBar = isTouchInsideQuickBar(ev.rawX.toInt(), ev.rawY.toInt())
        }
        if (touchStartedInQuickBar) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                touchStartedInQuickBar = false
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
                mainHandler.postDelayed(longPressRunnable, 600L)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(ev.rawX - touchDownX) > touchSlop || abs(ev.rawY - touchDownY) > touchSlop) {
                    touchMoved = true
                    mainHandler.removeCallbacks(longPressRunnable)
                }
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (longPressTriggered) return true
                val dx = ev.rawX - touchDownX
                val dy = ev.rawY - touchDownY
                val th = dpToPx(56f)
                if (dx >= th && abs(dx) > abs(dy) * 1.2f) {
                    openDrawerAtCurrentChannel()
                    return true
                }
                if (abs(dy) >= th && abs(dy) > abs(dx) * 1.2f) {
                    stepChannelImmediate(if (dy < 0) 1 else -1)
                    return true
                }
                if (!touchMoved) {
                    openDrawerAtCurrentChannel()
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> mainHandler.removeCallbacks(longPressRunnable)
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun isTouchInsideQuickBar(rawX: Int, rawY: Int): Boolean {
        if (binding.topRightQuickBar.visibility != View.VISIBLE) return false
        val rect = Rect()
        return binding.topRightQuickBar.getGlobalVisibleRect(rect) && rect.contains(rawX, rawY)
    }

    private fun setupDrawerRecyclerViews() {
        groupAdapter = GroupAdapter { _, group -> populateChannelsForGroup(group.name) }
        channelAdapter = ChannelAdapter(
            onChannelClicked = { item ->
                closeDrawer()
                val idx = item.globalNumber - 1
                if (idx in allChannels.indices) playChannelAtIndex(idx)
            },
            onItemLongClick = { item ->
                val prevPos = channelAdapter.indexOfChannelId(item.channel.id).coerceAtLeast(0)
                lifecycleScope.launch {
                    val isFav = repository.toggleFavoriteChannel(item.channel.id)
                    showToast(if (isFav) "已加入 $GROUP_FAVORITES" else "已取消收藏")
                    refreshDrawerState(preserveChannelPos = prevPos)
                }
            }
        )
        binding.rvGroups.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = groupAdapter
        }
        binding.rvChannels.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = channelAdapter
        }
        binding.btnDrawerManage.setOnClickListener {
            closeDrawer()
            openManageDialog()
        }
    }

    private fun setupQuickBarButtons() {
        binding.btnQuickRatio.setOnClickListener {
            cycleResizeModeAndNotify()
            resetOsdTimeout()
        }
        binding.btnQuickDecoder.setOnClickListener {
            toggleDecoderModeAndNotify()
            resetOsdTimeout()
        }
        binding.btnQuickSource.setOnClickListener {
            switchToNextSource()
        }
        binding.btnQuickPip.setOnClickListener {
            enterPictureInPictureSafe()
        }
        binding.btnQuickManage.setOnClickListener {
            hideOsdImmediate()
            openManageDialog()
        }
    }

    private fun setupManageDialogButtons() {
        binding.manageDialogOverlay.setOnClickListener { closeManageDialog() }
        binding.manageDialogCard.setOnClickListener { /* Consume taps inside card so overlay does not dismiss */ }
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
                    binding.tvManageHint.text = if (res.success) {
                        "同步完成：订阅 ${res.subscriptionChannelCount} 频道，总计 ${res.totalChannelCount} 频道"
                    } else {
                        "同步失败：${res.errorMessage ?: "请检查网络"}"
                    }
                }
            }
        }
        binding.btnOpenNativeImport.setOnClickListener {
            closeManageDialog()
            openNativeImportDialog()
        }
        binding.btnResetDefaults.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                repository.resetToDefaults()
                mainHandler.post {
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
        if (isDrawerVisible()) closeDrawer()
        binding.nativeImportOverlay.visibility = View.VISIBLE
        binding.nativeImportOverlay.bringToFront()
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
        binding.nativeImportOverlay.visibility = View.GONE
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
                    isNativeImportVisible() -> closeNativeImportDialog()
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
        dualEngine.playChannel(ch, 0)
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
        mainHandler.postDelayed(channelSwitchRunnable, 300L)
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
        hideOsdImmediate()
        closeDrawer()
        closeManageDialog()
        closeNativeImportDialog()
        numericBuffer.clear()
        mainHandler.removeCallbacks(numericCommitRunnable)
        binding.numericJumpCard.visibility = View.GONE
        binding.rawModeBadge.visibility = View.GONE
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
        binding.numericJumpCard.visibility = View.VISIBLE
        binding.tvNumericInput.text = numericBuffer.toString()
        binding.tvNumericPreview.text = if (num != null && num in 1..allChannels.size) allChannels[num - 1].name else "无此台号"
        mainHandler.removeCallbacks(numericCommitRunnable)
        mainHandler.postDelayed(numericCommitRunnable, 1500L)
    }

    private fun openDrawerAtCurrentChannel() {
        if (isCurrentlyInPip()) return
        if (allChannels.isEmpty()) return showToast("频道列表为空")
        val cur = allChannels.getOrNull(currentChannelIndex) ?: allChannels.first()
        val favIds = repository.getFavoriteChannelIdsSnapshot()
        groupEntries = buildGroupEntries(allChannels, favIds)
        val gIdx = groupEntries.indexOfFirst { it.name == cur.group }.coerceAtLeast(0)
        groupAdapter.submitList(groupEntries, gIdx)
        populateChannelsForGroup(groupEntries.getOrNull(gIdx)?.name.orEmpty(), favIds)
        binding.drawerPanel.layoutParams.width = minOf(dpToPx(480f).toInt(), (resources.displayMetrics.widthPixels * 0.82f).toInt())
        binding.overlaySafeAreaContainer.bringToFront()
        binding.drawerPanel.visibility = View.VISIBLE
        binding.drawerPanel.bringToFront()
        binding.rvGroups.scrollToPosition(gIdx)
        val cPos = channelAdapter.indexOfChannelId(cur.id).coerceAtLeast(0)
        binding.rvChannels.scrollToPosition(cPos)
        binding.rvChannels.post {
            binding.rvChannels.findViewHolderForAdapterPosition(cPos)?.itemView?.requestFocus()
                ?: binding.rvChannels.requestFocus()
        }
    }

    private fun closeDrawer() {
        binding.drawerPanel.visibility = View.GONE
    }

    private fun buildGroupEntries(channels: List<Channel>, favoriteIds: Set<String>): List<GroupEntry> {
        val grouped = channels.groupBy { it.group }.map { GroupEntry(it.key, it.value.size) }
        val favCount = channels.count { it.id in favoriteIds }
        return if (favCount > 0) listOf(GroupEntry(GROUP_FAVORITES, favCount)) + grouped else grouped
    }

    private fun refreshDrawerState(preserveChannelPos: Int? = null) {
        val favIds = repository.getFavoriteChannelIdsSnapshot()
        val prevGroupName = groupEntries.getOrNull(groupAdapter.selectedPosition)?.name
        groupEntries = buildGroupEntries(allChannels, favIds)
        if (!isDrawerVisible()) return

        val targetIdx = prevGroupName?.let { name -> groupEntries.indexOfFirst { it.name == name }.takeIf { it >= 0 } } ?: 0
        groupAdapter.submitList(groupEntries, targetIdx)
        populateChannelsForGroup(groupEntries.getOrNull(targetIdx)?.name.orEmpty(), favIds)

        if (preserveChannelPos != null && channelAdapter.itemCount > 0) {
            val safePos = preserveChannelPos.coerceIn(0, channelAdapter.itemCount - 1)
            binding.rvChannels.scrollToPosition(safePos)
            binding.rvChannels.post {
                binding.rvChannels.findViewHolderForAdapterPosition(safePos)?.itemView?.requestFocus()
                    ?: binding.rvChannels.requestFocus()
            }
        }
    }

    private fun populateChannelsForGroup(
        groupName: String,
        favoriteIds: Set<String> = repository.getFavoriteChannelIdsSnapshot()
    ) {
        val list = allChannels.mapIndexedNotNull { idx, ch ->
            val matched = if (groupName == GROUP_FAVORITES) ch.id in favoriteIds else ch.group == groupName
            if (matched) ChannelDisplayItem(idx + 1, ch) else null
        }
        val activeId = dualEngine.getCurrentChannel()?.id ?: allChannels.getOrNull(currentChannelIndex)?.id.orEmpty()
        channelAdapter.submitList(list, activeId, favoriteIds)
    }

    private fun openManageDialog() {
        if (isCurrentlyInPip()) return
        binding.manageDialogOverlay.visibility = View.VISIBLE
        binding.manageDialogOverlay.bringToFront()
        updateRawModeUi()
        updateManagePlaybackUi()
        startLocalWebServer()
        binding.manageDialogCard.postDelayed({
            if (isManageDialogVisible()) binding.btnToggleRawMode.requestFocus()
        }, 50L)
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
    }

    private fun closeManageDialog() {
        binding.manageDialogOverlay.visibility = View.GONE
        stopLocalWebServer()
    }

    private fun startLocalWebServer() {
        if (localWebServer != null) return
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { LocalWebServer.startAvailable(applicationContext, repository, remoteControlListener, LocalWebServer.DEFAULT_PORT) }
                .onSuccess { server ->
                    val url = NetworkUtils.buildLanServerUrl(applicationContext, server.boundPort)
                    val qr = NetworkUtils.generateQrCodeBitmap(url, 512)
                    mainHandler.post {
                        if (!isManageDialogVisible()) {
                            server.stop()
                            return@post
                        }
                        localWebServer = server
                        binding.tvServerUrl.text = url
                        binding.ivQrCode.setImageBitmap(qr)
                    }
                }.onFailure {
                    mainHandler.post { binding.tvServerUrl.text = "服务启动失败: ${it.message}" }
                }
        }
    }

    private fun stopLocalWebServer() {
        val s = localWebServer ?: return
        localWebServer = null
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
        binding.tvCurtainLogo.text = ChannelAdapter.buildLogoMonogram(channel.name)
        binding.tvCurtainChannelName.text = channel.name
        val total = channel.sources.size.coerceAtLeast(1)
        val idx = sourceIndex.coerceIn(0, total - 1)
        binding.tvCurtainSourceInfo.text = "${channel.sources.getOrNull(idx)?.label ?: "线路${idx + 1}"} (${idx + 1}/$total) · ${engineType.name}"
        binding.curtainSpinner.visibility = View.VISIBLE
    }

    private fun fadeOutLoadingCurtain() {
        val gen = curtainGeneration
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
            binding.overlayLoadingCurtain.animate().alpha(0f).setDuration(140L).withEndAction {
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

    private fun showOsd(channel: Channel, globalIndex: Int, sourceIndex: Int, engineType: EngineType, notice: String? = null) {
        if (isCurrentlyInPip()) return
        val total = channel.sources.size.coerceAtLeast(1)
        val idx = sourceIndex.coerceIn(0, total - 1)
        binding.tvOsdNumber.text = String.format(Locale.US, "%03d", globalIndex + 1)
        binding.tvOsdLogo.text = ChannelAdapter.buildLogoMonogram(channel.name)
        binding.tvOsdChannelName.text = channel.name
        binding.tvOsdGroup.text = channel.group
        binding.tvOsdSourceBadge.text = "线路 ${idx + 1}/$total · ${engineType.name}"

        val (currentProgram, nextProgram) = repository.getCurrentAndNextProgram(channel)
        if (currentProgram != null) {
            binding.tvOsdCurrentProgram.text = "正在播出：${currentProgram.title}"
            binding.tvOsdCurrentProgram.visibility = View.VISIBLE
            val duration = currentProgram.endMs - currentProgram.startMs
            val progress = if (duration > 0L) {
                (((System.currentTimeMillis() - currentProgram.startMs) * 100L) / duration).toInt().coerceIn(0, 100)
            } else 0
            binding.pbOsdProgramProgress.progress = progress
            binding.pbOsdProgramProgress.visibility = View.VISIBLE
        } else {
            binding.tvOsdCurrentProgram.visibility = View.GONE
            binding.pbOsdProgramProgress.visibility = View.GONE
        }
        if (nextProgram != null) {
            binding.tvOsdNextProgram.text = "接下来：${nextProgram.title}"
            binding.tvOsdNextProgram.visibility = View.VISIBLE
        } else {
            binding.tvOsdNextProgram.visibility = View.GONE
        }

        binding.tvOsdNotice.apply {
            text = notice.orEmpty()
            visibility = if (!notice.isNullOrBlank()) View.VISIBLE else View.GONE
        }
        fadeInView(binding.osdContainer)
        if (binding.numericJumpCard.visibility != View.VISIBLE) {
            fadeInView(binding.topRightQuickBar)
            binding.topRightQuickBar.bringToFront()
        }
        resetOsdTimeout()
    }

    private fun fadeInView(view: View) {
        view.animate().cancel()
        if (view.visibility != View.VISIBLE) {
            view.alpha = 0f
            view.visibility = View.VISIBLE
        }
        view.animate().alpha(1f).setDuration(180L).start()
    }

    private fun resetOsdTimeout() {
        mainHandler.removeCallbacks(hideOsdRunnable)
        mainHandler.postDelayed(hideOsdRunnable, 3000L)
    }

    private fun hideOsdImmediate() {
        mainHandler.removeCallbacks(hideOsdRunnable)
        binding.osdContainer.animate().cancel()
        binding.osdContainer.visibility = View.GONE
        binding.tvOsdCurrentProgram.visibility = View.GONE
        binding.pbOsdProgramProgress.visibility = View.GONE
        binding.tvOsdNextProgram.visibility = View.GONE
        binding.tvOsdNotice.visibility = View.GONE
        binding.topRightQuickBar.animate().cancel()
        binding.topRightQuickBar.visibility = View.GONE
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
    private fun isNativeImportVisible() = binding.nativeImportOverlay.visibility == View.VISIBLE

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
        val pad = dpToPx(28f).toInt()
        val dialogPad = dpToPx(16f).toInt()
        val importPad = dpToPx(8f).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.overlaySafeAreaContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val safeBottom = maxOf(pad, bars.bottom)
            v.setPadding(maxOf(pad, bars.left), maxOf(pad, bars.top), maxOf(pad, bars.right), safeBottom)
            binding.manageDialogOverlay.setPadding(maxOf(dialogPad, bars.left), maxOf(dialogPad, bars.top), maxOf(dialogPad, bars.right), maxOf(dialogPad, bars.bottom))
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
        private const val GROUP_FAVORITES = "⭐ 我的收藏"
        private const val AUTO_SYNC_CHECK_INTERVAL_MS = 30 * 60_000L
        private const val ENTRY_SYNC_DEBOUNCE_MS = 30_000L
        private const val MAX_IMPORT_FILE_BYTES = 5 * 1024 * 1024
        private const val MAX_PREVIEW_CHARS = 50_000
    }
}
