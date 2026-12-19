    override fun onStart() {
        super.onStart()
        enableImmersiveMode()
        if (hasRestoredInitialChannel && allChannels.isNotEmpty() && dualEngine.getCurrentChannel() == null) {
            playChannelAtIndex(currentChannelIndex)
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
        if (dualEngine.getCurrentEngineType() == EngineType.WEB) dualEngine.webController.setPaused(true)
        else dualEngine.exoController.pause()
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

        if (isManageDialogVisible()) {
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU) {
                if (isDown) closeManageDialog()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        if (isDrawerVisible()) {
            if (code == KeyEvent.KEYCODE_BACK) { if (isDown) closeDrawer(); return true }
            if (code == KeyEvent.KEYCODE_MENU) { if (isDown) { closeDrawer(); openManageDialog() }; return true }
            return super.dispatchKeyEvent(event)
        }

        if (dualEngine.webController.isRawMode) {
            if (code == KeyEvent.KEYCODE_BACK) { if (isDown) exitRawMode(); return true }
            if (code == KeyEvent.KEYCODE_MENU) { if (isDown) openManageDialog(); return true }
            return super.dispatchKeyEvent(event)
        }

        when (code) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { if (isDown) stepChannelDebounced(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { if (isDown) stepChannelDebounced(1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (isDown && event.repeatCount == 0) openDrawerAtCurrentChannel(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (isDown && event.repeatCount == 0) switchToNextSource(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isDown && event.repeatCount == 0) {
                    val now = System.currentTimeMillis()
                    if (now - lastLeftTapMs <= 450L) { lastLeftTapMs = 0L; toggleRawMode() } else lastLeftTapMs = now
                }
                return true
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_INFO -> { if (isDown && event.repeatCount == 0) openManageDialog(); return true }
            KeyEvent.KEYCODE_BACK -> { if (isDown && event.repeatCount == 0) handleDoubleBackExit(); return true }
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> { if (isDown) appendNumericDigit(code - KeyEvent.KEYCODE_0); return true }
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> { if (isDown) appendNumericDigit(code - KeyEvent.KEYCODE_NUMPAD_0); return true }
        }
        return if (event.action == KeyEvent.ACTION_UP && isHandledFullscreenKey(code)) true else super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isManageDialogVisible() || dualEngine.webController.isRawMode) return super.dispatchTouchEvent(ev)
        if (isDrawerVisible()) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                val rect = Rect()
                binding.drawerPanel.getGlobalVisibleRect(rect)
                if (!rect.contains(ev.rawX.toInt(), ev.rawY.toInt())) { closeDrawer(); return true }
            }
            return super.dispatchTouchEvent(ev)
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchDownX = ev.rawX; touchDownY = ev.rawY; touchMoved = false; longPressTriggered = false
                mainHandler.removeCallbacks(longPressRunnable)
                mainHandler.postDelayed(longPressRunnable, 600L)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(ev.rawX - touchDownX) > touchSlop || abs(ev.rawY - touchDownY) > touchSlop) {
                    touchMoved = true; mainHandler.removeCallbacks(longPressRunnable)
                }
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                if (longPressTriggered) return true
                val dx = ev.rawX - touchDownX; val dy = ev.rawY - touchDownY; val threshold = dpToPx(56f)
                if (dx >= threshold && abs(dx) > abs(dy) * 1.2f) { openDrawerAtCurrentChannel(); return true }
                if (abs(dy) >= threshold && abs(dy) > abs(dx) * 1.2f) { stepChannelImmediate(if (dy < 0) 1 else -1); return true }
                if (!touchMoved) { openDrawerAtCurrentChannel(); return true }
            }
            MotionEvent.ACTION_CANCEL -> mainHandler.removeCallbacks(longPressRunnable)
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun setupDrawerRecyclerViews() {
        groupAdapter = GroupAdapter { _, group -> populateChannelsForGroup(group.name) }
        channelAdapter = ChannelAdapter { item ->
            closeDrawer()
            val idx = item.globalNumber - 1
            if (idx in allChannels.indices) playChannelAtIndex(idx)
        }
        binding.rvGroups.apply { layoutManager = LinearLayoutManager(this@MainActivity); adapter = groupAdapter }
        binding.rvChannels.apply { layoutManager = LinearLayoutManager(this@MainActivity); adapter = channelAdapter }
        binding.btnDrawerManage.setOnClickListener { closeDrawer(); openManageDialog() }
    }

    private fun setupManageDialogButtons() {
        binding.btnToggleRawMode.setOnClickListener { toggleRawMode(); updateRawModeUi() }
        binding.btnSyncNow.setOnClickListener {
            binding.tvManageHint.text = "正在同步远程 M3U 订阅..."
            lifecycleScope.launch(Dispatchers.IO) {
                val res = repository.syncSubscriptions()
                mainHandler.post {
                    binding.tvManageHint.text = if (res.success) "同步完成：订阅 ${res.subscriptionChannelCount} 频道，总计 ${res.totalChannelCount} 频道"
                    else "同步失败：${res.errorMessage ?: "请检查网络"}"
                }
            }
        }
        binding.btnResetDefaults.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                repository.resetToDefaults()
                mainHandler.post { binding.tvManageHint.text = "已恢复默认内置源"; showToast("已恢复默认源") }
            }
        }
        binding.btnCloseManage.setOnClickListener { closeManageDialog() }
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
        lifecycleScope.launch { repository.initialize() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.channels.collect { channels ->
                    allChannels = channels
                    groupEntries = channels.groupBy { it.group }.map { GroupEntry(it.key, it.value.size) }
                    if (isDrawerVisible()) {
                        val curGroup = groupEntries.getOrNull(groupAdapter.selectedPosition)?.name ?: groupEntries.firstOrNull()?.name.orEmpty()
                        val targetIdx = groupEntries.indexOfFirst { it.name == curGroup }.coerceAtLeast(0)
                        groupAdapter.submitList(groupEntries, targetIdx)
                        populateChannelsForGroup(groupEntries.getOrNull(targetIdx)?.name.orEmpty())
                    }
                    if (!hasRestoredInitialChannel && channels.isNotEmpty()) {
                        hasRestoredInitialChannel = true
                        val lastId = repository.getConfigSnapshot().lastChannelId
                        playChannelAtIndex(channels.indexOfFirst { it.id == lastId }.takeIf { it >= 0 } ?: 0)
                        if (!hasTriggeredStartupSync) {
                            hasTriggeredStartupSync = true
                            lifecycleScope.launch(Dispatchers.IO) { repository.syncSubscriptions() }
                        }
                    } else if (channels.isNotEmpty()) {
                        val activeId = dualEngine.getCurrentChannel()?.id.orEmpty()
                        channels.indexOfFirst { it.id == activeId }.takeIf { it >= 0 }?.let { currentChannelIndex = it }
                    }
                }
            }
        }
    }

    private fun playChannelAtIndex(index: Int) {
        if (allChannels.isEmpty()) return
        val safeIdx = index.coerceIn(0, allChannels.lastIndex)
        currentChannelIndex = safeIdx; previewChannelIndex = safeIdx; isSwitchPending = false
        val ch = allChannels[safeIdx]
        dualEngine.playChannel(ch, 0)
        updateRawModeUi()
        lifecycleScope.launch(Dispatchers.IO) { repository.updateLastChannelId(ch.id) }
    }

    private fun stepChannelDebounced(delta: Int) {
if (allChannels.isEmpty()) return
val base = if (isSwitchPending) previewChannelIndex else currentChannelIndex
val next = (base + delta + allChannels.size) % allChannels.size
previewChannelIndex = next; isSwitchPending = true
val ch = allChannels[next]
showOsd(ch, next, 0, ch.sources.firstOrNull()?.engine ?: EngineType.AUTO)
mainHandler.removeCallbacks(channelSwitchRunnable)
mainHandler.postDelayed(channelSwitchRunnable, 300L)
}
private fun stepChannelImmediate(delta: Int) {
if (allChannels.isEmpty()) return
mainHandler.removeCallbacks(channelSwitchRunnable)
playChannelAtIndex((currentChannelIndex + delta + allChannels.size) % allChannels.size)
}
private fun switchToNextSource() {
val ch = dualEngine.getCurrentChannel() ?: return
if (ch.sources.size <= 1) { showToast("当前频道仅有一条线路"); showCurrentOsd(); return }
dualEngine.switchSource((dualEngine.getCurrentSourceIndex() + 1) % ch.sources.size)
}
private fun appendNumericDigit(digit: Int) {
if (numericBuffer.length >= 4) numericBuffer.clear()
numericBuffer.append(digit)
val num = numericBuffer.toString().toIntOrNull()
binding.numericJumpCard.visibility = View.VISIBLE
binding.tvNumericInput.text = numericBuffer.toString()
binding.tvNumericPreview.text = if (num != null && num in 1..allChannels.size) allChannels[num - 1].name else "无此台号"
mainHandler.removeCallbacks(numericCommitRunnable)
mainHandler.postDelayed(numericCommitRunnable, 1500L)
}
private fun openDrawerAtCurrentChannel() {
if (allChannels.isEmpty()) return showToast("频道列表为空")
val cur = allChannels.getOrNull(currentChannelIndex) ?: allChannels.first()
val gIdx = groupEntries.indexOfFirst { it.name == cur.group }.coerceAtLeast(0)
groupAdapter.submitList(groupEntries, gIdx)
populateChannelsForGroup(groupEntries.getOrNull(gIdx)?.name.orEmpty())
binding.drawerPanel.layoutParams.width = minOf(dpToPx(480f).toInt(), (resources.displayMetrics.widthPixels * 0.82f).toInt())
binding.overlaySafeAreaContainer.bringToFront()
binding.drawerPanel.visibility = View.VISIBLE
binding.drawerPanel.bringToFront()
binding.rvGroups.scrollToPosition(gIdx)
val cPos = channelAdapter.indexOfChannelId(cur.id).coerceAtLeast(0)
binding.rvChannels.scrollToPosition(cPos)
binding.rvChannels.post {
binding.rvChannels.findViewHolderForAdapterPosition(cPos)?.itemView?.requestFocus() ?: binding.rvChannels.requestFocus()
}
}
private fun closeDrawer() { binding.drawerPanel.visibility = View.GONE }
private fun populateChannelsForGroup(groupName: String) {
val list = allChannels.mapIndexedNotNull { idx, ch -> if (ch.group == groupName) ChannelDisplayItem(idx + 1, ch) else null }
val activeId = dualEngine.getCurrentChannel()?.id ?: allChannels.getOrNull(currentChannelIndex)?.id.orEmpty()
channelAdapter.submitList(list, activeId)
}
private fun openManageDialog() {
binding.overlaySafeAreaContainer.bringToFront()
binding.manageDialogOverlay.visibility = View.VISIBLE
binding.manageDialogOverlay.bringToFront()
updateRawModeUi()
startLocalWebServer()
binding.btnCloseManage.post { binding.btnToggleRawMode.requestFocus() }
}
private fun closeManageDialog() { binding.manageDialogOverlay.visibility = View.GONE; stopLocalWebServer() }
private fun startLocalWebServer() {
if (localWebServer != null) return
lifecycleScope.launch(Dispatchers.IO) {
runCatching { LocalWebServer.startAvailable(applicationContext, repository, remoteControlListener, LocalWebServer.DEFAULT_PORT) }
.onSuccess { server ->
val url = NetworkUtils.buildLanServerUrl(applicationContext, server.boundPort)
val qr = NetworkUtils.generateQrCodeBitmap(url, 512)
mainHandler.post {
if (!isManageDialogVisible()) { server.stop(); return@post }
localWebServer = server; binding.tvServerUrl.text = url; binding.ivQrCode.setImageBitmap(qr)
}
}
.onFailure { mainHandler.post { binding.tvServerUrl.text = "服务启动失败: ${it.message}" } }
}
}
private fun stopLocalWebServer() {
val server = localWebServer ?: return
localWebServer = null
lifecycleScope.launch(Dispatchers.IO) { runCatching { server.stop() } }
}
private fun toggleRawMode() {
val target = !dualEngine.webController.isRawMode
dualEngine.webController.setRawMode(target, true)
updateRawModeUi()
showToast(if (target) "已开启原始网页模式" else "已退出原始网页模式")
}
private fun exitRawMode() {
if (!dualEngine.webController.isRawMode) return
dualEngine.webController.setRawMode(false, true)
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
binding.overlayLoadingCurtain.alpha = 1f; binding.overlayLoadingCurtain.visibility = View.VISIBLE
binding.tvCurtainLogo.text = ChannelAdapter.buildLogoMonogram(channel.name)
binding.tvCurtainChannelName.text = channel.name
val total = channel.sources.size.coerceAtLeast(1)
val idx = sourceIndex.coerceIn(0, total - 1)
binding.tvCurtainSourceInfo.text = "${channel.sources.getOrNull(idx)?.label ?: "线路${idx + 1}"} (${idx + 1}/$total) · ${engineType.name}"
binding.curtainSpinner.visibility = View.VISIBLE
}
private fun fadeOutLoadingCurtain() {
if (binding.overlayLoadingCurtain.visibility != View.VISIBLE) return
binding.overlayLoadingCurtain.animate().alpha(0f).setDuration(220L).withEndAction {
binding.overlayLoadingCurtain.visibility = View.GONE
}.start()
}
private fun showCurrentOsd() {
val ch = dualEngine.getCurrentChannel() ?: allChannels.getOrNull(currentChannelIndex) ?: return
val idx = allChannels.indexOfFirst { it.id == ch.id }.takeIf { it >= 0 } ?: currentChannelIndex
showOsd(ch, idx, dualEngine.getCurrentSourceIndex(), dualEngine.getCurrentEngineType())
}
private fun showOsd(channel: Channel, globalIndex: Int, sourceIndex: Int, engineType: EngineType, notice: String? = null) {
val total = channel.sources.size.coerceAtLeast(1)
val idx = sourceIndex.coerceIn(0, total - 1)
binding.tvOsdNumber.text = String.format(Locale.US, "%03d", globalIndex + 1)
binding.tvOsdLogo.text = ChannelAdapter.buildLogoMonogram(channel.name)
binding.tvOsdChannelName.text = channel.name
binding.tvOsdGroup.text = channel.group
binding.tvOsdSourceBadge.text = "线路 ${idx + 1}/$total · ${engineType.name}"
binding.tvOsdNotice.apply { text = notice.orEmpty(); visibility = if (!notice.isNullOrBlank()) View.VISIBLE else View.GONE }
binding.osdContainer.animate().cancel()
binding.osdContainer.alpha = 1f; binding.osdContainer.visibility = View.VISIBLE
mainHandler.removeCallbacks(hideOsdRunnable)
mainHandler.postDelayed(hideOsdRunnable, 3000L)
}
private fun handleDoubleBackExit() {
val now = System.currentTimeMillis()
if (now - lastBackTapMs <= 2000L) finish() else { lastBackTapMs = now; showToast("再按一次返回键退出 ${getString(R.string.app_name)}") }
}
private fun isDrawerVisible() = binding.drawerPanel.visibility == View.VISIBLE
private fun isManageDialogVisible() = binding.manageDialogOverlay.visibility == View.VISIBLE
private fun isHandledFullscreenKey(code: Int) = code in listOf(
KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP,
KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN,
KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_RIGHT,
KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS,
KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_BACK
) || code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 || code in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9
private fun applyOverscanAndEdgeToEdgePadding() {
val pad = dpToPx(28f).toInt()
ViewCompat.setOnApplyWindowInsetsListener(binding.overlaySafeAreaContainer) { v, insets ->
val bars = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemBars())
v.setPadding(maxOf(pad, bars.left), maxOf(pad, bars.top), maxOf(pad, bars.right), maxOf(pad, bars.bottom))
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
}
