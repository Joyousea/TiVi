package com.example.server

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.example.data.Repository
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.SourceType
import com.example.model.StreamSource
import com.example.model.UserScript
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.HashMap
import java.util.Locale

class LocalWebServer(
    private val context: Context,
    private val repository: Repository,
    private val remoteListener: RemoteControlListener,
    port: Int = DEFAULT_PORT
) : NanoHTTPD(port) {

    interface RemoteControlListener {
        fun onRemoteUp()
        fun onRemoteDown()
        fun onRemoteNextSource()
        fun onRemoteToggleRawMode()
        fun onRemoteReload()
        fun onRemotePlayChannel(channelId: String)
    }

    private val appContext = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gson: Gson = GsonBuilder().create()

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

    override fun serve(session: IHTTPSession): Response {
        if (session.method == Method.OPTIONS) {
            return addCorsHeaders(newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, ""))
        }

        val uri = session.uri.orEmpty().trimEnd('/').ifEmpty { "/" }
        return try {
            val response = when {
                session.method == Method.GET && (uri == "/" || uri == "/index.html") -> {
                    serveWebConsole()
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
                session.method == Method.POST && uri == "/api/remote" -> {
                    handlePostRemote(session)
                }
                else -> {
                    jsonResponse(Response.Status.NOT_FOUND, mapOf("ok" to false, "error" to "API not found: $uri"))
                }
            }
            addCorsHeaders(response)
        } catch (e: Exception) {
            addCorsHeaders(
                jsonResponse(
                    Response.Status.INTERNAL_ERROR,
                    mapOf("ok" to false, "error" to (e.message ?: "Internal server error"))
                )
            )
        }
    }

    private fun serveWebConsole(): Response {
        val htmlBytes = appContext.assets.open(WEB_ASSET_PATH).use { it.readBytes() }
        val html = String(htmlBytes, Charsets.UTF_8)
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
    }

    private fun handleGetChannels(): Response {
        val channels = runBlocking(Dispatchers.IO) { repository.getChannelsSnapshot() }
        val groups = channels.map { it.group }.distinct()
        val payload = channels.mapIndexed { index, ch ->
            mapOf(
                "number" to (index + 1),
                "id" to ch.id,
                "name" to ch.name,
                "group" to ch.group,
                "logo" to ch.logo,
                "sourceType" to ch.sourceType.name,
                "sources" to ch.sources
            )
        }
        return jsonResponse(
            Response.Status.OK,
            mapOf("ok" to true, "channels" to payload, "groups" to groups)
        )
    }

    private fun handlePostChannels(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "请求体不能为空"))
        }
        val req = gson.fromJson(body, ChannelMutationRequest::class.java)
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

        val chDto = req.channel ?: req.toChannelPayload()
        val name = chDto.name?.trim().orEmpty()
        if (name.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "频道名称不能为空"))
        }

        val sources = chDto.sources.orEmpty().mapIndexedNotNull { idx, s ->
            val url = s.url?.trim().orEmpty()
            if (url.isBlank()) null else StreamSource(
                url = url,
                engine = parseEngineType(s.engine),
                userAgent = s.userAgent?.trim().orEmpty(),
                referer = s.referer?.trim().orEmpty(),
                label = s.label?.trim()?.ifBlank { null } ?: "线路${idx + 1}"
            )
        }.toMutableList()

        if (sources.isEmpty()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "至少需要一条有效播放地址"))
        }

        val channel = Channel(
            id = chDto.id?.trim().orEmpty(),
            name = name,
            group = chDto.group?.trim()?.ifBlank { null } ?: Repository.DEFAULT_WEB_GROUP,
            logo = chDto.logo?.trim().orEmpty(),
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

        val isM3u = textToImport.contains("#EXTM3U", ignoreCase = true) ||
            textToImport.contains("#EXTINF", ignoreCase = true)

        val importedCount = runBlocking(Dispatchers.IO) {
            if (isM3u) {
                val parsed = Repository.parseM3u(textToImport, SourceType.CUSTOM)
                for (ch in parsed) {
                    val target = if (customGroup != null) ch.copy(group = customGroup) else ch
                    repository.addOrUpdateCustomChannel(target)
                }
                parsed.size
            } else {
                val parsed = Repository.parseTvAutoFormat(
                    rawContent = textToImport,
                    group = customGroup ?: Repository.DEFAULT_WEB_GROUP,
                    sourceType = SourceType.CUSTOM
                )
                for (ch in parsed) {
                    repository.addOrUpdateCustomChannel(ch)
                }
                parsed.size
            }
        }

        return jsonResponse(
            Response.Status.OK,
            mapOf(
                "ok" to (importedCount > 0),
                "importedCount" to importedCount,
                "format" to if (isM3u) "m3u" else "tvauto"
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
        if (url.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "订阅链接不能为空"))
        }
        val group = req.group?.trim()?.ifBlank { null } ?: Repository.GROUP_CUSTOM
        val subscribe = req.subscribe ?: true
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
                    sb.append(" tvg-logo=\"").append(ch.logo).append("\"")
                }
                sb.append(" group-title=\"").append(ch.group).append("\"")
                if (src.userAgent.isNotBlank()) {
                    sb.append(" http-user-agent=\"").append(src.userAgent).append("\"")
                }
                if (src.referer.isNotBlank()) {
                    sb.append(" http-referrer=\"").append(src.referer).append("\"")
                }
                sb.append(",").append(ch.name).append('\n')
                sb.append(src.url).append('\n')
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

    private fun handleGetScripts(): Response {
        val scripts = runBlocking(Dispatchers.IO) { repository.getScriptsSnapshot() }
        return jsonResponse(Response.Status.OK, mapOf("ok" to true, "scripts" to scripts))
    }

    private fun handlePostScripts(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "请求体不能为空"))
        }
        val req = gson.fromJson(body, ScriptMutationRequest::class.java)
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
                val newUrls = when {
                    req.subscriptions != null -> req.subscriptions
                    !req.url.isNullOrBlank() -> listOf(req.url)
                    else -> null
                }
                val refreshMins = req.autoRefreshMinutes
                if (newUrls != null || refreshMins != null) {
                    repository.updateConfig { current ->
                        current.copy(
                            subscriptions = newUrls ?: current.subscriptions,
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

    private fun handlePostRemote(session: IHTTPSession): Response {
        val body = readUtf8Body(session)
        if (body.isBlank()) {
            return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "指令不能为空"))
        }
        val req = gson.fromJson(body, RemoteCommandRequest::class.java)
            ?: return jsonResponse(Response.Status.BAD_REQUEST, mapOf("ok" to false, "error" to "JSON 格式错误"))

        val command = (req.command ?: req.cmd).orEmpty().trim().uppercase(Locale.ROOT)
        val channelId = req.channelId?.trim().orEmpty()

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
            "PLAY_ID" -> {
                if (channelId.isBlank()) {
                    false
                } else {
                    mainHandler.post { remoteListener.onRemotePlayChannel(channelId) }
                    true
                }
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
        return newFixedLengthResponse(status, "application/json; charset=utf-8", gson.toJson(body))
    }

    private fun addCorsHeaders(response: Response): Response {
        response.addHeader("Access-Control-Allow-Origin", "*")
        response.addHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS")
        response.addHeader("Access-Control-Allow-Headers", "Content-Type, Accept")
        return response
    }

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

    private data class RemoteCommandRequest(
        val command: String? = null,
        val cmd: String? = null,
        val channelId: String? = null
    )

    companion object {
        const val DEFAULT_PORT = 8080
        private const val MAX_PORT_ATTEMPTS = 25
        private const val MAX_BODY_BYTES = 10 * 1024 * 1024
        private const val WEB_ASSET_PATH = "web/index.html"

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
