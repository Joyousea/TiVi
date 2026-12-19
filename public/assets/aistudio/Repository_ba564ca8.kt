package com.example.data

import android.content.Context
import com.example.model.AppConfig
import com.example.model.Channel
import com.example.model.EngineType
import com.example.model.SourceType
import com.example.model.StreamSource
import com.example.model.SyncResult
import com.example.model.UserScript
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

class Repository private constructor(private val appContext: Context) {

    private val mutex = Mutex()
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val channelsFile = File(appContext.filesDir, CHANNELS_FILE_NAME)
    private val scriptsFile = File(appContext.filesDir, SCRIPTS_FILE_NAME)
    private val configFile = File(appContext.filesDir, CONFIG_FILE_NAME)

    private var initialized = false
    private val channelsCache = mutableListOf<Channel>()
    private val scriptsCache = mutableListOf<UserScript>()
    private var configCache = defaultAppConfig()

    private val _channels = MutableStateFlow<List<Channel>>(emptyList())
    val channels: StateFlow<List<Channel>> = _channels.asStateFlow()

    private val _scripts = MutableStateFlow<List<UserScript>>(emptyList())
    val scripts: StateFlow<List<UserScript>> = _scripts.asStateFlow()

    private val _config = MutableStateFlow(configCache)
    val config: StateFlow<AppConfig> = _config.asStateFlow()

    suspend fun initialize() {
        mutex.withLock {
            if (initialized) return
            withContext(Dispatchers.IO) {
                loadOrSeedInternal()
            }
            initialized = true
        }
    }

    suspend fun getChannelsSnapshot(): List<Channel> {
        ensureInitialized()
        return mutex.withLock {
            snapshotChannelsLocked()
        }
    }

    suspend fun getScriptsSnapshot(): List<UserScript> {
        ensureInitialized()
        return mutex.withLock {
            scriptsCache.map { it.copy() }
        }
    }

    suspend fun getConfigSnapshot(): AppConfig {
        ensureInitialized()
        return mutex.withLock {
            configCache.copy(subscriptions = configCache.subscriptions.toList())
        }
    }

    suspend fun getChannelById(channelId: String): Channel? {
        ensureInitialized()
        return mutex.withLock {
            channelsCache.firstOrNull { it.id == channelId }?.deepCopy()
        }
    }

    suspend fun getChannelByNumber(channelNumber: Int): Channel? {
        if (channelNumber <= 0) return null
        ensureInitialized()
        return mutex.withLock {
            channelsCache.getOrNull(channelNumber - 1)?.deepCopy()
        }
    }

    suspend fun getGroups(): List<String> {
        ensureInitialized()
        return mutex.withLock {
            channelsCache.map { it.group }.distinct()
        }
    }

    suspend fun addOrUpdateCustomChannel(channel: Channel) {
        ensureInitialized()
        mutex.withLock {
            val normalizedSources = channel.sources.mapIndexed { idx, src ->
                src.copy(
                    url = cleanStreamUrl(src.url),
                    label = src.label.ifBlank { "线路${idx + 1}" }
                )
            }.filter { it.url.isNotBlank() }.toMutableList()
            if (normalizedSources.isEmpty()) return

            val targetId = channel.id.ifBlank { "custom_${UUID.randomUUID().toString().take(8)}" }
            val normalized = channel.copy(
                id = targetId,
                name = channel.name.trim().ifBlank { "未命名频道" },
                group = channel.group.trim().ifBlank { DEFAULT_WEB_GROUP },
                sources = normalizedSources,
                sourceType = SourceType.CUSTOM
            )

            val existingIdx = channelsCache.indexOfFirst { it.id == targetId }
            if (existingIdx >= 0) {
                channelsCache[existingIdx] = normalized
            } else {
                val sameNameCustomIdx = channelsCache.indexOfFirst {
                    it.sourceType == SourceType.CUSTOM && it.name.equals(normalized.name, ignoreCase = false)
                }
                if (sameNameCustomIdx >= 0) {
                    val existing = channelsCache[sameNameCustomIdx]
                    val mergedSources = existing.sources.map { it.copy() }.toMutableList()
                    for (src in normalized.sources) {
                        if (mergedSources.none { it.url == src.url && it.engine == src.engine }) {
                            mergedSources.add(src.copy(label = "线路${mergedSources.size + 1}"))
                        }
                    }
                    channelsCache[sameNameCustomIdx] = existing.copy(
                        group = normalized.group,
                        logo = normalized.logo.ifBlank { existing.logo },
                        sources = mergedSources
                    )
                } else {
                    channelsCache.add(normalized)
                }
            }

            withContext(Dispatchers.IO) { persistChannelsLocked() }
            emitChannelsLocked()
        }
    }

    suspend fun removeChannel(channelId: String): Boolean {
        ensureInitialized()
        return mutex.withLock {
            val removed = channelsCache.removeAll { it.id == channelId }
            if (removed) {
                withContext(Dispatchers.IO) { persistChannelsLocked() }
                emitChannelsLocked()
            }
            removed
        }
    }

    suspend fun updateSourceHeaders(
        channelId: String,
        sourceIndex: Int,
        userAgent: String,
        referer: String
    ): Boolean {
        ensureInitialized()
        return mutex.withLock {
            val idx = channelsCache.indexOfFirst { it.id == channelId }
            if (idx < 0) return@withLock false
            val channel = channelsCache[idx]
            if (sourceIndex !in channel.sources.indices) return@withLock false

            val updatedSources = channel.sources.toMutableList()
            val target = updatedSources[sourceIndex]
            updatedSources[sourceIndex] = target.copy(
                userAgent = userAgent.trim(),
                referer = referer.trim()
            )
            channelsCache[idx] = channel.copy(sources = updatedSources)
            withContext(Dispatchers.IO) { persistChannelsLocked() }
            emitChannelsLocked()
            true
        }
    }

    suspend fun saveScript(script: UserScript) {
        ensureInitialized()
        mutex.withLock {
            val targetId = script.id.ifBlank { "script_${UUID.randomUUID().toString().take(8)}" }
            val normalized = script.copy(
                id = targetId,
                name = script.name.trim().ifBlank { "未命名脚本" },
                matchPattern = script.matchPattern.trim().ifBlank { "*" }
            )
            val idx = scriptsCache.indexOfFirst { it.id == targetId }
            if (idx >= 0) {
                scriptsCache[idx] = normalized
            } else {
                scriptsCache.add(normalized)
            }
            withContext(Dispatchers.IO) { persistScriptsLocked() }
            emitScriptsLocked()
        }
    }

    suspend fun deleteScript(scriptId: String): Boolean {
        ensureInitialized()
        return mutex.withLock {
            val removed = scriptsCache.removeAll { it.id == scriptId }
            if (removed) {
                withContext(Dispatchers.IO) { persistScriptsLocked() }
                emitScriptsLocked()
            }
            removed
        }
    }

    suspend fun toggleScript(scriptId: String, enabled: Boolean): Boolean {
        ensureInitialized()
        return mutex.withLock {
            val idx = scriptsCache.indexOfFirst { it.id == scriptId }
            if (idx < 0) return@withLock false
            scriptsCache[idx] = scriptsCache[idx].copy(enabled = enabled)
            withContext(Dispatchers.IO) { persistScriptsLocked() }
            emitScriptsLocked()
            true
        }
    }

    suspend fun findMatchingScripts(url: String): List<UserScript> {
        ensureInitialized()
        return mutex.withLock {
            scriptsCache.filter { it.enabled && matchesPattern(url, it.matchPattern) }
                .map { it.copy() }
        }
    }

    suspend fun updateConfig(transform: (AppConfig) -> AppConfig) {
        ensureInitialized()
        mutex.withLock {
            val updated = transform(configCache)
            configCache = updated.copy(
                subscriptions = updated.subscriptions.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            )
            withContext(Dispatchers.IO) { persistConfigLocked() }
            emitConfigLocked()
        }
    }

    suspend fun updateLastChannelId(channelId: String) {
        ensureInitialized()
        mutex.withLock {
            if (configCache.lastChannelId == channelId) return
            configCache = configCache.copy(lastChannelId = channelId)
            withContext(Dispatchers.IO) { persistConfigLocked() }
            emitConfigLocked()
        }
    }

    suspend fun importTvAutoText(rawText: String, replaceCustomWeb: Boolean = false): Int {
        ensureInitialized()
        val parsed = parseTvAutoFormat(rawText, group = DEFAULT_WEB_GROUP, sourceType = SourceType.CUSTOM)
        if (parsed.isEmpty()) return 0

        mutex.withLock {
            if (replaceCustomWeb) {
                channelsCache.removeAll {
                    it.sourceType == SourceType.CUSTOM &&
                        it.sources.all { src -> src.engine == EngineType.WEB }
                }
            }
            for (incoming in parsed) {
                val existingIdx = channelsCache.indexOfFirst {
                    it.sourceType == SourceType.CUSTOM && it.name == incoming.name
                }
                if (existingIdx >= 0) {
                    val existing = channelsCache[existingIdx]
                    val merged = existing.sources.map { it.copy() }.toMutableList()
                    for (src in incoming.sources) {
                        if (merged.none { it.url == src.url && it.engine == src.engine }) {
                            merged.add(src.copy(label = "线路${merged.size + 1}"))
                        }
                    }
                    channelsCache[existingIdx] = existing.copy(sources = merged)
                } else {
                    channelsCache.add(incoming.deepCopy())
                }
            }
            withContext(Dispatchers.IO) { persistChannelsLocked() }
            emitChannelsLocked()
        }
        return parsed.size
    }

    suspend fun exportTvAutoText(onlyWebOrCustom: Boolean = false): String {
        ensureInitialized()
        val snapshot = mutex.withLock {
            if (onlyWebOrCustom) {
                channelsCache.filter {
                    it.sourceType == SourceType.CUSTOM ||
                        it.sources.any { src -> src.engine == EngineType.WEB }
                }.map { it.deepCopy() }
            } else {
                snapshotChannelsLocked()
            }
        }
        return exportTvAutoFormat(snapshot)
    }

    suspend fun syncSubscriptions(overrideUrls: List<String>? = null): SyncResult {
        ensureInitialized()
        val urls = mutex.withLock {
            (overrideUrls ?: configCache.subscriptions)
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
        }

        if (urls.isEmpty()) {
            val total = mutex.withLock { channelsCache.size }
            return SyncResult(
                success = false,
                syncedSubscriptions = 0,
                subscriptionChannelCount = 0,
                totalChannelCount = total,
                errorMessage = "未配置订阅链接"
            )
        }

        var syncedCount = 0
        val fetchedPayloads = mutableListOf<String>()
        var lastError: String? = null

        withContext(Dispatchers.IO) {
            for (url in urls) {
                try {
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", DEFAULT_FETCH_USER_AGENT)
                        .get()
                        .build()
                    httpClient.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            val body = response.body?.string().orEmpty()
                            if (body.isNotBlank()) {
                                fetchedPayloads.add(body)
                                syncedCount++
                            } else {
                                lastError = "订阅内容为空: $url"
                            }
                        } else {
                            lastError = "HTTP ${response.code}: $url"
                        }
                    }
                } catch (e: Exception) {
                    lastError = e.message ?: "订阅拉取失败: $url"
                }
            }
        }

        if (fetchedPayloads.isEmpty()) {
            val total = mutex.withLock { channelsCache.size }
            return SyncResult(
                success = false,
                syncedSubscriptions = 0,
                subscriptionChannelCount = 0,
                totalChannelCount = total,
                errorMessage = lastError ?: "所有订阅同步失败"
            )
        }

        val aggregatedSubChannels = parseMultipleM3u(fetchedPayloads, SourceType.SUBSCRIPTION)
        if (aggregatedSubChannels.isEmpty()) {
            val total = mutex.withLock { channelsCache.size }
            return SyncResult(
                success = false,
                syncedSubscriptions = syncedCount,
                subscriptionChannelCount = 0,
                totalChannelCount = total,
                errorMessage = "未解析到有效频道条目"
            )
        }

        return mutex.withLock {
            val preservedHeaders = HashMap<String, Pair<String, String>>()
            for (existing in channelsCache) {
                if (existing.sourceType == SourceType.SUBSCRIPTION) {
                    for (src in existing.sources) {
                        if (src.userAgent.isNotBlank() || src.referer.isNotBlank()) {
                            preservedHeaders["${existing.name}|${src.url}"] =
                                src.userAgent to src.referer
                        }
                    }
                }
            }

            val updatedSubChannels = aggregatedSubChannels.map { channel ->
                val mergedSources = channel.sources.map { src ->
                    val saved = preservedHeaders["${channel.name}|${src.url}"]
                    if (saved != null) {
                        src.copy(
                            userAgent = saved.first.ifBlank { src.userAgent },
                            referer = saved.second.ifBlank { src.referer }
                        )
                    } else {
                        src
                    }
                }.toMutableList()
                channel.copy(sources = mergedSources)
            }

            val preservedCustomChannels = channelsCache
                .filter { it.sourceType == SourceType.CUSTOM }
                .map { it.deepCopy() }

            channelsCache.clear()
            channelsCache.addAll(updatedSubChannels)
            channelsCache.addAll(preservedCustomChannels)

            withContext(Dispatchers.IO) { persistChannelsLocked() }
            emitChannelsLocked()

            SyncResult(
                success = true,
                syncedSubscriptions = syncedCount,
                subscriptionChannelCount = updatedSubChannels.size,
                totalChannelCount = channelsCache.size,
                errorMessage = lastError
            )
        }
    }

    suspend fun resetToDefaults() {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                channelsFile.delete()
                scriptsFile.delete()
                configFile.delete()
                channelsCache.clear()
                scriptsCache.clear()
                loadOrSeedInternal()
            }
            initialized = true
        }
    }

    private suspend fun ensureInitialized() {
        if (!initialized) {
            initialize()
        }
    }

    private fun loadOrSeedInternal() {
        // 1. Seed & emit user scripts BEFORE channels so WebView hijacking scripts are ready on first frame
        val loadedScripts = readJsonList<UserScript>(scriptsFile, SCRIPT_LIST_TYPE) { raw: UserScript ->
            raw.copy(
                id = raw.id.ifBlank { "script_${UUID.randomUUID().toString().take(8)}" },
                name = raw.name.ifBlank { "未命名脚本" },
                matchPattern = raw.matchPattern.ifBlank { "*" },
                jsCode = raw.jsCode
            )
        }

        scriptsCache.clear()
        if (loadedScripts != null && scriptsFile.exists()) {
            scriptsCache.addAll(loadedScripts)
        } else {
            scriptsCache.addAll(loadDefaultScriptsFromAssets())
            persistScriptsLocked()
        }
        emitScriptsLocked()

        // 2. Load cached channels or rebuild unified M3U + TVAuto official web channels from assets
        val loadedChannels = readJsonList(channelsFile, CHANNEL_LIST_TYPE) { raw: Channel ->
            raw.copy(
                id = raw.id.ifBlank { deterministicChannelId(raw.sourceType, raw.name) },
                name = raw.name.ifBlank { "未命名频道" },
                group = raw.group.ifBlank { DEFAULT_STREAM_GROUP },
                sources = raw.sources.orEmpty().mapIndexed { idx, src ->
                    src.copy(
                        url = cleanStreamUrl(src.url),
                        label = src.label.ifBlank { "线路${idx + 1}" }
                    )
                }.filter { it.url.isNotBlank() }.toMutableList()
            )
        }

        if (loadedChannels != null && channelsFile.exists()) {
            channelsCache.clear()
            channelsCache.addAll(loadedChannels.filter { it.sources.isNotEmpty() })
        } else {
            val seededChannels = buildDefaultChannelsFromAssets()
            channelsCache.clear()
            channelsCache.addAll(seededChannels)
            persistChannelsLocked()
        }

        // 3. Load or seed app config
        val loadedConfig = readJsonObject(configFile, AppConfig::class.java)
        configCache = if (loadedConfig != null && configFile.exists()) {
            loadedConfig.copy(
                subscriptions = loadedConfig.subscriptions.ifEmpty { listOf(DEFAULT_SUBSCRIPTION_URL) }
            )
        } else {
            defaultAppConfig(channelsCache.firstOrNull()?.id.orEmpty()).also {
                configCache = it
                persistConfigLocked()
            }
        }

        emitChannelsLocked()
        emitConfigLocked()
    }

    private fun loadDefaultScriptsFromAssets(): List<UserScript> {
        return runCatching {
            val jsonText = appContext.assets.open(DEFAULT_SCRIPTS_ASSET)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            if (jsonText.isBlank()) return@runCatching emptyList()

            val parsedDtos: List<DefaultScriptDto>? = gson.fromJson(jsonText, SCRIPT_DTO_LIST_TYPE)
            parsedDtos.orEmpty().mapIndexedNotNull { idx, dto ->
                val code = dto.jsCode?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                val pattern = dto.matchPattern?.trim()?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                UserScript(
                    id = dto.id?.trim()?.takeIf { it.isNotBlank() } ?: "builtin_script_${idx + 1}",
                    name = dto.name?.trim()?.takeIf { it.isNotBlank() } ?: "内置脚本 ${idx + 1}",
                    matchPattern = pattern,
                    jsCode = code,
                    enabled = dto.enabled ?: true
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun buildDefaultChannelsFromAssets(): List<Channel> {
        val m3uText = runCatching {
            appContext.assets.open(DEFAULT_M3U_ASSET)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        }.getOrDefault("")

        val tvAutoText = runCatching {
            appContext.assets.open(DEFAULT_TVAUTO_ASSET)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        }.getOrDefault("")

        val m3uChannels = parseM3u(m3uText, SourceType.SUBSCRIPTION)
        val webChannels = parseTvAutoFormat(
            rawContent = tvAutoText,
            group = OFFICIAL_WEB_GROUP,
            sourceType = SourceType.CUSTOM
        ).ifEmpty { createBuiltInWebChannels() }

        val mergedByName = LinkedHashMap<String, Channel>()

        for (channel in m3uChannels) {
            val key = channel.name.trim()
            val existing = mergedByName[key]
            if (existing != null) {
                mergeSourcesIntoChannel(existing, channel.sources)
            } else {
                mergedByName[key] = channel.deepCopy()
            }
        }

        for (webChannel in webChannels) {
            val key = webChannel.name.trim()
            val existing = mergedByName[key]
            if (existing != null) {
                mergeSourcesIntoChannel(existing, webChannel.sources)
            } else {
                mergedByName[key] = webChannel.deepCopy()
            }
        }

        return mergedByName.values.toList()
    }

    private fun mergeSourcesIntoChannel(target: Channel, incoming: List<StreamSource>) {
        for (src in incoming) {
            val exists = target.sources.any { it.url == src.url && it.engine == src.engine }
            if (!exists) {
                target.sources.add(src.copy(label = "线路${target.sources.size + 1}"))
            }
        }
    }

    private fun createBuiltInWebChannels(): List<Channel> {
        return listOf(
            Channel(
                id = "web_cctv1",
                name = "CCTV-1 综合",
                group = OFFICIAL_WEB_GROUP,
                logo = "",
                sources = mutableListOf(
                    StreamSource(
                        url = "https://tv.cctv.com/live/cctv1/",
                        engine = EngineType.WEB,
                        label = "线路1"
                    )
                ),
                sourceType = SourceType.CUSTOM
            ),
            Channel(
                id = "web_cctv5",
                name = "CCTV-5 体育",
                group = OFFICIAL_WEB_GROUP,
                logo = "",
                sources = mutableListOf(
                    StreamSource(
                        url = "https://tv.cctv.com/live/cctv5/",
                        engine = EngineType.WEB,
                        label = "线路1"
                    )
                ),
                sourceType = SourceType.CUSTOM
            ),
            Channel(
                id = "web_jstv",
                name = "江苏卫视",
                group = OFFICIAL_WEB_GROUP,
                logo = "",
                sources = mutableListOf(
                    StreamSource(
                        url = "https://jstv.com",
                        engine = EngineType.WEB,
                        label = "线路1"
                    )
                ),
                sourceType = SourceType.CUSTOM
            )
        )
    }

    private fun defaultAppConfig(lastChannelId: String = ""): AppConfig = AppConfig(
        subscriptions = listOf(DEFAULT_SUBSCRIPTION_URL),
        autoRefreshMinutes = 0,
        lastChannelId = lastChannelId
    )

    private fun snapshotChannelsLocked(): List<Channel> =
        channelsCache.map { it.deepCopy() }

    private fun emitChannelsLocked() {
        _channels.value = snapshotChannelsLocked()
    }

    private fun emitScriptsLocked() {
        _scripts.value = scriptsCache.map { it.copy() }
    }

    private fun emitConfigLocked() {
        _config.value = configCache.copy(subscriptions = configCache.subscriptions.toList())
    }

    private fun persistChannelsLocked() {
        writeAtomicJson(channelsFile, gson.toJson(channelsCache))
    }

    private fun persistScriptsLocked() {
        writeAtomicJson(scriptsFile, gson.toJson(scriptsCache))
    }

    private fun persistConfigLocked() {
        writeAtomicJson(configFile, gson.toJson(configCache))
    }

    private fun writeAtomicJson(target: File, json: String) {
        val tempFile = File(target.parentFile, "${target.name}.tmp")
        tempFile.writeText(json, Charsets.UTF_8)
        if (target.exists()) {
            target.delete()
        }
        if (!tempFile.renameTo(target)) {
            target.writeText(json, Charsets.UTF_8)
            tempFile.delete()
        }
    }

    private inline fun <T> readJsonList(
        file: File,
        type: java.lang.reflect.Type,
        sanitize: (T) -> T
    ): List<T>? {
        if (!file.exists()) return null
        return runCatching {
            val content = file.readText(Charsets.UTF_8)
            if (content.isBlank()) return null
            val list: List<T>? = gson.fromJson(content, type)
            list?.map(sanitize)
        }.getOrNull()
    }

    private fun <T> readJsonObject(file: File, clazz: Class<T>): T? {
        if (!file.exists()) return null
        return runCatching {
            val content = file.readText(Charsets.UTF_8)
            if (content.isBlank()) return null
            gson.fromJson(content, clazz)
        }.getOrNull()
    }

    private data class DefaultScriptDto(
        val id: String? = null,
        val name: String? = null,
        val matchPattern: String? = null,
        val jsCode: String? = null,
        val enabled: Boolean? = null
    )

    companion object {
        const val DEFAULT_M3U_ASSET = "default.m3u"
        const val DEFAULT_TVAUTO_ASSET = "tvauto_default.txt"
        const val DEFAULT_SCRIPTS_ASSET = "default_scripts.json"
        const val DEFAULT_SUBSCRIPTION_URL =
            "https://raw.githubusercontent.com/YueChan/Live/refs/heads/main/GNTV.m3u"
        const val DEFAULT_STREAM_GROUP = "默认频道"
        const val DEFAULT_WEB_GROUP = "网页直播"
        const val OFFICIAL_WEB_GROUP = "官方网页"

        private const val CHANNELS_FILE_NAME = "channels.json"
        private const val SCRIPTS_FILE_NAME = "scripts.json"
        private const val CONFIG_FILE_NAME = "config.json"
        private const val DEFAULT_FETCH_USER_AGENT = "TiviAutoPro/1.0 (Android TV; OkHttp)"

        private val EXTINF_ATTR_REGEX = Regex("""([A-Za-z0-9_-]+)\s*=\s*"([^"]*)"""")
        private val TVAUTO_PAIR_REGEX = Regex(""""((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*;?""")

        private val CHANNEL_LIST_TYPE =
            TypeToken.getParameterized(List::class.java, Channel::class.java).type
        private val SCRIPT_LIST_TYPE =
            TypeToken.getParameterized(List::class.java, UserScript::class.java).type
        private val SCRIPT_DTO_LIST_TYPE =
            TypeToken.getParameterized(List::class.java, DefaultScriptDto::class.java).type

        @Volatile
        private var instance: Repository? = null

        fun getInstance(context: Context): Repository {
            return instance ?: synchronized(this) {
                instance ?: Repository(context.applicationContext).also { instance = it }
            }
        }

        fun cleanStreamUrl(rawUrl: String): String {
            return rawUrl.trim()
                .replace("&amp%3B", "&", ignoreCase = true)
                .replace("&amp;", "&", ignoreCase = true)
        }

        fun parseM3u(
            rawContent: String,
            sourceType: SourceType = SourceType.SUBSCRIPTION
        ): List<Channel> {
            return parseMultipleM3u(listOf(rawContent), sourceType)
        }

        fun parseMultipleM3u(
            payloads: List<String>,
            sourceType: SourceType = SourceType.SUBSCRIPTION
        ): List<Channel> {
            val aggregated = LinkedHashMap<String, Channel>()

            for (rawContent in payloads) {
                val content = rawContent.removePrefix("\uFEFF")
                if (content.isBlank()) continue

                var pendingName: String? = null
                var pendingGroup: String? = null
                var pendingLogo: String? = null
                var pendingUserAgent: String? = null
                var pendingReferer: String? = null

                for (rawLine in content.lineSequence()) {
                    val line = rawLine.trim()
                    if (line.isEmpty()) continue

                    when {
                        line.startsWith("#EXTM3U", ignoreCase = true) -> continue

                        line.startsWith("#EXTINF:", ignoreCase = true) -> {
                            val headerBody = line.substringAfter(":", "")
                            val splitIdx = findCommaOutsideQuotes(headerBody)
                            val attrSegment = if (splitIdx >= 0) headerBody.substring(0, splitIdx) else headerBody
                            val titleSegment = if (splitIdx >= 0) headerBody.substring(splitIdx + 1).trim() else ""

                            val attrs = HashMap<String, String>()
                            for (match in EXTINF_ATTR_REGEX.findAll(attrSegment)) {
                                attrs[match.groupValues[1].lowercase()] = match.groupValues[2].trim()
                            }

                            pendingName = titleSegment.ifBlank { attrs["tvg-name"].orEmpty() }
                            pendingGroup = attrs["group-title"]
                            pendingLogo = attrs["tvg-logo"]
                            pendingUserAgent = attrs["user-agent"] ?: attrs["http-user-agent"]
                            pendingReferer = attrs["referer"]
                                ?: attrs["http-referer"]
                                ?: attrs["http-referrer"]
                        }

                        line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                            val grp = line.substringAfter(":", "").trim()
                            if (grp.isNotBlank() && pendingGroup.isNullOrBlank()) {
                                pendingGroup = grp
                            }
                        }

                        line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                            val opt = line.substringAfter(":", "").trim()
                            when {
                                opt.startsWith("http-user-agent=", ignoreCase = true) -> {
                                    pendingUserAgent = opt.substringAfter("=").trim()
                                }
                                opt.startsWith("http-referrer=", ignoreCase = true) ||
                                    opt.startsWith("http-referer=", ignoreCase = true) -> {
                                    pendingReferer = opt.substringAfter("=").trim()
                                }
                            }
                        }

                        line.startsWith("#") -> continue

                        else -> {
                            val cleanedUrl = cleanStreamUrl(line)
                            if (cleanedUrl.isNotBlank()) {
                                val channelName = pendingName?.trim()?.takeIf { it.isNotBlank() } ?: "未命名频道"
                                val groupName = pendingGroup?.trim()?.takeIf { it.isNotBlank() } ?: DEFAULT_STREAM_GROUP
                                val logoUrl = pendingLogo?.trim().orEmpty()
                                val ua = pendingUserAgent?.trim().orEmpty()
                                val ref = pendingReferer?.trim().orEmpty()

                                val existing = aggregated[channelName]
                                if (existing != null) {
                                    val duplicate = existing.sources.any {
                                        it.url == cleanedUrl && it.engine == EngineType.EXO
                                    }
                                    if (!duplicate) {
                                        existing.sources.add(
                                            StreamSource(
                                                url = cleanedUrl,
                                                engine = EngineType.EXO,
                                                userAgent = ua,
                                                referer = ref,
                                                label = "线路${existing.sources.size + 1}"
                                            )
                                        )
                                    }
                                    if (existing.logo.isBlank() && logoUrl.isNotBlank()) {
                                        aggregated[channelName] = existing.copy(logo = logoUrl)
                                    }
                                } else {
                                    aggregated[channelName] = Channel(
                                        id = deterministicChannelId(sourceType, channelName),
                                        name = channelName,
                                        group = groupName,
                                        logo = logoUrl,
                                        sources = mutableListOf(
                                            StreamSource(
                                                url = cleanedUrl,
                                                engine = EngineType.EXO,
                                                userAgent = ua,
                                                referer = ref,
                                                label = "线路1"
                                            )
                                        ),
                                        sourceType = sourceType
                                    )
                                }
                            }

                            pendingName = null
                            pendingGroup = null
                            pendingLogo = null
                            pendingUserAgent = null
                            pendingReferer = null
                        }
                    }
                }
            }

            return aggregated.values.toList()
        }

        fun parseTvAutoFormat(
            rawContent: String,
            group: String = DEFAULT_WEB_GROUP,
            sourceType: SourceType = SourceType.CUSTOM
        ): List<Channel> {
            val content = rawContent.removePrefix("\uFEFF")
            if (content.isBlank()) return emptyList()

            val aggregated = LinkedHashMap<String, Channel>()
            for (match in TVAUTO_PAIR_REGEX.findAll(content)) {
                val name = unescapeTvAutoField(match.groupValues[1]).trim()
                val rawUrl = unescapeTvAutoField(match.groupValues[2]).trim()
                val cleanedUrl = cleanStreamUrl(rawUrl)
                if (name.isBlank() || cleanedUrl.isBlank()) continue

                val existing = aggregated[name]
                if (existing != null) {
                    val duplicate = existing.sources.any {
                        it.url == cleanedUrl && it.engine == EngineType.WEB
                    }
                    if (!duplicate) {
                        existing.sources.add(
                            StreamSource(
                                url = cleanedUrl,
                                engine = EngineType.WEB,
                                label = "线路${existing.sources.size + 1}"
                            )
                        )
                    }
                } else {
                    aggregated[name] = Channel(
                        id = deterministicChannelId(sourceType, name),
                        name = name,
                        group = group.trim().ifBlank { DEFAULT_WEB_GROUP },
                        logo = "",
                        sources = mutableListOf(
                            StreamSource(
                                url = cleanedUrl,
                                engine = EngineType.WEB,
                                label = "线路1"
                            )
                        ),
                        sourceType = sourceType
                    )
                }
            }
            return aggregated.values.toList()
        }

        fun exportTvAutoFormat(channels: List<Channel>): String {
            val lines = mutableListOf<String>()
            for (channel in channels) {
                val safeName = escapeTvAutoField(channel.name)
                for (source in channel.sources) {
                    val safeUrl = escapeTvAutoField(source.url)
                    lines.add("\"$safeName\",\"$safeUrl\";")
                }
            }
            return lines.joinToString(separator = "\n")
        }

        private fun findCommaOutsideQuotes(text: String): Int {
            var inQuotes = false
            for (i in text.indices) {
                when (text[i]) {
                    '"' -> inQuotes = !inQuotes
                    ',' -> if (!inQuotes) return i
                }
            }
            return -1
        }

        private fun escapeTvAutoField(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "\\\"")

        private fun unescapeTvAutoField(value: String): String =
            value.replace("\\\"", "\"").replace("\\\\", "\\")

        private fun deterministicChannelId(sourceType: SourceType, name: String): String {
            val prefix = if (sourceType == SourceType.SUBSCRIPTION) "sub" else "custom"
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(name.trim().lowercase().toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(12)
            return "${prefix}_$digest"
        }

        private fun matchesPattern(url: String, pattern: String): Boolean {
            val trimmed = pattern.trim()
            if (trimmed.isEmpty() || trimmed == "*") return true
            val regexStr = Regex.escape(trimmed).replace("\\*", ".*")
            return Regex(regexStr, RegexOption.IGNORE_CASE).containsMatchIn(url)
        }
    }
}
