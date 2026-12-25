package com.example.server

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.example.data.Repository
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.SourceType
import com.example.model.StreamSource
import com.example.model.UserScript
import com.example.player.YouTubeStreamResolver
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.BindException
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.HashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class LocalWebServer(
    private val context: Context,
    private val repository: Repository,
    private val remoteListener: RemoteControlListener,
    port: Int = DEFAULT_PORT
) : NanoHTTPD(port) {

    data class SourceStatusOption(
        val index: Int,
        val label: String,
        val engine: String,
        val health: String
    )

    data class PlayerStatusSnapshot(
        val channelId: String = "",
        val channelName: String = "",
        val channelGroup: String = "",
        val channelNumber: Int = 0,
        val totalChannels: Int = 0,
        val favoriteCount: Int = 0,
        val isFavorite: Boolean = false,
        val sourceIndex: Int = 0,
        val sourceTotal: Int = 0,
        val sourceLabel: String = "",
        val sourceHealth: String = "",
        val engineType: String = "",
        val quality: String = "",
        val isPaused: Boolean = false,
        val isMuted: Boolean = false,
        val isRawMode: Boolean = false,
        val volumePercent: Int = 0,
        val brightnessPercent: Int = 50,
        val resizeModeLabel: String = "",
        val decoderLabel: String = "",
        val webRenderLabel: String = "",
        val autoTakeoverLabel: String = "",
        val sleepTimerRemainingMinutes: Int = 0,
        val currentProgram: String = "",
        val nextProgram: String = "",
        val previousChannelId: String = "",
        val previousChannelName: String = "",
        val previousChannelNumber: Int = 0,
        val isRecording: Boolean = false,
        val recordingChannelId: String = "",
        val recordingChannelName: String = "",
        val recordingDurationSec: Long = 0L,
        val recordingBytes: Long = 0L,
        val recordingReconnectCount: Int = 0,
        val recordingFormat: String = "TS",
        val sources: List<SourceStatusOption> = emptyList()
    )

    interface RemoteControlListener {
        fun onRemoteUp()
        fun onRemoteDown()
        fun onRemoteNextSource()
        fun onRemoteToggleRawMode()
        fun onRemoteReload()
        fun onRemotePlayChannel(channelId: String)

        fun getStatusSnapshot(): PlayerStatusSnapshot = PlayerStatusSnapshot()
        fun getSourceHealthLabel(url: String): String = ""
        fun onRemoteTogglePlayPause() = Unit
        fun onRemoteToggleMute() = Unit
        fun onRemoteSetVolume(percent: Int) = Unit
        fun onRemoteSetBrightness(percent: Int) = Unit
        fun onRemoteSelectSource(sourceIndex: Int) = Unit
        fun onRemoteCycleResizeMode() = Unit
        fun onRemoteToggleDecoder() = Unit
        fun onRemoteToggleFavorite(channelId: String): Boolean = false
        fun onRemoteSetSleepTimer(minutes: Int) = Unit
        fun onRemoteResetSourceHealth() = Unit
        fun onRemoteTogglePip() = Unit
        fun onRemoteSyncEpg() = Unit
        fun onActiveClientsChanged(activeCount: Int) = Unit
        fun onRemoteCast(channel: Channel, savedToFavorites: Boolean) = Unit
        fun onRemoteLastChannel() = Unit
        fun onRemoteKey(keyName: String) = Unit
        fun onRemoteToggleDrawer() = Unit
        fun onRemoteOpenSources() = Unit
        fun onRemoteToggleManage() = Unit
        fun onRemoteFavoriteCurrent() = Unit
        fun onRemoteAdjustVolume(deltaStep: Int) = Unit
        fun onRemoteJumpNumber(channelNumber: Int) = Unit
        fun onRemoteToggleRecord() = Unit
        fun onRemoteStartRecord(channelId: String, durationMinutes: Int): Boolean = false
        fun onRemoteStopRecord(): Boolean = false
        fun onRemoteDeleteRecording(recordingId: String): Boolean = false
        fun onRemoteExportRecordingMp4(recordingId: String, replaceOriginal: Boolean): Boolean = false
        fun getDvrSettingsSnapshot(): Map<String, Any> = emptyMap()
        fun onRemoteUpdateDvrSettings(format: String?, keepOriginal: Boolean?, qualityPolicy: String?, reconnectPolicy: String?, minFreeSpaceMb: Int?): Boolean = false
        fun getRecordingsSnapshot(): List<Map<String, Any>> = emptyList()
    }

    private val appContext = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gson: Gson = GsonBuilder().create()
    private val startedAtElapsedMs = SystemClock.elapsedRealtime()
    private val activeClients = ConcurrentHashMap<String, Long>()
    @Volatile private var lastReportedClientCount = -1

    var boundPort: Int = port
        private set

    init {
        val baseDir = context.cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: ".")
        val tempDir = File(baseDir, "nanohttpd_tmp")
        setTempFileManagerFactory(AppCacheTempFileManagerFactory(tempDir))
    }

    override fun start() {
        start(SOCKET_READ_TIMEOUT, false)
        boundPort = if (listeningPort > 0) listeningPort else boundPort
    }

    override fun stop() {
        activeClients.clear()
        reportActiveClientsIfChanged(0)
        super.stop()
    }

    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) {
            return applySecurityAndCorsHeaders(
                session,
                newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, "")
            )
        }

        val uri = session.uri.orEmpty().trimEnd('/').ifEmpty { "/" }
        recordClientHeartbeat(session, uri)

        return try {
            val response = when {
                session.method == Method.GET && (uri == "/" || uri == "/index.html") -> {
                    serveWebConsole()
                }
                session.method == Method.GET && uri == "/api/status" -> {
                    handleGetStatus()
                }
                session.method == Method.GET && uri == "/api/channels" -> {
                    handleGetChannels()
                }
                session.method == Method.POST && uri == "/api/channels" -> {
                    handlePostChannels(session)
                }
                session.method == Method.DELETE && uri == "/api/channels" -> {
                    handleDeleteChannel(session)
                }
                session.method == Method.POST && uri == "/api/favorites" -> {
                    handlePostFavorites(session)
                }
                session.method == Method.POST && uri == "/api/import" -> {
                    handlePostImport(session)
                }
                session.method == Method.POST && uri == "/api/import/text" -> {
                    handlePostImportText(session)
                }
                session.method == Method.POST && uri == "/api/import/url" -> {
                    handlePostImportUrl(session)
                }
                session.method == Method.GET && uri == "/api/export/txt" -> {
                    handleExportTxt(session)
                }
                session.method == Method.GET && uri == "/api/export/m3u" -> {
                    handleExportM3u()
                }
                session.method == Method.GET && uri == "/api/export/json" -> {
                    handleExportJsonBackup()
                }
                session.method == Method.POST && uri == "/api/backup/restore" -> {
                    handleRestoreJsonBackup(session)
                }
                session.method == Method.GET && uri == "/api/scripts" -> {
                    handleGetScripts()
                }
                session.method == Method.POST && uri == "/api/scripts" -> {
                    handlePostScripts(session)
                }
                session.method == Method.GET && uri == "/api/subscription" -> {
                    handleGetSubscription()
                }
                session.method == Method.POST && uri == "/api/subscription/sync" -> {
                    handlePostSubscriptionSync(session)
                }
                session.method == Method.POST && uri == "/api/subscription/epg" -> {
                    handlePostSyncEpg()
                }
                session.method == Method.POST && uri == "/api/system/restore-builtin" -> {
                    handlePostRestoreBuiltin(session)
                }
                session.method == Method.POST && uri == "/api/system/reset" -> {
                    handlePostSystemReset()
                }
                session.method == Method.POST && uri == "/api/cast" -> {
                    handlePostCast(session)
                }
                session.method == Method.GET && uri == "/api/recordings" -> {
                    handleGetRecordings()
                }
                session.method == Method.POST && uri == "/api/record/start" -> {
                    handlePostRecordStart(session)
                }
                session.method == Method.POST && uri == "/api/record/stop" -> {
                    handlePostRecordStop()
                }
                session.method == Method.POST && uri == "/api/record/delete" -> {
                    handlePostRecordDelete(session)
                }
                session.method == Method.POST && uri == "/api/record/export-mp4" -> {
                    handlePostRecordExportMp4(session)
                }
                session.method == Method.GET && uri == "/api/dvr/settings" -> {
                    handleGetDvrSettings()
                }
                session.method == Method.POST && uri == "/api/dvr/settings" -> {
                    handlePostDvrSettings(session)
                }
                session.method == Method.POST && uri == "/api/remote" -> {
                    handlePostRemote(session)
                }
                else -> {
                    jsonResponse(Response.Status.NOT_FOUND, mapOf("ok" to false, "error" to "API not found: $uri"))
                }
            }
            applySecurityAndCorsHeaders(session, response)
        } catch (e: Exception) {
            applySecurityAndCorsHeaders(
                session,
                jsonResponse(
                    Response.Status.INTERNAL_ERROR,
                    mapOf("ok" to false, "error" to (e.message ?: "Internal server error"))
                )
            )
        }
    }

    private fun recordClientHeartbeat(session: IHTTPSession, uri: String) {
        if (uri == "/favicon.ico") return
        val ip = session.headers["remote-addr"]
            ?: session.headers["http-client-ip"]
            ?: session.remoteIpAddress
            ?: return
        val uaHash = session.headers["user-agent"]?.hashCode() ?: 0
        val clientKey = "$ip#$uaHash"
        val now = SystemClock.elapsedRealtime()
        activeClients[clientKey] = now
        val cutoff = now - CLIENT_ACTIVE_WINDOW_MS
        activeClients.entries.removeIf { it.value < cutoff }
        reportActiveClientsIfChanged(activeClients.size)
    }

    private fun reportActiveClientsIfChanged(count: Int) {
        if (count == lastReportedClientCount) return
        lastReportedClientCount = count
        mainHandler.post { remoteListener.onActiveClientsChanged(count) }
    }

    private fun serveWebConsole(): Response {
        val htmlBytes = appContext.assets.open(WEB_ASSET_PATH).use { it.readBytes() }
        val html = String(htmlBytes, Charsets.UTF_8)
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun handleGetStatus(): Response {
        val snapshot = runCatching { remoteListener.getStatusSnapshot() }.getOrDefault(PlayerStatusSnapshot())
        val channels = runBlocking(Dispatchers.IO) { repository.getChannelsSnapshot() }
        val config = runBlocking(Dispatchers.IO) { repository.getConfigSnapshot() }
        val sourceCount = channels.sumOf { it.sources.size }
        val now = SystemClock.elapsedRealtime()
        val cutoff = now - CLIENT_ACTIVE_WINDOW_MS
        activeClients.entries.removeIf { it.value < cutoff }
        val uptimeSec = ((now - startedAtElapsedMs) / 1000L).coerceAtLeast(0L)
        reportActiveClientsIfChanged(activeClients.size)

        val (dismissedCh, dismissedSrc) = repository.getDismissedBuiltinCounts()
        return jsonResponse(
            Response.Status.OK,
            mapOf(
                "ok" to true,
                "status" to snapshot,
                "channelCount" to channels.size,
                "sourceCount" to sourceCount,
                "favoriteCount" to config.favoriteChannelIds.size,
                "favorites" to config.favoriteChannelIds,
                "lastSyncTimestampMs" to config.lastSyncTimestampMs,
                "subscriptionCount" to config.subscriptions.size,
                "dismissedBuiltinChannels" to dismissedCh,
                "dismissedBuiltinSources" to dismissedSrc,
                "activeClients" to activeClients.size,
                "uptimeSec" to uptimeSec,
                "port" to boundPort
            )
        )
    }

    private fun handleGetChannels(): Response {
        val channels = runBlocking(Dispatchers.IO) { repository.getChannelsSnapshot() }
        val favIds = repository.getFavoriteChannelIdsSnapshot()
        val groups = channels.map { it.group }.distinct()
        val payload = channels.mapIndexed { index, ch ->
            val (curProg, _) = repository.getCurrentAndNextProgram(ch)
            val sourcesPayload = ch.sources.map { s ->
                mapOf(
                    "url" to s.url,
                    "engine" to s.engine.name,
                    "userAgent" to s.userAgent,
                    "referer" to s.referer,
                    "label" to s.label,
                    "health" to runCatching { remoteListener.getSourceHealthLabel(s.url) }.getOrDefault("")
                )
            }
            mapOf(
                "number" to (index + 1),
                "id" to ch.id,
                "name" to ch.name,
                "group" to ch.group,
                "logo" to ch.logo,
                "sourceType" to ch.sourceType.name,
                "isFavorite" to (ch.id in favIds),
                "currentProgram" to curProg?.title.orEmpty(),
                "sources" to sourcesPayload
            )
        }
        val (dismissedCh, dismissedSrc) = repository.getDismissedBuiltinCounts()
        return jsonResponse(
            Response.Status.OK,
            mapOf(
                "ok" to true,
                "channels" to payload,
                "groups" to groups,
                "favoriteIds" to favIds.toList(),
                "dismissedBuiltinChannels" to dismissedCh,
                "dismissedBuiltinSources" to dismissedSrc
            )
        )
    }

    private fun handlePostChannels(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "请求体不能为空"))
        }
        val req = runCatching { gson.fromJson(body, ChannelMutationRequest::class.java) }.getOrNull()
            ?: return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "JSON 格式错误"))

        val action = req.action?.lowercase(Locale.ROOT)?.trim().orEmpty()
        if (action == "delete") {
            val targetId = req.id?.trim().orEmpty()
            if (targetId.isBlank()) {
                return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "缺少频道 ID"))
            }
            val removed = runBlocking(Dispatchers.IO) { repository.removeChannel(targetId) }
            return jsonResponse(Response.Status.OK, mapOf("ok" to removed, "deletedId" to targetId))
        }
        if (action == "batch_delete") {
            val ids = req.ids.orEmpty().map { it.trim() }.filter { it.isNotBlank() }.distinct().take(MAX_BATCH_DELETE)
            if (ids.isEmpty()) {
                return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "请先选择要删除的频道"))
            }
            var deleted = 0
            runBlocking(Dispatchers.IO) {
                for (id in ids) {
                    if (repository.removeChannel(id)) deleted++
                }
            }
            return jsonResponse(Response.Status.OK, mapOf("ok" to (deleted > 0), "deletedCount" to deleted))
        }
        if (action == "delete_source") {
            val targetId = req.id?.trim().orEmpty()
            val sourceIndex = req.sourceIndex ?: -1
            if (targetId.isBlank() || sourceIndex < 0) {
                return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "缺少有效的频道 ID 或线路序号"))
            }
            val (removed, channelRemoved) = runBlocking(Dispatchers.IO) {
                repository.removeChannelSource(targetId, sourceIndex)
            }
            return jsonResponse(
                Response.Status.OK,
                mapOf(
                    "ok" to removed,
                    "deletedId" to targetId,
                    "sourceIndex" to sourceIndex,
                    "channelRemoved" to channelRemoved
                )
            )
        }

        val chDto = req.channel ?: req.toChannelPayload()
        val name = chDto.name?.trim().orEmpty()
        if (name.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "频道名称不能为空"))
        }

        val sources = chDto.sources.orEmpty().mapIndexedNotNull { idx, s ->
            val url = s.url?.trim().orEmpty()
            if (!isAllowedStreamOrWebUrl(url)) null else StreamSource(
                url = url,
                engine = parseEngineType(s.engine),
                userAgent = s.userAgent?.trim().orEmpty(),
                referer = s.referer?.trim().orEmpty(),
                label = s.label?.trim()?.ifBlank { null } ?: "线路${idx + 1}"
            )
        }.toMutableList()

        if (sources.isEmpty()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "至少需要一条有效 http/https 播放地址"))
        }

        val safeLogo = chDto.logo?.trim().orEmpty().takeIf { it.isEmpty() || isHttpUrl(it) }.orEmpty()
        val channel = Channel(
            id = chDto.id?.trim().orEmpty(),
            name = name,
            group = chDto.group?.trim()?.ifBlank { null } ?: Repository.DEFAULT_WEB_GROUP,
            logo = safeLogo,
            sources = sources,
            sourceType = SourceType.CUSTOM
        )

        runBlocking(Dispatchers.IO) {
            repository.addOrUpdateCustomChannel(channel)
        }
        return jsonResponse(Response.Status.OK, mapOf("ok" to true))
    }

    private fun handleDeleteChannel(session: IHTTPSession): Response {
        val targetId = session.parms["id"]?.trim().orEmpty()
        if (targetId.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "缺少频道 ID"))
        }
        val removed = runBlocking(Dispatchers.IO) { repository.removeChannel(targetId) }
        return jsonResponse(Response.Status.OK, mapOf("ok" to removed, "deletedId" to targetId))
    }

    private fun handlePostFavorites(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        val req = runCatching { gson.fromJson(body, FavoriteRequest::class.java) }.getOrNull()
        val channelId = req?.channelId?.trim().orEmpty()
        if (channelId.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "缺少频道 ID"))
        }
        val isFav = runBlocking(Dispatchers.IO) { repository.toggleFavoriteChannel(channelId) }
        mainHandler.post { remoteListener.onRemoteToggleFavorite(channelId) }
        return jsonResponse(
            Response.Status.OK,
            mapOf(
                "ok" to true,
                "channelId" to channelId,
                "isFavorite" to isFav,
                "favoriteCount" to repository.getFavoriteChannelIdsSnapshot().size
            )
        )
    }

    private fun handlePostImport(session: IHTTPSession): Response {
        val rawBody = readUtf8Body(session)
        if (rawBody.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "导入文本为空"))
        }

        val (textToImport, customGroup) = if (rawBody.trimStart().startsWith("{")) {
            val dto = runCatching { gson.fromJson(rawBody, ImportRequest::class.java) }.getOrNull()
            val content = dto?.content.orEmpty()
            val grp = dto?.group?.trim()?.ifBlank { null }
            content to grp
        } else {
            rawBody to null
        }

        if (textToImport.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "未检测到可导入内容"))
        }

        val trimmedStart = textToImport.removePrefix("\uFEFF").trimStart()
        val detectedFormat = when {
            trimmedStart.startsWith("[") || trimmedStart.startsWith("{") -> "json"
            textToImport.contains("#EXTM3U", ignoreCase = true) ||
                textToImport.contains("#EXTINF", ignoreCase = true) -> "m3u"
            textToImport.contains(",#genre#", ignoreCase = true) -> "txt"
            else -> "tvauto"
        }

        val (importedChannels, importedSources) = runBlocking(Dispatchers.IO) {
            repository.importMixedPlaylist(
                rawContent = textToImport,
                defaultGroup = customGroup ?: Repository.DEFAULT_WEB_GROUP,
                replaceExistingCustom = false
            )
        }

        return jsonResponse(
            Response.Status.OK,
            mapOf(
                "ok" to (importedChannels > 0),
                "importedCount" to importedChannels,
                "channels" to importedChannels,
                "sources" to importedSources,
                "format" to detectedFormat
            )
        )
    }

    private fun handlePostImportText(session: IHTTPSession): Response {
        val rawBody = readJsonBody(session)
        if (rawBody.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "请求体不能为空"))
        }
        val req = runCatching { gson.fromJson(rawBody, ImportTextRequest::class.java) }.getOrNull()
            ?: return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "JSON 格式错误"))
        val content = req.content.orEmpty()
        if (content.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "导入内容不能为空"))
        }
        val group = req.group?.trim()?.ifBlank { null } ?: Repository.GROUP_CUSTOM
        val replace = req.replace ?: false
        val (channels, sources) = runBlocking(Dispatchers.IO) {
            repository.importMixedPlaylist(
                rawContent = content,
                defaultGroup = group,
                replaceExistingCustom = replace
            )
        }
        return jsonResponse(
            Response.Status.OK,
            mapOf(
                "ok" to (channels > 0),
                "channels" to channels,
                "sources" to sources
            )
        )
    }

    private fun handlePostImportUrl(session: IHTTPSession): Response {
        val rawBody = readJsonBody(session)
        if (rawBody.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "请求体不能为空"))
        }
        val req = runCatching { gson.fromJson(rawBody, ImportUrlRequest::class.java) }.getOrNull()
            ?: return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "JSON 格式错误"))
        val url = req.url?.trim().orEmpty()
        if (!isHttpUrl(url)) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "仅支持有效的 http/https 订阅链接"))
        }
        val rawGroup = req.group?.trim().orEmpty()
        val group = rawGroup.ifBlank { Repository.GROUP_CUSTOM }
        val subscribe = req.subscribe ?: true
        if (YouTubeStreamResolver.isYouTubeUrl(url)) {
            val ytGroup = rawGroup.ifBlank { Repository.GROUP_YOUTUBE }
            val normalized = YouTubeStreamResolver.normalizeYouTubeUrl(url)
            val outcome = runBlocking(Dispatchers.IO) {
                runCatching {
                    val resolver = YouTubeStreamResolver()
                    val title = resolver.fetchFriendlyTitle(normalized)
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
                    if (subscribe) {
                        repository.updateConfig { cfg ->
                            cfg.copy(favoriteChannelIds = cfg.favoriteChannelIds + channelId)
                        }
                    }
                    channel
                }
            }
            return outcome.fold(
                onSuccess = { ch ->
                    jsonResponse(
                        Response.Status.OK,
                        mapOf(
                            "ok" to true,
                            "channels" to 1,
                            "sources" to 1,
                            "name" to ch.name,
                            "group" to ch.group,
                            "youtube" to true
                        )
                    )
                },
                onFailure = { err ->
                    jsonResponse(
                        Response.Status.BAD_REQUEST,
                        mapOf("ok" to false, "error" to (err.message ?: "YouTube 链接导入失败"))
                    )
                }
            )
        }
        val outcome = runBlocking(Dispatchers.IO) {
            runCatching {
                repository.importFromUrl(
                    playlistUrl = url,
                    defaultGroup = group,
                    saveAsSubscription = subscribe
                )
            }
        }
        return outcome.fold(
            onSuccess = { (channels, sources) ->
                jsonResponse(
                    Response.Status.OK,
                    mapOf(
                        "ok" to (channels > 0),
                        "channels" to channels,
                        "sources" to sources
                    )
                )
            },
            onFailure = { err ->
                jsonResponse(
                    Response.Status.BAD_REQUEST,
                    mapOf("ok" to false, "error" to (err.message ?: "远程链接导入失败"))
                )
            }
        )
    }

    private fun handleExportTxt(session: IHTTPSession): Response {
        val onlyWeb = session.parms["scope"]?.equals("web", ignoreCase = true) == true
        val txt = runBlocking(Dispatchers.IO) { repository.exportTvAutoText(onlyWebOrCustom = onlyWeb) }
        val fileName = "tiviauto_channels_${currentDateStamp()}.txt"
        return newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", txt).apply {
            addHeader("Content-Disposition", "attachment; filename=\"$fileName\"")
        }
    }

    private fun handleExportM3u(): Response {
        val channels = runBlocking(Dispatchers.IO) { repository.getChannelsSnapshot() }
        val sb = StringBuilder("#EXTM3U\n")
        for (ch in channels) {
            for (src in ch.sources) {
                sb.append("#EXTINF:-1")
                if (ch.logo.isNotBlank()) {
                    sb.append(" tvg-logo=\"").append(sanitizeM3uAttr(ch.logo)).append("\"")
                }
                sb.append(" group-title=\"").append(sanitizeM3uAttr(ch.group)).append("\"")
                if (src.userAgent.isNotBlank()) {
                    sb.append(" http-user-agent=\"").append(sanitizeM3uAttr(src.userAgent)).append("\"")
                }
                if (src.referer.isNotBlank()) {
                    sb.append(" http-referrer=\"").append(sanitizeM3uAttr(src.referer)).append("\"")
                }
                sb.append(",").append(sanitizeM3uValue(ch.name)).append('\n')
                sb.append(sanitizeM3uValue(src.url)).append('\n')
            }
        }
        val fileName = "tiviauto_channels_${currentDateStamp()}.m3u"
        return newFixedLengthResponse(
            Response.Status.OK,
            "audio/x-mpegurl; charset=utf-8",
            sb.toString()
        ).apply {
            addHeader("Content-Disposition", "attachment; filename=\"$fileName\"")
        }
    }

    private fun handleExportJsonBackup(): Response {
        val backup = runBlocking(Dispatchers.IO) {
            val channels = repository.getChannelsSnapshot()
            val scripts = repository.getScriptsSnapshot()
            val config = repository.getConfigSnapshot()
            mapOf(
                "schema" to "tiviauto-backup-v1",
                "exportedAt" to System.currentTimeMillis(),
                "customChannels" to channels.filter { it.sourceType == SourceType.CUSTOM },
                "channels" to channels,
                "scripts" to scripts,
                "subscriptions" to config.subscriptions,
                "autoRefreshMinutes" to config.autoRefreshMinutes,
                "favorites" to config.favoriteChannelIds
            )
        }
        val fileName = "tiviauto_backup_${currentDateStamp()}.json"
        return newFixedLengthResponse(
            Response.Status.OK,
            "application/json; charset=utf-8",
            gson.toJson(backup)
        ).apply {
            addHeader("Content-Disposition", "attachment; filename=\"$fileName\"")
        }
    }

    private fun handleRestoreJsonBackup(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "备份内容为空"))
        }
        val req = runCatching { gson.fromJson(body, BackupRestoreRequest::class.java) }.getOrNull()
            ?: return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "备份 JSON 格式错误"))

        var restoredChannels = 0
        var restoredScripts = 0
        runBlocking(Dispatchers.IO) {
            val channelList = req.customChannels.takeIf { !it.isNullOrEmpty() } ?: req.channels.orEmpty()
            for (ch in channelList) {
                val cleanName = ch.name?.trim().orEmpty()
                val cleanSources = ch.sources.orEmpty().mapIndexedNotNull { idx, s ->
                    val u = s.url?.trim().orEmpty()
                    if (!isAllowedStreamOrWebUrl(u)) null else StreamSource(
                        url = u,
                        engine = parseEngineType(s.engine),
                        userAgent = s.userAgent?.trim().orEmpty(),
                        referer = s.referer?.trim().orEmpty(),
                        label = s.label?.trim()?.ifBlank { null } ?: "线路${idx + 1}"
                    )
                }.toMutableList()
                if (cleanName.isNotBlank() && cleanSources.isNotEmpty()) {
                    val safeLogo = ch.logo?.trim().orEmpty().takeIf { it.isEmpty() || isHttpUrl(it) }.orEmpty()
                    repository.addOrUpdateCustomChannel(
                        Channel(
                            id = ch.id?.trim().orEmpty(),
                            name = cleanName,
                            group = ch.group?.trim()?.ifBlank { null } ?: Repository.GROUP_CUSTOM,
                            logo = safeLogo,
                            sources = cleanSources,
                            sourceType = SourceType.CUSTOM
                        )
                    )
                    restoredChannels++
                }
            }
            for (s in req.scripts.orEmpty()) {
                val name = s.name?.trim().orEmpty()
                val match = s.matchPattern?.trim().orEmpty()
                val code = s.jsCode.orEmpty()
                if (name.isNotBlank() && match.isNotBlank() && code.isNotBlank()) {
                    repository.saveScript(
                        UserScript(
                            id = s.id?.trim().orEmpty(),
                            name = name,
                            matchPattern = match,
                            jsCode = code,
                            enabled = s.enabled ?: true
                        )
                    )
                    restoredScripts++
                }
            }
            val safeSubs = req.subscriptions?.map { it.trim() }?.filter { isHttpUrl(it) }
            val safeFavs = req.favorites?.map { it.trim() }?.filter { it.isNotBlank() }
            if (safeSubs != null || req.autoRefreshMinutes != null || safeFavs != null) {
                repository.updateConfig { cur ->
                    cur.copy(
                        subscriptions = safeSubs ?: cur.subscriptions,
                        autoRefreshMinutes = req.autoRefreshMinutes?.coerceIn(0, 1440) ?: cur.autoRefreshMinutes,
                        favoriteChannelIds = safeFavs?.distinct() ?: cur.favoriteChannelIds
                    )
                }
            }
        }
        return jsonResponse(
            Response.Status.OK,
            mapOf(
                "ok" to true,
                "restoredChannels" to restoredChannels,
                "restoredScripts" to restoredScripts
            )
        )
    }

    private fun handleGetScripts(): Response {
        val scripts = runBlocking(Dispatchers.IO) { repository.getScriptsSnapshot() }
        return jsonResponse(Response.Status.OK, mapOf("ok" to true, "scripts" to scripts))
    }

    private fun handlePostScripts(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "请求体不能为空"))
        }
        val req = runCatching { gson.fromJson(body, ScriptMutationRequest::class.java) }.getOrNull()
            ?: return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "JSON 格式错误"))

        val action = req.action?.lowercase(Locale.ROOT)?.trim().orEmpty()
        when (action) {
            "delete" -> {
                val id = req.id?.trim().orEmpty()
                if (id.isBlank()) {
                    return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "缺少脚本 ID"))
                }
                val removed = runBlocking(Dispatchers.IO) { repository.deleteScript(id) }
                return jsonResponse(Response.Status.OK, mapOf("ok" to removed))
            }
            "toggle" -> {
                val id = req.id?.trim().orEmpty()
                val enabled = req.enabled ?: true
                if (id.isBlank()) {
                    return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "缺少脚本 ID"))
                }
                val toggled = runBlocking(Dispatchers.IO) { repository.toggleScript(id, enabled) }
                return jsonResponse(Response.Status.OK, mapOf("ok" to toggled))
            }
            else -> {
                val dto = req.script ?: req.toScriptPayload()
                val name = dto.name?.trim().orEmpty()
                val matchPattern = dto.matchPattern?.trim().orEmpty()
                val jsCode = dto.jsCode.orEmpty()
                if (name.isBlank() || matchPattern.isBlank() || jsCode.isBlank()) {
                    return jsonResponse(
                        Response.Status.BAD_REQUEST,
                        mapOf("ok" to false, "error" to "脚本名称、匹配规则和 JS 代码不能为空")
                    )
                }
                val script = UserScript(
                    id = dto.id?.trim().orEmpty(),
                    name = name,
                    matchPattern = matchPattern,
                    jsCode = jsCode,
                    enabled = dto.enabled ?: true
                )
                runBlocking(Dispatchers.IO) { repository.saveScript(script) }
                return jsonResponse(Response.Status.OK, mapOf("ok" to true))
            }
        }
    }

    private fun handleGetSubscription(): Response {
        val config = runBlocking(Dispatchers.IO) { repository.getConfigSnapshot() }
        return jsonResponse(Response.Status.OK, mapOf("ok" to true, "config" to config))
    }

    private fun handlePostSubscriptionSync(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        val req = if (body.isNotBlank()) {
            runCatching { gson.fromJson(body, SubscriptionSyncRequest::class.java) }.getOrNull()
        } else {
            null
        }

        val syncResult = runBlocking(Dispatchers.IO) {
            if (req != null) {
                val rawUrls = when {
                    req.subscriptions != null -> req.subscriptions
                    !req.url.isNullOrBlank() -> listOf(req.url)
                    else -> null
                }
                val safeUrls = rawUrls?.map { it.trim() }?.filter { isHttpUrl(it) }
                val refreshMins = req.autoRefreshMinutes?.coerceIn(0, 1440)
                if (safeUrls != null || refreshMins != null) {
                    repository.updateConfig { current ->
                        current.copy(
                            subscriptions = safeUrls ?: current.subscriptions,
                            autoRefreshMinutes = refreshMins ?: current.autoRefreshMinutes
                        )
                    }
                }
            }
            repository.syncSubscriptions()
        }

        return jsonResponse(
            Response.Status.OK,
            mapOf(
                "ok" to syncResult.success,
                "result" to syncResult
            )
        )
    }

    private fun handlePostSyncEpg(): Response {
        val ok = runBlocking(Dispatchers.IO) {
            runCatching { repository.syncEpg() }.isSuccess
        }
        mainHandler.post { remoteListener.onRemoteSyncEpg() }
        return jsonResponse(Response.Status.OK, mapOf("ok" to ok))
    }

    private fun handlePostRestoreBuiltin(session: IHTTPSession): Response {
        val rawBody = readUtf8Body(session)
        val syncRemote = if (rawBody.isBlank()) true else {
            runCatching { gson.fromJson(rawBody, RestoreBuiltinRequest::class.java)?.syncRemote }.getOrNull() ?: true
        }
        val restored = runBlocking(Dispatchers.IO) { repository.restoreBuiltinSources() }
        val syncRes = if (syncRemote) {
            runBlocking(Dispatchers.IO) { runCatching { repository.syncSubscriptions() }.getOrNull() }
        } else null
        val totalAfter = runBlocking(Dispatchers.IO) { repository.getChannelsSnapshot().size }
        return jsonResponse(
            Response.Status.OK,
            mapOf(
                "ok" to true,
                "restoredChannels" to restored.restoredChannels,
                "restoredSources" to restored.restoredSources,
                "totalChannelCount" to totalAfter,
                "remoteSynced" to (syncRes?.success == true),
                "remoteError" to syncRes?.errorMessage.orEmpty()
            )
        )
    }

    private fun handlePostSystemReset(): Response {
        runBlocking(Dispatchers.IO) { repository.resetToDefaults() }
        return jsonResponse(Response.Status.OK, mapOf("ok" to true))
    }

    private fun handlePostCast(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "请先粘贴或输入播放链接"))
        }
        val req = runCatching { gson.fromJson(body, CastRequest::class.java) }.getOrNull()
            ?: return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "JSON 格式错误"))

        val extractedUrl = extractFirstCastableUrl(req.url.orEmpty())
        if (extractedUrl.isBlank() || extractedUrl.length > MAX_CAST_URL_LEN || !isAllowedStreamOrWebUrl(extractedUrl)) {
            return jsonResponse(
                Response.Status.BAD_REQUEST,
                mapOf("ok" to false, "error" to "未识别到有效的直播或视频链接（支持 http/https/rtsp/rtmp）")
            )
        }

        val cleanUa = sanitizeHeaderValue(req.userAgent.orEmpty(), MAX_HEADER_UA_LEN)
        val cleanReferer = sanitizeHeaderValue(req.referer.orEmpty(), MAX_HEADER_REF_LEN)
        if (cleanReferer.isNotEmpty() && !isHttpUrl(cleanReferer)) {
            return jsonResponse(
                Response.Status.BAD_REQUEST,
                mapOf("ok" to false, "error" to "Referer 仅支持有效的 http/https 地址")
            )
        }

        val requestedEngine = parseEngineType(req.engine)
        val effectiveEngine = if (requestedEngine == EngineType.AUTO) {
            Repository.inferEngineType(extractedUrl)
        } else {
            requestedEngine
        }

        val hostLabel = runCatching { URI(extractedUrl).host?.removePrefix("www.").orEmpty() }.getOrDefault("")
        val cleanName = sanitizeHeaderValue(req.name.orEmpty(), MAX_CAST_NAME_LEN)
            .ifBlank { if (hostLabel.isNotBlank()) "投屏 · $hostLabel" else "手机投屏直播" }

        val saveFavorite = req.saveFavorite == true
        val stableId = if (saveFavorite) {
            "cast_${Integer.toHexString(extractedUrl.hashCode())}"
        } else {
            "temp_cast_${SystemClock.elapsedRealtime()}"
        }

        val castChannel = Channel(
            id = stableId,
            name = cleanName,
            group = CAST_GROUP_NAME,
            logo = "",
            sources = mutableListOf(
                StreamSource(
                    url = extractedUrl,
                    engine = effectiveEngine,
                    userAgent = cleanUa,
                    referer = cleanReferer,
                    label = if (effectiveEngine == EngineType.EXO) "投屏直连" else "投屏网页"
                )
            ),
            sourceType = SourceType.CUSTOM
        )

        if (saveFavorite) {
            runBlocking(Dispatchers.IO) {
                repository.addOrUpdateCustomChannel(castChannel)
                repository.updateConfig { cur ->
                    val nextFavs = if (castChannel.id in cur.favoriteChannelIds) {
                        cur.favoriteChannelIds
                    } else {
                        cur.favoriteChannelIds + castChannel.id
                    }
                    cur.copy(favoriteChannelIds = nextFavs)
                }
            }
        }

        mainHandler.post {
            remoteListener.onRemoteCast(castChannel, saveFavorite)
        }

        return jsonResponse(
            Response.Status.OK,
            mapOf(
                "ok" to true,
                "mode" to if (saveFavorite) "saved_favorite" else "temporary",
                "channelId" to castChannel.id,
                "channelName" to castChannel.name,
                "url" to extractedUrl,
                "engine" to effectiveEngine.name,
                "hasCustomHeaders" to (cleanUa.isNotEmpty() || cleanReferer.isNotEmpty())
            )
        )
    }

    private fun extractFirstCastableUrl(raw: String): String {
        val cleaned = raw.trim()
        if (cleaned.isBlank()) return ""
        val lower = cleaned.lowercase(Locale.ROOT)
        if (lower.startsWith("http://") || lower.startsWith("https://") ||
            lower.startsWith("rtsp://") || lower.startsWith("rtmp://")
        ) {
            return cleaned.lineSequence().first().trim().substringBefore(' ')
        }
        val match = CAST_URL_EXTRACT_REGEX.find(cleaned)
        return match?.value?.trimEnd(')', '）', ']', '】', '>', '》', '"', '\'', '，', '。', ',', ';', '；').orEmpty()
    }

    private fun sanitizeHeaderValue(raw: String, maxLen: Int): String {
        val sb = StringBuilder()
        for (ch in raw.trim()) {
            if (ch == '\r' || ch == '\n' || ch.code < 0x20 || ch.code == 0x7F) continue
            sb.append(ch)
            if (sb.length >= maxLen) break
        }
        return sb.toString().trim()
    }

    private fun handlePostRemote(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "指令不能为空"))
        }
        val req = runCatching { gson.fromJson(body, RemoteCommandRequest::class.java) }.getOrNull()
            ?: return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "JSON 格式错误"))

        val command = (req.command ?: req.cmd).orEmpty().trim().uppercase(Locale.ROOT)
        val channelId = req.channelId?.trim().orEmpty()
        val numValue = req.value

        val valid = when (command) {
            "UP" -> {
                mainHandler.post { remoteListener.onRemoteUp() }
                true
            }
            "DOWN" -> {
                mainHandler.post { remoteListener.onRemoteDown() }
                true
            }
            "NEXT_SOURCE" -> {
                mainHandler.post { remoteListener.onRemoteNextSource() }
                true
            }
            "RAW_MODE" -> {
                mainHandler.post { remoteListener.onRemoteToggleRawMode() }
                true
            }
            "RELOAD" -> {
                mainHandler.post { remoteListener.onRemoteReload() }
                true
            }
            "PLAY_PAUSE" -> {
                mainHandler.post { remoteListener.onRemoteTogglePlayPause() }
                true
            }
            "MUTE" -> {
                mainHandler.post { remoteListener.onRemoteToggleMute() }
                true
            }
            "CYCLE_RATIO" -> {
                mainHandler.post { remoteListener.onRemoteCycleResizeMode() }
                true
            }
            "TOGGLE_DECODER" -> {
                mainHandler.post { remoteListener.onRemoteToggleDecoder() }
                true
            }
            "RESET_HEALTH" -> {
                mainHandler.post { remoteListener.onRemoteResetSourceHealth() }
                true
            }
            "SYNC_EPG" -> {
                mainHandler.post { remoteListener.onRemoteSyncEpg() }
                true
            }
            "PIP" -> {
                mainHandler.post { remoteListener.onRemoteTogglePip() }
                true
            }
            "SET_VOLUME" -> {
                val pct = numValue?.coerceIn(0, 100) ?: return jsonResponse(
                    Response.Status.BAD_REQUEST,
                    mapOf("ok" to false, "error" to "缺少音量参数")
                )
                mainHandler.post { remoteListener.onRemoteSetVolume(pct) }
                true
            }
            "SET_BRIGHTNESS" -> {
                val pct = numValue?.coerceIn(0, 100) ?: return jsonResponse(
                    Response.Status.BAD_REQUEST,
                    mapOf("ok" to false, "error" to "缺少亮度参数")
                )
                mainHandler.post { remoteListener.onRemoteSetBrightness(pct) }
                true
            }
            "SELECT_SOURCE" -> {
                val idx = numValue?.coerceAtLeast(0) ?: return jsonResponse(
                    Response.Status.BAD_REQUEST,
                    mapOf("ok" to false, "error" to "缺少线路索引")
                )
                mainHandler.post { remoteListener.onRemoteSelectSource(idx) }
                true
            }
            "SET_SLEEP" -> {
                val mins = numValue?.coerceIn(0, 240) ?: 0
                mainHandler.post { remoteListener.onRemoteSetSleepTimer(mins) }
                true
            }
            "TOGGLE_FAVORITE" -> {
                if (channelId.isBlank()) {
                    false
                } else {
                    mainHandler.post { remoteListener.onRemoteToggleFavorite(channelId) }
                    true
                }
            }
            "PLAY_ID" -> {
                if (channelId.isBlank()) {
                    false
                } else {
                    mainHandler.post { remoteListener.onRemotePlayChannel(channelId) }
                    true
                }
            }
            "LAST_CHANNEL" -> {
                mainHandler.post { remoteListener.onRemoteLastChannel() }
                true
            }
            "FAV_CURRENT" -> {
                mainHandler.post { remoteListener.onRemoteFavoriteCurrent() }
                true
            }
            "TOGGLE_DRAWER" -> {
                mainHandler.post { remoteListener.onRemoteToggleDrawer() }
                true
            }
            "OPEN_SOURCES" -> {
                mainHandler.post { remoteListener.onRemoteOpenSources() }
                true
            }
            "TOGGLE_MANAGE" -> {
                mainHandler.post { remoteListener.onRemoteToggleManage() }
                true
            }
            "VOL_UP" -> {
                val step = (numValue ?: 1).coerceIn(1, 5)
                mainHandler.post { remoteListener.onRemoteAdjustVolume(step) }
                true
            }
            "VOL_DOWN" -> {
                val step = (numValue ?: 1).coerceIn(1, 5)
                mainHandler.post { remoteListener.onRemoteAdjustVolume(-step) }
                true
            }
            "JUMP_NUMBER" -> {
                val targetNum = numValue?.takeIf { it in 1..9999 } ?: return jsonResponse(
                    Response.Status.BAD_REQUEST,
                    mapOf("ok" to false, "error" to "缺少有效台号参数 (1-9999)")
                )
                mainHandler.post { remoteListener.onRemoteJumpNumber(targetNum) }
                true
            }
            "RECORD_TOGGLE" -> {
                mainHandler.post { remoteListener.onRemoteToggleRecord() }
                true
            }
            "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT", "OK", "BACK", "MENU" -> {
                mainHandler.post { remoteListener.onRemoteKey(command) }
                true
            }
            else -> false
        }

        return if (valid) {
            jsonResponse(Response.Status.OK, mapOf("ok" to true, "command" to command))
        } else {
            jsonResponse(
                Response.Status.BAD_REQUEST,
                mapOf("ok" to false, "error" to "无效遥控指令: $command")
            )
        }
    }

    private fun handleGetRecordings(): Response {
        val status = runCatching { remoteListener.getStatusSnapshot() }.getOrDefault(PlayerStatusSnapshot())
        val items = runCatching { remoteListener.getRecordingsSnapshot() }.getOrDefault(emptyList())
        return jsonResponse(
            Response.Status.OK,
            mapOf(
                "ok" to true,
                "isRecording" to status.isRecording,
                "recordingChannelName" to status.recordingChannelName,
                "recordingDurationSec" to status.recordingDurationSec,
                "recordingBytes" to status.recordingBytes,
                "recordings" to items
            )
        )
    }

    private fun handlePostRecordStart(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        val req = if (body.isNotBlank()) {
            runCatching { gson.fromJson(body, RecordStartRequest::class.java) }.getOrNull()
        } else null
        val channelId = req?.channelId?.trim().orEmpty()
        val durationMinutes = (req?.durationMinutes ?: 0).coerceIn(0, 720)
        val started = runCatching { remoteListener.onRemoteStartRecord(channelId, durationMinutes) }.getOrDefault(false)
        return jsonResponse(
            if (started) Response.Status.OK else Response.Status.CONFLICT,
            mapOf("ok" to started, "channelId" to channelId, "durationMinutes" to durationMinutes)
        )
    }

    private fun handlePostRecordStop(): Response {
        val stopped = runCatching { remoteListener.onRemoteStopRecord() }.getOrDefault(false)
        return jsonResponse(Response.Status.OK, mapOf("ok" to stopped))
    }

    private fun handlePostRecordDelete(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        val req = runCatching { gson.fromJson(body, RecordDeleteRequest::class.java) }.getOrNull()
        val recId = req?.id?.trim().orEmpty()
        if (recId.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "缺少录像 ID"))
        }
        val deleted = runCatching { remoteListener.onRemoteDeleteRecording(recId) }.getOrDefault(false)
        return jsonResponse(Response.Status.OK, mapOf("ok" to deleted, "id" to recId))
    }

    private fun handlePostRecordExportMp4(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        val req = runCatching { gson.fromJson(body, RecordExportMp4Request::class.java) }.getOrNull()
        val recId = req?.id?.trim().orEmpty()
        if (recId.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "缺少录像 ID"))
        }
        val replaceOrig = req?.replaceOriginal ?: false
        val started = runCatching { remoteListener.onRemoteExportRecordingMp4(recId, replaceOrig) }.getOrDefault(false)
        return jsonResponse(
            if (started) Response.Status.OK else Response.Status.CONFLICT,
            mapOf("ok" to started, "id" to recId, "replaceOriginal" to replaceOrig)
        )
    }

    private fun handleGetDvrSettings(): Response {
        val settings = runCatching { remoteListener.getDvrSettingsSnapshot() }.getOrDefault(emptyMap())
        return jsonResponse(Response.Status.OK, mapOf("ok" to true, "settings" to settings))
    }

    private fun handlePostDvrSettings(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        val req = runCatching { gson.fromJson(body, DvrSettingsUpdateRequest::class.java) }.getOrNull()
            ?: return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "JSON 格式错误"))
        val ok = runCatching {
            remoteListener.onRemoteUpdateDvrSettings(
                format = req.format,
                keepOriginal = req.keepOriginalAfterRemux,
                qualityPolicy = req.qualityPolicy,
                reconnectPolicy = req.reconnectPolicy,
                minFreeSpaceMb = req.minFreeSpaceMb
            )
        }.getOrDefault(false)
        val updated = runCatching { remoteListener.getDvrSettingsSnapshot() }.getOrDefault(emptyMap())
        return jsonResponse(Response.Status.OK, mapOf("ok" to ok, "settings" to updated))
    }

    private fun readJsonBody(session: IHTTPSession): String {
        val files = HashMap<String, String>()
        session.parseBody(files)
        val postData = files["postData"].orEmpty()
        if (postData.isNotEmpty()) {
            val candidate = if (postData.length in 1..1024 && !postData.trimStart().startsWith("{")) {
                runCatching { File(postData) }.getOrNull()
            } else null
            if (candidate != null && candidate.exists() && candidate.isFile) {
                return candidate.readText(Charsets.UTF_8)
            }
            return postData
        }
        return readUtf8Body(session)
    }

    private fun readUtf8Body(session: IHTTPSession): String {
        val contentLengthHeader = session.headers["content-length"]?.toIntOrNull()
        val isChunked = session.headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        val inputStream = session.inputStream ?: return ""

        if (contentLengthHeader != null && contentLengthHeader > 0) {
            val cappedLength = contentLengthHeader.coerceAtMost(MAX_BODY_BYTES)
            val buffer = ByteArray(cappedLength)
            var totalRead = 0
            while (totalRead < cappedLength) {
                val read = inputStream.read(buffer, totalRead, cappedLength - totalRead)
                if (read == -1) break
                totalRead += read
            }
            return String(buffer, 0, totalRead, Charsets.UTF_8)
        }

        if (isChunked) {
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            var total = 0
            while (total < MAX_BODY_BYTES) {
                val read = inputStream.read(chunk)
                if (read <= 0) break
                val toWrite = minOf(read, MAX_BODY_BYTES - total)
                out.write(chunk, 0, toWrite)
                total += toWrite
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }

        return ""
    }

    private fun jsonResponse(status: Response.Status, body: Any): Response {
        return newFixedLengthResponse(status, "application/json; charset=utf-8", gson.toJson(body)).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    private fun applySecurityAndCorsHeaders(session: IHTTPSession, response: Response): Response {
        response.addHeader("X-Content-Type-Options", "nosniff")
        response.addHeader("Referrer-Policy", "no-referrer")
        val origin = session.headers["origin"]?.trim()
        if (!origin.isNullOrBlank() && isTrustedLanOrigin(origin, session.headers["host"])) {
            response.addHeader("Access-Control-Allow-Origin", origin)
            response.addHeader("Vary", "Origin")
            response.addHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
            response.addHeader("Access-Control-Allow-Headers", "Content-Type, Accept")
        }
        return response
    }

    private fun isTrustedLanOrigin(origin: String, hostHeader: String?): Boolean {
        return runCatching {
            val uri = URI(origin)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return false
            val originHost = uri.host?.lowercase(Locale.ROOT).orEmpty()
            if (originHost.isBlank()) return false
            val reqHost = hostHeader?.substringBefore(':')?.lowercase(Locale.ROOT).orEmpty()
            if (reqHost.isNotBlank() && originHost == reqHost) return true
            originHost == "localhost" ||
                originHost == "127.0.0.1" ||
                originHost.startsWith("192.168.") ||
                originHost.startsWith("10.")
        }.getOrDefault(false)
    }

    private fun isHttpUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return false
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
        }.getOrDefault(false)
    }

    private fun isAllowedStreamOrWebUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.startsWith("javascript:") || lower.startsWith("data:") || lower.startsWith("file:")) {
            return false
        }
        return lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("rtsp://") ||
            lower.startsWith("rtmp://")
    }

    private fun sanitizeM3uAttr(value: String): String =
        value.replace("\r", " ").replace("\n", " ").replace("\"", "'").trim()

    private fun sanitizeM3uValue(value: String): String =
        value.replace("\r", " ").replace("\n", " ").trim()

    private fun parseEngineType(raw: String?): EngineType {
        return when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "EXO" -> EngineType.EXO
            "WEB" -> EngineType.WEB
            else -> EngineType.AUTO
        }
    }

    private fun currentDateStamp(): String {
        return SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    }

    private data class StreamSourcePayload(
        val url: String? = null,
        val engine: String? = null,
        val userAgent: String? = null,
        val referer: String? = null,
        val label: String? = null
    )

    private data class ChannelPayload(
        val id: String? = null,
        val name: String? = null,
        val group: String? = null,
        val logo: String? = null,
        val sources: List<StreamSourcePayload>? = null
    )

    private data class ChannelMutationRequest(
        val action: String? = null,
        val id: String? = null,
        val ids: List<String>? = null,
        val sourceIndex: Int? = null,
        val name: String? = null,
        val group: String? = null,
        val logo: String? = null,
        val sources: List<StreamSourcePayload>? = null,
        val channel: ChannelPayload? = null
    ) {
        fun toChannelPayload() = ChannelPayload(
            id = id,
            name = name,
            group = group,
            logo = logo,
            sources = sources
        )
    }

    private data class RestoreBuiltinRequest(
        val syncRemote: Boolean? = true
    )

    private data class FavoriteRequest(
        val channelId: String? = null
    )

    private data class ImportRequest(
        val content: String? = null,
        val group: String? = null
    )

    private data class ImportTextRequest(
        val content: String? = null,
        val group: String? = null,
        val replace: Boolean? = false
    )

    private data class ImportUrlRequest(
        val url: String? = null,
        val group: String? = null,
        val subscribe: Boolean? = true
    )

    private data class BackupRestoreRequest(
        val customChannels: List<ChannelPayload>? = null,
        val channels: List<ChannelPayload>? = null,
        val scripts: List<ScriptPayload>? = null,
        val subscriptions: List<String>? = null,
        val autoRefreshMinutes: Int? = null,
        val favorites: List<String>? = null
    )

    private class AppCacheTempFileManagerFactory(private val tempRoot: File) : TempFileManagerFactory {
        override fun create(): TempFileManager = AppCacheTempFileManager(tempRoot)
    }

    private class AppCacheTempFileManager(private val tempRoot: File) : TempFileManager {
        private val tempFiles = mutableListOf<TempFile>()

        override fun clear() {
            tempFiles.forEach { runCatching { it.delete() } }
            tempFiles.clear()
        }

        override fun createTempFile(filenameHint: String?): TempFile {
            if (!tempRoot.exists()) tempRoot.mkdirs()
            val file = File.createTempFile("tivi_upload_", ".tmp", tempRoot)
            val tempFile = AppCacheTempFile(file)
            tempFiles.add(tempFile)
            return tempFile
        }
    }

    private class AppCacheTempFile(private val file: File) : TempFile {
        private val out = FileOutputStream(file)

        override fun delete() {
            runCatching { out.close() }
            if (!file.delete() && file.exists()) {
                file.deleteOnExit()
            }
        }

        override fun getName(): String = file.absolutePath

        override fun open(): OutputStream = out
    }

    private data class ScriptPayload(
        val id: String? = null,
        val name: String? = null,
        val matchPattern: String? = null,
        val jsCode: String? = null,
        val enabled: Boolean? = null
    )

    private data class ScriptMutationRequest(
        val action: String? = null,
        val id: String? = null,
        val name: String? = null,
        val matchPattern: String? = null,
        val jsCode: String? = null,
        val enabled: Boolean? = null,
        val script: ScriptPayload? = null
    ) {
        fun toScriptPayload() = ScriptPayload(
            id = id,
            name = name,
            matchPattern = matchPattern,
            jsCode = jsCode,
            enabled = enabled
        )
    }

    private data class SubscriptionSyncRequest(
        val url: String? = null,
        val subscriptions: List<String>? = null,
        val autoRefreshMinutes: Int? = null
    )

    private data class CastRequest(
        val url: String? = null,
        val name: String? = null,
        val saveFavorite: Boolean? = false,
        val userAgent: String? = null,
        val referer: String? = null,
        val engine: String? = null
    )

    private data class RemoteCommandRequest(
        val command: String? = null,
        val cmd: String? = null,
        val channelId: String? = null,
        val value: Int? = null
    )

    private data class RecordStartRequest(
        val channelId: String? = null,
        val durationMinutes: Int? = 0
    )

    private data class RecordDeleteRequest(
        val id: String? = null
    )

    private data class RecordExportMp4Request(
        val id: String? = null,
        val replaceOriginal: Boolean? = false
    )

    private data class DvrSettingsUpdateRequest(
        val format: String? = null,
        val keepOriginalAfterRemux: Boolean? = null,
        val qualityPolicy: String? = null,
        val reconnectPolicy: String? = null,
        val minFreeSpaceMb: Int? = null
    )

    companion object {
        const val DEFAULT_PORT = 8080
        const val CAST_GROUP_NAME = "我的投屏"
        private const val MAX_PORT_ATTEMPTS = 25
        private const val MAX_BODY_BYTES = 10 * 1024 * 1024
        private const val MAX_BATCH_DELETE = 500
        private const val MAX_CAST_URL_LEN = 4096
        private const val MAX_CAST_NAME_LEN = 80
        private const val MAX_HEADER_UA_LEN = 512
        private const val MAX_HEADER_REF_LEN = 1024
        private const val CLIENT_ACTIVE_WINDOW_MS = 12_000L
        private const val WEB_ASSET_PATH = "web/index.html"
        private val CAST_URL_EXTRACT_REGEX = Regex("""(?:https?|rtsp|rtmp)://[^\s<>"'，。；！？）】》]+""", RegexOption.IGNORE_CASE)

        fun startAvailable(
            context: Context,
            repository: Repository,
            remoteListener: RemoteControlListener,
            preferredPort: Int = DEFAULT_PORT
        ): LocalWebServer {
            var lastException: IOException? = null
            for (offset in 0 until MAX_PORT_ATTEMPTS) {
                val candidatePort = preferredPort + offset
                val server = LocalWebServer(context, repository, remoteListener, candidatePort)
                try {
                    server.start()
                    return server
                } catch (e: BindException) {
                    lastException = e
                    runCatching { server.stop() }
                } catch (e: IOException) {
                    lastException = e
                    runCatching { server.stop() }
                }
            }
            throw lastException ?: IOException("Unable to bind LocalWebServer starting at port $preferredPort")
        }
    }
}
