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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class Repository private constructor(private val appContext: Context) {

    private val mutex = Mutex()
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    // Fast-fail OkHttpClient dedicated to subscription probing & mirror fallback (3s connect / 6s read)
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(PROBE_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(PROBE_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
        .writeTimeout(PROBE_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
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
                loadOrSeedInternalLocked()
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

            val dedupedSources = deduplicateSourcesByUrl(normalizedSources)
            val targetId = channel.id.ifBlank { "custom_${UUID.randomUUID().toString().take(8)}" }
            val normalized = channel.copy(
                id = targetId,
                name = channel.name.trim().ifBlank { "未命名频道" },
                group = channel.group.trim().ifBlank { DEFAULT_WEB_GROUP },
                sources = dedupedSources,
                sourceType = SourceType.CUSTOM
            )

            val existingIdx = channelsCache.indexOfFirst { it.id == targetId }
            if (existingIdx >= 0) {
                channelsCache[existingIdx] = normalized
            } else {
                val normalizedKey = normalizeChannelMatchKey(normalized.name)
                val sameNameCustomIdx = channelsCache.indexOfFirst {
                    it.sourceType == SourceType.CUSTOM &&
                        normalizeChannelMatchKey(it.name) == normalizedKey
                }
                if (sameNameCustomIdx >= 0) {
                    val existing = channelsCache[sameNameCustomIdx]
                    val mergedSources = existing.sources.map { it.copy() }.toMutableList()
                    for (src in normalized.sources) {
                        val trimmedUrl = src.url.trim()
                        if (mergedSources.none { it.url.trim() == trimmedUrl }) {
                            mergedSources.add(src.copy(url = trimmedUrl, label = "线路${mergedSources.size + 1}"))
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
                val incomingKey = normalizeChannelMatchKey(incoming.name)
                val existingIdx = channelsCache.indexOfFirst {
                    it.sourceType == SourceType.CUSTOM &&
                        it.sources.all { src -> src.engine == EngineType.WEB } &&
                        normalizeChannelMatchKey(it.name) == incomingKey
                }
                if (existingIdx >= 0) {
                    val existing = channelsCache[existingIdx]
                    val merged = existing.sources.map { it.copy() }.toMutableList()
                    for (src in incoming.sources) {
                        val trimmedUrl = src.url.trim()
                        if (merged.none { it.url.trim() == trimmedUrl }) {
                            merged.add(src.copy(url = trimmedUrl, label = "线路${merged.size + 1}"))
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

        val preferredMirror = AtomicReference<String?>(null)
        val fetchResults = withContext(Dispatchers.IO) {
            supervisorScope {
                urls.map { url ->
                    async {
                        runCatching { fetchSubscriptionWithMirrorFallback(url, preferredMirror) }
                    }
                }.awaitAll()
            }
        }

        val fetchedPayloads = mutableListOf<Pair<String, String>>()
        var lastError: String? = null
        for (result in fetchResults) {
            result.onSuccess { fetched ->
                fetchedPayloads.add(fetched.sourceUrl to fetched.content)
            }.onFailure { err ->
                lastError = err.message ?: "订阅拉取失败"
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

        val aggregatedSubChannels = parseMultipleM3uWithOrigins(
            payloads = fetchedPayloads,
            sourceType = SourceType.SUBSCRIPTION
        )
        if (aggregatedSubChannels.isEmpty()) {
            val total = mutex.withLock { channelsCache.size }
            return SyncResult(
                success = false,
                syncedSubscriptions = fetchedPayloads.size,
                subscriptionChannelCount = 0,
                totalChannelCount = total,
                errorMessage = "未解析到有效频道条目"
            )
        }

        return mutex.withLock {
            val preservedHeaders = HashMap<String, Pair<String, String>>()
            for (existing in channelsCache) {
                if (existing.sourceType == SourceType.SUBSCRIPTION) {
                    val key = normalizeChannelMatchKey(existing.name)
                    for (src in existing.sources) {
                        if (src.userAgent.isNotBlank() || src.referer.isNotBlank()) {
                            preservedHeaders["$key|${src.url.trim()}"] =
                                src.userAgent to src.referer
                        }
                    }
                }
            }

            val updatedSubChannels = aggregatedSubChannels.map { channel ->
                val key = normalizeChannelMatchKey(channel.name)
                val mergedSources = channel.sources.map { src ->
                    val saved = preservedHeaders["$key|${src.url.trim()}"]
                    if (saved != null) {
                        src.copy(
                            userAgent = saved.first.ifBlank { src.userAgent },
                            referer = saved.second.ifBlank { src.referer }
                        )
                    } else {
                        src
                    }
                }.toMutableList()
                channel.copy(sources = deduplicateSourcesByUrl(mergedSources))
            }

            val preservedCustomChannels = channelsCache
                .filter { it.sourceType == SourceType.CUSTOM }
                .map { it.deepCopy() }

            val sortedUnified = sortChannelsByGroupPriority(updatedSubChannels + preservedCustomChannels)
            channelsCache.clear()
            channelsCache.addAll(sortedUnified)

            withContext(Dispatchers.IO) { persistChannelsLocked() }
            emitChannelsLocked()

            SyncResult(
                success = true,
                syncedSubscriptions = fetchedPayloads.size,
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
                loadOrSeedInternalLocked()
            }
            initialized = true
        }
    }

    private suspend fun ensureInitialized() {
        if (!initialized) {
            initialize()
        }
    }

    private fun fetchSubscriptionWithMirrorFallback(
        rawUrl: String,
        preferredMirror: AtomicReference<String?>
    ): FetchedSubscription {
        val cleanUrl = cleanStreamUrl(rawUrl)
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            throw IllegalArgumentException("无效订阅协议: $cleanUrl")
        }

        val candidates = buildAttemptCandidates(cleanUrl, preferredMirror.get())
        var lastException: Exception? = null

        for (candidate in candidates) {
            try {
                val request = Request.Builder()
                    .url(candidate.requestUrl)
                    .header("User-Agent", DEFAULT_FETCH_USER_AGENT)
                    .header("Accept", "*/*")
                    .get()
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        lastException = IllegalStateException("HTTP ${response.code}: ${candidate.label}")
                        return@use
                    }
                    val body = response.body?.string().orEmpty()
                    if (!body.contains(M3U_MAGIC_HEADER, ignoreCase = true)) {
                        lastException = IllegalStateException("响应非有效 #EXTM3U: ${candidate.label}")
                        return@use
                    }
                    if (candidate.mirrorHost != null) {
                        preferredMirror.set(candidate.mirrorHost)
                    }
                    return FetchedSubscription(sourceUrl = cleanUrl, content = body)
                }
            } catch (e: Exception) {
                lastException = e
            }
        }

        throw lastException ?: IllegalStateException("订阅拉取失败: $cleanUrl")
    }

    private fun buildAttemptCandidates(
        cleanTargetUrl: String,
        preferredMirrorHost: String?
    ): List<FetchCandidate> {
        if (!isGitHubRawUrl(cleanTargetUrl)) {
            return listOf(FetchCandidate(requestUrl = cleanTargetUrl, mirrorHost = null, label = "direct"))
        }

        val candidates = mutableListOf<FetchCandidate>()
        if (!preferredMirrorHost.isNullOrBlank()) {
            candidates.add(
                FetchCandidate(
                    requestUrl = buildMirrorUrl(preferredMirrorHost, cleanTargetUrl),
                    mirrorHost = preferredMirrorHost,
                    label = preferredMirrorHost
                )
            )
        }

        candidates.add(FetchCandidate(requestUrl = cleanTargetUrl, mirrorHost = null, label = "direct"))

        for (mirrorHost in GITHUB_MIRROR_HOSTS) {
            if (mirrorHost != preferredMirrorHost) {
                candidates.add(
                    FetchCandidate(
                        requestUrl = buildMirrorUrl(mirrorHost, cleanTargetUrl),
                        mirrorHost = mirrorHost,
                        label = mirrorHost
                    )
                )
            }
        }
        return candidates
    }

    private fun loadOrSeedInternalLocked() {
        val defaultScripts = loadDefaultScriptsFromAssets()
        val defaultWebChannels = loadDefaultWebChannelsFromAssets()

        // 1. Load & incrementally migrate user scripts BEFORE channels so WebView scripts are ready on first frame
        var scriptsDirty = false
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
            val existingIds = scriptsCache.mapTo(HashSet()) { it.id }
            for (builtin in defaultScripts) {
                if (existingIds.add(builtin.id)) {
                    scriptsCache.add(builtin.copy())
                    scriptsDirty = true
                }
            }
        } else {
            scriptsCache.addAll(defaultScripts)
            scriptsDirty = true
        }
        if (scriptsDirty) {
            persistScriptsLocked()
        }
        emitScriptsLocked()

        // 2. Load & incrementally migrate channels (preserving strict EXO / WEB engine isolation)
        var channelsDirty = false
        val loadedChannels = readJsonList(channelsFile, CHANNEL_LIST_TYPE) { raw: Channel ->
            raw.copy(
                id = raw.id.ifBlank { deterministicChannelId(raw.sourceType, raw.name) },
                name = raw.name.ifBlank { "未命名频道" },
                group = raw.group.ifBlank { DEFAULT_STREAM_GROUP },
                sources = deduplicateSourcesByUrl(
                    raw.sources.orEmpty().mapIndexed { idx, src ->
                        src.copy(
                            url = cleanStreamUrl(src.url),
                            label = src.label.ifBlank { "线路${idx + 1}" }
                        )
                    }.filter { it.url.isNotBlank() }
                )
            )
        }

        channelsCache.clear()
        if (loadedChannels != null && channelsFile.exists()) {
            channelsCache.addAll(loadedChannels.filter { it.sources.isNotEmpty() })
            val mergedWebDelta = mergeMissingOfficialWebChannelsLocked(defaultWebChannels)
            if (mergedWebDelta) {
                channelsDirty = true
            }
        } else {
            channelsCache.addAll(buildDefaultChannelsFromAssets(defaultWebChannels))
            channelsDirty = true
        }

        val sortedChannels = sortChannelsByGroupPriority(channelsCache)
        if (sortedChannels != channelsCache) {
            val orderChanged = sortedChannels.map { it.id } != channelsCache.map { it.id }
            channelsCache.clear()
            channelsCache.addAll(sortedChannels)
            if (orderChanged) {
                channelsDirty = true
            }
        }

        if (channelsDirty) {
            persistChannelsLocked()
        }

        // 3. Load & incrementally migrate app config subscriptions
        var configDirty = false
        val loadedConfig = readJsonObject(configFile, AppConfig::class.java)
        configCache = if (loadedConfig != null && configFile.exists()) {
            val existingSubs = loadedConfig.subscriptions
                .map { it.trim() }
                .filter { it.isNotBlank() }
            val mergedSubs = LinkedHashSet<String>(existingSubs)
            val beforeSize = mergedSubs.size
            for (defaultSub in DEFAULT_SUBSCRIPTIONS) {
                mergedSubs.add(defaultSub)
            }
            if (mergedSubs.size != beforeSize || existingSubs.size != loadedConfig.subscriptions.size) {
                configDirty = true
            }
            loadedConfig.copy(subscriptions = mergedSubs.toList())
        } else {
            configDirty = true
            defaultAppConfig(channelsCache.firstOrNull()?.id.orEmpty())
        }

        if (configDirty) {
            persistConfigLocked()
        }

        emitChannelsLocked()
        emitConfigLocked()
    }

    private fun mergeMissingOfficialWebChannelsLocked(defaultWebChannels: List<Channel>): Boolean {
        if (defaultWebChannels.isEmpty()) return false
        var changed = false

        val existingWebIndexByKey = HashMap<String, Int>()
        for (idx in channelsCache.indices) {
            val ch = channelsCache[idx]
            if (ch.sources.isNotEmpty() && ch.sources.all { it.engine == EngineType.WEB }) {
                existingWebIndexByKey[normalizeChannelMatchKey(ch.name)] = idx
            }
        }

        for (incoming in defaultWebChannels) {
            val key = normalizeChannelMatchKey(incoming.name)
            val existingIdx = existingWebIndexByKey[key]
            if (existingIdx == null) {
                channelsCache.add(incoming.deepCopy())
                existingWebIndexByKey[key] = channelsCache.lastIndex
                changed = true
            } else {
                val existing = channelsCache[existingIdx]
                val mergedSources = existing.sources.map { it.copy() }.toMutableList()
                var sourceAdded = false
                for (src in incoming.sources) {
                    val trimmedUrl = src.url.trim()
                    if (trimmedUrl.isNotBlank() && mergedSources.none { it.url.trim() == trimmedUrl }) {
                        mergedSources.add(src.copy(url = trimmedUrl, label = "线路${mergedSources.size + 1}"))
                        sourceAdded = true
                    }
                }
                if (sourceAdded) {
                    channelsCache[existingIdx] = existing.copy(sources = mergedSources)
                    changed = true
                }
            }
        }
        return changed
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

    private fun loadDefaultWebChannelsFromAssets(): List<Channel> {
        return runCatching {
            val tvAutoText = appContext.assets.open(DEFAULT_TVAUTO_ASSET)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            parseTvAutoFormat(
                rawContent = tvAutoText,
                group = OFFICIAL_WEB_GROUP,
                sourceType = SourceType.CUSTOM
            )
        }.getOrDefault(emptyList())
    }

    private fun buildDefaultChannelsFromAssets(defaultWebChannels: List<Channel>): List<Channel> {
        val m3uChannels = runCatching {
            val m3uText = appContext.assets.open(DEFAULT_M3U_ASSET)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            parseM3u(m3uText, SourceType.SUBSCRIPTION)
        }.getOrDefault(emptyList())

        // Keep EXO stream channels and WEB official channels strictly isolated (no cross-engine merge)
        val isolatedStreamChannels = deduplicateWithinEngine(m3uChannels)
        val isolatedWebChannels = deduplicateWithinEngine(defaultWebChannels)

        return sortChannelsByGroupPriority(isolatedStreamChannels + isolatedWebChannels)
    }

    private fun deduplicateWithinEngine(channels: List<Channel>): List<Channel> {
        val result = LinkedHashMap<String, Channel>()
        for (channel in channels) {
            val key = normalizeChannelMatchKey(channel.name)
            val existing = result[key]
            if (existing != null) {
                for (src in channel.sources) {
                    val trimmedUrl = src.url.trim()
                    val exists = existing.sources.any { it.url.trim() == trimmedUrl }
                    if (!exists && trimmedUrl.isNotBlank()) {
                        existing.sources.add(src.copy(url = trimmedUrl, label = "线路${existing.sources.size + 1}"))
                    }
                }
            } else {
                result[key] = channel.deepCopy().copy(sources = deduplicateSourcesByUrl(channel.sources))
            }
        }
        return result.values.toList()
    }

    private fun defaultAppConfig(lastChannelId: String = ""): AppConfig = AppConfig(
        subscriptions = DEFAULT_SUBSCRIPTIONS.toList(),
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

    private data class FetchCandidate(
        val requestUrl: String,
        val mirrorHost: String?,
        val label: String
    )

    private data class FetchedSubscription(
        val sourceUrl: String,
        val content: String
    )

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

        private const val RAW_GITHUB_PREFIX = "raw."
        private const val RAW_GITHUB_DOMAIN = "githubusercontent.com"
        private const val RAW_GITHUB_BASE = "https://$RAW_GITHUB_PREFIX$RAW_GITHUB_DOMAIN"

        const val DEFAULT_SUBSCRIPTION_URL =
            "$RAW_GITHUB_BASE/YueChan/Live/refs/heads/main/GNTV.m3u"

        val DEFAULT_SUBSCRIPTIONS: List<String> = listOf(
            "$RAW_GITHUB_BASE/YueChan/Live/refs/heads/main/GNTV.m3u",
            "$RAW_GITHUB_BASE/YueChan/Live/refs/heads/main/APTV.m3u",
            "$RAW_GITHUB_BASE/iptv-org/iptv/master/streams/tw.m3u",
            "$RAW_GITHUB_BASE/iptv-org/iptv/master/streams/hk.m3u"
        )

        private const val MIRROR_PREFIX_3 = "mirror."
        private const val MIRROR_DOMAIN_3 = "ghproxy.com"

        val GITHUB_MIRROR_HOSTS: List<String> = listOf(
            "gh-proxy.com",
            "ghproxy.net",
            "$MIRROR_PREFIX_3$MIRROR_DOMAIN_3"
        )

        const val GROUP_HK_TW = "港台频道"
        const val GROUP_TAIWAN = "台湾频道"
        const val OFFICIAL_WEB_GROUP = "官方网页"
        const val GROUP_LOCAL = "地方频道"
        const val GROUP_INTERNATIONAL = "国际频道"
        const val DEFAULT_STREAM_GROUP = "默认频道"
        const val DEFAULT_WEB_GROUP = "网页直播"

        private const val PROBE_CONNECT_TIMEOUT_SEC = 3L
        private const val PROBE_READ_TIMEOUT_SEC = 6L
        private const val M3U_MAGIC_HEADER = "#EXTM3U"

        private const val CHANNELS_FILE_NAME = "channels.json"
        private const val SCRIPTS_FILE_NAME = "scripts.json"
        private const val CONFIG_FILE_NAME = "config.json"
        private const val DEFAULT_FETCH_USER_AGENT = "TiviAutoPro/1.0 (Android TV; OkHttp)"

        private val EXTINF_ATTR_REGEX = Regex("""([A-Za-z0-9_-]+)\s*=\s*"([^"]*)"""")
        private val TVAUTO_PAIR_REGEX = Regex(""""((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*;?""")
        private val CHANNEL_KEY_STRIP_REGEX = Regex("""[\s\-_—–]+""")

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

        fun isGitHubRawUrl(rawUrl: String): Boolean {
            val lower = rawUrl.trim().lowercase()
            return lower.contains("://$RAW_GITHUB_PREFIX$RAW_GITHUB_DOMAIN/")
        }

        fun buildMirrorUrl(mirrorHost: String, cleanTargetUrl: String): String {
            return "https://$mirrorHost/$cleanTargetUrl"
        }

        fun normalizeChannelMatchKey(name: String): String {
            return name.trim()
                .lowercase()
                .replace(CHANNEL_KEY_STRIP_REGEX, "")
        }

        fun normalizeGroupName(rawGroup: String?, sourceUrl: String = ""): String {
            val lowerUrl = sourceUrl.trim().lowercase()
            val trimmedGroup = rawGroup?.trim().orEmpty()
            val lowerGroup = trimmedGroup.lowercase()

            return when {
                lowerUrl.contains("/tw.m3u") || lowerUrl.endsWith("tw.m3u") -> GROUP_TAIWAN
                lowerUrl.contains("/hk.m3u") || lowerUrl.endsWith("hk.m3u") -> GROUP_HK_TW
                trimmedGroup.contains("台湾") || lowerGroup.contains("taiwan") -> GROUP_TAIWAN
                trimmedGroup.contains("香港") ||
                    trimmedGroup.contains("港台") ||
                    lowerGroup.contains("hong kong") ||
                    lowerGroup.contains("hongkong") -> GROUP_HK_TW
                trimmedGroup.isNotBlank() -> trimmedGroup
                else -> DEFAULT_STREAM_GROUP
            }
        }

        fun sortChannelsByGroupPriority(channels: List<Channel>): List<Channel> {
            return channels.sortedBy { groupPriority(it.group) }
        }

        private fun groupPriority(group: String): Int = when (group.trim()) {
            GROUP_HK_TW -> 0
            GROUP_TAIWAN -> 1
            OFFICIAL_WEB_GROUP -> 2
            GROUP_LOCAL -> 3
            GROUP_INTERNATIONAL -> 4
            else -> 5
        }

        fun deduplicateSourcesByUrl(sources: List<StreamSource>): MutableList<StreamSource> {
            val seen = HashSet<String>()
            val result = mutableListOf<StreamSource>()
            for (src in sources) {
                val trimmedUrl = src.url.trim()
                if (trimmedUrl.isNotEmpty() && seen.add(trimmedUrl)) {
                    result.add(
                        src.copy(
                            url = trimmedUrl,
                            label = src.label.ifBlank { "线路${result.size + 1}" }
                        )
                    )
                }
            }
            return result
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
            return parseMultipleM3uWithOrigins(listOf("" to rawContent), sourceType)
        }

        fun parseMultipleM3u(
            payloads: List<String>,
            sourceType: SourceType = SourceType.SUBSCRIPTION
        ): List<Channel> {
            return parseMultipleM3uWithOrigins(payloads.map { "" to it }, sourceType)
        }

        fun parseMultipleM3uWithOrigins(
            payloads: List<Pair<String, String>>,
            sourceType: SourceType = SourceType.SUBSCRIPTION
        ): List<Channel> {
            val aggregated = LinkedHashMap<String, Channel>()

            for ((sourceUrl, rawContent) in payloads) {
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
                                val matchKey = normalizeChannelMatchKey(channelName)
                                val groupName = normalizeGroupName(pendingGroup, sourceUrl)
                                val logoUrl = pendingLogo?.trim().orEmpty()
                                val ua = pendingUserAgent?.trim().orEmpty()
                                val ref = pendingReferer?.trim().orEmpty()

                                val existing = aggregated[matchKey]
                                if (existing != null) {
                                    val duplicate = existing.sources.any { it.url.trim() == cleanedUrl }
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
                                    val upgradedLogo = existing.logo.ifBlank { logoUrl }
                                    val upgradedGroup = if (existing.group == DEFAULT_STREAM_GROUP && groupName != DEFAULT_STREAM_GROUP) {
                                        groupName
                                    } else {
                                        existing.group
                                    }
                                    if (upgradedLogo != existing.logo || upgradedGroup != existing.group) {
                                        aggregated[matchKey] = existing.copy(
                                            logo = upgradedLogo,
                                            group = upgradedGroup
                                        )
                                    }
                                } else {
                                    aggregated[matchKey] = Channel(
                                        id = deterministicChannelId(sourceType, matchKey),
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

                val matchKey = normalizeChannelMatchKey(name)
                val existing = aggregated[matchKey]
                if (existing != null) {
                    val duplicate = existing.sources.any { it.url.trim() == cleanedUrl }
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
                    aggregated[matchKey] = Channel(
                        id = deterministicChannelId(sourceType, matchKey),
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
