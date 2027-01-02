package com.example.server

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.example.data.Repository
import com.example.data.local.JsonCodec
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.SourceType
import com.example.model.StreamSource
import com.example.model.UserScript
import com.example.player.YouTubeStreamResolver
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.readAvailable
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.BindException
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

class LocalWebServer(
    private val context: Context,
    private val repository: Repository,
    private val remoteListener: RemoteControlListener,
    port: Int = DEFAULT_PORT
) {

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
        fun onRemoteUpdateDvrSettings(
            format: String?,
            keepOriginal: Boolean?,
            qualityPolicy: String?,
            reconnectPolicy: String?,
            minFreeSpaceMb: Int?
        ): Boolean = false
        fun getRecordingsSnapshot(): List<Map<String, Any>> = emptyList()
    }

    private val appContext = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val jsonCodec = JsonCodec.json
    private val startedAtElapsedMs = SystemClock.elapsedRealtime()
    private val activeClients = ConcurrentHashMap<String, Long>()
    private val wsSessions = ConcurrentHashMap<String, DefaultWebSocketServerSession>()
    @Volatile private var lastReportedClientCount = -1
    @Volatile private var isStopped = false
    @Volatile private var cachedIndexHtml: String? = null
    @Volatile private var serverEngine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var serverScope: CoroutineScope? = null
    private var statusBroadcastJob: Job? = null

    var boundPort: Int = port
        private set

    val listeningPort: Int
        get() = boundPort

    val activeWebSocketCount: Int
        get() = wsSessions.size

    fun start() {
        if (serverEngine != null) return
        isStopped = false
        val scopeErrorHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
            android.util.Log.e("LocalWebServer", "Uncaught server coroutine error", throwable)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeErrorHandler)
        serverScope = scope
        val engine = embeddedServer(CIO, host = "0.0.0.0", port = boundPort) {
            install(DefaultHeaders) {
                header("X-Content-Type-Options", "nosniff")
                header("Referrer-Policy", "no-referrer")
            }
            install(ContentNegotiation) {
                json(jsonCodec)
            }
            install(CORS) {
                allowMethod(HttpMethod.Get)
                allowMethod(HttpMethod.Post)
                allowMethod(HttpMethod.Delete)
                allowMethod(HttpMethod.Options)
                allowHeader(HttpHeaders.ContentType)
                allowHeader(HttpHeaders.Accept)
                allowOrigins { origin -> isTrustedLanOrigin(origin) }
            }
            install(WebSockets) {
                pingPeriod = 15.seconds
                timeout = 30.seconds
                maxFrameSize = 256L * 1024L
                masking = false
            }
            install(StatusPages) {
                exception<Throwable> { call, cause ->
                    if (cause is CancellationException) throw cause
                    call.respondJson(
                        HttpStatusCode.InternalServerError,
                        mapOf("ok" to false, "error" to (cause.message ?: "Internal server error"))
                    )
                }
                status(HttpStatusCode.NotFound) { call, _ ->
                    val path = call.request.path().trimEnd('/').ifEmpty { "/" }
                    call.respondJson(
                        HttpStatusCode.NotFound,
                        mapOf("ok" to false, "error" to "API not found: $path")
                    )
                }
            }
            intercept(ApplicationCallPipeline.Monitoring) {
                val path = context.request.path().trimEnd('/').ifEmpty { "/" }
                recordClientHeartbeat(context, path)
                proceed()
            }

            routing {
                get("/") { call.serveWebConsole() }
                get("/index.html") { call.serveWebConsole() }

                get("/api/status") { call.handleGetStatus() }
                get("/api/channels") { call.handleGetChannels() }
                post("/api/channels") { call.handlePostChannels() }
                delete("/api/channels") { call.handleDeleteChannel() }
                post("/api/favorites") { call.handlePostFavorites() }

                post("/api/import") { call.handlePostImport() }
                post("/api/import/text") { call.handlePostImportText() }
                post("/api/import/url") { call.handlePostImportUrl() }

                get("/api/export/txt") { call.handleExportTxt() }
                get("/api/export/m3u") { call.handleExportM3u() }
                get("/api/export/json") { call.handleExportJsonBackup() }
                post("/api/backup/restore") { call.handleRestoreJsonBackup() }

                get("/api/scripts") { call.handleGetScripts() }
                post("/api/scripts") { call.handlePostScripts() }

                get("/api/subscription") { call.handleGetSubscription() }
                post("/api/subscription/sync") { call.handlePostSubscriptionSync() }
                post("/api/subscription/epg") { call.handlePostSyncEpg() }

                post("/api/system/restore-builtin") { call.handlePostRestoreBuiltin() }
                post("/api/system/reset") { call.handlePostSystemReset() }
                post("/api/cast") { call.handlePostCast() }

                get("/api/recordings") { call.handleGetRecordings() }
                post("/api/record/start") { call.handlePostRecordStart() }
                post("/api/record/stop") { call.handlePostRecordStop() }
                post("/api/record/delete") { call.handlePostRecordDelete() }
                post("/api/record/export-mp4") { call.handlePostRecordExportMp4() }

                get("/api/dvr/settings") { call.handleGetDvrSettings() }
                post("/api/dvr/settings") { call.handlePostDvrSettings() }

                post("/api/remote") { call.handlePostRemote() }

                webSocket("/ws") {
                    handleWebSocketSession(this)
                }
            }
        }

        try {
            engine.start(wait = false)
            serverEngine = engine
            statusBroadcastJob = scope.launch {
                while (isActive) {
                    delay(WS_STATUS_PUSH_INTERVAL_MS)
                    if (wsSessions.isNotEmpty()) {
                        sendStatusFrameToAll()
                    }
                    pruneExpiredClients()
                }
            }
        } catch (t: Throwable) {
            runCatching { engine.stop(0L, 100L) }
            scope.cancel()
            serverScope = null
            throw t
        }
    }

    fun stop() {
        isStopped = true
        statusBroadcastJob?.cancel()
        statusBroadcastJob = null
        val sessions = wsSessions.values.toList()
        wsSessions.clear()
        val scope = serverScope
        serverScope = null
        val engine = serverEngine
        serverEngine = null
        activeClients.clear()
        if (sessions.isNotEmpty()) {
            sessions.forEach { session ->
                runCatching {
                    session.launch {
                        runCatching { session.close(CloseReason(CloseReason.Codes.GOING_AWAY, "Server stopped")) }
                    }
                }
            }
        }
        scope?.cancel()
        if (engine != null) {
            Thread({ runCatching { engine.stop(0L, 250L) } }, "tivi-ktor-stop").apply {
                isDaemon = true
                start()
            }
        }
    }

    fun broadcastStatus() {
        val scope = serverScope ?: return
        if (wsSessions.isEmpty()) return
        scope.launch {
            sendStatusFrameToAll()
        }
    }

    fun broadcastEvent(eventType: String, message: String = "") {
        val scope = serverScope ?: return
        if (wsSessions.isEmpty()) return
        scope.launch {
            val payload = buildJsonObject {
                put("type", "event")
                put("event", eventType)
                if (message.isNotBlank()) put("message", message)
                put("ts", System.currentTimeMillis())
            }.toString()
            broadcastRawText(payload)
        }
    }

    private suspend fun handleWebSocketSession(session: DefaultWebSocketServerSession) {
        val clientKey = "ws_${session.hashCode()}_${SystemClock.elapsedRealtimeNanos()}"
        wsSessions[clientKey] = session
        activeClients[clientKey] = SystemClock.elapsedRealtime()
        reportActiveClientsIfChanged(currentActiveClientCount())

        try {
            val initialPayload = buildStatusEnvelopeJson()
            session.send(Frame.Text(initialPayload))

            for (frame in session.incoming) {
                activeClients[clientKey] = SystemClock.elapsedRealtime()
                if (frame is Frame.Text) {
                    val raw = frame.readText().trim()
                    if (raw.isNotEmpty()) {
                        handleIncomingWebSocketText(session, raw)
                    }
                }
            }
        } catch (_: CancellationException) {
            // Normal close
        } catch (_: Throwable) {
            // Ignore broken client socket
        } finally {
            wsSessions.remove(clientKey)
            activeClients.remove(clientKey)
            pruneExpiredClients()
        }
    }

    private suspend fun handleIncomingWebSocketText(session: DefaultWebSocketServerSession, raw: String) {
        val obj = runCatching { jsonCodec.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        val type = obj["type"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT).orEmpty()
        when (type) {
            "ping" -> {
                val clientTs = obj["clientTs"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
                val pong = buildJsonObject {
                    put("type", "pong")
                    put("clientTs", clientTs)
                    put("serverTs", System.currentTimeMillis())
                }.toString()
                session.send(Frame.Text(pong))
            }
            "get_status" -> {
                session.send(Frame.Text(buildStatusEnvelopeJson()))
            }
            "command" -> {
                val command = (obj["command"] ?: obj["cmd"])?.jsonPrimitive?.contentOrNull
                    .orEmpty()
                    .trim()
                    .uppercase(Locale.ROOT)
                val channelId = obj["channelId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val numValue = obj["value"]?.jsonPrimitive?.intOrNull
                val outcome = dispatchRemoteCommand(command, channelId, numValue)
                val ack = buildJsonObject {
                    put("type", "ack")
                    put("command", command)
                    put("ok", outcome.ok)
                    if (!outcome.ok && outcome.error.isNotBlank()) put("error", outcome.error)
                }.toString()
                session.send(Frame.Text(ack))
                if (outcome.ok) {
                    delay(80L)
                    sendStatusFrameToAll()
                }
            }
        }
    }

    private suspend fun sendStatusFrameToAll() {
        if (wsSessions.isEmpty()) return
        val text = runCatching { buildStatusEnvelopeJson() }.getOrNull() ?: return
        broadcastRawText(text)
    }

    private suspend fun broadcastRawText(text: String) {
        val deadKeys = mutableListOf<String>()
        for ((key, session) in wsSessions) {
            try {
                session.send(Frame.Text(text))
            } catch (_: Throwable) {
                deadKeys.add(key)
            }
        }
        if (deadKeys.isNotEmpty()) {
            deadKeys.forEach {
                wsSessions.remove(it)
                activeClients.remove(it)
            }
            pruneExpiredClients()
        }
    }

    private suspend fun buildStatusEnvelopeJson(): String {
        val statusMap = buildStatusPayloadMap()
        val statusElement: JsonElement = JsonCodec.toJsonElement(statusMap)
        val root = JsonObject(
            mapOf(
                "type" to JsonPrimitive("status"),
                "ts" to JsonPrimitive(System.currentTimeMillis()),
                "payload" to statusElement
            )
        )
        return root.toString()
    }

    private suspend fun buildStatusPayloadMap(): Map<String, Any> {
        val snapshot = runCatching { remoteListener.getStatusSnapshot() }.getOrDefault(PlayerStatusSnapshot())
        val (channels, config) = withContext(Dispatchers.IO) {
            repository.getChannelsSnapshot() to repository.getConfigSnapshot()
        }
        val sourceCount = channels.sumOf { it.sources.size }
        val now = SystemClock.elapsedRealtime()
        pruneExpiredClients(now)
        val uptimeSec = ((now - startedAtElapsedMs) / 1000L).coerceAtLeast(0L)
        val (dismissedCh, dismissedSrc) = repository.getDismissedBuiltinCounts()
        return mapOf(
            "ok" to true,
            "engine" to SERVER_ENGINE_LABEL,
            "wsEnabled" to true,
            "wsClients" to wsSessions.size,
            "status" to snapshot,
            "channelCount" to channels.size,
            "sourceCount" to sourceCount,
            "favoriteCount" to config.favoriteChannelIds.size,
            "favorites" to config.favoriteChannelIds,
            "lastSyncTimestampMs" to config.lastSyncTimestampMs,
            "subscriptionCount" to config.subscriptions.size,
            "dismissedBuiltinChannels" to dismissedCh,
            "dismissedBuiltinSources" to dismissedSrc,
            "activeClients" to currentActiveClientCount(),
            "uptimeSec" to uptimeSec,
            "port" to boundPort
        )
    }

    private fun recordClientHeartbeat(call: ApplicationCall, uri: String) {
        if (uri == "/favicon.ico" || uri == "/ws") return
        val ip = call.request.origin.remoteHost.ifBlank { return }
        val uaHash = call.request.header(HttpHeaders.UserAgent)?.hashCode() ?: 0
        val clientKey = "$ip#$uaHash"
        val now = SystemClock.elapsedRealtime()
        activeClients[clientKey] = now
        pruneExpiredClients(now)
    }

    private fun pruneExpiredClients(now: Long = SystemClock.elapsedRealtime()) {
        val cutoff = now - CLIENT_ACTIVE_WINDOW_MS
        activeClients.entries.removeIf { (key, ts) ->
            !key.startsWith("ws_") && ts < cutoff
        }
        reportActiveClientsIfChanged(currentActiveClientCount())
    }

    private fun currentActiveClientCount(): Int = maxOf(activeClients.size, wsSessions.size)

    private fun reportActiveClientsIfChanged(count: Int) {
        if (isStopped || count == lastReportedClientCount) return
        lastReportedClientCount = count
        mainHandler.post {
            if (!isStopped) {
                remoteListener.onActiveClientsChanged(count)
            }
        }
    }

    private suspend fun ApplicationCall.serveWebConsole() {
        val html = cachedIndexHtml ?: withContext(Dispatchers.IO) {
            appContext.assets.open(WEB_ASSET_PATH).use { String(it.readBytes(), Charsets.UTF_8) }
        }.also { cachedIndexHtml = it }
        response.header(HttpHeaders.CacheControl, "no-store")
        respondText(
            text = html,
            contentType = ContentType.Text.Html.withCharset(Charsets.UTF_8),
            status = HttpStatusCode.OK
        )
    }

    private suspend fun ApplicationCall.handleGetStatus() {
        respondJson(HttpStatusCode.OK, buildStatusPayloadMap())
    }

    private suspend fun ApplicationCall.handleGetChannels() {
        val (channels, favIds) = withContext(Dispatchers.IO) {
            repository.getChannelsSnapshot() to repository.getFavoriteChannelIdsSnapshot()
        }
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
        respondJson(
            HttpStatusCode.OK,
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

    private suspend fun ApplicationCall.handlePostChannels() {
        val body = readUtf8BodyCapped()
        if (body.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "请求体不能为空"))
            return
        }
        val req = runCatching { jsonCodec.decodeFromString(ChannelMutationRequest.serializer(), body) }.getOrNull()
        if (req == null) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "JSON 格式错误"))
            return
        }

        val action = req.action?.lowercase(Locale.ROOT)?.trim().orEmpty()
        if (action == "delete") {
            val targetId = req.id?.trim().orEmpty()
            if (targetId.isBlank()) {
                respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "缺少频道 ID"))
                return
            }
            val removed = withContext(Dispatchers.IO) { repository.removeChannel(targetId) }
            if (removed) broadcastEvent("channels_updated")
            respondJson(HttpStatusCode.OK, mapOf("ok" to removed, "deletedId" to targetId))
            return
        }
        if (action == "batch_delete") {
            val ids = req.ids.orEmpty().map { it.trim() }.filter { it.isNotBlank() }.distinct().take(MAX_BATCH_DELETE)
            if (ids.isEmpty()) {
                respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "请先选择要删除的频道"))
                return
            }
            val deleted = withContext(Dispatchers.IO) {
                var count = 0
                for (id in ids) {
                    if (repository.removeChannel(id)) count++
                }
                count
            }
            if (deleted > 0) broadcastEvent("channels_updated")
            respondJson(HttpStatusCode.OK, mapOf("ok" to (deleted > 0), "deletedCount" to deleted))
            return
        }
        if (action == "delete_source") {
            val targetId = req.id?.trim().orEmpty()
            val sourceIndex = req.sourceIndex ?: -1
            if (targetId.isBlank() || sourceIndex < 0) {
                respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "缺少有效的频道 ID 或线路序号"))
                return
            }
            val (removed, channelRemoved) = withContext(Dispatchers.IO) {
                repository.removeChannelSource(targetId, sourceIndex)
            }
            if (removed) broadcastEvent("channels_updated")
            respondJson(
                HttpStatusCode.OK,
                mapOf(
                    "ok" to removed,
                    "deletedId" to targetId,
                    "sourceIndex" to sourceIndex,
                    "channelRemoved" to channelRemoved
                )
            )
            return
        }

        val chDto = req.channel ?: req.toChannelPayload()
        val name = chDto.name?.trim().orEmpty()
        if (name.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "频道名称不能为空"))
            return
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
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "至少需要一条有效 http/https 播放地址"))
            return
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

        withContext(Dispatchers.IO) {
            repository.addOrUpdateCustomChannel(channel)
        }
        broadcastEvent("channels_updated")
        respondJson(HttpStatusCode.OK, mapOf("ok" to true))
    }

    private suspend fun ApplicationCall.handleDeleteChannel() {
        val targetId = request.queryParameters["id"]?.trim().orEmpty()
        if (targetId.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "缺少频道 ID"))
            return
        }
        val removed = withContext(Dispatchers.IO) { repository.removeChannel(targetId) }
        if (removed) broadcastEvent("channels_updated")
        respondJson(HttpStatusCode.OK, mapOf("ok" to removed, "deletedId" to targetId))
    }

    private suspend fun ApplicationCall.handlePostFavorites() {
        val body = readUtf8BodyCapped()
        val req = runCatching { jsonCodec.decodeFromString(FavoriteRequest.serializer(), body) }.getOrNull()
        val channelId = req?.channelId?.trim().orEmpty()
        if (channelId.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "缺少频道 ID"))
            return
        }
        val isFav = withContext(Dispatchers.IO) { repository.toggleFavoriteChannel(channelId) }
        mainHandler.post { remoteListener.onRemoteToggleFavorite(channelId) }
        broadcastEvent("favorites_updated")
        broadcastStatus()
        respondJson(
            HttpStatusCode.OK,
            mapOf(
                "ok" to true,
                "channelId" to channelId,
                "isFavorite" to isFav,
                "favoriteCount" to repository.getFavoriteChannelIdsSnapshot().size
            )
        )
    }

    private suspend fun ApplicationCall.handlePostImport() {
        val rawBody = readUtf8BodyCapped()
        if (rawBody.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "导入文本为空"))
            return
        }

        val (textToImport, customGroup) = if (rawBody.trimStart().startsWith("{")) {
            val dto = runCatching { jsonCodec.decodeFromString(ImportRequest.serializer(), rawBody) }.getOrNull()
            val content = dto?.content.orEmpty()
            val grp = dto?.group?.trim()?.ifBlank { null }
            content to grp
        } else {
            rawBody to null
        }

        if (textToImport.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "未检测到可导入内容"))
            return
        }

        val trimmedStart = textToImport.removePrefix("\uFEFF").trimStart()
        val detectedFormat = when {
            trimmedStart.startsWith("[") || trimmedStart.startsWith("{") -> "json"
            textToImport.contains("#EXTM3U", ignoreCase = true) ||
                textToImport.contains("#EXTINF", ignoreCase = true) -> "m3u"
            textToImport.contains(",#genre#", ignoreCase = true) -> "txt"
            else -> "tvauto"
        }

        val (importedChannels, importedSources) = withContext(Dispatchers.IO) {
            repository.importMixedPlaylist(
                rawContent = textToImport,
                defaultGroup = customGroup ?: Repository.DEFAULT_WEB_GROUP,
                replaceExistingCustom = false
            )
        }
        if (importedChannels > 0) broadcastEvent("channels_updated")
        respondJson(
            HttpStatusCode.OK,
            mapOf(
                "ok" to (importedChannels > 0),
                "importedCount" to importedChannels,
                "channels" to importedChannels,
                "sources" to importedSources,
                "format" to detectedFormat
            )
        )
    }

    private suspend fun ApplicationCall.handlePostImportText() {
        val rawBody = readUtf8BodyCapped()
        if (rawBody.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "请求体不能为空"))
            return
        }
        val req = runCatching { jsonCodec.decodeFromString(ImportTextRequest.serializer(), rawBody) }.getOrNull()
        if (req == null) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "JSON 格式错误"))
            return
        }
        val content = req.content.orEmpty()
        if (content.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "导入内容不能为空"))
            return
        }
        val group = req.group?.trim()?.ifBlank { null } ?: Repository.GROUP_CUSTOM
        val replace = req.replace ?: false
        val (channels, sources) = withContext(Dispatchers.IO) {
            repository.importMixedPlaylist(
                rawContent = content,
                defaultGroup = group,
                replaceExistingCustom = replace
            )
        }
        if (channels > 0) broadcastEvent("channels_updated")
        respondJson(
            HttpStatusCode.OK,
            mapOf(
                "ok" to (channels > 0),
                "channels" to channels,
                "sources" to sources
            )
        )
    }

    private suspend fun ApplicationCall.handlePostImportUrl() {
        val rawBody = readUtf8BodyCapped()
        if (rawBody.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "请求体不能为空"))
            return
        }
        val req = runCatching { jsonCodec.decodeFromString(ImportUrlRequest.serializer(), rawBody) }.getOrNull()
        if (req == null) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "JSON 格式错误"))
            return
        }
        val url = req.url?.trim().orEmpty()
        if (!isHttpUrl(url)) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "仅支持有效的 http/https 订阅链接"))
            return
        }
        val rawGroup = req.group?.trim().orEmpty()
        val group = rawGroup.ifBlank { Repository.GROUP_CUSTOM }
        val subscribe = req.subscribe ?: true

        if (YouTubeStreamResolver.isYouTubeUrl(url)) {
            val ytGroup = rawGroup.ifBlank { Repository.GROUP_YOUTUBE }
            val normalized = YouTubeStreamResolver.normalizeYouTubeUrl(url)
            val outcome = withContext(Dispatchers.IO) {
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
                            cfg.copy(favoriteChannelIds = (cfg.favoriteChannelIds + channelId).distinct())
                        }
                    }
                    channel
                }
            }
            outcome.fold(
                onSuccess = { ch ->
                    broadcastEvent("channels_updated")
                    respondJson(
                        HttpStatusCode.OK,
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
                    respondJson(
                        HttpStatusCode.BadRequest,
                        mapOf("ok" to false, "error" to (err.message ?: "YouTube 链接导入失败"))
                    )
                }
            )
            return
        }

        val outcome = withContext(Dispatchers.IO) {
            runCatching {
                repository.importFromUrl(
                    playlistUrl = url,
                    defaultGroup = group,
                    saveAsSubscription = subscribe
                )
            }
        }
        outcome.fold(
            onSuccess = { (channels, sources) ->
                if (channels > 0) broadcastEvent("channels_updated")
                respondJson(
                    HttpStatusCode.OK,
                    mapOf(
                        "ok" to (channels > 0),
                        "channels" to channels,
                        "sources" to sources
                    )
                )
            },
            onFailure = { err ->
                respondJson(
                    HttpStatusCode.BadRequest,
                    mapOf("ok" to false, "error" to (err.message ?: "远程链接导入失败"))
                )
            }
        )
    }

    private suspend fun ApplicationCall.handleExportTxt() {
        val onlyWeb = request.queryParameters["scope"]?.equals("web", ignoreCase = true) == true
        val txt = withContext(Dispatchers.IO) { repository.exportTvAutoText(onlyWebOrCustom = onlyWeb) }
        val fileName = "tiviauto_channels_${currentDateStamp()}.txt"
        response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"$fileName\"")
        respondText(
            text = txt,
            contentType = ContentType.Text.Plain.withCharset(Charsets.UTF_8),
            status = HttpStatusCode.OK
        )
    }

    private suspend fun ApplicationCall.handleExportM3u() {
        val channels = withContext(Dispatchers.IO) { repository.getChannelsSnapshot() }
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
        response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"$fileName\"")
        respondText(
            text = sb.toString(),
            contentType = ContentType("audio", "x-mpegurl").withCharset(Charsets.UTF_8),
            status = HttpStatusCode.OK
        )
    }

    private suspend fun ApplicationCall.handleExportJsonBackup() {
        val backup = withContext(Dispatchers.IO) {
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
        response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"$fileName\"")
        respondText(
            text = JsonCodec.toJsonString(backup),
            contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8),
            status = HttpStatusCode.OK
        )
    }

    private suspend fun ApplicationCall.handleRestoreJsonBackup() {
        val body = readUtf8BodyCapped()
        if (body.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "备份内容为空"))
            return
        }
        val req = runCatching { jsonCodec.decodeFromString(BackupRestoreRequest.serializer(), body) }.getOrNull()
        if (req == null) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "备份 JSON 格式错误"))
            return
        }

        val (restoredChannels, restoredScripts) = withContext(Dispatchers.IO) {
            var chCount = 0
            var scCount = 0
            val channelList = req.customChannels.takeIf { !it.isNullOrEmpty() } ?: req.channels.orEmpty()
            for (ch in channelList) {
                val cleanName = ch.name?.trim().orEmpty()
                val cleanSources = ch.sources.orEmpty().mapIndexedNotNull { idx, s ->
                    val u = s.url?.trim().orEmpty()
                    val parsedEngine = parseEngineType(s.engine)
                    val safeEngine = if (parsedEngine == EngineType.EXO && YouTubeStreamResolver.isYouTubeUrl(u)) {
                        EngineType.WEB
                    } else {
                        parsedEngine
                    }
                    if (!isAllowedStreamOrWebUrl(u)) null else StreamSource(
                        url = u,
                        engine = safeEngine,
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
                    chCount++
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
                    scCount++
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
            chCount to scCount
        }
        broadcastEvent("channels_updated")
        respondJson(
            HttpStatusCode.OK,
            mapOf(
                "ok" to true,
                "restoredChannels" to restoredChannels,
                "restoredScripts" to restoredScripts
            )
        )
    }

    private suspend fun ApplicationCall.handleGetScripts() {
        val scripts = withContext(Dispatchers.IO) { repository.getScriptsSnapshot() }
        respondJson(HttpStatusCode.OK, mapOf("ok" to true, "scripts" to scripts))
    }

    private suspend fun ApplicationCall.handlePostScripts() {
        val body = readUtf8BodyCapped()
        if (body.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "请求体不能为空"))
            return
        }
        val req = runCatching { jsonCodec.decodeFromString(ScriptMutationRequest.serializer(), body) }.getOrNull()
        if (req == null) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "JSON 格式错误"))
            return
        }

        val action = req.action?.lowercase(Locale.ROOT)?.trim().orEmpty()
        when (action) {
            "delete" -> {
                val id = req.id?.trim().orEmpty()
                if (id.isBlank()) {
                    respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "缺少脚本 ID"))
                    return
                }
                val removed = withContext(Dispatchers.IO) { repository.deleteScript(id) }
                if (removed) broadcastEvent("scripts_updated")
                respondJson(HttpStatusCode.OK, mapOf("ok" to removed))
            }
            "toggle" -> {
                val id = req.id?.trim().orEmpty()
                val enabled = req.enabled ?: true
                if (id.isBlank()) {
                    respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "缺少脚本 ID"))
                    return
                }
                val toggled = withContext(Dispatchers.IO) { repository.toggleScript(id, enabled) }
                if (toggled) broadcastEvent("scripts_updated")
                respondJson(HttpStatusCode.OK, mapOf("ok" to toggled))
            }
            else -> {
                val dto = req.script ?: req.toScriptPayload()
                val name = dto.name?.trim().orEmpty()
                val matchPattern = dto.matchPattern?.trim().orEmpty()
                val jsCode = dto.jsCode.orEmpty()
                if (name.isBlank() || matchPattern.isBlank() || jsCode.isBlank()) {
                    respondJson(
                        HttpStatusCode.BadRequest,
                        mapOf("ok" to false, "error" to "脚本名称、匹配规则和 JS 代码不能为空")
                    )
                    return
                }
                val script = UserScript(
                    id = dto.id?.trim().orEmpty(),
                    name = name,
                    matchPattern = matchPattern,
                    jsCode = jsCode,
                    enabled = dto.enabled ?: true
                )
                withContext(Dispatchers.IO) { repository.saveScript(script) }
                broadcastEvent("scripts_updated")
                respondJson(HttpStatusCode.OK, mapOf("ok" to true))
            }
        }
    }

    private suspend fun ApplicationCall.handleGetSubscription() {
        val config = withContext(Dispatchers.IO) { repository.getConfigSnapshot() }
        respondJson(HttpStatusCode.OK, mapOf("ok" to true, "config" to config))
    }

    private suspend fun ApplicationCall.handlePostSubscriptionSync() {
        val body = readUtf8BodyCapped()
        val req = if (body.isNotBlank()) {
            runCatching { jsonCodec.decodeFromString(SubscriptionSyncRequest.serializer(), body) }.getOrNull()
        } else {
            null
        }

        val syncResult = withContext(Dispatchers.IO) {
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
        if (syncResult.success) broadcastEvent("subscription_updated")
        respondJson(
            HttpStatusCode.OK,
            mapOf(
                "ok" to syncResult.success,
                "result" to syncResult
            )
        )
    }

    private suspend fun ApplicationCall.handlePostSyncEpg() {
        val ok = withContext(Dispatchers.IO) {
            runCatching { repository.syncEpg() }.isSuccess
        }
        mainHandler.post { remoteListener.onRemoteSyncEpg() }
        respondJson(HttpStatusCode.OK, mapOf("ok" to ok))
    }

    private suspend fun ApplicationCall.handlePostRestoreBuiltin() {
        val rawBody = readUtf8BodyCapped()
        val syncRemote = if (rawBody.isBlank()) true else {
            runCatching { jsonCodec.decodeFromString(RestoreBuiltinRequest.serializer(), rawBody).syncRemote }
                .getOrNull() ?: true
        }
        val (restored, syncRes, totalAfter) = withContext(Dispatchers.IO) {
            val r = repository.restoreBuiltinSources()
            val s = if (syncRemote) runCatching { repository.syncSubscriptions() }.getOrNull() else null
            Triple(r, s, repository.getChannelsSnapshot().size)
        }
        broadcastEvent("channels_updated")
        respondJson(
            HttpStatusCode.OK,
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

    private suspend fun ApplicationCall.handlePostSystemReset() {
        withContext(Dispatchers.IO) { repository.resetToDefaults() }
        broadcastEvent("channels_updated")
        respondJson(HttpStatusCode.OK, mapOf("ok" to true))
    }

    private suspend fun ApplicationCall.handlePostCast() {
        val body = readUtf8BodyCapped()
        if (body.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "请先粘贴或输入播放链接"))
            return
        }
        val req = runCatching { jsonCodec.decodeFromString(CastRequest.serializer(), body) }.getOrNull()
        if (req == null) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "JSON 格式错误"))
            return
        }

        val extractedUrl = extractFirstCastableUrl(req.url.orEmpty())
        if (extractedUrl.isBlank() || extractedUrl.length > MAX_CAST_URL_LEN || !isAllowedStreamOrWebUrl(extractedUrl)) {
            respondJson(
                HttpStatusCode.BadRequest,
                mapOf("ok" to false, "error" to "未识别到有效的直播或视频链接（支持 http/https/rtsp/rtmp）")
            )
            return
        }

        val cleanUa = sanitizeHeaderValue(req.userAgent.orEmpty(), MAX_HEADER_UA_LEN)
        val cleanReferer = sanitizeHeaderValue(req.referer.orEmpty(), MAX_HEADER_REF_LEN)
        if (cleanReferer.isNotEmpty() && !isHttpUrl(cleanReferer)) {
            respondJson(
                HttpStatusCode.BadRequest,
                mapOf("ok" to false, "error" to "Referer 仅支持有效的 http/https 地址")
            )
            return
        }

        val requestedEngine = parseEngineType(req.engine)
        val effectiveEngine = when {
            YouTubeStreamResolver.isYouTubeUrl(extractedUrl) -> EngineType.WEB
            requestedEngine == EngineType.AUTO -> Repository.inferEngineType(extractedUrl)
            else -> requestedEngine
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
            withContext(Dispatchers.IO) {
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
            broadcastEvent("channels_updated")
        }

        mainHandler.post {
            remoteListener.onRemoteCast(castChannel, saveFavorite)
        }
        broadcastStatus()

        respondJson(
            HttpStatusCode.OK,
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

    private suspend fun ApplicationCall.handlePostRemote() {
        val body = readUtf8BodyCapped()
        if (body.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "指令不能为空"))
            return
        }
        val req = runCatching { jsonCodec.decodeFromString(RemoteCommandRequest.serializer(), body) }.getOrNull()
        if (req == null) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "JSON 格式错误"))
            return
        }

        val command = (req.command ?: req.cmd).orEmpty().trim().uppercase(Locale.ROOT)
        val channelId = req.channelId?.trim().orEmpty()
        val outcome = dispatchRemoteCommand(command, channelId, req.value)
        if (outcome.ok) {
            broadcastStatus()
            respondJson(HttpStatusCode.OK, mapOf("ok" to true, "command" to command))
        } else {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to outcome.error))
        }
    }

    private data class CommandOutcome(val ok: Boolean, val error: String = "")

    private fun dispatchRemoteCommand(command: String, channelId: String, numValue: Int?): CommandOutcome {
        return when (command) {
            "UP" -> { mainHandler.post { remoteListener.onRemoteUp() }; CommandOutcome(true) }
            "DOWN" -> { mainHandler.post { remoteListener.onRemoteDown() }; CommandOutcome(true) }
            "NEXT_SOURCE" -> { mainHandler.post { remoteListener.onRemoteNextSource() }; CommandOutcome(true) }
            "RAW_MODE" -> { mainHandler.post { remoteListener.onRemoteToggleRawMode() }; CommandOutcome(true) }
            "RELOAD" -> { mainHandler.post { remoteListener.onRemoteReload() }; CommandOutcome(true) }
            "PLAY_PAUSE" -> { mainHandler.post { remoteListener.onRemoteTogglePlayPause() }; CommandOutcome(true) }
            "MUTE" -> { mainHandler.post { remoteListener.onRemoteToggleMute() }; CommandOutcome(true) }
            "CYCLE_RATIO" -> { mainHandler.post { remoteListener.onRemoteCycleResizeMode() }; CommandOutcome(true) }
            "TOGGLE_DECODER" -> { mainHandler.post { remoteListener.onRemoteToggleDecoder() }; CommandOutcome(true) }
            "RESET_HEALTH" -> { mainHandler.post { remoteListener.onRemoteResetSourceHealth() }; CommandOutcome(true) }
            "SYNC_EPG" -> { mainHandler.post { remoteListener.onRemoteSyncEpg() }; CommandOutcome(true) }
            "PIP" -> { mainHandler.post { remoteListener.onRemoteTogglePip() }; CommandOutcome(true) }
            "SET_VOLUME" -> {
                val pct = numValue?.coerceIn(0, 100) ?: return CommandOutcome(false, "缺少音量参数")
                mainHandler.post { remoteListener.onRemoteSetVolume(pct) }
                CommandOutcome(true)
            }
            "SET_BRIGHTNESS" -> {
                val pct = numValue?.coerceIn(0, 100) ?: return CommandOutcome(false, "缺少亮度参数")
                mainHandler.post { remoteListener.onRemoteSetBrightness(pct) }
                CommandOutcome(true)
            }
            "SELECT_SOURCE" -> {
                val idx = numValue?.coerceAtLeast(0) ?: return CommandOutcome(false, "缺少线路索引")
                mainHandler.post { remoteListener.onRemoteSelectSource(idx) }
                CommandOutcome(true)
            }
            "SET_SLEEP" -> {
                val mins = numValue?.coerceIn(0, 240) ?: 0
                mainHandler.post { remoteListener.onRemoteSetSleepTimer(mins) }
                CommandOutcome(true)
            }
            "TOGGLE_FAVORITE" -> {
                if (channelId.isBlank()) CommandOutcome(false, "无效遥控指令: $command")
                else { mainHandler.post { remoteListener.onRemoteToggleFavorite(channelId) }; CommandOutcome(true) }
            }
            "PLAY_ID" -> {
                if (channelId.isBlank()) CommandOutcome(false, "无效遥控指令: $command")
                else { mainHandler.post { remoteListener.onRemotePlayChannel(channelId) }; CommandOutcome(true) }
            }
            "LAST_CHANNEL" -> { mainHandler.post { remoteListener.onRemoteLastChannel() }; CommandOutcome(true) }
            "FAV_CURRENT" -> { mainHandler.post { remoteListener.onRemoteFavoriteCurrent() }; CommandOutcome(true) }
            "TOGGLE_DRAWER" -> { mainHandler.post { remoteListener.onRemoteToggleDrawer() }; CommandOutcome(true) }
            "OPEN_SOURCES" -> { mainHandler.post { remoteListener.onRemoteOpenSources() }; CommandOutcome(true) }
            "TOGGLE_MANAGE" -> { mainHandler.post { remoteListener.onRemoteToggleManage() }; CommandOutcome(true) }
            "VOL_UP" -> {
                val step = (numValue ?: 1).coerceIn(1, 5)
                mainHandler.post { remoteListener.onRemoteAdjustVolume(step) }
                CommandOutcome(true)
            }
            "VOL_DOWN" -> {
                val step = (numValue ?: 1).coerceIn(1, 5)
                mainHandler.post { remoteListener.onRemoteAdjustVolume(-step) }
                CommandOutcome(true)
            }
            "JUMP_NUMBER" -> {
                val targetNum = numValue?.takeIf { it in 1..9999 }
                    ?: return CommandOutcome(false, "缺少有效台号参数 (1-9999)")
                mainHandler.post { remoteListener.onRemoteJumpNumber(targetNum) }
                CommandOutcome(true)
            }
            "RECORD_TOGGLE" -> { mainHandler.post { remoteListener.onRemoteToggleRecord() }; CommandOutcome(true) }
            "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT", "OK", "BACK", "MENU" -> {
                mainHandler.post { remoteListener.onRemoteKey(command) }
                CommandOutcome(true)
            }
            else -> CommandOutcome(false, "无效遥控指令: $command")
        }
    }

    private suspend fun ApplicationCall.handleGetRecordings() {
        val status = runCatching { remoteListener.getStatusSnapshot() }.getOrDefault(PlayerStatusSnapshot())
        val items = runCatching { remoteListener.getRecordingsSnapshot() }.getOrDefault(emptyList())
        respondJson(
            HttpStatusCode.OK,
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

    private suspend fun ApplicationCall.handlePostRecordStart() {
        val body = readUtf8BodyCapped()
        val req = if (body.isNotBlank()) {
            runCatching { jsonCodec.decodeFromString(RecordStartRequest.serializer(), body) }.getOrNull()
        } else null
        val channelId = req?.channelId?.trim().orEmpty()
        val durationMinutes = (req?.durationMinutes ?: 0).coerceIn(0, 720)
        val started = runCatching { remoteListener.onRemoteStartRecord(channelId, durationMinutes) }.getOrDefault(false)
        if (started) {
            broadcastEvent("recordings_updated")
            broadcastStatus()
        }
        respondJson(
            if (started) HttpStatusCode.OK else HttpStatusCode.Conflict,
            mapOf("ok" to started, "channelId" to channelId, "durationMinutes" to durationMinutes)
        )
    }

    private suspend fun ApplicationCall.handlePostRecordStop() {
        val stopped = runCatching { remoteListener.onRemoteStopRecord() }.getOrDefault(false)
        if (stopped) {
            broadcastEvent("recordings_updated")
            broadcastStatus()
        }
        respondJson(HttpStatusCode.OK, mapOf("ok" to stopped))
    }

    private suspend fun ApplicationCall.handlePostRecordDelete() {
        val body = readUtf8BodyCapped()
        val req = runCatching { jsonCodec.decodeFromString(RecordDeleteRequest.serializer(), body) }.getOrNull()
        val recId = req?.id?.trim().orEmpty()
        if (recId.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "缺少录像 ID"))
            return
        }
        val deleted = runCatching { remoteListener.onRemoteDeleteRecording(recId) }.getOrDefault(false)
        if (deleted) broadcastEvent("recordings_updated")
        respondJson(HttpStatusCode.OK, mapOf("ok" to deleted, "id" to recId))
    }

    private suspend fun ApplicationCall.handlePostRecordExportMp4() {
        val body = readUtf8BodyCapped()
        val req = runCatching { jsonCodec.decodeFromString(RecordExportMp4Request.serializer(), body) }.getOrNull()
        val recId = req?.id?.trim().orEmpty()
        if (recId.isBlank()) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "缺少录像 ID"))
            return
        }
        val replaceOrig = req?.replaceOriginal ?: false
        val started = runCatching { remoteListener.onRemoteExportRecordingMp4(recId, replaceOrig) }.getOrDefault(false)
        if (started) broadcastEvent("recordings_updated")
        respondJson(
            if (started) HttpStatusCode.OK else HttpStatusCode.Conflict,
            mapOf("ok" to started, "id" to recId, "replaceOriginal" to replaceOrig)
        )
    }

    private suspend fun ApplicationCall.handleGetDvrSettings() {
        val settings = runCatching { remoteListener.getDvrSettingsSnapshot() }.getOrDefault(emptyMap())
        respondJson(HttpStatusCode.OK, mapOf("ok" to true, "settings" to settings))
    }

    private suspend fun ApplicationCall.handlePostDvrSettings() {
        val body = readUtf8BodyCapped()
        val req = runCatching { jsonCodec.decodeFromString(DvrSettingsUpdateRequest.serializer(), body) }.getOrNull()
        if (req == null) {
            respondJson(HttpStatusCode.BadRequest, mapOf("ok" to false, "error" to "JSON 格式错误"))
            return
        }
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
        respondJson(HttpStatusCode.OK, mapOf("ok" to ok, "settings" to updated))
    }

    private suspend fun ApplicationCall.readUtf8BodyCapped(): String {
        val channel = receiveChannel()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var total = 0
        while (total < MAX_BODY_BYTES) {
            val read = channel.readAvailable(buffer, 0, minOf(buffer.size, MAX_BODY_BYTES - total))
            if (read <= 0) break
            out.write(buffer, 0, read)
            total += read
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private suspend fun ApplicationCall.respondJson(status: HttpStatusCode, body: Any) {
        response.header(HttpHeaders.CacheControl, "no-store")
        respondText(
            text = JsonCodec.toJsonString(body),
            contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8),
            status = status
        )
    }

    private fun isTrustedLanOrigin(origin: String): Boolean {
        return runCatching {
            val uri = URI(origin)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return false
            val originHost = uri.host?.lowercase(Locale.ROOT).orEmpty()
            originHost == "localhost" ||
                originHost == "127.0.0.1" ||
                originHost.startsWith("192.168.") ||
                originHost.startsWith("10.") ||
                originHost.startsWith("172.")
        }.getOrDefault(false)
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

    @Serializable
    private data class StreamSourcePayload(
        val url: String? = null,
        val engine: String? = null,
        val userAgent: String? = null,
        val referer: String? = null,
        val label: String? = null
    )

    @Serializable
    private data class ChannelPayload(
        val id: String? = null,
        val name: String? = null,
        val group: String? = null,
        val logo: String? = null,
        val sources: List<StreamSourcePayload>? = null
    )

    @Serializable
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

    @Serializable
    private data class RestoreBuiltinRequest(
        val syncRemote: Boolean? = true
    )

    @Serializable
    private data class FavoriteRequest(
        val channelId: String? = null
    )

    @Serializable
    private data class ImportRequest(
        val content: String? = null,
        val group: String? = null
    )

    @Serializable
    private data class ImportTextRequest(
        val content: String? = null,
        val group: String? = null,
        val replace: Boolean? = false
    )

    @Serializable
    private data class ImportUrlRequest(
        val url: String? = null,
        val group: String? = null,
        val subscribe: Boolean? = true
    )

    @Serializable
    private data class BackupRestoreRequest(
        val customChannels: List<ChannelPayload>? = null,
        val channels: List<ChannelPayload>? = null,
        val scripts: List<ScriptPayload>? = null,
        val subscriptions: List<String>? = null,
        val autoRefreshMinutes: Int? = null,
        val favorites: List<String>? = null
    )

    @Serializable
    private data class ScriptPayload(
        val id: String? = null,
        val name: String? = null,
        val matchPattern: String? = null,
        val jsCode: String? = null,
        val enabled: Boolean? = null
    )

    @Serializable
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

    @Serializable
    private data class SubscriptionSyncRequest(
        val url: String? = null,
        val subscriptions: List<String>? = null,
        val autoRefreshMinutes: Int? = null
    )

    @Serializable
    private data class CastRequest(
        val url: String? = null,
        val name: String? = null,
        val saveFavorite: Boolean? = false,
        val userAgent: String? = null,
        val referer: String? = null,
        val engine: String? = null
    )

    @Serializable
    private data class RemoteCommandRequest(
        val command: String? = null,
        val cmd: String? = null,
        val channelId: String? = null,
        val value: Int? = null
    )

    @Serializable
    private data class RecordStartRequest(
        val channelId: String? = null,
        val durationMinutes: Int? = 0
    )

    @Serializable
    private data class RecordDeleteRequest(
        val id: String? = null
    )

    @Serializable
    private data class RecordExportMp4Request(
        val id: String? = null,
        val replaceOriginal: Boolean? = false
    )

    @Serializable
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
        const val SERVER_ENGINE_LABEL = "ktor-cio/3.6.3"
        private const val MAX_PORT_ATTEMPTS = 25
        private const val MAX_BODY_BYTES = 5 * 1024 * 1024
        private const val MAX_BATCH_DELETE = 500
        private const val MAX_CAST_URL_LEN = 4096
        private const val MAX_CAST_NAME_LEN = 80
        private const val MAX_HEADER_UA_LEN = 512
        private const val MAX_HEADER_REF_LEN = 1024
        private const val CLIENT_ACTIVE_WINDOW_MS = 12_000L
        private const val WS_STATUS_PUSH_INTERVAL_MS = 1_500L
        private const val WEB_ASSET_PATH = "web/index.html"
        private val CAST_URL_EXTRACT_REGEX = Regex("""(?:https?|rtsp|rtmp)://[^\s<>"'，。；！？）】》]+""", RegexOption.IGNORE_CASE)

        fun startAvailable(
            context: Context,
            repository: Repository,
            remoteListener: RemoteControlListener,
            preferredPort: Int = DEFAULT_PORT
        ): LocalWebServer {
            var lastException: Throwable? = null
            val candidatePorts = buildList {
                for (offset in 0 until MAX_PORT_ATTEMPTS) add(preferredPort + offset)
                val ephemeral = runCatching { java.net.ServerSocket(0).use { it.localPort } }.getOrDefault(0)
                if (ephemeral > 0 && !contains(ephemeral)) add(ephemeral)
            }
            for (candidatePort in candidatePorts) {
                val server = LocalWebServer(context, repository, remoteListener, candidatePort)
                try {
                    server.start()
                    return server
                } catch (ce: CancellationException) {
                    runCatching { server.stop() }
                    throw ce
                } catch (e: BindException) {
                    lastException = e
                    runCatching { server.stop() }
                } catch (e: IOException) {
                    lastException = e
                    runCatching { server.stop() }
                } catch (e: SecurityException) {
                    lastException = e
                    runCatching { server.stop() }
                } catch (e: IllegalStateException) {
                    lastException = e
                    runCatching { server.stop() }
                }
            }
            throw (lastException as? IOException)
                ?: IOException("Unable to bind LocalWebServer starting at port $preferredPort", lastException)
        }
    }
}
