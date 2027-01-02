package com.example.model

import kotlinx.serialization.Serializable

@Serializable
enum class EngineType {
    AUTO,
    EXO,
    WEB
}

@Serializable
enum class SourceType {
    SUBSCRIPTION,
    CUSTOM
}

@Serializable
data class StreamSource(
    val url: String,
    val engine: EngineType = EngineType.AUTO,
    val userAgent: String = "",
    val referer: String = "",
    val label: String = "线路1"
)

@Serializable
data class Channel(
    val id: String,
    val name: String,
    val group: String,
    val logo: String = "",
    val sources: MutableList<StreamSource>,
    val sourceType: SourceType = SourceType.SUBSCRIPTION,
    val tvgId: String = ""
) {
    fun deepCopy(): Channel = copy(
        sources = sources.map { it.copy() }.toMutableList()
    )
}

@Serializable
data class EpgProgram(
    val channelKey: String,
    val title: String,
    val startMs: Long,
    val endMs: Long
)

@Serializable
data class UserScript(
    val id: String,
    val name: String,
    val matchPattern: String,
    val jsCode: String,
    val enabled: Boolean = true
)

@Serializable
data class AppConfig(
    val subscriptions: List<String>,
    val autoRefreshMinutes: Int = 0,
    val lastChannelId: String = "",
    val favoriteChannelIds: List<String> = emptyList(),
    val lastSyncTimestampMs: Long = 0L,
    val epgUrls: List<String> = DEFAULT_EPG_URLS,
    val dismissedChannelKeys: List<String> = emptyList(),
    val dismissedSourceUrls: List<String> = emptyList()
) {
    companion object {
        const val DEFAULT_EPG_URL = "http://epg.51zmt.top:8000/e.xml.gz"
        val DEFAULT_EPG_URLS = listOf(DEFAULT_EPG_URL)
    }
}

@Serializable
data class SyncResult(
    val success: Boolean,
    val syncedSubscriptions: Int,
    val subscriptionChannelCount: Int,
    val totalChannelCount: Int,
    val errorMessage: String? = null
)

@Serializable
data class RestoreBuiltinResult(
    val restoredChannels: Int,
    val restoredSources: Int,
    val totalChannelCount: Int
)
