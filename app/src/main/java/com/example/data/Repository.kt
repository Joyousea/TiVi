package com.example.data

import android.annotation.SuppressLint
import android.content.Context
import com.example.model.*
import com.google.gson.*
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.*
import okhttp3.*
import org.xmlpull.v1.*
import java.io.*
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.*
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import javax.net.ssl.*

class Repository private constructor(private val appContext: Context) {

    private val mutex = Mutex()
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var probeJob: Job? = null
    private val syncInFlight = AtomicBoolean(false)

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(SUB_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(SUB_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
        .writeTimeout(SUB_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
        .followRedirects(true).followSslRedirects(true).build()
    private val probeHttpClient: OkHttpClient = buildPermissiveProbeClient()
    private val permissivePlaylistClient: OkHttpClient = probeHttpClient.newBuilder()
        .connectTimeout(SUB_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(SUB_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
        .writeTimeout(SUB_READ_TIMEOUT_SEC, TimeUnit.SECONDS).build()
    private val epgHttpClient: OkHttpClient = httpClient.newBuilder().connectTimeout(6, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
    private val epgProgramsMap = ConcurrentHashMap<String, List<EpgProgram>>()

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

    suspend fun initialize() = mutex.withLock {
        if (!initialized) {
            withContext(Dispatchers.IO) {
                runCatching { loadOrSeedInternalLocked() }.onFailure {
                    runCatching { channelsFile.delete(); scriptsFile.delete(); configFile.delete() }
                    channelsCache.clear(); scriptsCache.clear(); configCache = defaultAppConfig()
                    loadOrSeedInternalLocked()
                }
            }
            initialized = true
        }
    }

    suspend fun getChannelsSnapshot(): List<Channel> { ensureInitialized(); return mutex.withLock { snapshotChannelsLocked() } }
    suspend fun getScriptsSnapshot(): List<UserScript> { ensureInitialized(); return mutex.withLock { scriptsCache.map { it.copy() } } }
    suspend fun getConfigSnapshot(): AppConfig { ensureInitialized(); return mutex.withLock { snapshotConfigLocked() } }
    fun getFavoriteChannelIdsSnapshot(): Set<String> = _config.value.favoriteChannelIds.toSet()
    fun shouldAutoSync(): Boolean = _config.value.let { it.autoRefreshMinutes > 0 && (System.currentTimeMillis() - it.lastSyncTimestampMs) > it.autoRefreshMinutes * 60_000L }

    fun getCurrentAndNextProgram(channel: Channel): Pair<EpgProgram?, EpgProgram?> {
        val tvgKey = channel.tvgId.trim().lowercase()
        val list = (if (tvgKey.isNotEmpty()) epgProgramsMap[tvgKey] else null)?.takeIf { it.isNotEmpty() }
            ?: epgProgramsMap[normalizeChannelMatchKey(channel.name)].orEmpty()
        if (list.isEmpty()) return null to null
        val nowMs = System.currentTimeMillis()
        val cur = list.firstOrNull { it.startMs <= nowMs && nowMs < it.endMs }
        return cur to list.firstOrNull { it != cur && it.startMs >= (cur?.endMs ?: nowMs) }
    }

    suspend fun getChannelById(channelId: String): Channel? { ensureInitialized(); return mutex.withLock { channelsCache.firstOrNull { it.id == channelId }?.deepCopy() } }
    suspend fun getChannelByNumber(channelNumber: Int): Channel? { if (channelNumber <= 0) return null; ensureInitialized(); return mutex.withLock { channelsCache.getOrNull(channelNumber - 1)?.deepCopy() } }
    suspend fun getGroups(): List<String> { ensureInitialized(); return mutex.withLock { channelsCache.map { it.group }.distinct() } }

    suspend fun addOrUpdateCustomChannel(channel: Channel) {
        ensureInitialized()
        mutex.withLock {
            val cleaned = deduplicateSourcesByUrl(channel.sources.mapIndexed { i, s ->
                s.copy(url = cleanStreamUrl(s.url), label = s.label.ifBlank { "线路${i + 1}" })
            }.filter { it.url.isNotBlank() })
            if (cleaned.isEmpty()) return
            val targetId = channel.id.ifBlank { "custom_${UUID.randomUUID().toString().take(8)}" }
            val normalized = channel.copy(id = targetId, name = channel.name.trim().ifBlank { "未命名频道" }, group = channel.group.trim().ifBlank { DEFAULT_WEB_GROUP }, sources = cleaned, sourceType = SourceType.CUSTOM)
            val idIdx = channelsCache.indexOfFirst { it.id == targetId }
            if (idIdx >= 0) channelsCache[idIdx] = normalized else {
                val key = normalizeChannelMatchKey(normalized.name)
                val sameIdx = channelsCache.indexOfFirst { it.sourceType == SourceType.CUSTOM && normalizeChannelMatchKey(it.name) == key }
                if (sameIdx >= 0) {
                    val existing = channelsCache[sameIdx]
                    val merged = existing.sources.map { it.copy() }.toMutableList().also { appendUniqueSources(it, normalized.sources) }
                    channelsCache[sameIdx] = existing.copy(group = normalized.group, logo = normalized.logo.ifBlank { existing.logo }, sources = merged)
                } else channelsCache.add(normalized)
            }
            unDismissChannelLocked(normalized)
            commitChannelsLocked()
        }
    }

    suspend fun removeChannel(channelId: String): Boolean {
        ensureInitialized()
        return mutex.withLock {
            val target = channelsCache.firstOrNull { it.id == channelId } ?: return@withLock false
            val removed = channelsCache.removeAll { it.id == channelId }
            if (!removed) return@withLock false
            val updatedFavs = configCache.favoriteChannelIds.filterNot { it == channelId }
            val newDismissedKeys = LinkedHashSet(configCache.dismissedChannelKeys).apply {
                addAll(channelDismissalKeys(target))
            }.toList()
            configCache = configCache.copy(
                favoriteChannelIds = updatedFavs,
                dismissedChannelKeys = newDismissedKeys
            )
            withContext(Dispatchers.IO) { persistConfigLocked() }
            emitConfigLocked()
            commitChannelsLocked()
            true
        }
    }

    /**
     * Deletes a single source line from a channel (built-in or custom) and persists a tombstone
     * so the deleted line won't reappear on restart or subscription sync.
     * Returns true if removed, and sets channelRemoved=true when the last line was deleted.
     */
    suspend fun removeChannelSource(channelId: String, sourceIndex: Int): Pair<Boolean, Boolean> {
        ensureInitialized()
        return mutex.withLock {
            val idx = channelsCache.indexOfFirst { it.id == channelId }
            val ch = channelsCache.getOrNull(idx) ?: return@withLock (false to false)
            if (sourceIndex !in ch.sources.indices) return@withLock (false to false)
            val removedSource = ch.sources[sourceIndex]
            val srcKey = sourceDismissalKey(ch.name, removedSource.url)
            if (ch.sources.size <= 1) {
                channelsCache.removeAt(idx)
                val updatedFavs = configCache.favoriteChannelIds.filterNot { it == channelId }
                val newDismissedKeys = LinkedHashSet(configCache.dismissedChannelKeys).apply {
                    addAll(channelDismissalKeys(ch))
                }.toList()
                val newDismissedSources = LinkedHashSet(configCache.dismissedSourceUrls).apply {
                    if (srcKey.isNotBlank()) add(srcKey)
                }.toList()
                configCache = configCache.copy(
                    favoriteChannelIds = updatedFavs,
                    dismissedChannelKeys = newDismissedKeys,
                    dismissedSourceUrls = newDismissedSources
                )
                withContext(Dispatchers.IO) { persistConfigLocked() }
                emitConfigLocked()
                commitChannelsLocked()
                return@withLock (true to true)
            }
            val updatedSources = ch.sources.map { it.copy() }.toMutableList().apply {
                removeAt(sourceIndex)
            }
            for (i in updatedSources.indices) {
                val curLabel = updatedSources[i].label
                if (curLabel.startsWith("线路")) {
                    updatedSources[i] = updatedSources[i].copy(label = "线路${i + 1}")
                }
            }
            channelsCache[idx] = ch.copy(sources = updatedSources)
            if (srcKey.isNotBlank()) {
                val newDismissedSources = LinkedHashSet(configCache.dismissedSourceUrls).apply { add(srcKey) }.toList()
                configCache = configCache.copy(dismissedSourceUrls = newDismissedSources)
                withContext(Dispatchers.IO) { persistConfigLocked() }
                emitConfigLocked()
            }
            commitChannelsLocked()
            true to false
        }
    }

    /** Returns counts of user-dismissed built-in/synced channels and source lines. */
    fun getDismissedBuiltinCounts(): Pair<Int, Int> {
        val cfg = _config.value
        val chCount = cfg.dismissedChannelKeys.count { it.startsWith("id:") }
        val srcCount = cfg.dismissedSourceUrls.size
        return chCount to srcCount
    }

    /**
     * One-tap restore & merge of all built-in channels and source lines (clearing tombstones)
     * while preserving user custom channels, custom scripts, favorites, and custom subscriptions.
     */
    suspend fun restoreBuiltinSources(): RestoreBuiltinResult {
        ensureInitialized()
        val (defaultWeb, defaultExtraWeb, defaultIptv) = withContext(Dispatchers.IO) {
            val web = loadDefaultWebChannelsFromAssets()
            val extra = loadDefaultExtraWebChannelsFromAssets()
            val iptv = loadDefaultIptvChannelsFromAssets(web + extra)
            Triple(web, extra, iptv)
        }
        return mutex.withLock {
            val beforeChannelCount = channelsCache.size
            val beforeSourceCount = channelsCache.sumOf { it.sources.size }

            configCache = configCache.copy(
                subscriptions = LinkedHashSet(configCache.subscriptions).apply { addAll(DEFAULT_SUBSCRIPTIONS) }.toList(),
                dismissedChannelKeys = emptyList(),
                dismissedSourceUrls = emptyList()
            )

            mergeMissingOfficialWebChannelsLocked(defaultWeb)
            mergeMissingBuiltinExtraWebChannelsLocked(defaultExtraWeb)
            mergeMissingBuiltinIptvChannelsLocked(defaultIptv)
            mergeMissingBuiltinDefaultM3uChannelsLocked(allowEmptySubscriptionBase = true)
            pruneDeadNewsKidsSourcesLocked()

            val sorted = sortChannelsByGroupPriority(channelsCache)
            channelsCache.clear()
            channelsCache.addAll(sorted)

            withContext(Dispatchers.IO) { persistConfigLocked() }
            emitConfigLocked()
            commitChannelsLocked()

            val afterChannelCount = channelsCache.size
            val afterSourceCount = channelsCache.sumOf { it.sources.size }
            RestoreBuiltinResult(
                restoredChannels = (afterChannelCount - beforeChannelCount).coerceAtLeast(0),
                restoredSources = (afterSourceCount - beforeSourceCount).coerceAtLeast(0),
                totalChannelCount = afterChannelCount
            )
        }
    }
    suspend fun updateSourceHeaders(channelId: String, sourceIndex: Int, userAgent: String, referer: String): Boolean {
        ensureInitialized()
        return mutex.withLock {
            val idx = channelsCache.indexOfFirst { it.id == channelId }
            val ch = channelsCache.getOrNull(idx) ?: return@withLock false
            if (sourceIndex !in ch.sources.indices) return@withLock false
            val updated = ch.sources.toMutableList().apply { this[sourceIndex] = this[sourceIndex].copy(userAgent = userAgent.trim(), referer = referer.trim()) }
            channelsCache[idx] = ch.copy(sources = updated); commitChannelsLocked(); true
        }
    }

    suspend fun saveScript(script: UserScript) {
        ensureInitialized()
        mutex.withLock {
            val targetId = script.id.ifBlank { "script_${UUID.randomUUID().toString().take(8)}" }
            val norm = script.copy(id = targetId, name = script.name.trim().ifBlank { "未命名脚本" }, matchPattern = script.matchPattern.trim().ifBlank { "*" })
            val idx = scriptsCache.indexOfFirst { it.id == targetId }
            if (idx >= 0) scriptsCache[idx] = norm else scriptsCache.add(norm)
            withContext(Dispatchers.IO) { persistScriptsLocked() }; emitScriptsLocked()
        }
    }

    suspend fun deleteScript(scriptId: String): Boolean {
        ensureInitialized()
        return mutex.withLock { scriptsCache.removeAll { it.id == scriptId }.also { if (it) { withContext(Dispatchers.IO) { persistScriptsLocked() }; emitScriptsLocked() } } }
    }

    suspend fun toggleScript(scriptId: String, enabled: Boolean): Boolean {
        ensureInitialized()
        return mutex.withLock {
            val idx = scriptsCache.indexOfFirst { it.id == scriptId }; if (idx < 0) return@withLock false
            scriptsCache[idx] = scriptsCache[idx].copy(enabled = enabled)
            withContext(Dispatchers.IO) { persistScriptsLocked() }; emitScriptsLocked(); true
        }
    }

    suspend fun findMatchingScripts(url: String): List<UserScript> { ensureInitialized(); return mutex.withLock { scriptsCache.filter { it.enabled && matchesPattern(url, it.matchPattern) }.map { it.copy() } } }

    suspend fun promoteWorkingSource(channelId: String, workingUrl: String) {
        val targetUrl = cleanStreamUrl(workingUrl); if (channelId.isBlank() || targetUrl.isBlank()) return
        ensureInitialized()
        mutex.withLock {
            val idx = channelsCache.indexOfFirst { it.id == channelId }
            val ch = channelsCache.getOrNull(idx) ?: return@withLock
            val srcIdx = ch.sources.indexOfFirst { cleanStreamUrl(it.url) == targetUrl || it.url.trim() == workingUrl.trim() }
            if (srcIdx <= 0) return@withLock
            val reordered = ch.sources.map { it.copy() }.toMutableList().apply { add(0, removeAt(srcIdx)) }
            channelsCache[idx] = ch.copy(sources = reordered); commitChannelsLocked()
        }
    }

    suspend fun toggleFavoriteChannel(channelId: String): Boolean {
        val cleanId = channelId.trim(); if (cleanId.isBlank()) return false
        ensureInitialized()
        return mutex.withLock {
            val favs = LinkedHashSet(configCache.favoriteChannelIds)
            val isNowFavorite = if (favs.contains(cleanId)) { favs.remove(cleanId); false } else { favs.add(cleanId); true }
            configCache = configCache.copy(favoriteChannelIds = favs.toList())
            withContext(Dispatchers.IO) { persistConfigLocked() }; emitConfigLocked(); isNowFavorite
        }
    }

    suspend fun updateConfig(transform: (AppConfig) -> AppConfig) {
        ensureInitialized()
        mutex.withLock {
            val updated = transform(configCache)
            configCache = updated.copy(
                subscriptions = updated.subscriptions.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                favoriteChannelIds = updated.favoriteChannelIds.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                lastSyncTimestampMs = updated.lastSyncTimestampMs.coerceAtLeast(0L),
                epgUrls = updated.epgUrls.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                dismissedChannelKeys = updated.dismissedChannelKeys.map { it.trim() }.filter { it.isNotBlank() }.distinct(),
                dismissedSourceUrls = updated.dismissedSourceUrls.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            )
            withContext(Dispatchers.IO) { persistConfigLocked() }; emitConfigLocked()
        }
    }

    suspend fun updateLastChannelId(channelId: String) {
        ensureInitialized()
        mutex.withLock {
            if (configCache.lastChannelId == channelId) return
            configCache = configCache.copy(lastChannelId = channelId)
            withContext(Dispatchers.IO) { persistConfigLocked() }; emitConfigLocked()
        }
    }

    suspend fun importTvAutoText(rawText: String, replaceCustomWeb: Boolean = false): Int {
        ensureInitialized()
        val parsed = parseTvAutoFormat(rawText, group = DEFAULT_WEB_GROUP, sourceType = SourceType.CUSTOM)
        if (parsed.isEmpty()) return 0
        mutex.withLock {
            if (replaceCustomWeb) channelsCache.removeAll { it.sourceType == SourceType.CUSTOM && it.sources.all { s -> s.engine == EngineType.WEB } }
            for (incoming in parsed) {
                val key = normalizeChannelMatchKey(incoming.name)
                val idx = channelsCache.indexOfFirst { it.sourceType == SourceType.CUSTOM && it.sources.all { s -> s.engine == EngineType.WEB } && normalizeChannelMatchKey(it.name) == key }
                if (idx >= 0) {
                    val existing = channelsCache[idx]
                    val merged = existing.sources.map { it.copy() }.toMutableList().also { appendUniqueSources(it, incoming.sources) }
                    channelsCache[idx] = existing.copy(sources = merged)
                } else channelsCache.add(incoming.deepCopy())
                unDismissChannelLocked(incoming)
            }
            commitChannelsLocked()
        }
        return parsed.size
    }

    suspend fun importMixedPlaylist(
        rawContent: String,
        defaultGroup: String = GROUP_CUSTOM,
        replaceExistingCustom: Boolean = false
    ): Pair<Int, Int> {
        ensureInitialized()
        val fallbackGroup = defaultGroup.trim().ifBlank { GROUP_CUSTOM }
        val parsed = parseMixedPlaylist(rawContent, fallbackGroup)
        if (parsed.isEmpty()) return 0 to 0
        val totalLines = parsed.sumOf { it.sources.size }
        mutex.withLock {
            if (replaceExistingCustom) channelsCache.removeAll { it.sourceType == SourceType.CUSTOM }
            for (incoming in parsed) {
                val key = normalizeChannelMatchKey(incoming.name)
                val idx = channelsCache.indexOfFirst { it.sourceType == SourceType.CUSTOM && normalizeChannelMatchKey(it.name) == key }
                if (idx >= 0) {
                    val existing = channelsCache[idx]
                    val merged = existing.sources.map { it.copy() }.toMutableList().also { appendUniqueSources(it, incoming.sources) }
                    val mergedGroup = if (existing.group == fallbackGroup && incoming.group != fallbackGroup) incoming.group else existing.group
                    channelsCache[idx] = existing.copy(
                        group = mergedGroup,
                        logo = existing.logo.ifBlank { incoming.logo },
                        tvgId = existing.tvgId.ifBlank { incoming.tvgId },
                        sources = merged
                    )
                } else channelsCache.add(incoming.deepCopy())
                unDismissChannelLocked(incoming)
            }
            val sorted = sortChannelsByGroupPriority(channelsCache)
            channelsCache.clear(); channelsCache.addAll(sorted)
            commitChannelsLocked()
        }
        return parsed.size to totalLines
    }

    data class ImportPreview(
        val formatLabel: String,
        val channelCount: Int,
        val sourceCount: Int,
        val groups: List<String>
    )

    data class BatchImportResult(
        val succeededCount: Int,
        val failedCount: Int,
        val totalUrls: Int,
        val channels: Int,
        val sources: Int,
        val lastError: String? = null
    )

    suspend fun importFromUrl(
        playlistUrl: String,
        defaultGroup: String = GROUP_CUSTOM,
        saveAsSubscription: Boolean = true
    ): Pair<Int, Int> = importFromUrlWithOptions(
        playlistUrl = playlistUrl,
        defaultGroup = defaultGroup,
        saveAsSubscription = saveAsSubscription,
        replaceExistingCustom = false
    )

    suspend fun importFromUrlWithOptions(
        playlistUrl: String,
        defaultGroup: String = GROUP_CUSTOM,
        saveAsSubscription: Boolean = true,
        replaceExistingCustom: Boolean = false
    ): Pair<Int, Int> {
        val cleanUrl = normalizeRemotePlaylistUrl(cleanStreamUrl(playlistUrl))
        if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) {
            throw IllegalArgumentException("无效播放列表链接: $cleanUrl")
        }
        ensureInitialized()
        if (saveAsSubscription) {
            mutex.withLock {
                val updatedSubs = LinkedHashSet(configCache.subscriptions).apply { add(cleanUrl) }.toList()
                configCache = configCache.copy(subscriptions = updatedSubs)
                withContext(Dispatchers.IO) { persistConfigLocked() }; emitConfigLocked()
            }
            val syncRes = syncSubscriptions()
            if (!syncRes.success) throw IllegalStateException(syncRes.errorMessage ?: "订阅同步失败")
            val sourceTotal = mutex.withLock {
                channelsCache.filter { it.sourceType == SourceType.SUBSCRIPTION }.sumOf { it.sources.size }
            }
            return syncRes.subscriptionChannelCount to sourceTotal
        }
        val rawText = withContext(Dispatchers.IO) {
            fetchRawTextWithMirrorFallback(cleanUrl, AtomicReference(null))
        }
        return importMixedPlaylist(
            rawContent = rawText,
            defaultGroup = defaultGroup,
            replaceExistingCustom = replaceExistingCustom
        )
    }

    suspend fun importMultipleUrls(
        urls: List<String>,
        defaultGroup: String = GROUP_CUSTOM,
        saveAsSubscription: Boolean = true,
        replaceExistingCustom: Boolean = false
    ): BatchImportResult {
        val normalized = urls
            .map { normalizeRemotePlaylistUrl(cleanStreamUrl(it)) }
            .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
            .distinct()
        if (normalized.isEmpty()) {
            return BatchImportResult(0, urls.size, urls.size, 0, 0, "未检测到有效的 http(s):// 链接")
        }
        ensureInitialized()
        var succeeded = 0
        var failed = 0
        var totalChannels = 0
        var totalSources = 0
        var lastError: String? = null
        val preferredMirror = AtomicReference<String?>(null)

        if (saveAsSubscription) {
            val validAdded = mutableListOf<String>()
            val fetchOutcomes = withContext(Dispatchers.IO) {
                supervisorScope {
                    normalized.map { u ->
                        async { u to runCatching { fetchRawTextWithMirrorFallback(u, preferredMirror) } }
                    }.awaitAll()
                }
            }
            var firstReplaceDone = !replaceExistingCustom
            for ((u, res) in fetchOutcomes) {
                res.fold(
                    onSuccess = { body ->
                        if (body.contains(M3U_MAGIC_HEADER, true) || body.contains("#EXTINF:", true)) {
                            validAdded.add(u)
                            val parsed = parseMixedPlaylist(body, defaultGroup)
                            totalChannels += parsed.size
                            totalSources += parsed.sumOf { it.sources.size }
                            if (parsed.isNotEmpty()) succeeded++ else { failed++; lastError = "链接未解析到有效频道" }
                        } else {
                            val (c, s) = importMixedPlaylist(body, defaultGroup, replaceExistingCustom = !firstReplaceDone)
                            firstReplaceDone = true
                            if (c > 0) {
                                succeeded++; totalChannels += c; totalSources += s
                            } else {
                                failed++; lastError = "链接未解析到有效频道"
                            }
                        }
                    },
                    onFailure = { err ->
                        failed++; lastError = err.message ?: "链接拉取失败"
                    }
                )
            }
            if (validAdded.isNotEmpty()) {
                mutex.withLock {
                    val updatedSubs = LinkedHashSet(configCache.subscriptions).apply { addAll(validAdded) }.toList()
                    configCache = configCache.copy(subscriptions = updatedSubs)
                    withContext(Dispatchers.IO) { persistConfigLocked() }; emitConfigLocked()
                }
                syncSubscriptions()
            }
        } else {
            val fetchOutcomes = withContext(Dispatchers.IO) {
                supervisorScope {
                    normalized.map { u ->
                        async { u to runCatching { fetchRawTextWithMirrorFallback(u, preferredMirror) } }
                    }.awaitAll()
                }
            }
            var replaceNext = replaceExistingCustom
            for ((_, res) in fetchOutcomes) {
                res.fold(
                    onSuccess = { body ->
                        val (c, s) = importMixedPlaylist(body, defaultGroup, replaceExistingCustom = replaceNext)
                        if (c > 0) {
                            replaceNext = false
                            succeeded++; totalChannels += c; totalSources += s
                        } else {
                            failed++; lastError = "链接未解析到有效频道"
                        }
                    },
                    onFailure = { err ->
                        failed++; lastError = err.message ?: "链接拉取失败"
                    }
                )
            }
        }
        return BatchImportResult(succeeded, failed, normalized.size, totalChannels, totalSources, lastError)
    }

    suspend fun exportTvAutoText(onlyWebOrCustom: Boolean = false): String {
        ensureInitialized()
        val snapshot = mutex.withLock {
            if (onlyWebOrCustom) channelsCache.filter { it.sourceType == SourceType.CUSTOM || it.sources.any { s -> s.engine == EngineType.WEB } }.map { it.deepCopy() }
            else snapshotChannelsLocked()
        }
        return exportTvAutoFormat(snapshot)
    }

    suspend fun syncSubscriptions(overrideUrls: List<String>? = null): SyncResult {
        ensureInitialized()
        if (!syncInFlight.compareAndSet(false, true)) {
            return SyncResult(false, 0, 0, mutex.withLock { channelsCache.size }, "订阅正在同步中")
        }
        try {
            val urls = mutex.withLock { (overrideUrls ?: configCache.subscriptions).map { it.trim() }.filter { it.isNotBlank() }.distinct() }
            if (urls.isEmpty()) return SyncResult(false, 0, 0, mutex.withLock { channelsCache.size }, "未配置订阅链接")

            val preferredMirror = AtomicReference<String?>(null)
            val fetchResults = withContext(Dispatchers.IO) { supervisorScope { urls.map { u -> async { runCatching { fetchSubscriptionWithMirrorFallback(u, preferredMirror) } } }.awaitAll() } }
            val payloads = mutableListOf<Pair<String, String>>(); var lastError: String? = null
            fetchResults.forEach { r -> r.onSuccess { payloads.add(it) }.onFailure { lastError = it.message ?: "订阅拉取失败" } }
            if (payloads.isEmpty()) return SyncResult(false, 0, 0, mutex.withLock { channelsCache.size }, lastError ?: "所有订阅同步失败")

            val aggregatedSub = parseMultipleM3uWithOrigins(payloads, SourceType.SUBSCRIPTION)
            if (aggregatedSub.isEmpty()) return SyncResult(false, payloads.size, 0, mutex.withLock { channelsCache.size }, "未解析到有效频道条目")

            val (result, snapshotForProbe) = mutex.withLock {
                val savedHeaders = HashMap<String, Pair<String, String>>()
                val preferredFirstUrl = HashMap<String, String>()
                channelsCache.filter { it.sourceType == SourceType.SUBSCRIPTION }.forEach { ch ->
                    val key = normalizeChannelMatchKey(ch.name)
                    ch.sources.firstOrNull()?.url?.trim()?.takeIf { it.isNotBlank() }?.let { preferredFirstUrl[key] = it }
                    ch.sources.forEach { s -> if (s.userAgent.isNotBlank() || s.referer.isNotBlank()) savedHeaders["$key|${s.url.trim()}"] = s.userAgent to s.referer }
                }
                val updatedSub = aggregatedSub.mapNotNull { ch ->
                    if (isChannelDismissedLocked(ch)) return@mapNotNull null
                    val key = normalizeChannelMatchKey(ch.name)
                    val filteredSources = ch.sources.filterNot { isSourceDismissedLocked(ch.name, it.url) }
                    if (filteredSources.isEmpty()) return@mapNotNull null
                    val deduped = deduplicateSourcesByUrl(filteredSources.map { s -> savedHeaders["$key|${s.url.trim()}"]?.let { s.copy(userAgent = it.first.ifBlank { s.userAgent }, referer = it.second.ifBlank { s.referer }) } ?: s })
                    preferredFirstUrl[key]?.let { best -> val i = deduped.indexOfFirst { it.url.trim() == best }; if (i > 0) deduped.add(0, deduped.removeAt(i)) }
                    ch.copy(sources = deduped)
                }
                val custom = channelsCache.filter { it.sourceType == SourceType.CUSTOM }.map { it.deepCopy() }
                channelsCache.clear()
                channelsCache.addAll(updatedSub + custom)
                mergeMissingBuiltinDefaultM3uChannelsLocked()
                pruneDeadNewsKidsSourcesLocked()
                val sorted = sortChannelsByGroupPriority(channelsCache)
                channelsCache.clear()
                channelsCache.addAll(sorted)
                commitChannelsLocked()
                configCache = configCache.copy(lastSyncTimestampMs = System.currentTimeMillis())
                withContext(Dispatchers.IO) { persistConfigLocked() }; emitConfigLocked()
                SyncResult(true, payloads.size, updatedSub.size, channelsCache.size, lastError) to snapshotChannelsLocked()
            }
            scheduleBackgroundProbe(snapshotForProbe)
            return result
        } finally {
            syncInFlight.set(false)
        }
    }

    private fun scheduleBackgroundProbe(snapshot: List<Channel>) {
        probeJob?.cancel()
        probeJob = probeScope.launch { runCatching { probeAndSortHealthySources(snapshot) } }
    }

    suspend fun probeAndSortHealthySources(snapshot: List<Channel>) {
        val candidates = snapshot.filter { ch -> ch.sources.size > 1 && ch.sources.any { it.engine == EngineType.EXO } }
            .sortedBy { ch -> when (ch.group.trim()) { GROUP_HK_TW -> 0; GROUP_TAIWAN -> 1; else -> 2 } }
        if (candidates.isEmpty()) return
        val semaphore = Semaphore(PROBE_CONCURRENCY)
        val sortedById: Map<String, List<StreamSource>> = withContext(Dispatchers.IO) {
            coroutineScope {
                candidates.map { ch ->
                    async {
                        val latencies = ch.sources.map { s -> if (s.engine != EngineType.EXO) 0L else semaphore.withPermit { if (!isActive) Long.MAX_VALUE else probeStreamLatencyMs(s) } }
                        ch.id to sortSourcesByLatency(ch.sources, latencies)
                    }
                }.awaitAll().toMap()
            }
        }
        if (sortedById.isEmpty()) return
        mutex.withLock {
            var changed = false
            for (idx in channelsCache.indices) {
                val cur = channelsCache[idx]; val order = sortedById[cur.id] ?: continue
                val rank = HashMap<String, Int>(order.size).apply { order.forEachIndexed { p, s -> this[s.url.trim()] = p } }
                val reordered = cur.sources.withIndex().sortedBy { (i, s) -> (rank[s.url.trim()] ?: Int.MAX_VALUE).toLong() * 10_000L + i }.map { it.value.copy() }.toMutableList()
                if (reordered.map { it.url.trim() } != cur.sources.map { it.url.trim() }) { channelsCache[idx] = cur.copy(sources = reordered); changed = true }
            }
            if (changed) commitChannelsLocked()
        }
    }

    private fun probeStreamLatencyMs(source: StreamSource): Long {
        val cleanUrl = cleanStreamUrl(source.url)
        if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) return Long.MAX_VALUE
        return runCatching {
            val req = Request.Builder().url(cleanUrl).header("User-Agent", source.userAgent.trim().ifBlank { DEFAULT_BROWSER_UA }).header("Accept", "*/*")
                .apply { if (source.referer.isNotBlank()) header("Referer", source.referer.trim()) }.get().build()
            val startNs = System.nanoTime()
            val response = probeHttpClient.newCall(req).execute()
            try {
                if (response.code !in 200..299) return@runCatching Long.MAX_VALUE
                val body = response.body?.source() ?: return@runCatching Long.MAX_VALUE
                val buf = ByteArray(PROBE_SAMPLE_BYTES); val read = body.read(buf, 0, buf.size)
                if (read > 0) {
                    val sample = String(buf, 0, read, Charsets.UTF_8).lowercase()
                    if (sample.contains("<html") || sample.contains("<!doctype html")) return@runCatching Long.MAX_VALUE
                }
                ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            } finally { runCatching { response.close() } }
        }.getOrDefault(Long.MAX_VALUE)
    }

    suspend fun syncEpg() {
        ensureInitialized()
        val (epgUrls, whitelist) = mutex.withLock {
            val urls = configCache.epgUrls.map { it.trim() }.filter { it.startsWith("http://", true) || it.startsWith("https://", true) }.distinct()
            val keys = HashSet<String>(channelsCache.size * 2)
            channelsCache.forEach { ch ->
                ch.tvgId.trim().lowercase().takeIf { it.isNotEmpty() }?.let(keys::add)
                normalizeChannelMatchKey(ch.name).takeIf { it.isNotEmpty() }?.let(keys::add)
            }
            urls to keys
        }
        if (epgUrls.isEmpty() || whitelist.isEmpty()) return
        val nowMs = System.currentTimeMillis()
        val parsed = withContext(Dispatchers.IO) {
            val merged = HashMap<String, MutableList<EpgProgram>>()
            for (url in epgUrls) runCatching {
                val req = Request.Builder().url(url).header("User-Agent", DEFAULT_FETCH_USER_AGENT).header("Accept", "*/*").get().build()
                epgHttpClient.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use
                    val rawStream = res.body?.byteStream() ?: return@use
                    parseXmltvStream(rawStream, url.lowercase().endsWith(".gz"), whitelist, nowMs - EPG_PAST_WINDOW_MS, nowMs + EPG_FUTURE_WINDOW_MS, merged)
                }
            }
            merged
        }
        if (parsed.isEmpty()) return
        epgProgramsMap.clear()
        parsed.forEach { (k, v) -> epgProgramsMap[k] = v.sortedBy { it.startMs }.distinctBy { it.startMs to it.title } }
    }

    suspend fun resetToDefaults() {
        probeJob?.cancel(); epgProgramsMap.clear()
        mutex.withLock {
            withContext(Dispatchers.IO) { channelsFile.delete(); scriptsFile.delete(); configFile.delete(); channelsCache.clear(); scriptsCache.clear(); loadOrSeedInternalLocked() }
            initialized = true
        }
    }

    private suspend fun ensureInitialized() { if (!initialized) initialize() }
    private suspend fun commitChannelsLocked() { withContext(Dispatchers.IO) { persistChannelsLocked() }; emitChannelsLocked() }

    private fun buildFetchCandidates(cleanUrl: String, preferredMirror: AtomicReference<String?>): List<Triple<String, String?, String>> =
        if (!isGitHubRawUrl(cleanUrl)) listOf(Triple(cleanUrl, null, "direct"))
        else buildList<Triple<String, String?, String>> {
            preferredMirror.get()?.takeIf { it.isNotBlank() }?.let { add(Triple(buildMirrorUrl(it, cleanUrl), it, it)) }
            add(Triple(cleanUrl, null, "direct"))
            GITHUB_MIRROR_HOSTS.filter { it != preferredMirror.get() }.forEach { add(Triple(buildMirrorUrl(it, cleanUrl), it, it)) }
        }

    private fun fetchSubscriptionWithMirrorFallback(rawUrl: String, preferredMirror: AtomicReference<String?>): Pair<String, String> {
        val cleanUrl = normalizeRemotePlaylistUrl(cleanStreamUrl(rawUrl))
        if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) throw IllegalArgumentException("无效订阅协议: $cleanUrl")
        var lastEx: Exception? = null
        for ((reqUrl, mirrorHost, label) in buildFetchCandidates(cleanUrl, preferredMirror)) try {
            val req = Request.Builder().url(reqUrl).header("User-Agent", DEFAULT_FETCH_USER_AGENT).header("Accept", "*/*").get().build()
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) { lastEx = IllegalStateException("HTTP ${res.code}: $label"); return@use }
                val bytes = res.body?.bytes() ?: ByteArray(0)
                val body = decodePlaylistBytes(bytes)
                if (!body.contains(M3U_MAGIC_HEADER, ignoreCase = true)) { lastEx = IllegalStateException("响应非有效 #EXTM3U: $label"); return@use }
                if (mirrorHost != null) preferredMirror.set(mirrorHost)
                return cleanUrl to body
            }
        } catch (e: Exception) { lastEx = e }
        throw lastEx ?: IllegalStateException("订阅拉取失败: $cleanUrl")
    }

    private fun fetchRawTextWithMirrorFallback(rawUrl: String, preferredMirror: AtomicReference<String?>): String {
        val cleanUrl = normalizeRemotePlaylistUrl(cleanStreamUrl(rawUrl))
        if (!cleanUrl.startsWith("http://", true) && !cleanUrl.startsWith("https://", true)) throw IllegalArgumentException("无效链接协议: $cleanUrl")
        var lastEx: Exception? = null
        for ((reqUrl, mirrorHost, label) in buildFetchCandidates(cleanUrl, preferredMirror)) try {
            val req = Request.Builder().url(reqUrl).header("User-Agent", DEFAULT_BROWSER_UA).header("Accept", "*/*").get().build()
            permissivePlaylistClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) { lastEx = IllegalStateException("HTTP ${res.code}: $label"); return@use }
                val bytes = res.body?.bytes() ?: ByteArray(0)
                val body = decodePlaylistBytes(bytes)
                if (body.isBlank()) { lastEx = IllegalStateException("响应内容为空: $label"); return@use }
                if (mirrorHost != null) preferredMirror.set(mirrorHost)
                return body
            }
        } catch (e: Exception) { lastEx = e }
        throw lastEx ?: IllegalStateException("远程列表拉取失败: $cleanUrl")
    }

    @Suppress("UNCHECKED_CAST", "USELESS_CAST")
    private fun loadOrSeedInternalLocked() {
        val defaultScripts = loadDefaultScriptsFromAssets()
        val defaultWeb = loadDefaultWebChannelsFromAssets()
        val defaultExtraWeb = loadDefaultExtraWebChannelsFromAssets()
        val defaultIptv = loadDefaultIptvChannelsFromAssets(defaultWeb + defaultExtraWeb)

        var scriptsDirty = false
        val loadedScripts = readJsonList<UserScript>(scriptsFile, SCRIPT_LIST_TYPE) { raw ->
            val rawId = raw.id as String?; val rawName = raw.name as String?; val rawPat = raw.matchPattern as String?; val rawCode = raw.jsCode as String?
            if (rawId == null || rawName == null || rawPat == null || rawCode == null) scriptsDirty = true
            UserScript(rawId?.trim()?.ifBlank { null } ?: "script_${UUID.randomUUID().toString().take(8)}", rawName?.trim()?.ifBlank { null } ?: "未命名脚本", rawPat?.trim()?.ifBlank { null } ?: "*", rawCode.orEmpty(), raw.enabled)
        }
        scriptsCache.clear()
        if (loadedScripts != null && scriptsFile.exists()) {
            scriptsCache.addAll(loadedScripts)
            val indexById = HashMap<String, Int>()
            scriptsCache.forEachIndexed { idx, s -> indexById[s.id] = idx }
            defaultScripts.forEach { def ->
                val existingIdx = indexById[def.id]
                if (existingIdx == null) {
                    scriptsCache.add(def.copy())
                    indexById[def.id] = scriptsCache.lastIndex
                    scriptsDirty = true
                } else {
                    val cur = scriptsCache[existingIdx]
                    if (def.id.startsWith("builtin_") && (cur.jsCode != def.jsCode || cur.matchPattern != def.matchPattern || cur.name != def.name)) {
                        scriptsCache[existingIdx] = def.copy(enabled = cur.enabled)
                        scriptsDirty = true
                    }
                }
            }
        } else { scriptsCache.addAll(defaultScripts); scriptsDirty = true }
        if (scriptsDirty) persistScriptsLocked()
        emitScriptsLocked()

        val loadedCfg = readJsonObject(configFile, AppConfig::class.java)
        val rawCfgSubsNullable = if (loadedCfg != null) loadedCfg.subscriptions as List<String?>? else null
        val hadDeprecatedSubs = rawCfgSubsNullable.orEmpty().any { (it as String?)?.let(::isDeprecatedSubscription) == true }

        // Load config BEFORE merging missing built-in channels so tombstones prevent deleted built-in items from coming back.
        var configDirty = false
        configCache = if (loadedCfg != null && configFile.exists()) {
            val rawLastId = loadedCfg.lastChannelId as String?; val rawFavs = loadedCfg.favoriteChannelIds as List<String?>?; val rawEpg = loadedCfg.epgUrls as List<String?>?
            val rawDismissedCh = loadedCfg.dismissedChannelKeys as List<String?>?
            val rawDismissedSrc = loadedCfg.dismissedSourceUrls as List<String?>?
            val nonBlank = rawCfgSubsNullable.orEmpty().mapNotNull { (it as String?)?.trim()?.takeIf { u -> u.isNotBlank() } }
            val cleaned = nonBlank.filterNot(::isDeprecatedSubscription)
            val merged = LinkedHashSet(cleaned).apply { addAll(DEFAULT_SUBSCRIPTIONS) }
            val cleanedFavs = rawFavs.orEmpty().mapNotNull { (it as String?)?.trim()?.takeIf { id -> id.isNotBlank() } }.distinct()
            val cleanedEpg = rawEpg.orEmpty().mapNotNull { (it as String?)?.trim()?.takeIf { u -> u.isNotBlank() } }.distinct()
            val cleanedDismissedCh = rawDismissedCh.orEmpty().mapNotNull { (it as String?)?.trim()?.takeIf { k -> k.isNotBlank() } }.distinct()
            val cleanedDismissedSrc = rawDismissedSrc.orEmpty().mapNotNull { (it as String?)?.trim()?.takeIf { u -> u.isNotBlank() } }.distinct()
            val finalEpg = cleanedEpg.ifEmpty { AppConfig.DEFAULT_EPG_URLS.toList() }
            val syncTs = loadedCfg.lastSyncTimestampMs.coerceAtLeast(0L)
            if (rawCfgSubsNullable == null || rawLastId == null || rawFavs == null || rawEpg == null || rawDismissedCh == null || rawDismissedSrc == null || cleaned.size != nonBlank.size || merged.size != cleaned.size || cleaned.size != rawCfgSubsNullable.size || cleanedFavs.size != rawFavs.size || cleanedEpg.isEmpty() || cleanedEpg.size != rawEpg.size || syncTs != loadedCfg.lastSyncTimestampMs) configDirty = true
            AppConfig(merged.toList(), loadedCfg.autoRefreshMinutes, rawLastId.orEmpty().trim(), cleanedFavs, syncTs, finalEpg, cleanedDismissedCh, cleanedDismissedSrc)
        } else { configDirty = true; defaultAppConfig() }

        var channelsDirty = false
        val loadedChannels = readJsonList<Channel>(channelsFile, CHANNEL_LIST_TYPE) { raw ->
            val rawType = raw.sourceType as SourceType?; val rawId = raw.id as String?; val rawName = raw.name as String?
            val rawGroup = raw.group as String?; val rawLogo = raw.logo as String?; val rawSources = raw.sources as List<StreamSource?>?; val rawTvgId = raw.tvgId as String?
            if (rawType == null || rawId == null || rawName == null || rawGroup == null || rawLogo == null || rawSources == null || rawTvgId == null) channelsDirty = true
            val sourceType = rawType ?: SourceType.SUBSCRIPTION; val name = rawName?.trim()?.ifBlank { null } ?: "未命名频道"
            val cleanSources = deduplicateSourcesByUrl(rawSources.orEmpty().mapIndexedNotNull { i, s ->
                if (s == null) { channelsDirty = true; return@mapIndexedNotNull null }
                val sUrl = s.url as String?; val sEngine = s.engine as EngineType?; val sUa = s.userAgent as String?; val sRef = s.referer as String?; val sLabel = s.label as String?
                if (sUrl == null || sEngine == null || sUa == null || sRef == null || sLabel == null) channelsDirty = true
                val url = cleanStreamUrl(sUrl.orEmpty()); if (url.isBlank()) return@mapIndexedNotNull null
                StreamSource(url, sEngine ?: EngineType.AUTO, sUa.orEmpty().trim(), sRef.orEmpty().trim(), sLabel?.trim()?.ifBlank { null } ?: "线路${i + 1}")
            })
            Channel(rawId?.trim()?.ifBlank { null } ?: deterministicChannelId(sourceType, name), name, rawGroup?.trim()?.ifBlank { null } ?: DEFAULT_STREAM_GROUP, rawLogo.orEmpty().trim(), cleanSources, sourceType, rawTvgId.orEmpty().trim())
        }
        channelsCache.clear()
        if (loadedChannels != null && channelsFile.exists()) {
            val nonEmpty = loadedChannels.filter { it.sources.isNotEmpty() }
            val filtered = if (hadDeprecatedSubs) nonEmpty.filter { it.sourceType != SourceType.SUBSCRIPTION || it.group.trim() in BUILTIN_SUBSCRIPTION_GROUP_WHITELIST }.also { if (it.size != nonEmpty.size) channelsDirty = true } else nonEmpty
            channelsCache.addAll(filtered)
            if (mergeMissingOfficialWebChannelsLocked(defaultWeb)) channelsDirty = true
            if (mergeMissingBuiltinExtraWebChannelsLocked(defaultExtraWeb)) channelsDirty = true
            if (mergeMissingBuiltinIptvChannelsLocked(defaultIptv)) channelsDirty = true
            if (mergeMissingBuiltinDefaultM3uChannelsLocked()) channelsDirty = true
            if (pruneDeadNewsKidsSourcesLocked()) channelsDirty = true
        } else { channelsCache.addAll(buildDefaultChannelsFromAssets(defaultWeb, defaultExtraWeb, defaultIptv)); channelsDirty = true }
        val sorted = sortChannelsByGroupPriority(channelsCache)
        if (sorted.map { it.id } != channelsCache.map { it.id }) { channelsCache.clear(); channelsCache.addAll(sorted); channelsDirty = true }
        if (channelsDirty) persistChannelsLocked()

        if (loadedCfg == null || !configFile.exists()) {
            configCache = defaultAppConfig(channelsCache.firstOrNull()?.id.orEmpty())
            configDirty = true
        }
        if (configDirty) persistConfigLocked()
        emitChannelsLocked(); emitConfigLocked()
    }

    private fun channelDismissalKeys(ch: Channel): Set<String> {
        val keys = LinkedHashSet<String>()
        if (ch.id.isNotBlank()) keys.add("id:${ch.id.trim()}")
        val nameKey = normalizeChannelMatchKey(ch.name)
        if (nameKey.isNotBlank()) {
            val bucket = if (ch.sources.isNotEmpty() && ch.sources.all { it.engine == EngineType.WEB }) "web" else "exo"
            keys.add("$bucket:$nameKey")
        }
        return keys
    }

    private fun sourceDismissalKey(channelName: String, url: String): String {
        val cleanUrl = cleanStreamUrl(url)
        if (cleanUrl.isBlank()) return ""
        return "${normalizeChannelMatchKey(channelName)}|$cleanUrl"
    }

    private fun isChannelDismissedLocked(ch: Channel): Boolean {
        val dismissed = configCache.dismissedChannelKeys
        if (dismissed.isEmpty()) return false
        return channelDismissalKeys(ch).any { it in dismissed }
    }

    private fun isSourceDismissedLocked(channelName: String, url: String): Boolean {
        val dismissed = configCache.dismissedSourceUrls
        if (dismissed.isEmpty()) return false
        val key = sourceDismissalKey(channelName, url)
        return key.isNotBlank() && key in dismissed
    }

    private suspend fun unDismissChannelLocked(ch: Channel) {
        val keysToRemove = channelDismissalKeys(ch)
        val sourceKeysToRemove = ch.sources.mapNotNull { s ->
            sourceDismissalKey(ch.name, s.url).takeIf { it.isNotBlank() }
        }.toSet()
        val newChKeys = configCache.dismissedChannelKeys.filterNot { it in keysToRemove }
        val newSrcKeys = configCache.dismissedSourceUrls.filterNot { it in sourceKeysToRemove }
        if (newChKeys.size != configCache.dismissedChannelKeys.size || newSrcKeys.size != configCache.dismissedSourceUrls.size) {
            configCache = configCache.copy(
                dismissedChannelKeys = newChKeys,
                dismissedSourceUrls = newSrcKeys
            )
            withContext(Dispatchers.IO) { persistConfigLocked() }
            emitConfigLocked()
        }
    }

    private fun mergeMissingOfficialWebChannelsLocked(defaults: List<Channel>): Boolean {
        if (defaults.isEmpty()) return false
        var changed = false; val webIndex = HashMap<String, Int>()
        channelsCache.forEachIndexed { i, ch -> if (ch.sources.isNotEmpty() && ch.sources.all { it.engine == EngineType.WEB }) webIndex[normalizeChannelMatchKey(ch.name)] = i }
        for (incoming in defaults) {
            if (isChannelDismissedLocked(incoming)) continue
            val visibleSources = incoming.sources.filterNot { isSourceDismissedLocked(incoming.name, it.url) }
            if (visibleSources.isEmpty()) continue
            val key = normalizeChannelMatchKey(incoming.name); val idx = webIndex[key]
            if (idx == null) { channelsCache.add(incoming.deepCopy().copy(sources = visibleSources.map { it.copy() }.toMutableList())); webIndex[key] = channelsCache.lastIndex; changed = true }
            else {
                val existing = channelsCache[idx]; val merged = existing.sources.map { it.copy() }.toMutableList()
                var updated = appendUniqueSources(merged, visibleSources)
                val preferredUrl = visibleSources.firstOrNull()?.url?.trim().orEmpty()
                val curFirst = merged.firstOrNull()?.url?.trim().orEmpty()
                val shouldPromote = preferredUrl.isNotBlank() && curFirst != preferredUrl && (
                    (preferredUrl.contains("tv.cctv.com/live/") && curFirst.contains("yangshipin.cn")) ||
                    curFirst.contains("hkatv.com/live") ||
                    curFirst.contains("hkatv.com/zh-CN") ||
                    curFirst.contains("setn.com/Online.aspx") ||
                    curFirst.contains("pts.org.tw/live.html") ||
                    curFirst.equals("https://www.pts.org.tw/", ignoreCase = true) ||
                    curFirst.contains("mnews.tw/live") ||
                    curFirst.equals("https://www.mnews.tw/", ignoreCase = true) ||
                    curFirst.equals("https://ctinews.com/live", ignoreCase = true) ||
                    (preferredUrl.contains("youtube.com/@") && curFirst.contains("youtube.com/watch?v=")) ||
                    (preferredUrl.contains("rthk.hk/tv/dtt") && curFirst.equals("https://www.rthk.hk/tv", ignoreCase = true))
                )
                if (shouldPromote) {
                    val targetIdx = merged.indexOfFirst { it.url.trim() == preferredUrl }
                    if (targetIdx > 0) {
                        merged.add(0, merged.removeAt(targetIdx))
                        for (j in merged.indices) merged[j] = merged[j].copy(label = "线路${j + 1}")
                        updated = true
                    }
                }
                if (updated) { channelsCache[idx] = existing.copy(sources = merged); changed = true }
            }
        }
        return changed
    }

    private fun mergeMissingBuiltinIptvChannelsLocked(defaults: List<Channel>): Boolean {
        if (defaults.isEmpty()) return false
        var changed = false
        val idIndex = HashMap<String, Int>()
        val exoNameIndex = HashMap<String, Int>()
        channelsCache.forEachIndexed { i, ch ->
            idIndex[ch.id] = i
            if (ch.sources.isNotEmpty() && ch.sources.all { it.engine == EngineType.EXO }) {
                exoNameIndex[normalizeChannelMatchKey(ch.name)] = i
            }
        }
        for (incoming in defaults) {
            if (isChannelDismissedLocked(incoming)) continue
            val visibleSources = incoming.sources.filterNot { isSourceDismissedLocked(incoming.name, it.url) }
            if (visibleSources.isEmpty()) continue
            val key = normalizeChannelMatchKey(incoming.name)
            val idx = idIndex[incoming.id] ?: exoNameIndex[key]
            if (idx == null) {
                channelsCache.add(incoming.deepCopy().copy(sources = visibleSources.map { it.copy() }.toMutableList()))
                val newIdx = channelsCache.lastIndex
                idIndex[incoming.id] = newIdx
                exoNameIndex[key] = newIdx
                changed = true
            } else {
                val existing = channelsCache[idx]
                if (existing.sources.all { it.engine == EngineType.EXO }) {
                    val merged = existing.sources.map { it.copy() }.toMutableList()
                    val added = appendUniqueSources(merged, visibleSources)
                    val newLogo = existing.logo.ifBlank { incoming.logo }
                    val newTvgId = existing.tvgId.ifBlank { incoming.tvgId }
                    if (added || newLogo != existing.logo || newTvgId != existing.tvgId) {
                        channelsCache[idx] = existing.copy(sources = merged, logo = newLogo, tvgId = newTvgId)
                        changed = true
                    }
                }
            }
        }
        return changed
    }

    private fun mergeMissingBuiltinExtraWebChannelsLocked(defaults: List<Channel>): Boolean {
        if (defaults.isEmpty()) return false
        var changed = false
        val webIndex = HashMap<String, Int>()
        channelsCache.forEachIndexed { i, ch ->
            if (ch.sources.isNotEmpty() && ch.sources.all { it.engine == EngineType.WEB }) {
                webIndex[normalizeChannelMatchKey(ch.name)] = i
            }
        }
        for (incoming in defaults) {
            if (isChannelDismissedLocked(incoming)) continue
            val visibleSources = incoming.sources.filterNot { isSourceDismissedLocked(incoming.name, it.url) }
            if (visibleSources.isEmpty()) continue
            val key = normalizeChannelMatchKey(incoming.name)
            val idx = webIndex[key]
            if (idx == null) {
                channelsCache.add(incoming.deepCopy().copy(sources = visibleSources.map { it.copy() }.toMutableList()))
                webIndex[key] = channelsCache.lastIndex
                changed = true
            } else {
                val existing = channelsCache[idx]
                val merged = existing.sources.map { it.copy() }.toMutableList()
                if (appendUniqueSources(merged, visibleSources)) {
                    channelsCache[idx] = existing.copy(sources = merged)
                    changed = true
                }
            }
        }
        return changed
    }

    private fun mergeMissingBuiltinDefaultM3uChannelsLocked(allowEmptySubscriptionBase: Boolean = false): Boolean {
        if (!allowEmptySubscriptionBase && channelsCache.none { it.sourceType == SourceType.SUBSCRIPTION } && configCache.dismissedChannelKeys.isEmpty()) return false
        val builtinGroups = runCatching {
            parseM3u(appContext.assets.open(DEFAULT_M3U_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }, SourceType.SUBSCRIPTION)
                .filter { it.group == GROUP_HK_TW || it.group == GROUP_TAIWAN || it.group == GROUP_INTERNATIONAL || it.group == GROUP_LOCAL || it.group == GROUP_NEWS || it.group == GROUP_KIDS }
        }.getOrDefault(emptyList())
        if (builtinGroups.isEmpty()) return false
        var changed = false
        val nameIndex = HashMap<String, Int>()
        channelsCache.forEachIndexed { i, ch ->
            if (ch.sources.isNotEmpty() && ch.sources.all { it.engine == EngineType.EXO }) {
                nameIndex[normalizeChannelMatchKey(ch.name)] = i
            }
        }
        for (incoming in builtinGroups) {
            if (isChannelDismissedLocked(incoming)) continue
            val visibleSources = incoming.sources.filterNot { isSourceDismissedLocked(incoming.name, it.url) }
            if (visibleSources.isEmpty()) continue
            val key = normalizeChannelMatchKey(incoming.name)
            val idx = nameIndex[key]
            if (idx == null) {
                channelsCache.add(incoming.deepCopy().copy(sources = visibleSources.map { it.copy() }.toMutableList()))
                nameIndex[key] = channelsCache.lastIndex
                changed = true
            } else {
                val existing = channelsCache[idx]
                val merged = existing.sources.map { it.copy() }.toMutableList()
                if (appendUniqueSources(merged, visibleSources)) {
                    channelsCache[idx] = existing.copy(sources = merged, tvgId = existing.tvgId.ifBlank { incoming.tvgId })
                    changed = true
                }
            }
        }
        return changed
    }

    private fun pruneDeadNewsKidsSourcesLocked(): Boolean {
        var changed = false
        val iterator = channelsCache.listIterator()
        while (iterator.hasNext()) {
            val ch = iterator.next()
            if (ch.group != GROUP_NEWS && ch.group != GROUP_KIDS) continue
            val filtered = ch.sources.filterNot { src ->
                DEAD_NEWS_KIDS_URLS.any { dead -> src.url.equals(dead, ignoreCase = true) || src.url.contains(dead, ignoreCase = true) }
            }.toMutableList()
            if (filtered.size != ch.sources.size) {
                changed = true
                if (filtered.isEmpty()) {
                    if (ch.name in RETIRED_EMPTY_KIDS_CHANNEL_NAMES) {
                        iterator.remove()
                    }
                } else {
                    for (j in filtered.indices) filtered[j] = filtered[j].copy(label = "线路${j + 1}")
                    iterator.set(ch.copy(sources = filtered))
                }
            }
        }
        return changed
    }

    private fun loadDefaultScriptsFromAssets(): List<UserScript> = runCatching {
        val text = appContext.assets.open(DEFAULT_SCRIPTS_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        if (text.isBlank()) return@runCatching emptyList()
        gson.fromJson<List<DefaultScriptDto>>(text, SCRIPT_DTO_LIST_TYPE).orEmpty().mapIndexedNotNull { i, d ->
            val code = d.jsCode?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
            val p = d.matchPattern?.trim()?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
            UserScript(d.id?.trim()?.ifBlank { null } ?: "builtin_script_${i + 1}", d.name?.trim()?.ifBlank { null } ?: "内置脚本 ${i + 1}", p, code, d.enabled ?: true)
        }
    }.getOrDefault(emptyList())

    private fun loadDefaultWebChannelsFromAssets(): List<Channel> = runCatching {
        parseTvAutoFormat(appContext.assets.open(DEFAULT_TVAUTO_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }, OFFICIAL_WEB_GROUP, SourceType.CUSTOM)
    }.getOrDefault(emptyList())

    private fun loadDefaultExtraWebChannelsFromAssets(): List<Channel> = runCatching {
        val raw = appContext.assets.open(DEFAULT_EXTRA_WEB_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        parseMixedPlaylist(raw, GROUP_NEWS).map { ch ->
            ch.copy(
                id = deterministicChannelId(SourceType.CUSTOM, "extra_web_${normalizeChannelMatchKey(ch.name)}"),
                sources = ch.sources.map { it.copy(engine = EngineType.WEB) }.toMutableList(),
                sourceType = SourceType.CUSTOM
            )
        }
    }.getOrDefault(emptyList())

    private fun loadDefaultIptvChannelsFromAssets(defaultWeb: List<Channel>): List<Channel> = runCatching {
        val raw = appContext.assets.open(DEFAULT_IPTV_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val reservedKeys = defaultWeb.mapTo(HashSet()) { normalizeChannelMatchKey(it.name) }
        parseM3u(raw, SourceType.CUSTOM).map { ch ->
            val rawKey = normalizeChannelMatchKey(ch.name)
            val displayName = if (rawKey in reservedKeys && !ch.name.endsWith("（组播）")) "${ch.name}（组播）" else ch.name
            ch.copy(
                id = deterministicChannelId(SourceType.CUSTOM, "iptv_$rawKey"),
                name = displayName,
                sources = deduplicateSourcesByUrl(ch.sources),
                sourceType = SourceType.CUSTOM
            )
        }
    }.getOrDefault(emptyList())

    private fun buildDefaultChannelsFromAssets(defaultWeb: List<Channel>, defaultExtraWeb: List<Channel>, defaultIptv: List<Channel>): List<Channel> {
        val m3u = runCatching { parseM3u(appContext.assets.open(DEFAULT_M3U_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }, SourceType.SUBSCRIPTION) }.getOrDefault(emptyList())
        return sortChannelsByGroupPriority(deduplicateWithinEngine(m3u) + deduplicateWithinEngine(defaultWeb) + deduplicateWithinEngine(defaultExtraWeb) + deduplicateWithinEngine(defaultIptv))
    }

    private fun deduplicateWithinEngine(channels: List<Channel>): List<Channel> {
        val out = LinkedHashMap<String, Channel>()
        channels.forEach { ch ->
            val key = normalizeChannelMatchKey(ch.name)
            out[key]?.let { appendUniqueSources(it.sources, ch.sources) } ?: run { out[key] = ch.deepCopy().copy(sources = deduplicateSourcesByUrl(ch.sources)) }
        }
        return out.values.toList()
    }

    private fun appendUniqueSources(target: MutableList<StreamSource>, incoming: List<StreamSource>): Boolean {
        var added = false
        incoming.forEach { s -> val u = s.url.trim(); if (u.isNotBlank() && target.none { it.url.trim() == u }) { target.add(s.copy(url = u, label = "线路${target.size + 1}")); added = true } }
        return added
    }

    private fun defaultAppConfig(lastChannelId: String = "") = AppConfig(DEFAULT_SUBSCRIPTIONS.toList(), DEFAULT_AUTO_REFRESH_MINUTES, lastChannelId, emptyList(), 0L, AppConfig.DEFAULT_EPG_URLS.toList(), emptyList(), emptyList())
    private fun snapshotChannelsLocked(): List<Channel> = channelsCache.map { it.deepCopy() }
    private fun snapshotConfigLocked(): AppConfig = configCache.copy(
        subscriptions = configCache.subscriptions.toList(),
        favoriteChannelIds = configCache.favoriteChannelIds.toList(),
        epgUrls = configCache.epgUrls.toList(),
        dismissedChannelKeys = configCache.dismissedChannelKeys.toList(),
        dismissedSourceUrls = configCache.dismissedSourceUrls.toList()
    )
    private fun emitChannelsLocked() { _channels.value = snapshotChannelsLocked() }
    private fun emitScriptsLocked() { _scripts.value = scriptsCache.map { it.copy() } }
    private fun emitConfigLocked() { _config.value = snapshotConfigLocked() }
    private fun persistChannelsLocked() = writeAtomicJson(channelsFile, gson.toJson(channelsCache))
    private fun persistScriptsLocked() = writeAtomicJson(scriptsFile, gson.toJson(scriptsCache))
    private fun persistConfigLocked() = writeAtomicJson(configFile, gson.toJson(configCache))
    private fun writeAtomicJson(target: File, json: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp").apply { writeText(json, Charsets.UTF_8) }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) { target.writeText(json, Charsets.UTF_8); tmp.delete() }
    }
    private inline fun <T : Any> readJsonList(file: File, type: java.lang.reflect.Type, sanitize: (T) -> T): List<T>? =
        if (!file.exists()) null else runCatching { file.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }?.let { gson.fromJson<List<T?>>(it, type)?.mapNotNull { item -> item?.let(sanitize) } } }.getOrNull()
    private fun <T> readJsonObject(file: File, clazz: Class<T>): T? =
        if (!file.exists()) null else runCatching { file.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }?.let { gson.fromJson(it, clazz) } }.getOrNull()
    private data class DefaultScriptDto(val id: String? = null, val name: String? = null, val matchPattern: String? = null, val jsCode: String? = null, val enabled: Boolean? = null)

    companion object {
        const val DEFAULT_M3U_ASSET = "default.m3u"
        const val DEFAULT_IPTV_ASSET = "iptv_yuechan.m3u"
        const val DEFAULT_TVAUTO_ASSET = "tvauto_default.txt"
        const val DEFAULT_EXTRA_WEB_ASSET = "extra_web_channels.txt"
        const val DEFAULT_SCRIPTS_ASSET = "default_scripts.json"
        private const val RAW_GITHUB_PREFIX = "raw."
        private const val RAW_GITHUB_DOMAIN = "githubusercontent.com"
        private const val RAW_GITHUB_BASE = "https://$RAW_GITHUB_PREFIX$RAW_GITHUB_DOMAIN"
        const val DEFAULT_SUBSCRIPTION_URL = "$RAW_GITHUB_BASE/YueChan/Live/refs/heads/main/GNTV.m3u"
        val DEFAULT_SUBSCRIPTIONS = listOf("$RAW_GITHUB_BASE/YueChan/Live/refs/heads/main/GNTV.m3u", "$RAW_GITHUB_BASE/YueChan/Live/refs/heads/main/APTV.m3u")
        private val DEPRECATED_SUBSCRIPTION_MARKERS = listOf("streams/hk.m3u", "streams/tw.m3u")
        private fun isDeprecatedSubscription(url: String): Boolean = url.trim().lowercase().let { lower -> DEPRECATED_SUBSCRIPTION_MARKERS.any { lower.contains(it) } }
        private const val MIRROR_PREFIX_3 = "mirror."
        private const val MIRROR_DOMAIN_3 = "ghproxy.com"
        val GITHUB_MIRROR_HOSTS = listOf("gh-proxy.com", "ghproxy.net", "$MIRROR_PREFIX_3$MIRROR_DOMAIN_3")

        const val GROUP_HK_TW = "港台频道"; const val GROUP_TAIWAN = "台湾频道"; const val OFFICIAL_WEB_GROUP = "官方网页"
        const val GROUP_CUSTOM = "自定义源"; const val GROUP_LOCAL = "地方频道"; const val GROUP_INTERNATIONAL = "国际频道"
        const val GROUP_NEWS = "新闻频道"; const val GROUP_KIDS = "儿童频道"; const val GROUP_YOUTUBE = "YouTube 直播"
        private val DEAD_NEWS_KIDS_URLS = setOf(
            "live-hls-web-aje.getaj.net/AJE/index.m3u8",
            "euronews.alteox.app/hls/en_stream.m3u8",
            "d1mpprlbe8tn2j.cloudfront.net/v1/master/7b67fbda7ab859400a821e9aa0deda20ab7ca3d2/euronewsLive",
            "abcnews-streams.akamaized.net/hls/live/2023560/abcnewshudson1/master.m3u8",
            "cbsnews.akamaized.net/hls/live/2020607/cbsnlineup_8/master.m3u8",
            "152.32.229.52:5050/4gtv-live017/index.m3u8",
            "livestream.pbskids.org/out/v1/1e3d77b418ad4a819b3f4c80ac0373b5/est.m3u8",
            "amg02333-pbs-amg02333c6-firetv-us-4236.playouts.now.amagi.tv/playlist.m3u8",
            "youtube.com/@FRANCE24English/live",
            "youtube.com/@DreamWorksTV/live",
            "youtube.com/@DreamWorksTV/videos",
            "youtube.com/@PeacockKids/live",
            "youtube.com/@PeacockKids/videos",
            "youtube.com/@DreamWorksJR/live",
            "youtube.com/@DreamWorksJR/videos",
            "h5cdn3.kylintv.tv/live/tvbnews_iphone.m3u8",
            "r.jdshipin.com/CkuBd",
            "youtube.com/@tvbnewsofficial/videos",
            "youtube.com/@CtsTw/videos"
        )
        private val RETIRED_EMPTY_KIDS_CHANNEL_NAMES = setOf(
            "梦工厂动画（直连）",
            "PBS Retro 经典动画",
            "Peacock Kids 梦工厂精选",
            "DreamWorks JR 梦工厂幼儿"
        )
        const val GROUP_CCTV = "央视"; const val GROUP_SATELLITE = "卫视"; const val GROUP_DIGITAL = "数字"
        const val DEFAULT_STREAM_GROUP = "默认频道"; const val DEFAULT_WEB_GROUP = "网页直播"; const val DEFAULT_AUTO_REFRESH_MINUTES = 360
        private val BUILTIN_IPTV_GROUPS = setOf(GROUP_CCTV, GROUP_SATELLITE, GROUP_DIGITAL)
        private val BUILTIN_SUBSCRIPTION_GROUP_WHITELIST = setOf(GROUP_HK_TW, GROUP_TAIWAN, OFFICIAL_WEB_GROUP, GROUP_LOCAL, GROUP_INTERNATIONAL, GROUP_NEWS, GROUP_KIDS, GROUP_CCTV, GROUP_SATELLITE, GROUP_DIGITAL)

        private const val SUB_CONNECT_TIMEOUT_SEC = 3L; private const val SUB_READ_TIMEOUT_SEC = 6L
        private const val PROBE_TIMEOUT_SEC = 2L; private const val PROBE_CONCURRENCY = 8; private const val PROBE_SAMPLE_BYTES = 512
        private const val EPG_PAST_WINDOW_MS = 2 * 3_600_000L; private const val EPG_FUTURE_WINDOW_MS = 12 * 3_600_000L
        private const val M3U_MAGIC_HEADER = "#EXTM3U"
        private const val CHANNELS_FILE_NAME = "channels.json"; private const val SCRIPTS_FILE_NAME = "scripts.json"; private const val CONFIG_FILE_NAME = "config.json"
        private const val DEFAULT_FETCH_USER_AGENT = "TiviAutoPro/1.0 (Android TV; OkHttp)"
        const val DEFAULT_BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val EXTINF_ATTR_REGEX = Regex("""([A-Za-z0-9_-]+)\s*=\s*"([^"]*)"""")
        private val TVAUTO_PAIR_REGEX = Regex(""""((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*;?""")
        private val MULTI_URL_SPLIT_REGEX = Regex("#(?=(?:https?|rtmps?|rtsp|rtp|udp|igmp|mms)://)", RegexOption.IGNORE_CASE)
        private val GITHUB_BLOB_REGEX = Regex("""^https?://github\.com/([^/]+)/([^/]+)/blob/(.+)$""", RegexOption.IGNORE_CASE)
        private val GITEE_BLOB_REGEX = Regex("""^https?://gitee\.com/([^/]+)/([^/]+)/blob/(.+)$""", RegexOption.IGNORE_CASE)
        private val STREAM_PORT_REGEX = Regex(""":(1935|4022|5140|8000|8080|8081|8088|8090|8888|9000|9999)(/|\?|$)""")
        private val CHANNEL_KEY_STRIP_REGEX = Regex("""[\s\-_—–]+""")
        private val XMLTV_TZ_REGEX = Regex("""([+-])(\d{2}):?(\d{2})""")
        private val CHANNEL_LIST_TYPE = TypeToken.getParameterized(List::class.java, Channel::class.java).type
        private val SCRIPT_LIST_TYPE = TypeToken.getParameterized(List::class.java, UserScript::class.java).type
        private val SCRIPT_DTO_LIST_TYPE = TypeToken.getParameterized(List::class.java, DefaultScriptDto::class.java).type

        @Volatile private var instance: Repository? = null
        fun getInstance(context: Context): Repository = instance ?: synchronized(this) { instance ?: Repository(context.applicationContext).also { instance = it } }

        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        private fun buildPermissiveProbeClient(): OkHttpClient {
            val trustAll = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trustAll), SecureRandom()) }
            return OkHttpClient.Builder().connectTimeout(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS).readTimeout(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS)
                .writeTimeout(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS).followRedirects(true).followSslRedirects(true)
                .sslSocketFactory(ssl.socketFactory, trustAll).hostnameVerifier(HostnameVerifier { _, _ -> true }).build()
        }

        fun sortSourcesByLatency(sources: List<StreamSource>, latenciesMs: List<Long>): List<StreamSource> =
            sources.mapIndexed { i, s -> Triple(i, latenciesMs.getOrElse(i) { Long.MAX_VALUE }, s) }
                .sortedWith(compareBy<Triple<Int, Long, StreamSource>> { it.second }.thenBy { it.first }).map { it.third.copy() }
        fun isGitHubRawUrl(rawUrl: String): Boolean = rawUrl.trim().lowercase().contains("://$RAW_GITHUB_PREFIX$RAW_GITHUB_DOMAIN/")
        fun buildMirrorUrl(mirrorHost: String, cleanTargetUrl: String): String = "https://$mirrorHost/$cleanTargetUrl"
        fun normalizeChannelMatchKey(name: String): String = name.trim().lowercase().replace(CHANNEL_KEY_STRIP_REGEX, "")

        fun normalizeGroupName(rawGroup: String?, sourceUrl: String = ""): String {
            val u = sourceUrl.trim().lowercase(); val g = rawGroup?.trim().orEmpty(); val lg = g.lowercase()
            return when {
                u.contains("/tw.m3u") || u.endsWith("tw.m3u") -> GROUP_TAIWAN
                u.contains("/hk.m3u") || u.endsWith("hk.m3u") -> GROUP_HK_TW
                g.contains("台湾") || lg.contains("taiwan") -> GROUP_TAIWAN
                g.contains("香港") || g.contains("港台") || lg.contains("hong kong") || lg.contains("hongkong") -> GROUP_HK_TW
                g.isNotBlank() -> g; else -> DEFAULT_STREAM_GROUP
            }
        }

        fun sortChannelsByGroupPriority(channels: List<Channel>): List<Channel> = channels.sortedBy { ch ->
            val g = ch.group.trim()
            when {
                g == GROUP_HK_TW -> 0
                g == GROUP_TAIWAN -> 1
                g == OFFICIAL_WEB_GROUP -> 2
                g == GROUP_CUSTOM || (ch.sourceType == SourceType.CUSTOM && g != GROUP_LOCAL && g != GROUP_INTERNATIONAL && g != GROUP_NEWS && g != GROUP_KIDS && g !in BUILTIN_IPTV_GROUPS) -> 3
                g == GROUP_LOCAL -> 4
                g == GROUP_INTERNATIONAL -> 5
                g == GROUP_NEWS -> 6
                g == GROUP_KIDS -> 7
                g == GROUP_CCTV -> 8
                g == GROUP_SATELLITE -> 9
                g == GROUP_DIGITAL -> 10
                else -> 11
            }
        }

        fun deduplicateSourcesByUrl(sources: List<StreamSource>): MutableList<StreamSource> {
            val seen = HashSet<String>(); val out = mutableListOf<StreamSource>()
            sources.forEach { s -> val u = s.url.trim(); if (u.isNotEmpty() && seen.add(u)) out.add(s.copy(url = u, label = s.label.ifBlank { "线路${out.size + 1}" })) }
            return out
        }

        fun cleanStreamUrl(rawUrl: String): String = rawUrl.trim().replace("&amp%3B", "&", true).replace("&amp;", "&", true)
        fun parseM3u(rawContent: String, sourceType: SourceType = SourceType.SUBSCRIPTION): List<Channel> = parseMultipleM3uWithOrigins(listOf("" to rawContent), sourceType)
        fun parseMultipleM3u(payloads: List<String>, sourceType: SourceType = SourceType.SUBSCRIPTION): List<Channel> = parseMultipleM3uWithOrigins(payloads.map { "" to it }, sourceType)

        fun parseMultipleM3uWithOrigins(payloads: List<Pair<String, String>>, sourceType: SourceType = SourceType.SUBSCRIPTION): List<Channel> {
            val aggregated = LinkedHashMap<String, Channel>()
            for ((sourceUrl, rawContent) in payloads) {
                val content = rawContent.removePrefix("\uFEFF"); if (content.isBlank()) continue
                var pName: String? = null; var pGroup: String? = null; var pLogo: String? = null; var pUa: String? = null; var pRef: String? = null; var pTvgId: String? = null
                for (rawLine in content.lineSequence()) {
                    val line = rawLine.trim(); if (line.isEmpty()) continue
                    when {
                        line.startsWith("#EXTM3U", true) -> continue
                        line.startsWith("#EXTINF:", true) -> {
                            val body = line.substringAfter(":", ""); val split = findCommaOutsideQuotes(body)
                            val attrs = EXTINF_ATTR_REGEX.findAll(if (split >= 0) body.substring(0, split) else body).associate { it.groupValues[1].lowercase() to it.groupValues[2].trim() }
                            pName = (if (split >= 0) body.substring(split + 1).trim() else "").ifBlank { attrs["tvg-name"].orEmpty() }
                            pGroup = attrs["group-title"]; pLogo = attrs["tvg-logo"]; pTvgId = attrs["tvg-id"]
                            pUa = attrs["user-agent"] ?: attrs["http-user-agent"]; pRef = attrs["referer"] ?: attrs["http-referer"] ?: attrs["http-referrer"]
                        }
                        line.startsWith("#EXTGRP:", true) -> line.substringAfter(":", "").trim().takeIf { it.isNotBlank() && pGroup.isNullOrBlank() }?.let { pGroup = it }
                        line.startsWith("#EXTVLCOPT:", true) -> {
                            val opt = line.substringAfter(":", "").trim()
                            if (opt.startsWith("http-user-agent=", true)) pUa = opt.substringAfter("=").trim()
                            else if (opt.startsWith("http-referrer=", true) || opt.startsWith("http-referer=", true)) pRef = opt.substringAfter("=").trim()
                        }
                        line.startsWith("#") -> continue
                        else -> {
                            val url = cleanStreamUrl(line)
                            if (url.isNotBlank()) {
                                val name = pName?.trim()?.ifBlank { null } ?: "未命名频道"
                                val key = normalizeChannelMatchKey(name); val group = normalizeGroupName(pGroup, sourceUrl)
                                val logo = pLogo?.trim().orEmpty(); val ua = pUa?.trim().orEmpty(); val ref = pRef?.trim().orEmpty(); val tvgId = pTvgId?.trim().orEmpty()
                                val existing = aggregated[key]
                                if (existing != null) {
                                    if (existing.sources.none { it.url.trim() == url }) existing.sources.add(StreamSource(url, EngineType.EXO, ua, ref, "线路${existing.sources.size + 1}"))
                                    val newLogo = existing.logo.ifBlank { logo }; val newTvgId = existing.tvgId.ifBlank { tvgId }
                                    val newGroup = if (existing.group == DEFAULT_STREAM_GROUP && group != DEFAULT_STREAM_GROUP) group else existing.group
                                    if (newLogo != existing.logo || newGroup != existing.group || newTvgId != existing.tvgId) aggregated[key] = existing.copy(logo = newLogo, group = newGroup, tvgId = newTvgId)
                                } else aggregated[key] = Channel(deterministicChannelId(sourceType, key), name, group, logo, mutableListOf(StreamSource(url, EngineType.EXO, ua, ref, "线路1")), sourceType, tvgId)
                            }
                            pName = null; pGroup = null; pLogo = null; pUa = null; pRef = null; pTvgId = null
                        }
                    }
                }
            }
            return aggregated.values.toList()
        }

        fun parseTvAutoFormat(rawContent: String, group: String = DEFAULT_WEB_GROUP, sourceType: SourceType = SourceType.CUSTOM): List<Channel> {
            val content = rawContent.removePrefix("\uFEFF"); if (content.isBlank()) return emptyList()
            val aggregated = LinkedHashMap<String, Channel>()
            for (m in TVAUTO_PAIR_REGEX.findAll(content)) {
                val name = unescapeTvAutoField(m.groupValues[1]).trim(); val url = cleanStreamUrl(unescapeTvAutoField(m.groupValues[2]).trim())
                if (name.isBlank() || url.isBlank()) continue
                val key = normalizeChannelMatchKey(name); val existing = aggregated[key]
                if (existing != null) { if (existing.sources.none { it.url.trim() == url }) existing.sources.add(StreamSource(url, EngineType.WEB, label = "线路${existing.sources.size + 1}")) }
                else aggregated[key] = Channel(deterministicChannelId(sourceType, key), name, group.trim().ifBlank { DEFAULT_WEB_GROUP }, "", mutableListOf(StreamSource(url, EngineType.WEB, label = "线路1")), sourceType)
            }
            return aggregated.values.toList()
        }

        fun normalizeRemotePlaylistUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            GITHUB_BLOB_REGEX.matchEntire(trimmed)?.let { m ->
                return "$RAW_GITHUB_BASE/${m.groupValues[1]}/${m.groupValues[2]}/${m.groupValues[3]}"
            }
            GITEE_BLOB_REGEX.matchEntire(trimmed)?.let { m ->
                return "https://gitee.com/${m.groupValues[1]}/${m.groupValues[2]}/raw/${m.groupValues[3]}"
            }
            return trimmed
        }

        fun decodePlaylistBytes(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            val text = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (_: CharacterCodingException) {
                String(bytes, Charset.forName("GB18030"))
            }
            return text.removePrefix("\uFEFF")
        }

        fun inferEngineType(rawUrl: String): EngineType {
            val cleaned = cleanStreamUrl(rawUrl)
            if (com.example.player.YouTubeStreamResolver.isYouTubeUrl(cleaned)) return EngineType.WEB
            val lower = cleaned.lowercase()
            return if (
                lower.startsWith("rtmp://") || lower.startsWith("rtmps://") ||
                lower.startsWith("rtsp://") || lower.startsWith("rtp://") ||
                lower.startsWith("udp://") || lower.startsWith("igmp://") ||
                lower.startsWith("mms://") ||
                lower.contains(".m3u8") || lower.contains(".flv") || lower.contains(".mp4") ||
                lower.contains(".ts") || lower.contains(".mpd") ||
                lower.contains("/hls/") || lower.contains("/rtp/") || lower.contains("/udp/") ||
                STREAM_PORT_REGEX.containsMatchIn(lower)
            ) EngineType.EXO else EngineType.WEB
        }

        private fun isSupportedPlaylistUrl(url: String): Boolean {
            val lower = url.lowercase()
            return lower.startsWith("http://") || lower.startsWith("https://") ||
                lower.startsWith("rtmp://") || lower.startsWith("rtmps://") ||
                lower.startsWith("rtsp://") || lower.startsWith("rtp://") ||
                lower.startsWith("udp://") || lower.startsWith("igmp://") ||
                lower.startsWith("mms://")
        }

        fun previewMixedPlaylist(rawContent: String, defaultGroup: String = GROUP_CUSTOM): ImportPreview {
            val trimmed = rawContent.removePrefix("\uFEFF").trim()
            if (trimmed.isEmpty()) return ImportPreview("未识别", 0, 0, emptyList())
            val ytCount = com.example.player.YouTubeStreamResolver.extractAllYouTubeUrls(trimmed).size
            val formatLabel = when {
                trimmed.startsWith("[") || trimmed.startsWith("{") -> "JSON"
                trimmed.contains("#EXTM3U", true) || trimmed.contains("#EXTINF:", true) ->
                    if (ytCount > 0) "M3U（含 YouTube）" else "M3U / M3U8"
                trimmed.contains(",#genre#", true) ->
                    if (ytCount > 0) "TXT 分组源（含 YouTube）" else "TXT 分组源"
                TVAUTO_PAIR_REGEX.containsMatchIn(trimmed) -> "TVAuto / 骆驼源"
                ytCount > 0 -> "YouTube 直播源"
                else -> "TXT 列表"
            }
            val parsed = parseMixedPlaylist(trimmed, defaultGroup)
            val groups = parsed.map { it.group }.filter { it.isNotBlank() }.distinct()
            return ImportPreview(
                formatLabel = formatLabel,
                channelCount = parsed.size,
                sourceCount = parsed.sumOf { it.sources.size },
                groups = groups
            )
        }

        fun parseMixedPlaylist(rawContent: String, defaultGroup: String = GROUP_CUSTOM): List<Channel> {
            val content = rawContent.removePrefix("\uFEFF"); if (content.isBlank()) return emptyList()
            val fallbackGroup = defaultGroup.trim().ifBlank { GROUP_CUSTOM }
            val trimmedStart = content.trimStart()
            if (trimmedStart.startsWith("[") || trimmedStart.startsWith("{")) {
                val jsonChannels = parseJsonPlaylist(trimmedStart, fallbackGroup)
                if (jsonChannels.isNotEmpty()) return jsonChannels
            }
            val aggregated = LinkedHashMap<String, Channel>()
            var currentTxtGroup = fallbackGroup
            var pName: String? = null; var pGroup: String? = null; var pLogo: String? = null
            var pUa: String? = null; var pRef: String? = null; var pTvgId: String? = null

            fun resetPending() { pName = null; pGroup = null; pLogo = null; pUa = null; pRef = null; pTvgId = null }

            fun addEntry(name: String, group: String, rawUrls: String, logo: String = "", ua: String = "", ref: String = "", tvgId: String = "") {
                val cleanName = name.trim(); if (cleanName.isBlank()) return
                val urls = rawUrls.split(MULTI_URL_SPLIT_REGEX).map { cleanStreamUrl(it) }.filter { it.isNotBlank() && isSupportedPlaylistUrl(it) }
                if (urls.isEmpty()) return
                val key = normalizeChannelMatchKey(cleanName)
                val resolvedGroup = group.trim().ifBlank { fallbackGroup }
                val existing = aggregated[key]
                if (existing != null) {
                    urls.forEach { u ->
                        if (existing.sources.none { it.url.trim() == u }) {
                            existing.sources.add(StreamSource(u, inferEngineType(u), ua, ref, "线路${existing.sources.size + 1}"))
                        }
                    }
                    val newLogo = existing.logo.ifBlank { logo }
                    val newTvgId = existing.tvgId.ifBlank { tvgId }
                    val newGroup = if (existing.group == fallbackGroup && resolvedGroup != fallbackGroup) resolvedGroup else existing.group
                    if (newLogo != existing.logo || newGroup != existing.group || newTvgId != existing.tvgId) {
                        aggregated[key] = existing.copy(logo = newLogo, group = newGroup, tvgId = newTvgId)
                    }
                } else {
                    val srcList = deduplicateSourcesByUrl(urls.mapIndexed { i, u ->
                        StreamSource(u, inferEngineType(u), ua, ref, "线路${i + 1}")
                    })
                    aggregated[key] = Channel(deterministicChannelId(SourceType.CUSTOM, key), cleanName, resolvedGroup, logo, srcList, SourceType.CUSTOM, tvgId)
                }
            }

            for (rawLine in content.lineSequence()) {
                val line = rawLine.trim(); if (line.isEmpty()) continue
                when {
                    line.startsWith("//") || line.startsWith(";") -> continue
                    line.startsWith("#EXTM3U", true) -> continue
                    line.startsWith("#EXTINF:", true) -> {
                        val body = line.substringAfter(":", ""); val split = findCommaOutsideQuotes(body)
                        val attrs = EXTINF_ATTR_REGEX.findAll(if (split >= 0) body.substring(0, split) else body).associate { it.groupValues[1].lowercase() to it.groupValues[2].trim() }
                        pName = (if (split >= 0) body.substring(split + 1).trim() else "").ifBlank { attrs["tvg-name"].orEmpty() }
                        pGroup = attrs["group-title"]?.takeIf { it.isNotBlank() }
                        pLogo = attrs["tvg-logo"]; pTvgId = attrs["tvg-id"]
                        pUa = attrs["user-agent"] ?: attrs["http-user-agent"]
                        pRef = attrs["referer"] ?: attrs["http-referer"] ?: attrs["http-referrer"]
                    }
                    line.startsWith("#EXTGRP:", true) -> line.substringAfter(":", "").trim().takeIf { it.isNotBlank() && pGroup.isNullOrBlank() }?.let { pGroup = it }
                    line.startsWith("#EXTVLCOPT:", true) -> {
                        val opt = line.substringAfter(":", "").trim()
                        if (opt.startsWith("http-user-agent=", true)) pUa = opt.substringAfter("=").trim()
                        else if (opt.startsWith("http-referrer=", true) || opt.startsWith("http-referer=", true)) pRef = opt.substringAfter("=").trim()
                    }
                    line.startsWith("#EXTHTTP:", true) -> {
                        val jsonStr = line.substringAfter(":", "").trim()
                        runCatching {
                            val obj = JsonParser.parseString(jsonStr).asJsonObject
                            obj.entrySet().forEach { (k, v) ->
                                val valStr = v.asString.trim()
                                if (valStr.isNotBlank()) {
                                    if (k.equals("User-Agent", true)) pUa = valStr
                                    else if (k.equals("Referer", true) || k.equals("Referrer", true)) pRef = valStr
                                }
                            }
                        }
                    }
                    line.startsWith("#KODIPROP:", true) -> {
                        val opt = line.substringAfter(":", "").trim()
                        if (opt.startsWith("inputstream.adaptive.stream_headers=", true)) {
                            val hdrs = opt.substringAfter("=").trim()
                            hdrs.split('&').forEach { pair ->
                                val k = pair.substringBefore('=').trim()
                                val v = pair.substringAfter('=', "").trim()
                                if (v.isNotBlank()) {
                                    if (k.equals("User-Agent", true)) pUa = v
                                    else if (k.equals("Referer", true) || k.equals("Referrer", true)) pRef = v
                                }
                            }
                        }
                    }
                    line.startsWith("#") -> continue
                    line.contains(",#genre#", true) || line.contains("，#genre#", true) -> {
                        line.substringBefore(",").substringBefore("，").trim().takeIf { it.isNotBlank() }?.let { currentTxtGroup = it }
                        resetPending()
                    }
                    pName != null -> {
                        addEntry(
                            name = pName.orEmpty(),
                            group = pGroup ?: fallbackGroup,
                            rawUrls = line,
                            logo = pLogo?.trim().orEmpty(),
                            ua = pUa?.trim().orEmpty(),
                            ref = pRef?.trim().orEmpty(),
                            tvgId = pTvgId?.trim().orEmpty()
                        )
                        resetPending()
                    }
                    else -> {
                        val quotedMatches = TVAUTO_PAIR_REGEX.findAll(line).toList()
                        if (quotedMatches.isNotEmpty()) {
                            quotedMatches.forEach { m ->
                                addEntry(unescapeTvAutoField(m.groupValues[1]), currentTxtGroup, unescapeTvAutoField(m.groupValues[2]))
                            }
                        } else {
                            val commaIdx = line.indexOf(',').takeIf { it > 0 && it < line.lastIndex }
                                ?: line.indexOf('，').takeIf { it > 0 && it < line.lastIndex }
                                ?: -1
                            if (commaIdx > 0 && commaIdx < line.lastIndex) {
                                addEntry(line.substring(0, commaIdx), currentTxtGroup, line.substring(commaIdx + 1))
                            } else {
                                val ytUrls = com.example.player.YouTubeStreamResolver.extractAllYouTubeUrls(line)
                                ytUrls.forEach { ytUrl ->
                                    val ytGroup = if (currentTxtGroup == fallbackGroup && fallbackGroup == GROUP_CUSTOM) {
                                        GROUP_YOUTUBE
                                    } else {
                                        currentTxtGroup
                                    }
                                    val ytTitle = com.example.player.YouTubeStreamResolver.deriveFallbackTitle(ytUrl)
                                    addEntry(ytTitle, ytGroup, ytUrl)
                                }
                            }
                        }
                    }
                }
            }
            return aggregated.values.toList()
        }

        private fun parseJsonPlaylist(jsonText: String, fallbackGroup: String): List<Channel> = runCatching {
            val root = JsonParser.parseString(jsonText)
            val aggregated = LinkedHashMap<String, Channel>()
            fun pushChannel(name: String, group: String, urls: List<String>, logo: String = "", ua: String = "", ref: String = "") {
                val cleanName = name.trim(); if (cleanName.isBlank()) return
                val validUrls = urls.flatMap { it.split(MULTI_URL_SPLIT_REGEX) }
                    .map { cleanStreamUrl(it) }
                    .filter { it.isNotBlank() && isSupportedPlaylistUrl(it) }
                if (validUrls.isEmpty()) return
                val key = normalizeChannelMatchKey(cleanName)
                val resolvedGroup = group.trim().ifBlank { fallbackGroup }
                val existing = aggregated[key]
                if (existing != null) {
                    validUrls.forEach { u ->
                        if (existing.sources.none { it.url.trim() == u }) {
                            existing.sources.add(StreamSource(u, inferEngineType(u), ua, ref, "线路${existing.sources.size + 1}"))
                        }
                    }
                } else {
                    val srcList = deduplicateSourcesByUrl(validUrls.mapIndexed { i, u ->
                        StreamSource(u, inferEngineType(u), ua, ref, "线路${i + 1}")
                    })
                    aggregated[key] = Channel(deterministicChannelId(SourceType.CUSTOM, key), cleanName, resolvedGroup, logo, srcList, SourceType.CUSTOM)
                }
            }
            fun readObj(obj: JsonObject, defaultGroup: String) {
                val name = listOf("name", "title", "channel").firstNotNullOfOrNull { k ->
                    obj.get(k)?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotBlank() }
                } ?: return
                val group = listOf("group", "groupTitle", "group-title", "category").firstNotNullOfOrNull { k ->
                    obj.get(k)?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotBlank() }
                } ?: defaultGroup
                val logo = listOf("logo", "tvgLogo", "tvg-logo").firstNotNullOfOrNull { k ->
                    obj.get(k)?.takeIf { it.isJsonPrimitive }?.asString?.trim()
                }.orEmpty()
                val ua = obj.get("userAgent")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                val ref = obj.get("referer")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                val urls = mutableListOf<String>()
                obj.get("url")?.takeIf { it.isJsonPrimitive }?.asString?.let { urls.add(it) }
                obj.get("urls")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
                    if (el.isJsonPrimitive) urls.add(el.asString)
                }
                obj.get("sources")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { el ->
                    if (el.isJsonPrimitive) urls.add(el.asString)
                    else if (el.isJsonObject) el.asJsonObject.get("url")?.takeIf { it.isJsonPrimitive }?.asString?.let { urls.add(it) }
                }
                pushChannel(name, group, urls, logo, ua, ref)
            }
            fun walkArray(arr: JsonArray, group: String) {
                arr.forEach { el ->
                    if (!el.isJsonObject) return@forEach
                    val obj = el.asJsonObject
                    val nested = obj.get("channels")?.takeIf { it.isJsonArray }?.asJsonArray
                    if (nested != null) {
                        val g = obj.get("group")?.takeIf { it.isJsonPrimitive }?.asString ?: obj.get("name")?.takeIf { it.isJsonPrimitive }?.asString ?: group
                        walkArray(nested, g)
                    } else readObj(obj, group)
                }
            }
            when {
                root.isJsonArray -> walkArray(root.asJsonArray, fallbackGroup)
                root.isJsonObject -> {
                    val obj = root.asJsonObject
                    val arr = obj.get("channels")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?: obj.get("groups")?.takeIf { it.isJsonArray }?.asJsonArray
                        ?: obj.get("lives")?.takeIf { it.isJsonArray }?.asJsonArray
                    if (arr != null) walkArray(arr, fallbackGroup) else readObj(obj, fallbackGroup)
                }
            }
            aggregated.values.toList()
        }.getOrDefault(emptyList())

        fun exportTvAutoFormat(channels: List<Channel>): String = channels.flatMap { ch ->
            val n = escapeTvAutoField(ch.name); ch.sources.map { "\"$n\",\"${escapeTvAutoField(it.url)}\";" }
        }.joinToString("\n")

        fun parseXmltvTimeMs(raw: String?): Long? = runCatching {
            val s = raw?.trim().orEmpty(); if (s.length < 14) return@runCatching null
            val digits = s.substring(0, 14); if (!digits.all { it.isDigit() }) return@runCatching null
            val tail = s.substring(14).trim()
            val tz = XMLTV_TZ_REGEX.find(tail)?.let { TimeZone.getTimeZone("GMT${it.groupValues[1]}${it.groupValues[2]}:${it.groupValues[3]}") }
                ?: if (tail.startsWith("Z", true)) TimeZone.getTimeZone("GMT") else TimeZone.getTimeZone("GMT+8")
            SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply { isLenient = false; timeZone = tz }.parse(digits)?.time
        }.getOrNull()

        fun parseXmltvStream(
            rawStream: InputStream, forceGzip: Boolean, whitelist: Set<String>, windowStartMs: Long, windowEndMs: Long,
            out: MutableMap<String, MutableList<EpgProgram>> = HashMap()
        ): MutableMap<String, MutableList<EpgProgram>> {
            val buffered = BufferedInputStream(rawStream, 8192)
            val stream = if (forceGzip || isGzipHeader(buffered)) GZIPInputStream(buffered) else buffered
            val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }.newPullParser().apply { setInput(stream, "UTF-8") }
            val aliases = HashMap<String, MutableSet<String>>()
            var chId = ""; var progKeys: List<String> = emptyList(); var progStart = 0L; var progEnd = 0L; var progTitle = ""; var inTitle = false; var inDisplayName = false
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "channel" -> chId = parser.getAttributeValue(null, "id").orEmpty().trim()
                        "display-name" -> if (chId.isNotEmpty()) inDisplayName = true
                        "programme" -> {
                            val rawCh = parser.getAttributeValue(null, "channel").orEmpty().trim()
                            val matched = buildList { rawCh.lowercase().takeIf { it in whitelist }?.let(::add); aliases[rawCh]?.let(::addAll) }.distinct()
                            val st = if (matched.isNotEmpty()) parseXmltvTimeMs(parser.getAttributeValue(null, "start")) else null
                            val ed = if (st != null) parseXmltvTimeMs(parser.getAttributeValue(null, "stop")) else null
                            if (st != null && ed != null && ed > st && ed >= windowStartMs && st <= windowEndMs) { progKeys = matched; progStart = st; progEnd = ed; progTitle = "" } else progKeys = emptyList()
                        }
                        "title" -> if (progKeys.isNotEmpty()) inTitle = true
                    }
                    XmlPullParser.TEXT -> when {
                        inDisplayName -> parser.text?.trim()?.takeIf { it.isNotEmpty() }?.let { n ->
                            normalizeChannelMatchKey(n).takeIf { it in whitelist }?.let { aliases.getOrPut(chId) { HashSet() }.add(it) }
                            chId.lowercase().takeIf { it in whitelist }?.let { aliases.getOrPut(chId) { HashSet() }.add(it) }
                        }
                        inTitle && progTitle.isEmpty() -> progTitle = parser.text.orEmpty().trim()
                    }
                    XmlPullParser.END_TAG -> when (parser.name) {
                        "display-name" -> inDisplayName = false
                        "channel" -> { chId = ""; inDisplayName = false }
                        "title" -> inTitle = false
                        "programme" -> {
                            if (progKeys.isNotEmpty() && progTitle.isNotEmpty()) progKeys.forEach { k -> out.getOrPut(k) { mutableListOf() }.add(EpgProgram(k, progTitle, progStart, progEnd)) }
                            progKeys = emptyList(); progTitle = ""; inTitle = false
                        }
                    }
                }
                event = parser.next()
            }
            return out
        }

        private fun isGzipHeader(buffered: BufferedInputStream): Boolean = runCatching {
            buffered.mark(2); val b1 = buffered.read(); val b2 = buffered.read(); buffered.reset(); b1 == 0x1F && b2 == 0x8B
        }.getOrDefault(false)
        private fun findCommaOutsideQuotes(text: String): Int { var inQ = false; for (i in text.indices) when (text[i]) { '"' -> inQ = !inQ; ',' -> if (!inQ) return i }; return -1 }
        private fun escapeTvAutoField(v: String): String = v.replace("\\", "\\\\").replace("\"", "\\\"")
        private fun unescapeTvAutoField(v: String): String = v.replace("\\\"", "\"").replace("\\\\", "\\")
        private fun deterministicChannelId(sourceType: SourceType, name: String): String =
            "${if (sourceType == SourceType.SUBSCRIPTION) "sub" else "custom"}_" + MessageDigest.getInstance("SHA-256").digest(name.trim().lowercase().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }.take(12)
        private fun matchesPattern(url: String, pattern: String): Boolean {
            val t = pattern.trim(); return t.isEmpty() || t == "*" || Regex(Regex.escape(t).replace("\\*", ".*"), RegexOption.IGNORE_CASE).containsMatchIn(url)
        }
    }
}
