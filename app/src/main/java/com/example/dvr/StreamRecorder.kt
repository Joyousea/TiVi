package com.example.dvr

import android.content.Context
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.StreamSource
import com.example.data.local.JsonCodec
import com.example.data.local.RecordingDao
import com.example.data.local.RecordingEntity
import com.example.player.ExoPlayerController
import com.example.player.YouTubeStreamResolver
import kotlinx.serialization.builtins.ListSerializer
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext

/**
 * Background DVR recorder modeled after Sparkle TV:
 * - Independent of the active player so users can watch the same channel or zap freely while recording.
 * - Supports HLS (.m3u8, best variant, AES-128, discontinuity stitching) and direct MPEG-TS/MP4/FLV streams.
 * - Reconnects automatically with exponential backoff, realigns MPEG-TS 0x47 sync boundaries,
 *   and seamlessly appends into a single continuous recording file.
 * - Supports multi-source failover, low-space guard, timed/EPG auto-stop, and restart recovery.
 */
class StreamRecorder(
    context: Context,
    val storageManager: DvrStorageManager,
    private val httpClient: OkHttpClient,
    private val youtubeResolver: YouTubeStreamResolver = YouTubeStreamResolver(),
    private val recordingDao: RecordingDao? = null,
    onEvent: (String) -> Unit = {}
) {
    @Volatile
    private var eventCallback: ((String) -> Unit)? = onEvent
    private fun onEvent(message: String) {
        eventCallback?.invoke(message)
    }

    private val appContext = context.applicationContext ?: context
    private val metadataFile = File(appContext.filesDir, METADATA_FILE_NAME)
    private val scopeErrorHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("StreamRecorder", "Uncaught background coroutine error", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeErrorHandler)
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1) + scopeErrorHandler)
    private val fileLock = Any()
    private val stateLock = Any()
    private val startStopLock = Any()

    private val _recordings = MutableStateFlow<List<RecordingItem>>(emptyList())
    val recordings: StateFlow<List<RecordingItem>> = _recordings.asStateFlow()

    private val _activeSnapshot = MutableStateFlow<ActiveRecordingSnapshot?>(null)
    val activeSnapshot: StateFlow<ActiveRecordingSnapshot?> = _activeSnapshot.asStateFlow()

    private val _remuxProgress = MutableStateFlow<Map<String, Int>>(emptyMap())
    val remuxProgress: StateFlow<Map<String, Int>> = _remuxProgress.asStateFlow()

    @Volatile
    private var currentJob: Job? = null

    @Volatile
    private var tickerJob: Job? = null

    @Volatile
    private var stopRequested = false

    @Volatile
    private var activeItem: RecordingItem? = null

    private val keyCache = HashMap<String, ByteArray>()

    init {
        scope.launch {
            runCatching { loadAndRecoverMetadata() }
        }
    }

    fun isRecording(): Boolean = currentJob?.isActive == true

    fun isRecordingChannel(channelId: String): Boolean =
        isRecording() && activeItem?.channelId == channelId

    fun getActiveRecording(): ActiveRecordingSnapshot? = _activeSnapshot.value

    fun startRecording(
        channel: Channel,
        activePlayableSource: StreamSource? = null,
        programTitle: String = "",
        plannedEndAtMs: Long = 0L
    ): Boolean = synchronized(startStopLock) {
        if (isRecording()) {
            onEvent("当前正在录制 ${activeItem?.channelName.orEmpty()}，请先停止")
            return false
        }
        val candidates = buildCandidateSources(channel, activePlayableSource)
        if (candidates.isEmpty()) {
            onEvent("该频道暂无可录制的视频流地址")
            return false
        }

        stopRequested = false
        keyCache.clear()
        val settings = storageManager.getSettings()
        val nowMs = System.currentTimeMillis()
        val recId = "rec_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val tsLabel = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        val firstExt = StreamRecorderMath.resolveRecordingExtension(candidates.first().url, settings.format)
        val mimeType = StreamRecorderMath.mimeTypeForExtension(firstExt)
        val fileName = StreamRecorderMath.sanitizeRecordingFileName(
            channelName = channel.name,
            programTitle = programTitle,
            timestampStr = tsLabel,
            extension = firstExt
        )

        val target = runCatching {
            storageManager.createRecordingTarget(fileName, mimeType)
        }.getOrElse { e ->
            onEvent("创建录像文件失败：${e.message ?: "存储不可写"}")
            return false
        }

        val initialItem = RecordingItem(
            id = recId,
            channelId = channel.id,
            channelName = channel.name,
            channelGroup = channel.group,
            programTitle = programTitle,
            sourceUrl = candidates.first().url,
            storageId = target.storageId,
            storageLabel = target.storageLabel,
            filePathOrUri = target.pathOrUri,
            mimeType = mimeType,
            startedAtMs = nowMs,
            endedAtMs = 0L,
            durationSec = 0L,
            bytesWritten = 0L,
            reconnectCount = 0,
            segmentsStitched = 0,
            status = RecordingStatus.RECORDING,
            plannedEndAtMs = plannedEndAtMs,
            recordedFormat = firstExt
        )

        synchronized(stateLock) {
            activeItem = initialItem
        }
        upsertRecordingMetadata(initialItem)
        publishActiveSnapshot(initialItem)

        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive && !stopRequested) {
                delay(1_000L)
                val updated = synchronized(stateLock) {
                    val item = activeItem ?: return@synchronized null
                    val elapsedSec = ((System.currentTimeMillis() - item.startedAtMs) / 1000L).coerceAtLeast(0L)
                    item.copy(durationSec = elapsedSec).also { activeItem = it }
                } ?: break
                publishActiveSnapshot(updated)
                if (updated.durationSec > 0L && updated.durationSec % 3L == 0L) {
                    upsertRecordingMetadata(updated)
                }
                if (updated.plannedEndAtMs > 0L && System.currentTimeMillis() >= updated.plannedEndAtMs) {
                    stopRequested = true
                    onEvent("已到达定时，自动结束并保存录制：${updated.channelName}")
                    break
                }
            }
        }

        currentJob = scope.launch {
            runRecordingLoop(
                initialItem = initialItem,
                initialOutputStream = target.outputStream,
                candidates = candidates,
                primaryExtension = firstExt,
                settings = settings
            )
        }

        val formatHint = settings.format.shortBadge
        onEvent("开始录制：${channel.name}（$formatHint · ${target.storageLabel}）")
        return true
    }

    fun stopRecording() {
        if (!isRecording()) return
        stopRequested = true
        currentJob?.cancel()
    }

    fun deleteRecording(recordingId: String): Boolean {
        if (activeItem?.id == recordingId && isRecording()) {
            return false
        }
        if (_remuxProgress.value.containsKey(recordingId)) {
            return false
        }
        val target = _recordings.value.firstOrNull { it.id == recordingId } ?: return false
        target.allPlayableUris().forEach { uri ->
            storageManager.deleteRecordingFile(uri)
        }
        if (target.exportedMp4Uri.isNotBlank() && !target.exportedMp4Uri.startsWith("content://media/")) {
            storageManager.deleteRecordingFile(target.exportedMp4Uri)
        }
        synchronized(fileLock) {
            val next = _recordings.value.filterNot { it.id == recordingId }
            _recordings.value = next
            saveMetadataLocked(next)
        }
        return true
    }

    fun renameRecording(recordingId: String, newTitle: String): Boolean {
        val clean = newTitle.trim().take(48)
        val existing = _recordings.value.firstOrNull { it.id == recordingId } ?: return false
        upsertRecordingMetadata(existing.copy(programTitle = clean))
        return true
    }

    fun getSettings(): DvrSettings = storageManager.getSettings()

    fun updateSettings(settings: DvrSettings) {
        storageManager.saveSettings(settings)
    }

    fun isRemuxing(recordingId: String): Boolean = _remuxProgress.value.containsKey(recordingId)

    /**
     * Losslessly converts a saved recording (.ts / .flv / .mkv or multi-part) into a single
     * standard .mp4 container inside the recording library using MediaExtractor + MediaMuxer.
     */
    fun exportRecordingToMp4(
        recordingId: String,
        replaceOriginal: Boolean,
        onComplete: (Mp4RemuxResult) -> Unit = {}
    ) {
        val item = _recordings.value.firstOrNull { it.id == recordingId } ?: run {
            onComplete(Mp4RemuxResult(ok = false, errorMessage = "未找到该录像记录"))
            return
        }
        if (!item.canExportToMp4() || isRemuxing(recordingId)) {
            onComplete(Mp4RemuxResult(ok = false, errorMessage = "该录像正在处理中，请稍候"))
            return
        }
        setRemuxProgress(recordingId, 1)
        scope.launch {
            val fileName = StreamRecorderMath.formatExportFileName(
                channelName = item.channelName,
                programTitle = item.programTitle,
                startedAtMs = item.startedAtMs,
                extension = "mp4"
            )
            val tempFile = storageManager.createTempRemuxFile(fileName)
            try {
                val res = LosslessMp4Remuxer.remuxToFile(
                    context = appContext,
                    inputPathsOrUris = item.allPlayableUris(),
                    outputFile = tempFile,
                    onProgress = { pct -> setRemuxProgress(recordingId, pct) }
                )
                if (!res.ok) {
                    onEvent(res.errorMessage.ifBlank { "无损转 MP4 失败" })
                    onComplete(res)
                    return@launch
                }

                // Store into the same DVR storage (works for internal, SD/USB, and SAF tree)
                val finalTarget = storageManager.createTargetInStorage(item.storageId, fileName, "video/mp4")
                val copiedBytes = finalTarget.outputStream.use { out ->
                    storageManager.copyPathOrUriToOutputStream(tempFile.absolutePath, out)
                }

                val secs = String.format(Locale.US, "%.1f", res.elapsedMs / 1000.0)
                val note = buildString {
                    append("无损 MP4 · ${secs}s")
                    if (res.transcodedAudioCodec.isNotBlank()) {
                        append("（${res.transcodedAudioCodec}→AAC 音轨）")
                    } else if (res.skippedAudioCodec.isNotBlank()) {
                        append("（原音轨 ${res.skippedAudioCodec} 不兼容已略过）")
                    }
                }

                if (replaceOriginal) {
                    item.allPlayableUris().forEach { storageManager.deleteRecordingFile(it) }
                    updateRecordingMetadata(recordingId, fallback = item) { cur ->
                        cur.copy(
                            filePathOrUri = finalTarget.pathOrUri,
                            extraPartUris = emptyList(),
                            mimeType = "video/mp4",
                            recordedFormat = "mp4",
                            storageId = finalTarget.storageId,
                            storageLabel = finalTarget.storageLabel,
                            bytesWritten = copiedBytes,
                            exportedMp4Uri = "",
                            lastExportNote = note
                        )
                    }
                } else {
                    updateRecordingMetadata(recordingId, fallback = item) { cur ->
                        cur.copy(
                            exportedMp4Uri = finalTarget.pathOrUri,
                            lastExportNote = note
                        )
                    }
                }

                val finalResult = res.copy(
                    outputPathOrUri = finalTarget.pathOrUri,
                    outputDisplayName = fileName,
                    bytesWritten = copiedBytes
                )
                val audioTip = when {
                    res.transcodedAudioCodec.isNotBlank() -> "，已自动将 ${res.transcodedAudioCodec} 音轨转 AAC"
                    res.skippedAudioCodec.isNotBlank() -> "，原 ${res.skippedAudioCodec} 音轨不兼容已略过"
                    else -> ""
                }
                onEvent("已无损转 MP4（${secs}秒 · ${StreamRecorderMath.formatBytes(copiedBytes)}$audioTip）")
                onComplete(finalResult)
            } catch (e: Exception) {
                val err = e.message?.take(60) ?: "写入 MP4 文件失败"
                onEvent("导出 MP4 失败：$err")
                onComplete(Mp4RemuxResult(ok = false, errorMessage = err))
            } finally {
                runCatching { tempFile.delete() }
                clearRemuxProgress(recordingId)
            }
        }
    }

    /**
     * Zero-permission export to Movies/TiviAutoPro (Android 10+) or selected storage (API 24-28).
     * Already-MP4 files are stream-copied directly; TS/FLV/MKV are losslessly remuxed on the fly.
     */
    fun exportRecordingToSystemMovies(
        recordingId: String,
        onComplete: (Mp4RemuxResult) -> Unit = {}
    ) {
        val item = _recordings.value.firstOrNull { it.id == recordingId } ?: run {
            onComplete(Mp4RemuxResult(ok = false, errorMessage = "未找到该录像记录"))
            return
        }
        if (!item.canExportToMp4() || isRemuxing(recordingId)) {
            onComplete(Mp4RemuxResult(ok = false, errorMessage = "该录像正在处理中，请稍候"))
            return
        }
        setRemuxProgress(recordingId, 1)
        scope.launch {
            val fileName = StreamRecorderMath.formatExportFileName(
                channelName = item.channelName,
                programTitle = item.programTitle,
                startedAtMs = item.startedAtMs,
                extension = "mp4"
            )
            var tempFile: File? = null
            var createdMoviesUri: android.net.Uri? = null
            try {
                val startMs = System.currentTimeMillis()
                val sourceToCopy: String
                var skippedAudio = ""
                if (item.isMp4Container() && item.extraPartUris.isEmpty()) {
                    sourceToCopy = item.filePathOrUri
                    setRemuxProgress(recordingId, 50)
                } else {
                    val tmp = storageManager.createTempRemuxFile(fileName)
                    tempFile = tmp
                    val remux = LosslessMp4Remuxer.remuxToFile(
                        context = appContext,
                        inputPathsOrUris = item.allPlayableUris(),
                        outputFile = tmp,
                        onProgress = { pct -> setRemuxProgress(recordingId, (pct * 0.85f).toInt().coerceIn(1, 85)) }
                    )
                    if (!remux.ok) {
                        onEvent(remux.errorMessage.ifBlank { "无损转 MP4 失败" })
                        onComplete(remux)
                        return@launch
                    }
                    skippedAudio = remux.skippedAudioCodec
                    sourceToCopy = tmp.absolutePath
                }

                val moviesTarget = storageManager.createMoviesExportUri(fileName, "video/mp4")
                val outUriStr: String
                val outLabel: String
                val bytes: Long
                if (moviesTarget != null) {
                    createdMoviesUri = moviesTarget.first
                    outUriStr = moviesTarget.first.toString()
                    outLabel = moviesTarget.second
                    bytes = appContext.contentResolver.openOutputStream(moviesTarget.first, "w")?.use { out ->
                        storageManager.copyPathOrUriToOutputStream(sourceToCopy, out)
                    } ?: throw IllegalStateException("无法写入系统影片库")
                    storageManager.markMoviesExportReady(moviesTarget.first)
                } else {
                    val fallback = storageManager.createTargetInStorage(item.storageId, fileName, "video/mp4")
                    outUriStr = fallback.pathOrUri
                    outLabel = fallback.storageLabel
                    bytes = fallback.outputStream.use { out ->
                        storageManager.copyPathOrUriToOutputStream(sourceToCopy, out)
                    }
                }
                setRemuxProgress(recordingId, 100)
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val secs = String.format(Locale.US, "%.1f", elapsed / 1000.0)
                updateRecordingMetadata(recordingId, fallback = item) { cur ->
                    cur.copy(lastExportNote = "已导出影片库 · ${secs}s")
                }
                onEvent("已导出 MP4 至 $outLabel（${StreamRecorderMath.formatBytes(bytes)}）")
                onComplete(
                    Mp4RemuxResult(
                        ok = true,
                        outputPathOrUri = outUriStr,
                        outputDisplayName = fileName,
                        bytesWritten = bytes,
                        elapsedMs = elapsed,
                        videoTrackIncluded = true,
                        audioTrackIncluded = skippedAudio.isBlank(),
                        skippedAudioCodec = skippedAudio
                    )
                )
            } catch (e: Exception) {
                createdMoviesUri?.let { storageManager.deleteMediaStoreEntry(it) }
                val err = e.message?.take(60) ?: "导出至影片库失败"
                onEvent("导出失败：$err")
                onComplete(Mp4RemuxResult(ok = false, errorMessage = err))
            } finally {
                tempFile?.let { runCatching { it.delete() } }
                clearRemuxProgress(recordingId)
            }
        }
    }

    /**
     * Losslessly exports a recording as .mp4 to any user-selected SAF CreateDocument URI.
     */
    fun exportRecordingToSafUri(
        recordingId: String,
        destUri: android.net.Uri,
        onComplete: (Mp4RemuxResult) -> Unit = {}
    ) {
        val item = _recordings.value.firstOrNull { it.id == recordingId } ?: run {
            onComplete(Mp4RemuxResult(ok = false, errorMessage = "未找到该录像记录"))
            return
        }
        if (!item.canExportToMp4() || isRemuxing(recordingId)) {
            onComplete(Mp4RemuxResult(ok = false, errorMessage = "该录像正在处理中，请稍候"))
            return
        }
        setRemuxProgress(recordingId, 1)
        scope.launch {
            val fileName = StreamRecorderMath.formatExportFileName(
                channelName = item.channelName,
                programTitle = item.programTitle,
                startedAtMs = item.startedAtMs,
                extension = "mp4"
            )
            var tempFile: File? = null
            try {
                val startMs = System.currentTimeMillis()
                val sourceToCopy: String
                var skippedAudio = ""
                if (item.isMp4Container() && item.extraPartUris.isEmpty()) {
                    sourceToCopy = item.filePathOrUri
                    setRemuxProgress(recordingId, 50)
                } else {
                    val tmp = storageManager.createTempRemuxFile(fileName)
                    tempFile = tmp
                    val remux = LosslessMp4Remuxer.remuxToFile(
                        context = appContext,
                        inputPathsOrUris = item.allPlayableUris(),
                        outputFile = tmp,
                        onProgress = { pct -> setRemuxProgress(recordingId, (pct * 0.85f).toInt().coerceIn(1, 85)) }
                    )
                    if (!remux.ok) {
                        onEvent(remux.errorMessage.ifBlank { "无损转 MP4 失败" })
                        onComplete(remux)
                        return@launch
                    }
                    skippedAudio = remux.skippedAudioCodec
                    sourceToCopy = tmp.absolutePath
                }

                val bytes = appContext.contentResolver.openOutputStream(destUri, "w")?.use { out ->
                    storageManager.copyPathOrUriToOutputStream(sourceToCopy, out)
                } ?: throw IllegalStateException("无法写入所选位置")

                setRemuxProgress(recordingId, 100)
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val secs = String.format(Locale.US, "%.1f", elapsed / 1000.0)
                updateRecordingMetadata(recordingId, fallback = item) { cur ->
                    cur.copy(lastExportNote = "已另存 MP4 · ${secs}s")
                }
                onEvent("已无损另存 MP4（${secs}秒 · ${StreamRecorderMath.formatBytes(bytes)}）")
                onComplete(
                    Mp4RemuxResult(
                        ok = true,
                        outputPathOrUri = destUri.toString(),
                        outputDisplayName = fileName,
                        bytesWritten = bytes,
                        elapsedMs = elapsed,
                        videoTrackIncluded = true,
                        audioTrackIncluded = skippedAudio.isBlank(),
                        skippedAudioCodec = skippedAudio
                    )
                )
            } catch (e: Exception) {
                val err = e.message?.take(60) ?: "另存 MP4 失败"
                onEvent("另存失败：$err")
                onComplete(Mp4RemuxResult(ok = false, errorMessage = err))
            } finally {
                tempFile?.let { runCatching { it.delete() } }
                clearRemuxProgress(recordingId)
            }
        }
    }

    private fun setRemuxProgress(recordingId: String, pct: Int) {
        val clamped = pct.coerceIn(0, 100)
        _remuxProgress.update { current ->
            current + (recordingId to clamped)
        }
    }

    private fun clearRemuxProgress(recordingId: String) {
        _remuxProgress.update { current ->
            if (current.containsKey(recordingId)) current - recordingId else current
        }
    }

    fun release() {
        stopRequested = true
        eventCallback = null
        tickerJob?.cancel()
        currentJob?.cancel()
        scope.cancel()
        persistScope.cancel()
    }

    private suspend fun runRecordingLoop(
        initialItem: RecordingItem,
        initialOutputStream: OutputStream,
        candidates: List<StreamSource>,
        primaryExtension: String,
        settings: DvrSettings
    ) {
        val minFreeBytesGuard = settings.minFreeSpaceMb.toLong().coerceAtLeast(50L) * 1024L * 1024L
        val maxRetriesPerSource = settings.reconnectPolicy.maxRetriesPerSource
        val maxTotalReconnects = settings.reconnectPolicy.maxTotalReconnects
        val reconnectEnabled = settings.reconnectPolicy != DvrReconnectPolicy.OFF
        var item = initialItem
        var bufferedOut: BufferedOutputStream? = BufferedOutputStream(initialOutputStream, STREAM_BUFFER_BYTES)
        var sourceIdx = 0
        var reconnectAttemptInSource = 0
        var totalBytes = 0L
        var totalReconnects = 0
        var totalSegments = 0
        var lastCheckSpaceMs = 0L
        var finalStatus = RecordingStatus.COMPLETED
        var finalError = ""
        val seenSegmentUrls = LinkedHashSet<String>()
        val forceHlsUrls = HashSet<String>()
        var lastHlsSequence = -1L
        var hasWrittenAnyData = false

        try {
            while (coroutineContext.isActive && !stopRequested) {
                if (item.plannedEndAtMs > 0L && System.currentTimeMillis() >= item.plannedEndAtMs) {
                    break
                }

                // Periodic storage space guard
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastCheckSpaceMs >= 8_000L) {
                    lastCheckSpaceMs = nowMs
                    val freeBytes = storageManager.getFreeBytesForStorage(item.storageId)
                    if (freeBytes in 0L until minFreeBytesGuard) {
                        finalStatus = if (hasWrittenAnyData) RecordingStatus.PARTIAL else RecordingStatus.FAILED
                        finalError = "存储空间不足（剩余不足 ${settings.minFreeSpaceMb}MB），已自动安全保存"
                        onEvent(finalError)
                        break
                    }
                }

                val rawSource = candidates[sourceIdx % candidates.size]
                val resolvedSource = resolveSourceForRecording(rawSource)
                if (resolvedSource == null) {
                    if (!reconnectEnabled) {
                        finalStatus = if (hasWrittenAnyData) RecordingStatus.PARTIAL else RecordingStatus.FAILED
                        finalError = "录制源无响应，已停止"
                        break
                    }
                    reconnectAttemptInSource += 1
                    totalReconnects += 1
                    if (totalReconnects > maxTotalReconnects) {
                        finalStatus = if (hasWrittenAnyData) RecordingStatus.PARTIAL else RecordingStatus.FAILED
                        finalError = "连续断流重连超时，已保留已录内容"
                        onEvent(finalError)
                        break
                    }
                    if (reconnectAttemptInSource >= maxRetriesPerSource && candidates.size > 1) {
                        sourceIdx = (sourceIdx + 1) % candidates.size
                        reconnectAttemptInSource = 0
                        onEvent("录制源无响应，自动切换备用线路续录")
                    }
                    item = updateLiveState(item, RecordingStatus.RECONNECTING, totalBytes, totalReconnects, totalSegments)
                    delay(StreamRecorderMath.computeReconnectBackoffMs(reconnectAttemptInSource))
                    continue
                }

                if (item.sourceUrl != resolvedSource.url) {
                    item = synchronized(stateLock) {
                        val base = activeItem ?: item
                        base.copy(sourceUrl = resolvedSource.url).also { activeItem = it }
                    }
                }

                // Reopen the latest active part in append mode after a reconnect failure closed it
                if (bufferedOut == null) {
                    val activePartPath = item.extraPartUris.lastOrNull() ?: item.filePathOrUri
                    val reopened = storageManager.openAppendStream(activePartPath)
                    if (reopened == null) {
                        finalStatus = if (hasWrittenAnyData) RecordingStatus.PARTIAL else RecordingStatus.FAILED
                        finalError = "存储设备已断开或不可写入，已保留已录内容"
                        onEvent(finalError)
                        break
                    }
                    bufferedOut = BufferedOutputStream(reopened, STREAM_BUFFER_BYTES)
                }

                val activeOut = bufferedOut
                try {
                    val looksHls = resolvedSource.url.lowercase(Locale.US).contains(".m3u8") ||
                        forceHlsUrls.contains(resolvedSource.url)
                    if (looksHls) {
                        val result = recordHlsSession(
                            source = resolvedSource,
                            output = activeOut,
                            qualityPolicy = settings.qualityPolicy,
                            seenSegmentUrls = seenSegmentUrls,
                            initialLastSequence = lastHlsSequence,
                            onBytes = { added, segCount, isReconnectStitch ->
                                totalBytes += added
                                hasWrittenAnyData = totalBytes > 0L
                                if (segCount > 0) totalSegments += segCount
                                if (isReconnectStitch) totalReconnects += 1
                                item = updateLiveState(item, RecordingStatus.RECORDING, totalBytes, totalReconnects, totalSegments)
                            },
                            onSequenceAdvance = { seq -> lastHlsSequence = seq },
                            checkLowSpace = {
                                val free = storageManager.getFreeBytesForStorage(item.storageId)
                                free in 0L until minFreeBytesGuard
                            }
                        )
                        if (result == SessionEndReason.LOW_SPACE) {
                            finalStatus = if (hasWrittenAnyData) RecordingStatus.PARTIAL else RecordingStatus.FAILED
                            finalError = "存储空间不足，已自动安全保存"
                            onEvent(finalError)
                            break
                        }
                        if (result == SessionEndReason.STOPPED) break
                        if (result == SessionEndReason.END_OF_LIST) break
                    } else {
                        val resumeOffset = if (primaryExtension != "ts") totalBytes else 0L
                        val result = recordDirectStreamSession(
                            source = resolvedSource,
                            output = activeOut,
                            alignTsBoundary = (primaryExtension == "ts" && hasWrittenAnyData),
                            resumeByteOffset = resumeOffset,
                            onBytes = { added ->
                                totalBytes += added
                                hasWrittenAnyData = totalBytes > 0L
                                item = updateLiveState(item, RecordingStatus.RECORDING, totalBytes, totalReconnects, totalSegments)
                            },
                            onPartRotationNeeded = {
                                // Server ignored Range for non-TS stream: safely start a new seamless part
                                runCatching { activeOut.flush(); activeOut.close() }
                                bufferedOut = null
                                val partName = StreamRecorderMath.sanitizeRecordingFileName(
                                    channelName = item.channelName,
                                    programTitle = "p${item.extraPartUris.size + 2}",
                                    timestampStr = SimpleDateFormat("HHmmss", Locale.US).format(Date()),
                                    extension = primaryExtension
                                )
                                val nextTarget = storageManager.createTargetInStorage(item.storageId, partName, item.mimeType)
                                item = synchronized(stateLock) {
                                    val base = activeItem ?: item
                                    base.copy(extraPartUris = base.extraPartUris + nextTarget.pathOrUri).also {
                                        activeItem = it
                                    }
                                }
                                totalSegments += 1
                                upsertRecordingMetadata(item)
                                BufferedOutputStream(nextTarget.outputStream, STREAM_BUFFER_BYTES).also {
                                    bufferedOut = it
                                }
                            },
                            onStitched = {
                                totalSegments += 1
                                item = updateLiveState(item, RecordingStatus.RECORDING, totalBytes, totalReconnects, totalSegments)
                            }
                        )
                        if (result == SessionEndReason.SWITCH_TO_HLS) {
                            forceHlsUrls.add(resolvedSource.url)
                            continue
                        }
                        if (result == SessionEndReason.STOPPED) break
                        if (result == SessionEndReason.END_OF_LIST) break
                    }

                    // Unexpected EOF / drop -> reconnect & stitch seamlessly
                    if (!stopRequested) {
                        if (!reconnectEnabled) {
                            finalStatus = if (hasWrittenAnyData) RecordingStatus.PARTIAL else RecordingStatus.FAILED
                            finalError = "直播流中断，已自动保留已录内容"
                            break
                        }
                        reconnectAttemptInSource += 1
                        totalReconnects += 1
                        if (totalReconnects > maxTotalReconnects) {
                            finalStatus = if (hasWrittenAnyData) RecordingStatus.PARTIAL else RecordingStatus.FAILED
                            finalError = "连续断流重连超时，已保留已录内容"
                            onEvent(finalError)
                            break
                        }
                        if (reconnectAttemptInSource >= maxRetriesPerSource && candidates.size > 1) {
                            sourceIdx = (sourceIdx + 1) % candidates.size
                            reconnectAttemptInSource = 0
                            onEvent("主线中断，已自动切备用线路无缝续录")
                        }
                        item = updateLiveState(item, RecordingStatus.RECONNECTING, totalBytes, totalReconnects, totalSegments)
                        delay(StreamRecorderMath.computeReconnectBackoffMs(reconnectAttemptInSource))
                    }
                } catch (e: IOException) {
                    if (stopRequested) break
                    if (!reconnectEnabled) {
                        finalStatus = if (hasWrittenAnyData) RecordingStatus.PARTIAL else RecordingStatus.FAILED
                        finalError = "网络异常中断，已自动保留已录内容"
                        break
                    }
                    reconnectAttemptInSource += 1
                    totalReconnects += 1
                    if (reconnectAttemptInSource >= maxRetriesPerSource && candidates.size > 1) {
                        sourceIdx = (sourceIdx + 1) % candidates.size
                        reconnectAttemptInSource = 0
                        onEvent("录制连接中断，正切备用线路无缝续录")
                    }
                    runCatching { bufferedOut?.flush() }
                    item = updateLiveState(item, RecordingStatus.RECONNECTING, totalBytes, totalReconnects, totalSegments)
                    if (totalReconnects > maxTotalReconnects) {
                        finalStatus = if (hasWrittenAnyData) RecordingStatus.PARTIAL else RecordingStatus.FAILED
                        finalError = "连续断流重连超时，已保留已录内容"
                        onEvent(finalError)
                        break
                    }
                    delay(StreamRecorderMath.computeReconnectBackoffMs(reconnectAttemptInSource))
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Normal user-initiated stop
        } catch (e: Exception) {
            finalStatus = if (hasWrittenAnyData) RecordingStatus.PARTIAL else RecordingStatus.FAILED
            finalError = e.message?.take(60) ?: "录制异常中断"
        } finally {
            runCatching { bufferedOut?.flush() }
            runCatching { bufferedOut?.close() }
            tickerJob?.cancel()
            tickerJob = null
            stopRequested = false

            val endedAt = System.currentTimeMillis()
            val durationSec = ((endedAt - item.startedAtMs) / 1000L).coerceAtLeast(0L)
            if (totalBytes <= 0L) {
                storageManager.deleteRecordingFile(item.filePathOrUri)
                item.extraPartUris.forEach { storageManager.deleteRecordingFile(it) }
                synchronized(fileLock) {
                    val next = _recordings.value.filterNot { it.id == item.id }
                    _recordings.value = next
                    saveMetadataLocked(next)
                }
                synchronized(stateLock) { activeItem = null }
                _activeSnapshot.value = null
                if (finalError.isBlank()) onEvent("未录到有效视频数据，已自动清理空文件")
            } else {
                val resolvedStatus = when {
                    finalStatus == RecordingStatus.FAILED -> RecordingStatus.PARTIAL
                    else -> finalStatus
                }
                val finished = item.copy(
                    endedAtMs = endedAt,
                    durationSec = durationSec,
                    bytesWritten = totalBytes,
                    reconnectCount = totalReconnects,
                    segmentsStitched = totalSegments,
                    status = resolvedStatus,
                    errorMessage = finalError,
                    recordedFormat = primaryExtension
                )
                synchronized(stateLock) { activeItem = null }
                _activeSnapshot.value = null
                upsertRecordingMetadata(finished)
                val sizeLabel = StreamRecorderMath.formatBytes(totalBytes)
                val durLabel = StreamRecorderMath.formatDuration(durationSec)
                if (settings.format == DvrRecordFormat.MP4_AUTO && !finished.isMp4Container()) {
                    onEvent("录制已完成（$durLabel · $sizeLabel），正在无损秒转 MP4…")
                    exportRecordingToMp4(
                        recordingId = finished.id,
                        replaceOriginal = !settings.keepOriginalAfterRemux
                    )
                } else {
                    onEvent("录制已保存：${finished.channelName}（$durLabel · $sizeLabel）")
                }
            }
        }
    }

    private enum class SessionEndReason {
        STOPPED,
        DROPPED,
        END_OF_LIST,
        LOW_SPACE,
        SWITCH_TO_HLS
    }

    private suspend fun recordHlsSession(
        source: StreamSource,
        output: BufferedOutputStream,
        qualityPolicy: DvrQualityPolicy,
        seenSegmentUrls: LinkedHashSet<String>,
        initialLastSequence: Long,
        onBytes: (addedBytes: Long, addedSegments: Int, isReconnectStitch: Boolean) -> Unit,
        onSequenceAdvance: (Long) -> Unit,
        checkLowSpace: () -> Boolean
    ): SessionEndReason {
        var playlistUrl = source.url
        var lastSeq = initialLastSequence
        var consecutiveEmptyPolls = 0

        // Resolve master playlist according to user's quality policy
        val initialText = fetchText(playlistUrl, source) ?: return SessionEndReason.DROPPED
        if (StreamRecorderMath.isHlsMasterPlaylist(initialText)) {
            val chosenVariant = StreamRecorderMath.parseHlsMasterVariantForPolicy(initialText, playlistUrl, qualityPolicy)
            if (!chosenVariant.isNullOrBlank()) {
                playlistUrl = chosenVariant
            }
        }

        while (coroutineContext.isActive && !stopRequested) {
            val text = fetchText(playlistUrl, source) ?: return SessionEndReason.DROPPED
            if (!StreamRecorderMath.isHlsPlaylistText(text)) return SessionEndReason.DROPPED
            val playlist = StreamRecorderMath.parseHlsMediaPlaylist(text, playlistUrl)

            var wroteAnyInPoll = false
            for (seg in playlist.segments) {
                if (!coroutineContext.isActive || stopRequested) return SessionEndReason.STOPPED
                if (seenSegmentUrls.contains(seg.url)) continue

                if (checkLowSpace()) return SessionEndReason.LOW_SPACE

                val rawBytes = fetchBytes(seg.url, source) ?: return SessionEndReason.DROPPED
                val plainBytes = if (playlist.keyMethod == "AES-128" && playlist.keyUri.isNotBlank()) {
                    decryptAes128Segment(rawBytes, playlist.keyUri, playlist.keyIvHex, seg.sequence, source)
                        ?: rawBytes
                } else {
                    rawBytes
                }

                // Align TS packet boundary on discontinuity or first packet after reconnect
                val writeOffset = if (seg.isDiscontinuity) {
                    StreamRecorderMath.findTsSyncOffset(plainBytes, plainBytes.size).coerceAtLeast(0)
                } else 0
                val writeLen = (plainBytes.size - writeOffset).coerceAtLeast(0)
                if (writeLen > 0) {
                    output.write(plainBytes, writeOffset, writeLen)
                    output.flush()
                    seenSegmentUrls.add(seg.url)
                    trimSeenSet(seenSegmentUrls)
                    if (seg.sequence > lastSeq) {
                        lastSeq = seg.sequence
                        onSequenceAdvance(lastSeq)
                    }
                    onBytes(writeLen.toLong(), 1, false)
                    wroteAnyInPoll = true
                }
            }

            if (playlist.isEndList) return SessionEndReason.END_OF_LIST

            if (!wroteAnyInPoll) {
                consecutiveEmptyPolls += 1
                if (consecutiveEmptyPolls >= MAX_EMPTY_HLS_POLLS) {
                    return SessionEndReason.DROPPED
                }
            } else {
                consecutiveEmptyPolls = 0
            }

            val pollDelayMs = (playlist.targetDurationSec * 500.0).toLong().coerceIn(900L, 4_000L)
            delay(pollDelayMs)
        }
        return SessionEndReason.STOPPED
    }

    private suspend fun recordDirectStreamSession(
        source: StreamSource,
        output: BufferedOutputStream,
        alignTsBoundary: Boolean,
        resumeByteOffset: Long,
        onBytes: (Long) -> Unit,
        onPartRotationNeeded: () -> BufferedOutputStream,
        onStitched: () -> Unit
    ): SessionEndReason {
        val reqBuilder = buildAuthorizedRequest(source.url, source)
        if (resumeByteOffset > 0L) {
            reqBuilder.header("Range", "bytes=$resumeByteOffset-")
        }
        var activeOutput = output
        httpClient.newCall(reqBuilder.build()).execute().use { res ->
            if (!res.isSuccessful && res.code != 206) {
                throw IOException("HTTP ${res.code}")
            }
            val contentType = res.header("Content-Type").orEmpty()
            val bodyTextPeek = contentType.contains("mpegurl", ignoreCase = true)
            if (bodyTextPeek) {
                return SessionEndReason.SWITCH_TO_HLS
            }
            if (resumeByteOffset > 0L && res.code == 200) {
                // Server ignored Range header for a non-TS container -> split cleanly into a playable part
                activeOutput = onPartRotationNeeded()
            }

            val stream = res.body.byteStream()
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var pendingSync = alignTsBoundary
            while (coroutineContext.isActive && !stopRequested) {
                val read = stream.read(buffer)
                if (read == -1) return SessionEndReason.DROPPED
                if (read == 0) continue

                if (pendingSync) {
                    val syncOffset = StreamRecorderMath.findTsSyncOffset(buffer, read)
                    if (syncOffset < 0) {
                        // Keep reading until we hit a clean MPEG-TS 0x47 sync boundary
                        continue
                    }
                    pendingSync = false
                    val writeLen = read - syncOffset
                    activeOutput.write(buffer, syncOffset, writeLen)
                    activeOutput.flush()
                    onStitched()
                    onBytes(writeLen.toLong())
                } else {
                    activeOutput.write(buffer, 0, read)
                    activeOutput.flush()
                    onBytes(read.toLong())
                }
            }
            return SessionEndReason.STOPPED
        }
    }

    private suspend fun resolveSourceForRecording(source: StreamSource): StreamSource? {
        val lower = source.url.lowercase(Locale.US)
        if (YouTubeStreamResolver.isYouTubeUrl(source.url)) {
            val resolved = youtubeResolver.resolve(source.url) ?: return null
            val hls = resolved.hlsManifestUrl?.takeIf { it.isNotBlank() } ?: return null
            return source.copy(
                url = hls,
                engine = EngineType.EXO,
                userAgent = resolved.hlsUserAgent?.takeIf { it.isNotBlank() }
                    ?: ExoPlayerController.DEFAULT_BROWSER_UA,
                referer = "https://www.youtube.com/"
            )
        }
        if (lower.startsWith("http://") || lower.startsWith("https://")) return source
        return null
    }

    private fun buildCandidateSources(channel: Channel, activePlayable: StreamSource?): List<StreamSource> {
        val list = mutableListOf<StreamSource>()
        if (activePlayable != null &&
            (activePlayable.url.startsWith("http://", true) || activePlayable.url.startsWith("https://", true))
        ) {
            list.add(activePlayable)
        }
        val direct = channel.sources.filter { src ->
            val u = src.url.lowercase(Locale.US)
            u.startsWith("http://") || u.startsWith("https://")
        }
        // Prefer direct stream sources (.m3u8/.ts/.mp4/.flv) before web/YouTube pages
        val sortedDirect = direct.sortedBy { src ->
            val u = src.url.lowercase(Locale.US)
            when {
                u.contains(".m3u8") || u.contains(".ts") -> 0
                u.contains(".mp4") || u.contains(".flv") -> 1
                YouTubeStreamResolver.isYouTubeUrl(src.url) -> 2
                else -> 3
            }
        }
        for (src in sortedDirect) {
            if (list.none { it.url == src.url }) list.add(src)
        }
        return list
    }

    private fun fetchText(url: String, source: StreamSource): String? = runCatching {
        httpClient.newCall(buildAuthorizedRequest(url, source).build()).execute().use { res ->
            if (!res.isSuccessful) return@use null
            val src = res.body.source()
            val buf = okio.Buffer()
            var total = 0L
            while (total < MAX_PLAYLIST_BYTES) {
                val chunk = src.read(buf, minOf(32_768L, MAX_PLAYLIST_BYTES - total))
                if (chunk <= 0L) break
                total += chunk
            }
            buf.readUtf8()
        }
    }.getOrNull()

    private fun fetchBytes(url: String, source: StreamSource): ByteArray? = runCatching {
        httpClient.newCall(buildAuthorizedRequest(url, source).build()).execute().use { res ->
            if (!res.isSuccessful) return@use null
            val src = res.body.source()
            val buf = okio.Buffer()
            var total = 0L
            while (total < MAX_KEY_BYTES) {
                val chunk = src.read(buf, minOf(8_192L, MAX_KEY_BYTES - total))
                if (chunk <= 0L) break
                total += chunk
            }
            buf.readByteArray()
        }
    }.getOrNull()

    private fun decryptAes128Segment(
        encrypted: ByteArray,
        keyUri: String,
        ivHex: String,
        sequence: Long,
        source: StreamSource
    ): ByteArray? = runCatching {
        val keyBytes = keyCache[keyUri] ?: fetchBytes(keyUri, source)?.also {
            if (it.size == 16) keyCache[keyUri] = it
        } ?: return null
        if (keyBytes.size != 16) return null
        val ivBytes = StreamRecorderMath.hexToBytes16(ivHex, sequence)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        cipher.doFinal(encrypted)
    }.getOrNull()

    private fun buildAuthorizedRequest(url: String, source: StreamSource): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", source.userAgent.ifBlank { ExoPlayerController.DEFAULT_BROWSER_UA })
            .header("Accept", "*/*")
        if (source.referer.isNotBlank()) {
            builder.header("Referer", source.referer)
        }
        return builder
    }

    private fun updateLiveState(
        current: RecordingItem,
        status: RecordingStatus,
        bytes: Long,
        reconnects: Int,
        segments: Int
    ): RecordingItem {
        val next = synchronized(stateLock) {
            val base = activeItem ?: current
            val elapsedSec = ((System.currentTimeMillis() - base.startedAtMs) / 1000L).coerceAtLeast(0L)
            base.copy(
                status = status,
                durationSec = elapsedSec,
                bytesWritten = bytes,
                reconnectCount = reconnects,
                segmentsStitched = segments
            ).also { activeItem = it }
        }
        publishActiveSnapshot(next)
        return next
    }

    private fun publishActiveSnapshot(item: RecordingItem) {
        _activeSnapshot.value = ActiveRecordingSnapshot(
            id = item.id,
            channelId = item.channelId,
            channelName = item.channelName,
            programTitle = item.programTitle,
            storageLabel = item.storageLabel,
            status = item.status,
            durationSec = item.durationSec,
            bytesWritten = item.bytesWritten,
            reconnectCount = item.reconnectCount,
            segmentsStitched = item.segmentsStitched,
            plannedEndAtMs = item.plannedEndAtMs,
            formatLabel = item.resolvedExtension().uppercase(Locale.US)
        )
    }

    private fun trimSeenSet(seen: LinkedHashSet<String>) {
        while (seen.size > MAX_SEEN_SEGMENTS) {
            val it = seen.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            } else break
        }
    }

    private suspend fun loadAndRecoverMetadata() {
        val fromRoom = recordingDao?.let { dao ->
            runCatching { dao.getAll().map { it.toModel() } }.getOrNull()
        }
        val raw: List<RecordingItem> = when {
            !fromRoom.isNullOrEmpty() -> fromRoom
            metadataFile.exists() -> runCatching {
                JsonCodec.json.decodeFromString(
                    ListSerializer(RecordingItem.serializer()),
                    metadataFile.readText(Charsets.UTF_8)
                )
            }.getOrNull().orEmpty()
            else -> emptyList()
        }
        if (raw.isEmpty()) return
        var changed = fromRoom.isNullOrEmpty() && metadataFile.exists()
        val recovered = raw.mapNotNull { item ->
            if (item.status == RecordingStatus.RECORDING || item.status == RecordingStatus.RECONNECTING) {
                changed = true
                val actualSize = item.allPlayableUris().sumOf { storageManager.getFileSizeBytes(it) }
                if (actualSize <= 0L) {
                    null
                } else {
                    item.copy(
                        status = RecordingStatus.PARTIAL,
                        bytesWritten = actualSize,
                        endedAtMs = if (item.endedAtMs > 0L) item.endedAtMs else System.currentTimeMillis(),
                        errorMessage = "上次应用退出前已自动保存"
                    )
                }
            } else item
        }
        val sorted = recovered.sortedByDescending { it.startedAtMs }
        synchronized(fileLock) {
            // Merge recovered items underneath any brand-new recording started before async load completed
            val existing = _recordings.value
            val merged = if (existing.isEmpty()) {
                sorted
            } else {
                val existingIds = existing.mapTo(HashSet()) { it.id }
                (existing + sorted.filterNot { it.id in existingIds }).sortedByDescending { it.startedAtMs }
            }
            _recordings.value = merged
            if (changed) saveMetadataLocked(merged)
        }
    }

    private fun upsertRecordingMetadata(item: RecordingItem) {
        synchronized(fileLock) {
            val current = _recordings.value.toMutableList()
            val idx = current.indexOfFirst { it.id == item.id }
            if (idx >= 0) current[idx] = item else current.add(0, item)
            val sorted = current.sortedByDescending { it.startedAtMs }
            _recordings.value = sorted
            saveMetadataLocked(sorted)
        }
    }

    private fun updateRecordingMetadata(
        recordingId: String,
        fallback: RecordingItem,
        transform: (RecordingItem) -> RecordingItem
    ) {
        synchronized(fileLock) {
            val current = _recordings.value.toMutableList()
            val idx = current.indexOfFirst { it.id == recordingId }
            val updated = transform(if (idx >= 0) current[idx] else fallback)
            if (idx >= 0) current[idx] = updated else current.add(0, updated)
            val sorted = current.sortedByDescending { it.startedAtMs }
            _recordings.value = sorted
            saveMetadataLocked(sorted)
        }
    }

    private fun saveMetadataLocked(items: List<RecordingItem>) {
        val snapshot = items.toList()
        val dao = recordingDao
        if (dao != null) {
            persistScope.launch {
                runCatching {
                    dao.replaceAll(snapshot.map(RecordingEntity::fromModel))
                }
                if (metadataFile.exists()) runCatching { metadataFile.delete() }
            }
            return
        }
        persistScope.launch {
            runCatching {
                val json = JsonCodec.json.encodeToString(ListSerializer(RecordingItem.serializer()), snapshot)
                val tmp = File(metadataFile.parentFile, "${metadataFile.name}.tmp")
                tmp.writeText(json, Charsets.UTF_8)
                if (!tmp.renameTo(metadataFile)) {
                    if (metadataFile.exists()) metadataFile.delete()
                    if (!tmp.renameTo(metadataFile)) {
                        metadataFile.writeText(json, Charsets.UTF_8)
                        tmp.delete()
                    }
                }
            }
        }
    }

    companion object {
        private const val METADATA_FILE_NAME = "dvr_recordings.json"
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val MAX_SEEN_SEGMENTS = 180
        private const val MAX_RETRIES_PER_SOURCE = 3
        private const val MAX_TOTAL_RECONNECTS = 60
        private const val MAX_EMPTY_HLS_POLLS = 14
        private const val MAX_PLAYLIST_BYTES = 2L * 1024L * 1024L
        private const val MAX_KEY_BYTES = 64L * 1024L
    }
}
