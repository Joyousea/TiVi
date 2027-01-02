package com.example.dvr

import kotlinx.serialization.Serializable

@Serializable
enum class DvrStorageType {
    INTERNAL_APP,
    REMOVABLE_APP,
    SAF_TREE
}

@Serializable
data class DvrStorageLocation(
    val id: String,
    val label: String,
    val type: DvrStorageType,
    val pathOrUri: String,
    val freeBytes: Long = -1L,
    val totalBytes: Long = -1L,
    val isRemovable: Boolean = false,
    val isAvailable: Boolean = true
)

@Serializable
enum class DvrRecordFormat(
    val displayName: String,
    val shortBadge: String,
    val description: String,
    val isRecommended: Boolean = false
) {
    TS(
        displayName = "TS 直播原流（推荐）",
        shortBadge = "TS",
        description = "断流无缝续录、崩溃不丢档，完成后可一键秒转 MP4",
        isRecommended = true
    ),
    MP4_AUTO(
        displayName = "MP4（录后自动无损封装）",
        shortBadge = "TS→MP4",
        description = "录制时 TS 保底防丢档，停录自动秒转通用 .mp4"
    ),
    ORIGINAL(
        displayName = "跟随源原格式",
        shortBadge = "原格式",
        description = "直接保存源流原始容器（TS / MP4 / FLV / MKV）"
    )
}

@Serializable
enum class DvrQualityPolicy(
    val displayName: String,
    val description: String
) {
    BEST("最高画质（推荐）", "自动优选 HLS 最高码率清晰度"),
    BALANCED("均衡省流量", "优先选择 ≤ 3.2 Mbps 流畅清晰档")
}

@Serializable
enum class DvrReconnectPolicy(
    val displayName: String,
    val maxRetriesPerSource: Int,
    val maxTotalReconnects: Int
) {
    STANDARD("标准续录（推荐）", 3, 60),
    PERSISTENT("强力持久续录", 4, 150),
    OFF("仅单次尝试", 1, 0)
}

@Serializable
enum class DvrRecordingFilter(val label: String) {
    ALL("全部"),
    COMPLETED("已完成"),
    CONVERTIBLE_TS("可转 MP4"),
    PARTIAL("已保留")
}

@Serializable
data class DvrSettings(
    val format: DvrRecordFormat = DvrRecordFormat.TS,
    val keepOriginalAfterRemux: Boolean = false,
    val qualityPolicy: DvrQualityPolicy = DvrQualityPolicy.BEST,
    val reconnectPolicy: DvrReconnectPolicy = DvrReconnectPolicy.STANDARD,
    val defaultDurationMinutes: Int = 0, // 0=manual, -1=EPG end, >0=minutes
    val minFreeSpaceMb: Int = 100
)

@Serializable
enum class RecordingStatus {
    RECORDING,
    RECONNECTING,
    COMPLETED,
    PARTIAL,
    FAILED
}

@Serializable
data class RecordingItem(
    val id: String,
    val channelId: String,
    val channelName: String,
    val channelGroup: String = "",
    val programTitle: String = "",
    val sourceUrl: String = "",
    val storageId: String = "",
    val storageLabel: String = "",
    val filePathOrUri: String = "",
    val extraPartUris: List<String> = emptyList(),
    val mimeType: String = "video/mp2t",
    val startedAtMs: Long = 0L,
    val endedAtMs: Long = 0L,
    val durationSec: Long = 0L,
    val bytesWritten: Long = 0L,
    val reconnectCount: Int = 0,
    val segmentsStitched: Int = 0,
    val status: RecordingStatus = RecordingStatus.RECORDING,
    val errorMessage: String = "",
    val plannedEndAtMs: Long = 0L,
    val recordedFormat: String = "",
    val exportedMp4Uri: String = "",
    val lastExportNote: String = ""
) {
    fun allPlayableUris(): List<String> = buildList {
        if (filePathOrUri.isNotBlank()) add(filePathOrUri)
        extraPartUris.forEach { if (it.isNotBlank()) add(it) }
    }

    fun resolvedExtension(): String {
        val explicit = recordedFormat.orEmpty().trim().trimStart('.').lowercase()
        if (explicit in setOf("ts", "mp4", "flv", "mkv")) return explicit
        return when {
            mimeType.contains("mp4", true) || filePathOrUri.endsWith(".mp4", true) -> "mp4"
            mimeType.contains("flv", true) || filePathOrUri.endsWith(".flv", true) -> "flv"
            mimeType.contains("matroska", true) || filePathOrUri.endsWith(".mkv", true) -> "mkv"
            else -> "ts"
        }
    }

    fun isMp4Container(): Boolean = resolvedExtension() == "mp4"

    fun hasExportedMp4(): Boolean = !exportedMp4Uri.isNullOrBlank() || isMp4Container()

    fun canExportToMp4(): Boolean =
        status != RecordingStatus.RECORDING &&
            status != RecordingStatus.RECONNECTING &&
            bytesWritten > 0L

    fun displayFormatTag(): String {
        val ext = resolvedExtension().uppercase()
        return if (!isMp4Container() && !exportedMp4Uri.isNullOrBlank()) "$ext·MP4" else ext
    }
}

@Serializable
data class ActiveRecordingSnapshot(
    val id: String,
    val channelId: String,
    val channelName: String,
    val programTitle: String,
    val storageLabel: String,
    val status: RecordingStatus,
    val durationSec: Long,
    val bytesWritten: Long,
    val reconnectCount: Int,
    val segmentsStitched: Int,
    val plannedEndAtMs: Long,
    val formatLabel: String = "TS"
)

@Serializable
data class Mp4RemuxResult(
    val ok: Boolean,
    val outputPathOrUri: String = "",
    val outputDisplayName: String = "",
    val bytesWritten: Long = 0L,
    val elapsedMs: Long = 0L,
    val videoTrackIncluded: Boolean = false,
    val audioTrackIncluded: Boolean = false,
    val skippedAudioCodec: String = "",
    val transcodedAudioCodec: String = "",
    val errorMessage: String = ""
)
